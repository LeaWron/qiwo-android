/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import org.json.JSONObject
import org.junit.Assert
import org.junit.Test
import java.time.Instant

/**
 * 清单线格式的跨端契约。
 *
 * `ManifestSerializer` 手写的字段名必须与 qiwo-sync-core 里 serde `rename`
 * 产出的完全一致——这是第三条「严格一致」注释，此前同样没有任何测试守着。
 * 任一端改了字段名，另一端就读不了对方的清单。
 *
 * 样本文件是 qiwo-sync-core 的 `qiwo-sync/tests/fixtures/manifest_sample.json`
 * 的逐字节副本，Rust 侧由 `manifest_contract.rs` 跑同一份。
 */
class ManifestContractTest {

    private val fixture = "/qiwo/sync/manifest_sample.json"

    /** 见 qiwo-sync-core 的 MANIFEST_SAMPLE_SHA256。 */
    private val sampleSha256 =
        "6dfdf212eec437cd21634ec696fe66c9e638eb15d529ae9755a875b956bb7fcc"

    private val manifestKeys = setOf("version", "deviceId", "frontend", "updatedAtUtc", "files")
    private val entryKeys = setOf("relativePath", "size", "sha256", "lastWriteUtc")

    private fun readSample(): String =
        javaClass.getResourceAsStream(fixture)?.bufferedReader()?.readText()
            ?: throw AssertionError("缺少清单样本 $fixture")

    @Test
    fun manifestSampleIsUnchangedOnBothSides() {
        val normalized = readSample().replace("\r\n", "\n")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        Assert.assertEquals(
            "清单样本已变更。请把 qiwo-sync-core 的 " +
                "qiwo-sync/tests/fixtures/manifest_sample.json 同步过来，" +
                "并在两个仓库里同时更新 sampleSha256。",
            sampleSha256,
            digest
        )
    }

    @Test
    fun manifestSampleDeserializesWithTheExpectedValues() {
        val manifest = ManifestSerializer.fromJsonBytes(readSample().toByteArray(Charsets.UTF_8))

        Assert.assertEquals(1, manifest.version)
        Assert.assertEquals("windows-main", manifest.deviceId)
        Assert.assertEquals("Weasel", manifest.frontend)
        Assert.assertEquals(Instant.parse("2026-08-31T12:34:56Z"), manifest.updatedAtUtc)
        Assert.assertEquals(2, manifest.files.size)

        val entry = manifest.files["sync/android-pixel-7/rime_frost.userdb.txt"]
            ?: throw AssertionError("嵌套条目应以相对路径为键")
        Assert.assertEquals("sync/android-pixel-7/rime_frost.userdb.txt", entry.relativePath)
        Assert.assertEquals(4096L, entry.size)
        Assert.assertEquals(
            "0011223344556677889900aabbccddeeff00112233445566778899aabbccddee",
            entry.sha256
        )
        Assert.assertEquals(Instant.parse("2026-08-31T09:08:07Z"), entry.lastWriteUtc)
    }

    /** 字段名本身就是契约。 */
    @Test
    fun serializedManifestUsesExactlyTheAgreedFieldNames() {
        val manifest = ManifestSerializer.fromJsonBytes(readSample().toByteArray(Charsets.UTF_8))
        val json = JSONObject(String(ManifestSerializer.toJsonBytes(manifest), Charsets.UTF_8))

        Assert.assertEquals("清单字段名", manifestKeys, json.keys().asSequence().toSet())

        val files = json.getJSONObject("files")
        for (path in files.keys()) {
            Assert.assertEquals(
                "条目字段名 ($path)",
                entryKeys,
                files.getJSONObject(path).keys().asSequence().toSet()
            )
        }
    }

    /**
     * Rust 侧的 eTag 是可选字段（`skip_serializing_if`），本端从不写它，
     * 必须能容忍它出现在远端清单里而不炸。
     */
    @Test
    fun anUnknownOptionalFieldIsToleratedOnRead() {
        val withETag = JSONObject(readSample()).apply {
            getJSONObject("files")
                .getJSONObject("default.custom.yaml")
                .put("eTag", "\"abc123\"")
        }.toString()

        val manifest = ManifestSerializer.fromJsonBytes(withETag.toByteArray(Charsets.UTF_8))
        Assert.assertEquals(2, manifest.files.size)
        Assert.assertEquals(128L, manifest.files.getValue("default.custom.yaml").size)
    }
}
