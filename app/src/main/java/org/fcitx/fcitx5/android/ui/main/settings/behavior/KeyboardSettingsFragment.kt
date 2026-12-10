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

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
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
