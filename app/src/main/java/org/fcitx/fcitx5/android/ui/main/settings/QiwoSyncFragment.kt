/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.ui.main.settings

import android.os.Bundle
import android.text.InputType
import android.widget.EditText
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

    private fun runSync(mode: SyncMode) {
        val ctx = requireContext()
        lifecycleScope.withLoadingDialog(ctx) {
            val summary = QiwoSync.run(mode)
            ctx.toast(summary.toDisplayString())
        }
    }

    private fun SyncSummary.toDisplayString(): String =
        if (hasErrors) getString(R.string.qiwo_sync_result_error, errors.first(), errors.size)
        else buildString {
            append(getString(R.string.qiwo_sync_result_ok, uploaded, downloaded, conflictsBackedUp))
            messages.lastOrNull { it == getString(R.string.qiwo_sync_platform_newer_hint) }
                ?.let { append("\n"); append(it) }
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
