/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.setPadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.qiwo.data.GrammarModelManager
import org.fcitx.fcitx5.android.qiwo.sync.QiwoSync
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp
import java.util.concurrent.atomic.AtomicBoolean

/** Owns SAF and dialog lifecycle; core verification and filesystem operations remain testable. */
class GrammarModelController(private val fragment: Fragment) {
    private var preference: Preference? = null
    private var busy = false
    private var revision = 0
    private val picker = fragment.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) perform { manager, progress, cancelled ->
            fragment.requireContext().contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Cannot open selected file" }
                manager.importLocalFile(QiwoSync.rimeUserDir, input, onProgress = progress, isCancelled = cancelled)
            }
        }
    }

    fun bind(preference: Preference) {
        this.preference = preference
        preference.setOnPreferenceClickListener { if (!busy) showActions(); true }
        refresh()
    }

    fun refresh() {
        val request = ++revision
        fragment.lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) { runCatching { GrammarModelManager(GrammarModelManager.releaseModel()).status(QiwoSync.rimeUserDir) } }
            if (request != revision || !fragment.isAdded) return@launch
            preference?.summary = status.fold(::statusText) { fragment.getString(R.string.qiwo_grammar_status_unavailable) }
        }
    }

    private fun statusText(status: GrammarModelManager.Status): String = when (status.state) {
        GrammarModelManager.State.NotInstalled -> fragment.getString(R.string.qiwo_grammar_not_installed)
        GrammarModelManager.State.Enabled -> fragment.getString(R.string.qiwo_grammar_enabled, status.bytes / 1048576.0)
        GrammarModelManager.State.InstalledInactive -> fragment.getString(R.string.qiwo_grammar_inactive, status.bytes / 1048576.0)
        GrammarModelManager.State.SizeMismatch -> fragment.getString(R.string.qiwo_grammar_size_mismatch,
            status.bytes / 1048576.0, status.expectedBytes / 1048576.0)
    }

    private fun showActions() {
        fragment.lifecycleScope.launch {
            val status = withContext(Dispatchers.IO) { runCatching { GrammarModelManager(GrammarModelManager.releaseModel()).status(QiwoSync.rimeUserDir) } }
                .getOrElse { fragment.requireContext().toast(R.string.qiwo_grammar_status_unavailable); return@launch }
            if (!fragment.isAdded || busy) return@launch
            val actions = when (status.state) {
                GrammarModelManager.State.NotInstalled -> listOf(R.string.qiwo_grammar_download, R.string.qiwo_grammar_import)
                GrammarModelManager.State.SizeMismatch -> listOf(R.string.qiwo_grammar_download, R.string.qiwo_grammar_reimport, R.string.qiwo_grammar_uninstall)
                else -> listOf(R.string.qiwo_grammar_reimport, R.string.qiwo_grammar_uninstall)
            }
            AlertDialog.Builder(fragment.requireContext())
                .setTitle(R.string.qiwo_grammar_model)
                .setItems(actions.map { fragment.getString(it) }.toTypedArray()) { _, index ->
                    when (actions[index]) {
                        R.string.qiwo_grammar_download -> showDownload()
                        R.string.qiwo_grammar_uninstall -> confirmUninstall()
                        else -> picker.launch(arrayOf("*/*"))
                    }
                }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }

    private fun showDownload() {
        val context = fragment.requireContext()
        val mirror = EditText(context).apply {
            hint = context.getString(R.string.qiwo_grammar_mirror_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(context.dp(20))
        }
        AlertDialog.Builder(context).setTitle(R.string.qiwo_grammar_download)
            .setMessage(R.string.qiwo_grammar_download_description).setView(mirror)
            .setPositiveButton(R.string.qiwo_grammar_download_start) { _, _ ->
                val prefix = mirror.text.toString().trim()
                perform { manager, progress, cancelled ->
                    manager.downloadAndInstall(QiwoSync.rimeUserDir, prefix, progress, cancelled)
                }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun confirmUninstall() {
        AlertDialog.Builder(fragment.requireContext()).setTitle(R.string.qiwo_grammar_uninstall)
            .setMessage(R.string.qiwo_grammar_uninstall_description)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                perform { manager, _, _ -> manager.uninstall(QiwoSync.rimeUserDir) }
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun perform(action: (GrammarModelManager, (GrammarModelManager.Progress) -> Unit, () -> Boolean) -> Unit) {
        if (busy) return
        busy = true
        val context = fragment.requireContext()
        val cancelled = AtomicBoolean(false)
        val text = TextView(context).apply { setText(R.string.qiwo_grammar_preparing) }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(24))
            addView(text)
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(context).setTitle(R.string.qiwo_grammar_model).setView(content)
            .setCancelable(false).setNegativeButton(android.R.string.cancel, null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                cancelled.set(true)
                text.setText(R.string.qiwo_grammar_cancelling)
                it.isEnabled = false
            }
        }
        dialog.show()
        fragment.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext()
                    val main = ContextCompat.getMainExecutor(context)
                    val manager = GrammarModelManager(GrammarModelManager.releaseModel(), applyChange = { mutation ->
                        if (cancelled.get() || !job.isActive) throw CancellationException()
                        main.execute {
                            text.setText(R.string.qiwo_grammar_installing)
                            bar.isIndeterminate = true
                            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                        }
                        runBlocking(job) {
                            QiwoSync.changeGrammarModel {
                                if (cancelled.get() || !job.isActive) throw CancellationException()
                                mutation()
                            }
                        }
                    })
                    var lastPercent = -1
                    var lastUpdate = 0L
                    action(manager, { progress ->
                        val now = System.nanoTime()
                        if (progress.percent != lastPercent || now - lastUpdate > 250000000L) {
                            lastPercent = progress.percent
                            lastUpdate = now
                            main.execute {
                                if (!cancelled.get() && dialog.isShowing) {
                                    bar.progress = progress.percent
                                    text.text = context.getString(R.string.qiwo_grammar_progress,
                                        progress.percent, progress.downloadedMb, progress.totalMb)
                                }
                            }
                        }
                    }, { cancelled.get() || !job.isActive })
                }
                context.toast(R.string.qiwo_grammar_done)
            } catch (_: CancellationException) {
                if (isActive) context.toast(R.string.qiwo_grammar_cancelled)
            } catch (_: GrammarModelManager.VerificationException) {
                if (fragment.isAdded) AlertDialog.Builder(context).setTitle(R.string.qiwo_grammar_failed)
                    .setMessage(R.string.qiwo_grammar_verification_failed).setPositiveButton(android.R.string.ok, null).show()
            } catch (_: Exception) {
                if (fragment.isAdded) AlertDialog.Builder(context).setTitle(R.string.qiwo_grammar_failed)
                    .setMessage(R.string.qiwo_grammar_failed_description).setPositiveButton(android.R.string.ok, null).show()
            } finally {
                dialog.dismiss()
                busy = false
                if (fragment.isAdded) refresh()
            }
        }
    }
}
