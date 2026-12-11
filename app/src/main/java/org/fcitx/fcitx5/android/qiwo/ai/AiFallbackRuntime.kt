/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.ai

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.qiwo.data.RimeDataFiles
import org.fcitx.fcitx5.android.qiwo.sync.QiwoSync
import org.fcitx.fcitx5.android.utils.appContext

/** Credentials stay in credential-protected, backup-excluded app-private preferences. */
object AiFallbackRuntime {
    private val configGate = Mutex()
    private var service: AiFallbackService? = null
    private fun preferences() = appContext.getSharedPreferences("qiwo_ai_private", Context.MODE_PRIVATE)

    fun load(): AiFallbackService.Config {
        if ((appContext as FcitxApplication).isDirectBootMode) return AiFallbackService.Config()
        val p = preferences()
        return AiFallbackService.Config(p.getBoolean("enabled", false), p.getString("preset", "ollama")!!,
            p.getString("base", "http://127.0.0.1:11434/v1")!!, p.getString("model", "qwen2.5:1.5b")!!,
            p.getString("key", "")!!, p.getInt("timeout", 1500), p.getBoolean("auto", false),
            p.getInt("minimum", 12), p.getInt("debounce", 250))
    }

    @Synchronized fun restore(): Boolean {
        val config = runCatching { load() }.getOrDefault(AiFallbackService.Config())
        runCatching { service?.close() }
        service = null
        val next = AiFallbackService(QiwoSync.rimeUserDir)
        return try {
            next.configure(config).also { changed ->
                if (changed) RimeDataFiles.clearBuild(QiwoSync.rimeUserDir)
                service = next
            }
        } catch (_: Exception) { runCatching { next.close() }; service = null; false }
    }

    /** Blank Key preserves it only for the same endpoint, never sends an old Key to a new host. */
    suspend fun save(config: AiFallbackService.Config) = configGate.withLock {
        val old = load()
        val sameEndpoint = old.baseUrl.trimEnd('/') == config.baseUrl.trimEnd('/')
        require(sameEndpoint || config.apiKey.isNotEmpty() || old.apiKey.isEmpty() || config.providerPreset == "ollama" || !config.enabled) {
            "更改接口地址时请重新输入 Key"
        }
        val next = AiFallbackService.Config(config.enabled, config.providerPreset, config.baseUrl.trim(), config.model.trim(),
            config.apiKey.ifEmpty { if (sameEndpoint) old.apiKey else "" }, config.timeoutMs,
            config.autoLongSentence, config.autoMinLength, config.autoDebounceMs)
        next.validate()
        val persist = {
            check(preferences().edit().putBoolean("enabled", next.enabled).putString("preset", next.providerPreset)
                .putString("base", next.baseUrl).putString("model", next.model).putString("key", next.apiKey)
                .putInt("timeout", next.timeoutMs).putBoolean("auto", next.autoLongSentence)
                .putInt("minimum", next.autoMinLength).putInt("debounce", next.autoDebounceMs).commit()) { "无法保存 AI 设置" }
        }
        val mutation = {
            synchronized(this) {
                val root = QiwoSync.rimeUserDir
                val previous = service
                val files = listOf(AiFallbackService.STATE, AiFallbackService.PATCH).associate {
                    val file = RimeDataFiles.child(root, it)
                    file to if (file.isFile) file.readText() else null
                }
                val replacement = AiFallbackService(root)
                try {
                    replacement.configure(next)
                    service = replacement
                    persist()
                } catch (error: Exception) {
                    service = previous
                    replacement.retire()
                    for ((file, contents) in files) {
                        if (contents == null) file.delete() else RimeDataFiles.write(file, contents)
                    }
                    throw error
                }
                previous?.retire()
            }
        }
        if (old.enabled && !next.enabled) {
            mutation()
            QiwoSync.changeGrammarModel { RimeDataFiles.clearBuild(QiwoSync.rimeUserDir) }
        } else if (next.enabled) {
            QiwoSync.changeGrammarModel { mutation(); RimeDataFiles.clearBuild(QiwoSync.rimeUserDir) }
        } else mutation()
        Unit
    }

    @Synchronized fun stop() { try { service?.close() } finally { service = null } }
    fun testConnection(): String = synchronized(this) { service ?: error("请先启用并保存 AI 设置") }.testConnection()
}
