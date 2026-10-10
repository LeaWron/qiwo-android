/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.ui.main.settings

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.qiwo.sync.SyncChanges
import androidx.appcompat.app.AlertDialog
import androidx.core.view.setPadding
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreference
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.qiwo.sync.QiwoSync
import org.fcitx.fcitx5.android.qiwo.sync.SyncMode
import org.fcitx.fcitx5.android.qiwo.sync.SyncSummary
import org.fcitx.fcitx5.android.qiwo.sync.SyncWorker
import org.fcitx.fcitx5.android.qiwo.sync.WebDavConfig
import org.fcitx.fcitx5.android.ui.common.withLoadingDialog
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp

/** Qiwo WebDAV 同步设置页，配置保存到应用内部存储。 */
class QiwoSyncFragment : PreferenceFragmentCompat() {

    private var config: WebDavConfig = WebDavConfig()
    private var pending = SyncChanges.Pending(emptyList(), emptyList(), emptyList())
    private var resultText = "正在读取处理结果"
    private var pendingRevision = 0

    override fun onResume() {
        super.onResume()
        refreshPending()
    }

    private fun refreshPending() {
        val revision = ++pendingRevision
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { QiwoSync.pendingChanges() to QiwoSync.syncResultText() }
            }
            if (!isAdded || revision != pendingRevision) return@launch
            result.onSuccess { (changes, text) -> pending = changes;resultText = text }
                .onFailure { resultText = "读取待处理记录失败：${it.message ?: "请检查用户目录"}" }
            rebuildScreen()
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        config = QiwoSync.loadConfig()
        rebuildScreen()
    }

    private fun rebuildScreen() {
        preferenceScreen = preferenceManager.createPreferenceScreen(requireContext()).apply {
            addCategory(getString(R.string.qiwo_sync_server)) {
                addTextPreference(
                    R.string.qiwo_sync_server_url, config.serverUrl,
                    hint = "https://dav.example.com"
                ) { config = config.copy(serverUrl = it) }
                addTextPreference(
                    R.string.qiwo_sync_remote_path, config.remotePath,
                    hint = "qiwo-rime-sync"
                ) { config = config.copy(remotePath = it.ifBlank { "qiwo-rime-sync" }) }
                addTextPreference(
                    R.string.qiwo_sync_username, config.username
                ) { config = config.copy(username = it) }
                addTextPreference(
                    R.string.qiwo_sync_password, config.password,
                    password = true
                ) { config = config.copy(password = it) }
                addTextPreference(
                    R.string.qiwo_sync_device_id, config.deviceId
                ) { config = config.copy(deviceId = it.ifBlank { QiwoSync.defaultDeviceId() }) }
                addPreference(SwitchPreference(context).apply {
                    isPersistent = false
                    setTitle(R.string.qiwo_sync_auto)
                    setSummary(R.string.qiwo_sync_auto_summary)
                    isChecked = config.autoSync
                    setOnPreferenceChangeListener { _, newValue ->
                        config = config.copy(autoSync = newValue as Boolean)
                        persist()
                        true
                    }
                })
                addPreference(
                    R.string.qiwo_sync_interval,
                    getString(R.string.qiwo_sync_interval_summary, config.autoSyncMinutes)
                ) { editSyncInterval() }
            }
            addCategory("同步待处理") {
                addPreference("最近处理结果", resultText)
                addPreference("查看变更文件", "待合并 ${pending.merge.map { it.path }.distinct().size} 个；待部署 ${pending.deploy.map { it.path }.distinct().size} 个") {
                    AlertDialog.Builder(requireContext()).setTitle("变更文件")
                        .setMessage((pending.merge.map { "待合并：${it.path}（${it.operation}）" } +
                            pending.deploy.map { "待部署：${it.path}（${it.operation}）" } +
                            pending.review.map { "请检查：${it.path}（${it.operation}）" }).joinToString("\n").ifEmpty { "没有待处理变更" })
                        .setPositiveButton(android.R.string.ok, null).show()
                }
                if (pending.merge.isNotEmpty()) addPreference("重试合并词库", "等待至少 5 秒无输入后合并") { runPending(false) }
                if (pending.deploy.isNotEmpty()) addPreference("立即部署 Rime", "等待输入空闲后应用配置、方案与基础词典") { runPending(true) }
            }
            addCategory(getString(R.string.qiwo_sync_actions)) {
                addPreference(R.string.qiwo_sync_test) { runProbe() }
                addPreference(
                    R.string.qiwo_sync_now, R.string.qiwo_sync_now_summary
                ) { runSync(SyncMode.Sync) }
                addPreference(R.string.qiwo_sync_push) { runSync(SyncMode.Push) }
                addPreference(R.string.qiwo_sync_pull) { runSync(SyncMode.Pull) }
                addPreference(
                    R.string.qiwo_sync_apply_platform,
                    R.string.qiwo_sync_apply_platform_summary
                ) { confirmApplyPlatform() }
            }
        }
    }

    private fun androidx.preference.PreferenceGroup.addTextPreference(
        titleRes: Int,
        value: String,
        hint: String = "",
        password: Boolean = false,
        onChanged: (String) -> Unit
    ) {
        val title = getString(titleRes)
        val display = when {
            value.isEmpty() -> getString(R.string.qiwo_sync_unset)
            password -> "••••••"
            else -> value
        }
        addPreference(title, display) {
            val ctx = requireContext()
            val editText = EditText(ctx).apply {
                setText(value)
                if (hint.isNotEmpty()) setHint(hint)
                inputType = if (password)
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                else
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setPadding(dp(20))
            }
            AlertDialog.Builder(ctx)
                .setTitle(title)
                .setView(editText)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    onChanged(editText.text.toString().trim())
                    persist()
                    rebuildScreen()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun persist() {
        QiwoSync.saveConfig(config)
        SyncWorker.applySchedule(requireContext().applicationContext)
    }

    private fun editSyncInterval() {
        val ctx = requireContext()
        val editText = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(config.autoSyncMinutes.toString())
            selectAll()
            setPadding(dp(20))
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.qiwo_sync_interval)
            .setMessage(R.string.qiwo_sync_interval_hint)
            .setView(editText)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val minutes = editText.text.toString().trim().toIntOrNull()
                if (minutes == null || minutes < WebDavConfig.MIN_AUTO_SYNC_MINUTES) {
                    editText.error = getString(R.string.qiwo_sync_interval_invalid)
                } else {
                    config = config.copy(autoSyncMinutes = minutes)
                    persist()
                    rebuildScreen()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun runProbe() {
        val ctx = requireContext()
        lifecycleScope.withLoadingDialog(ctx) {
            val (ok, message) = QiwoSync.probe(config)
            ctx.toast(
                if (ok) getString(R.string.qiwo_sync_test_ok, message)
                else getString(R.string.qiwo_sync_test_fail, message)
            )
        }
    }

    private fun runSync(mode: SyncMode) = runSyncTask { QiwoSync.run(mode).toDisplayString() }

    private fun runPending(deploy: Boolean) = runSyncTask {
        if (deploy) QiwoSync.deployPending() else QiwoSync.mergePending()
    }

    private fun runSyncTask(action: suspend () -> String) {
        val ctx = requireContext()
        val dialog = AlertDialog.Builder(ctx).setTitle("同步任务")
            .setMessage("等待输入空闲后执行；网络传输期间可以正常输入。")
            .setNegativeButton("取消", null).setCancelable(false).create()
        dialog.show()
        val task = lifecycleScope.launch {
            try { ctx.toast(withContext(Dispatchers.IO) { action() }) }
            catch (_: kotlinx.coroutines.CancellationException) { ctx.toast("任务已取消，已下载内容和待处理状态已保留") }
            catch (error: Exception) { ctx.toast(error.message ?: "操作失败，待处理记录已保留") }
            finally { dialog.dismiss();if (isAdded) refreshPending() }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            it.isEnabled = false
            dialog.setMessage("正在取消；已开始的词库写入会等待安全结束。")
            task.cancel()
        }
    }

    private fun SyncSummary.toDisplayString(): String = buildString {
        append(if (hasErrors) getString(R.string.qiwo_sync_result_error, errors.first(), errors.size)
            else getString(R.string.qiwo_sync_result_ok, uploaded, downloaded, conflictsBackedUp))
        messages.forEach { append("\n");append(it) }
    }

    private fun confirmApplyPlatform() {
        val ctx = requireContext()
        AlertDialog.Builder(ctx)
            .setTitle(R.string.qiwo_sync_apply_platform)
            .setMessage(R.string.qiwo_sync_apply_platform_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ -> applyPlatform() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun applyPlatform() {
        val ctx = requireContext()
        val url = config.remoteUrl ?: run {
            ctx.toast(getString(R.string.qiwo_sync_test_fail, getString(R.string.qiwo_sync_unset)))
            return
        }
        lifecycleScope.withLoadingDialog(ctx) {
            QiwoSync.withExclusiveTask {
            val webDav = org.fcitx.fcitx5.android.qiwo.sync.WebDavClient(
                url,
                config.username.takeIf { it.isNotBlank() },
                config.password.takeIf { it.isNotBlank() }
            )
            org.fcitx.fcitx5.android.daemon.FcitxDaemon.stopFcitx()
            val ok = org.fcitx.fcitx5.android.qiwo.sync.PlatformSync.downloadAndApply(webDav)
            if (ok) {
                org.fcitx.fcitx5.android.utils.AppUtil.showRestartNotification(ctx)
                ctx.toast(R.string.qiwo_sync_apply_platform_done)
                kotlinx.coroutines.delay(400L)
                org.fcitx.fcitx5.android.utils.AppUtil.exit()
            } else {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.startFcitx()
                ctx.toast(getString(R.string.qiwo_sync_apply_platform_none))
            }
            }
        }
    }
}
