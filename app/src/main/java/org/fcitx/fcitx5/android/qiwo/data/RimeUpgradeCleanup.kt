/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.data

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.composer.Composer
import org.yaml.snakeyaml.parser.ParserImpl
import org.yaml.snakeyaml.reader.StreamReader
import org.yaml.snakeyaml.resolver.Resolver
import org.fcitx.fcitx5.android.qiwo.sync.SyncConstants
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Runs before native startup, once per installed Rime asset fingerprint in each user directory. */
object RimeUpgradeCleanup {
    private const val PREFIX = "usr/share/rime-data/"
    private const val STAMP = ".qiwo-rime-assets.sha256"
    data class Result(val changed: Boolean, val removedSchemas: List<String> = emptyList())

    fun fingerprint(files: Map<String, String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        files.mapKeys { it.key.replace('\\', '/') }
            .filter { it.key.startsWith(PREFIX) && it.value.isNotEmpty() }.toSortedMap().forEach { (name, hash) ->
                digest.update(name.replace('\\', '/').toByteArray())
                digest.update(0.toByte())
                digest.update(hash.toByteArray())
                digest.update(0.toByte())
            }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun run(sharedDir: File, userDir: File, fingerprint: String, force: Boolean = false): Result {
        require(fingerprint.matches(Regex("[a-f0-9]{64}")))
        if (!sharedDir.isDirectory) return Result(false)
        require(sharedDir.canonicalFile != userDir.canonicalFile)
        check(userDir.mkdirs() || userDir.isDirectory)
        val stamp = RimeDataFiles.child(userDir, STAMP)
        if (!force && stamp.isFile && stamp.readText().trim() == fingerprint) return Result(false)
        RimeDataFiles.clearBuild(userDir)
        val removed = filterMissingSchemas(sharedDir, userDir)
        RimeDataFiles.write(stamp, fingerprint + "\n")
        return Result(true, removed)
    }

    private data class Edit(val start: Int, val end: Int, val replacement: String)

    private fun filterMissingSchemas(sharedDir: File, userDir: File): List<String> {
        val file = RimeDataFiles.child(userDir, "default.custom.yaml")
        if (!file.isFile) return emptyList()
        val text = file.readText()
        val options = LoaderOptions().apply {
            codePointLimit = 1024 * 1024
            maxAliasesForCollections = 20
        }
        // Use only parser/composer nodes: no JavaBean reflection or custom-tag construction.
        fun compose(source: String) = Composer(ParserImpl(StreamReader(source), options), Resolver(), options).singleNode
        val root = try { compose(text) } catch (_: RuntimeException) {
            return emptyList() // An unfamiliar/broken user file must never be rewritten by guessing.
        } ?: return emptyList()
        val edits = mutableListOf<Edit>()
        val removed = mutableListOf<String>()
        val seen = mutableSetOf<Node>()
        fun index(codePointIndex: Int) = text.offsetByCodePoints(0, codePointIndex)
        fun lineStart(line: Int): Int {
            if (line == 0) return 0
            var position = 0
            repeat(line) {
                val next = text.indexOf('\n', position)
                if (next < 0) return text.length
                position = next + 1
            }
            return position
        }
        fun schema(node: Node): String? = (node as? MappingNode)?.value?.firstOrNull {
            (it.keyNode as? ScalarNode)?.value == "schema"
        }?.valueNode?.let { it as? ScalarNode }?.value
        fun missing(id: String): Boolean = id.matches(Regex("[A-Za-z0-9_-]+")) &&
            !File(sharedDir, "$id.schema.yaml").isFile && !File(userDir, "$id.schema.yaml").isFile
        fun filter(parent: MappingNode, key: Node, sequence: SequenceNode) {
            // Anchors can be referenced outside this list. Leave such shared structures intact.
            if (sequence.anchor != null || sequence.value.any { it.anchor != null }) return
            val invalid = sequence.value.filter { node -> schema(node)?.let(::missing) == true }
            if (invalid.isEmpty()) return
            removed.addAll(invalid.mapNotNull(::schema))
            val start = index(sequence.startMark.index)
            val end = index(sequence.endMark.index)
            if (sequence.value.all { it in invalid }) {
                // An empty schema_list disables all schemas. Remove the obsolete override
                // instead, allowing the current bundled default.yaml list to take effect.
                if (parent.flowStyle == DumperOptions.FlowStyle.FLOW) {
                    val kept = parent.value.filterNot { it.keyNode === key }.map {
                        text.substring(index(it.keyNode.startMark.index), index(it.valueNode.endMark.index))
                    }
                    edits.add(Edit(index(parent.startMark.index), index(parent.endMark.index), kept.joinToString(", ", "{", "}")))
                } else {
                    val to = if (sequence.endMark.line > key.startMark.line)
                        lineStart(sequence.endMark.line) else text.indexOf('\n', end).let { if (it < 0) text.length else it + 1 }
                    val replacement = if (parent.value.size == 1)
                        " ".repeat(key.startMark.column) + "{}\n" else ""
                    edits.add(Edit(lineStart(key.startMark.line), to, replacement))
                }
                return
            }
            if (text[start] == '[') {
                val kept = sequence.value.filterNot { it in invalid }.map {
                    text.substring(index(it.startMark.index), index(it.endMark.index))
                }
                edits.add(Edit(start, end, kept.joinToString(", ", "[", "]")))
            } else {
                val firstLine = sequence.value.first().startMark.line
                val blockStart = lineStart(firstLine)
                val blockEnd = if (sequence.endMark.line > sequence.value.last().startMark.line)
                    lineStart(sequence.endMark.line) else text.indexOf('\n', end).let { if (it < 0) text.length else it + 1 }
                val kept = buildString {
                    sequence.value.forEachIndexed { position, node ->
                        val from = lineStart(node.startMark.line)
                        val to = if (position + 1 < sequence.value.size)
                            lineStart(sequence.value[position + 1].startMark.line) else blockEnd
                        val source = text.substring(from, to)
                        if (node !in invalid) append(source)
                        else source.lineSequence().filter { it.isBlank() || it.trimStart().startsWith('#') }
                            .forEach { if (it.isNotEmpty()) append(it).append('\n') }
                    }
                }
                edits.add(Edit(blockStart, blockEnd, kept))
            }
        }
        fun visit(node: Node, patch: Boolean = false) {
            if (!seen.add(node) || node !is MappingNode) return
            node.value.forEach {
                val name = (it.keyNode as? ScalarNode)?.value
                if (name == "schema_list" && it.valueNode is SequenceNode)
                    filter(node, it.keyNode, it.valueNode as SequenceNode)
                else if (!patch && name == "patch") visit(it.valueNode, true)
            }
        }
        visit(root)
        if (edits.isEmpty()) return emptyList()
        var updated = text
        edits.sortedByDescending { it.start }.forEach { updated = updated.replaceRange(it.start, it.end, it.replacement) }
        // Validate the edited syntax before backing up and atomically replacing the original.
        try { compose(updated) } catch (_: RuntimeException) { return emptyList() }
        val backup = File(userDir, "${SyncConstants.STATE_DIR}/upgrade-backups/${System.currentTimeMillis()}-${UUID.randomUUID()}/default.custom.yaml")
        check(backup.parentFile!!.mkdirs())
        file.copyTo(backup)
        RimeDataFiles.write(file, updated)
        return removed
    }
}
