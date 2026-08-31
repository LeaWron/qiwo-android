/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android

import kotlinx.serialization.json.Json
import org.fcitx.fcitx5.android.data.theme.CustomThemeSerializer
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.data.theme.ThemePreset
import org.junit.Assert
import org.junit.Test

class ThemeSerializationTest {

    private fun Theme.Custom.toJson() = Json.encodeToString(CustomThemeSerializer, this)
    private fun String.toCustomTheme() =
        Json.decodeFromString(CustomThemeSerializer.WithMigrationStatus, this)

    @Test
    fun preservation() {
        val fakeCustomTheme =
            ThemePreset
                .TransparentDark
                .deriveCustomBackground("", "", "")

        val (decoded, migrated) = fakeCustomTheme.toJson().toCustomTheme()

        Assert.assertEquals("Migration shouldn't happen", false, migrated)
        Assert.assertEquals("Versioning preserves the original structure", fakeCustomTheme, decoded)
    }

    @Test
    fun version1() {
        // Version 1.0, outdated
        val raw = """
            {
                "name": "",
                "backgroundImage": {
                    "croppedFilePath": "",
                    "srcFilePath": "",
                    "cropRect": null
                },
                "backgroundColor": -13816531,
                "barColor": 1275068416,
                "keyboardColor": 0,
                "keyBackgroundColor": 1275068415,
                "keyTextColor": -1,
                "altKeyBackgroundColor": 218103807,
                "altKeyTextColor": -905969665,
                "accentKeyBackgroundColor": -10577930,
                "accentKeyTextColor": -1,
                "keyPressHighlightColor": 520093696,
                "keyShadowColor": 0,
                "spaceBarColor": 1275068415,
                "dividerColor": 536870911,
                "clipboardEntryColor": 855638015,
                "isDark": true,
                "version": "1.0"
            }
        """.trimIndent()
        val (decoded, migrated) = raw.toCustomTheme()
        Assert.assertEquals("Migration should happen", true, migrated)
        Assert.assertEquals("Round trip", decoded, decoded.toJson().toCustomTheme().first)
    }

    /**
     * Qiwo: this case used to assert that a 2.0 document needs no migration, which
     * was true while `CURRENT_VERSION` was "2.0". Upstream fda9ecbc ("Add theme
     * properties for candidate label/text/comment color", #647, 2024-12-29) added
     * the 2.1 `MigrationStrategy` and bumped `CURRENT_VERSION` to "2.1" without
     * touching this file, so the assertion has been wrong — and the test red —
     * upstream ever since. Fixed here rather than carried as a known failure;
     * drop the divergence if a rebase brings in an upstream fix.
     */
    @Test
    fun version2() {
        // Version 2.0, outdated
        val raw = """
            {
               "name":"",
               "backgroundImage":{
                  "croppedFilePath":"",
                  "srcFilePath":"",
                  "cropRect": null
               },
               "backgroundColor":-13816531,
               "barColor":1275068416,
               "keyboardColor":0,
               "keyBackgroundColor":1275068415,
               "keyTextColor":-1,
               "altKeyBackgroundColor":218103807,
               "altKeyTextColor":-905969665,
               "accentKeyBackgroundColor":-10577930,
               "accentKeyTextColor":-1,
               "keyPressHighlightColor":520093696,
               "keyShadowColor":0,
               "popupBackgroundColor":-13158601,
               "popupTextColor":-1,
               "spaceBarColor":1275068415,
               "dividerColor":536870911,
               "clipboardEntryColor":855638015,
               "genericActiveBackgroundColor":-10577930,
               "genericActiveForegroundColor":-1,
               "isDark":true,
               "version":"2.0"
            }
        """.trimIndent()
        val (decoded, migrated) = raw.toCustomTheme()
        Assert.assertEquals("Migration should happen", true, migrated)
        // Assert what the 2.1 migration actually does, not just that it ran.
        Assert.assertEquals(
            "candidateTextColor derives from keyTextColor",
            decoded.keyTextColor,
            decoded.candidateTextColor
        )
        Assert.assertEquals(
            "candidateLabelColor derives from keyTextColor",
            decoded.keyTextColor,
            decoded.candidateLabelColor
        )
        Assert.assertEquals(
            "candidateCommentColor derives from altKeyTextColor",
            decoded.altKeyTextColor,
            decoded.candidateCommentColor
        )
        Assert.assertEquals("Round trip", decoded, decoded.toJson().toCustomTheme().first)
    }

    /**
     * Qiwo: pins the on-disk shape of the *current* version.
     *
     * `preservation` only round-trips whatever the current code happens to emit, so
     * it cannot notice a field being added to [Theme.Custom] without a matching
     * `MigrationStrategy` — this literal fixture can. Add a new case (and leave this
     * one) whenever `CURRENT_VERSION` is bumped.
     */
    @Test
    fun version21() {
        // Version 2.1, current
        val raw = """
            {
               "name":"",
               "backgroundImage":{
                  "croppedFilePath":"",
                  "srcFilePath":"",
                  "cropRect": null
               },
               "backgroundColor":-13816531,
               "barColor":1275068416,
               "keyboardColor":0,
               "keyBackgroundColor":1275068415,
               "keyTextColor":-1,
               "candidateTextColor":-1,
               "candidateLabelColor":-1,
               "candidateCommentColor":-905969665,
               "altKeyBackgroundColor":218103807,
               "altKeyTextColor":-905969665,
               "accentKeyBackgroundColor":-10577930,
               "accentKeyTextColor":-1,
               "keyPressHighlightColor":520093696,
               "keyShadowColor":0,
               "popupBackgroundColor":-13158601,
               "popupTextColor":-1,
               "spaceBarColor":1275068415,
               "dividerColor":536870911,
               "clipboardEntryColor":855638015,
               "genericActiveBackgroundColor":-10577930,
               "genericActiveForegroundColor":-1,
               "isDark":true,
               "version":"2.1"
            }
        """.trimIndent()
        val (decoded, migrated) = raw.toCustomTheme()
        Assert.assertEquals("Migration shouldn't happen", false, migrated)
        Assert.assertEquals("Round trip", decoded, decoded.toJson().toCustomTheme().first)
    }
}