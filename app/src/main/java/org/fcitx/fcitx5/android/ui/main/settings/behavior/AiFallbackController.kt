/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import android.os.Build
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.setPadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.qiwo.ai.AiFallbackRuntime
import org.fcitx.fcitx5.android.qiwo.ai.AiFallbackService
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp

/** User initiated configuration only. Opening this page never starts a service or probes an API. */
class AiFallbackController(private val fragment: Fragment) {
    private var preference: Preference? = null

    fun bind(preference: Preference) {
        this.preference = preference
        preference.setOnPreferenceClickListener { show(); true }
        refresh()
    }

    fun refresh() {
        preference?.setSummary(if (AiFallbackRuntime.load().enabled) R.string.qiwo_ai_enabled else R.string.qiwo_ai_disabled)
    }

    private fun show() {
        val context = fragment.requireContext()
        val current = AiFallbackRuntime.load()
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(context.dp(24)) }
        fun label(resource: Int) { content.addView(TextView(context).apply { setText(resource) }) }
        fun toggle(resource: Int, checked: Boolean) = SwitchCompat(context).apply {
            setText(resource); isChecked = checked; content.addView(this)
        }
        fun field(resource: Int, value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(context).apply {
            label(resource); inputType = type; setText(value); isSingleLine = true
            content.addView(this, LinearLayout.LayoutParams(-1, -2))
        }
        label(R.string.qiwo_ai_privacy)
        val enabled = toggle(R.string.qiwo_ai_enable, current.enabled)
        label(R.string.qiwo_ai_preset)
        val preset = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                arrayOf(context.getString(R.string.qiwo_ai_ollama), context.getString(R.string.qiwo_ai_openai)))
            setSelection(if (current.providerPreset == "ollama") 0 else 1)
            content.addView(this)
        }
        val base = field(R.string.qiwo_ai_base, current.baseUrl, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val model = field(R.string.qiwo_ai_model, current.model)
        val key = field(R.string.qiwo_ai_key, "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            setHint(if (current.apiKey.isEmpty()) R.string.qiwo_ai_key_empty else R.string.qiwo_ai_key_keep)
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val timeout = field(R.string.qiwo_ai_timeout, current.timeoutMs.toString(), InputType.TYPE_CLASS_NUMBER)
        val auto = toggle(R.string.qiwo_ai_auto, current.autoLongSentence)
        label(R.string.qiwo_ai_auto_description)
        val minimum = field(R.string.qiwo_ai_minimum, current.autoMinLength.toString(), InputType.TYPE_CLASS_NUMBER)
        val error = TextView(context).also { content.addView(it) }
        val dialog = AlertDialog.Builder(context).setTitle(R.string.qiwo_ai_title)
            .setView(ScrollView(context).apply { addView(content) })
            .setPositiveButton(R.string.qiwo_ai_save, null)
            .setNeutralButton(R.string.qiwo_ai_test, null)
            .setNegativeButton(android.R.string.cancel, null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val test = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            test.isEnabled = current.enabled
            save.setOnClickListener {
                val config = AiFallbackService.Config(enabled.isChecked,
                    if (preset.selectedItemPosition == 0) "ollama" else "openai_compatible", base.text.toString().trim(),
                    model.text.toString().trim(), key.text.toString(), timeout.text.toString().toIntOrNull() ?: -1,
                    auto.isChecked, minimum.text.toString().toIntOrNull() ?: -1, current.autoDebounceMs)
                save.isEnabled = false; test.isEnabled = false
                fragment.lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { AiFallbackRuntime.save(config) } }
                    if (!fragment.isAdded) { dialog.dismiss(); return@launch }
                    if (result.isSuccess) {
                        key.text.clear(); refresh(); context.toast(R.string.qiwo_ai_saved); dialog.dismiss()
                    } else {
                        // Fixed messages only: platform/network exception text may contain credentials.
                        error.setText(R.string.qiwo_ai_save_failed)
                        save.isEnabled = true; test.isEnabled = AiFallbackRuntime.load().enabled
                    }
                }
            }
            test.setOnClickListener {
                test.isEnabled = false; save.isEnabled = false
                error.setText(R.string.qiwo_ai_testing)
                fragment.lifecycleScope.launch {
                    val success = withContext(Dispatchers.IO) { runCatching { AiFallbackRuntime.testConnection() }.isSuccess }
                    if (dialog.isShowing) {
                        error.setText(if (success) R.string.qiwo_ai_test_ok else R.string.qiwo_ai_test_failed)
                        test.isEnabled = true; save.isEnabled = true
                    }
                }
            }
        }
        dialog.setOnDismissListener { key.text.clear() }
        dialog.show()
    }
}
