/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main.settings.behavior

import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment
import org.fcitx.fcitx5.android.qiwo.input.HitboxPreviewView
import org.fcitx.fcitx5.android.ui.main.settings.DialogSeekBarPreference

class KeyboardSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().keyboard) {

    private val aiFallback by lazy { AiFallbackController(this) }
    private val grammarModels by lazy { GrammarModelController(this) }

    override fun onResume() {
        super.onResume()
        grammarModels.refresh()
        aiFallback.refresh()
    }

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val correctionKey = AppPrefs.getInstance().keyboard.spellingCorrection.key
        // Assign orders before adding an external action so it can sit next to correction.
        val entries = (0 until screen.preferenceCount).map { screen.getPreference(it) }
        entries.forEachIndexed { index, preference -> preference.order = index * 4 }
        val correction = screen.findPreference<Preference>(AppPrefs.getInstance().keyboard.spellingCorrectionComment.key)
            ?: screen.findPreference<Preference>(correctionKey)
        val model = Preference(screen.context).apply {
            key = "qiwo_grammar_model"
            setTitle(R.string.qiwo_grammar_model)
            isIconSpaceReserved = false
            isSingleLineTitle = false
            order = (correction?.order ?: 0) + 1
        }
        screen.addPreference(model)
        grammarModels.bind(model)
        val ai = Preference(screen.context).apply {
            key = "qiwo_ai_fallback"
            setTitle(R.string.qiwo_ai_title)
            isIconSpaceReserved = false
            isSingleLineTitle = false
            order = model.order + 1
        }
        screen.addPreference(ai)
        aiFallback.bind(ai)
        val strength = AppPrefs.getInstance().keyboard.dynamicPinyinHitboxStrength
        screen.findPreference<DialogSeekBarPreference>(strength.key)?.apply {
            dialogMessage = getString(R.string.qiwo_dynamic_hitbox_strength_explanation)
            summaryProvider = Preference.SummaryProvider<DialogSeekBarPreference> {
                val percent = strength.getValue().coerceIn(15, 45)
                getString(R.string.qiwo_dynamic_hitbox_strength_summary, percent, 100 - 2 * percent)
            }
            previewProvider = { context ->
                val preview = HitboxPreviewView(context)
                DialogSeekBarPreference.ValuePreview(preview) { percent ->
                    preview.edgeRatio = (percent / 100f).coerceIn(0.15f, 0.45f)
                }
            }
        }
    }
}
