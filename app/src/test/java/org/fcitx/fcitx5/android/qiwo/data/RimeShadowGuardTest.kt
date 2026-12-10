/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RimeShadowGuardTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test fun installedWanxiangGrammarRemainsPersonal() {
        val shared = temp.newFolder("shared")
        val user = temp.newFolder("user")
        shared.resolve("qiwo_grammar.yaml").writeText("grammar:\n  language: zh-moqi\n")
        val grammar = "grammar:\n  language: wanxiang-lts-zh-hans\n"
        user.resolve("qiwo_grammar.yaml").writeText(grammar)
        user.resolve("wanxiang-lts-zh-hans.gram").writeText("model")
        assertEquals(0, RimeShadowGuard.run(shared, user))
        assertEquals(grammar, user.resolve("qiwo_grammar.yaml").readText())
    }

    @Test fun staleBundledGrammarIsStillBackedUp() {
        val shared = temp.newFolder("shared")
        val user = temp.newFolder("user")
        shared.resolve("qiwo_grammar.yaml").writeText("grammar:\n  language: zh-moqi\n")
        user.resolve("qiwo_grammar.yaml").writeText("grammar:\n  language: zh-moqi\n")
        user.resolve("wanxiang-lts-zh-hans.gram").writeText("model")
        assertEquals(1, RimeShadowGuard.run(shared, user))
        assertFalse(user.resolve("qiwo_grammar.yaml").exists())
        assertTrue(user.resolve(RimeShadowGuard.BACKUP_DIR).walkTopDown().any { it.name == "qiwo_grammar.yaml" })
    }

    @Test fun grammarWithoutItsModelDoesNotShadowBundledFallback() {
        val shared = temp.newFolder("shared")
        val user = temp.newFolder("user")
        shared.resolve("qiwo_grammar.yaml").writeText("grammar:\n  language: zh-moqi\n")
        user.resolve("qiwo_grammar.yaml").writeText("grammar:\n  language: wanxiang-lts-zh-hans\n")
        assertEquals(1, RimeShadowGuard.run(shared, user))
        assertFalse(user.resolve("qiwo_grammar.yaml").exists())
    }
}
