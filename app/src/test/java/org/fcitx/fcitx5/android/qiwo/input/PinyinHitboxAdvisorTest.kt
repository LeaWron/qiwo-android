/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.qiwo.input

import org.junit.Assert.*
import org.junit.Test

class PinyinHitboxAdvisorTest {
    private fun next(raw: String) = PinyinHitboxAdvisor.validNextLetters(raw)
    private fun rect(index: Int, letter: Char, left: Float, top: Float = 0f) =
        LetterKeyRect(index, letter, left, top, left + 100f, top + 100f)
    private val keys = listOf(rect(7, 'a', 0f), rect(9, 's', 100f), rect(12, 'd', 200f))

    @Test fun incompleteInitials() {
        assertEquals("aeiou".toSet(), next("zh"))
        for (initial in listOf("q", "j", "x")) {
            assertEquals("iuv".toSet(), next(initial))
        }
        assertEquals("aeiou".toSet(), next("ch"))
        assertEquals("aeiou".toSet(), next("sh"))
    }

    @Test fun completeSyllableMayContinueOrStartAnother() {
        val initials = PinyinHitboxAdvisor.syllables.map { it.first() }.toSet()
        assertEquals(initials + "aenou".toSet(), next("xi"))
        assertEquals(next("zh"), next("nizhongguozh"))
        assertEquals(next("q"), next("xi'q"))
        assertTrue(next("xian").containsAll(initials))
        assertTrue(next("xian").contains('g'))
        assertEquals(next("q"), next("`code`q"))
    }

    @Test fun inventoryAndPrefixes() {
        assertTrue(PinyinHitboxAdvisor.syllables.size in 400..440)
        for (s in PinyinHitboxAdvisor.syllables) {
            for (length in 1..s.length) assertTrue(s.take(length) in PinyinHitboxAdvisor.prefixes)
            for (length in 1 until s.length) assertTrue(next(s.take(length)).contains(s[length]))
        }
        assertTrue(listOf("nv", "nve", "lv", "lve", "jue", "qiong", "xiong", "zhuang", "yo")
            .all { it in PinyinHitboxAdvisor.syllables })
    }

    @Test fun emptyEnglishCodeAndNonLowercaseEndDoNothing() {
        for (raw in listOf("", "`zh", "ni`code", "`abc`zh`", "ZH", "zhA", "zh1", "zh!", "zh ", "hello")) {
            assertTrue("Unexpected advice for $raw", next(raw).isEmpty())
        }
        assertEquals(next("zh"), next("`code`zh"))
        // "english" can be parsed as eng + li + sh. Language is gated by Rime, not guessed here.
        assertEquals(next("sh"), next("english"))
    }

    @Test fun centerAlwaysWinsEvenWhenLetterIsIllegal() {
        for (x in listOf(132.01f, 150f, 167.99f)) {
            assertNull(PinyinHitboxAdvisor.resolveLetterTarget(x, 50f, keys, next("zh")))
        }
    }

    @Test fun invalidEdgesPreferLegalNeighbor() {
        assertEquals(7, PinyinHitboxAdvisor.resolveLetterTarget(105f, 50f, keys, next("zh")))
        val io = listOf(rect(1, 'i', 0f), rect(2, 'o', 100f))
        assertEquals(1, PinyinHitboxAdvisor.resolveLetterTarget(105f, 50f, io, next("q")))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(133f, 50f, io, next("q")))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(132.01f, 50f, io, next("q")))
        assertEquals(1, PinyinHitboxAdvisor.resolveLetterTarget(132f, 50f, io, next("q")))
    }

    @Test fun widerEdgesCorrectThreeIllegalNeighborsButKeepLegalNu() {
        assertEquals(7, PinyinHitboxAdvisor.resolveLetterTarget(130f, 50f, keys, next("zh")))
        assertEquals(7, PinyinHitboxAdvisor.resolveLetterTarget(130f, 50f, keys, next("b")))
        val io = listOf(rect(1, 'i', 0f), rect(2, 'o', 100f))
        assertEquals(1, PinyinHitboxAdvisor.resolveLetterTarget(130f, 50f, io, next("q")))
        val ui = listOf(rect(1, 'i', 0f), rect(2, 'u', 100f))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(105f, 50f, ui, next("n")))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(150f, 50f, keys, next("zh")))
    }

    @Test fun strengthChangesEdgeToleranceButAlwaysProtectsTheCenter() {
        val valid = next("zh")
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(125f, 50f, keys, valid, 0.15f))
        assertEquals(7, PinyinHitboxAdvisor.resolveLetterTarget(125f, 50f, keys, valid, 0.32f))
        assertEquals(7, PinyinHitboxAdvisor.resolveLetterTarget(125f, 50f, keys, valid, 0.45f))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(140f, 50f, keys, valid, 0.32f))
        assertEquals(7, PinyinHitboxAdvisor.resolveLetterTarget(140f, 50f, keys, valid, 0.45f))
        for (ratio in listOf(0.15f, 0.32f, 0.45f)) {
            assertNull(PinyinHitboxAdvisor.resolveLetterTarget(150f, 50f, keys, valid, ratio))
            assertNull(PinyinHitboxAdvisor.resolveLetterTarget(99f, 50f, keys, valid, ratio))
        }
    }

    @Test fun validDirectHitAndNoContextAreUntouched() {
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(99f, 50f, keys, next("zh")))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(105f, 50f, keys, emptySet()))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(-1f, 50f, keys, setOf('a')))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(199f, 50f, keys, setOf('a')))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(105f, 50f, keys, setOf('a', 's')))
    }

    @Test fun functionAndUppercaseKeysCannotBeStolen() {
        for (c in listOf(' ', '\n', '.', 'S')) {
            val mixed = listOf(rect(0, 'a', 0f), rect(1, c, 100f))
            assertNull(PinyinHitboxAdvisor.resolveLetterTarget(101f, 50f, mixed, setOf('a')))
        }
        val uppercase = listOf(rect(0, 'A', 0f), rect(1, 's', 100f))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(101f, 50f, uppercase, setOf('A')))
    }

    @Test fun closestNeighborWinsAndExactTiesAbstain() {
        val corner = listOf(rect(0, 's', 100f, 100f), rect(1, 'a', 0f, 100f), rect(2, 'i', 100f, 0f))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(105f, 105f, corner, setOf('a', 'i')))
        assertEquals(1, PinyinHitboxAdvisor.resolveLetterTarget(104f, 108f, corner, setOf('a', 'i')))
        assertEquals(2, PinyinHitboxAdvisor.resolveLetterTarget(108f, 104f, corner, setOf('a', 'i')))
    }

    @Test fun verticalEdgesGapsAndTolerance() {
        val rows = listOf(rect(0, 'i', 0f, 0f), rect(1, 'o', 0f, 110f))
        assertEquals(0, PinyinHitboxAdvisor.resolveLetterTarget(50f, 115f, rows, setOf('i')))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(50f, 133f, rows, setOf('i')))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(50f, 105f, rows, setOf('i')))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(105f, 50f, keys, setOf('a'), 0f))
        assertNull(PinyinHitboxAdvisor.resolveLetterTarget(Float.NaN, 50f, keys, setOf('a')))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidToleranceRejected() {
        PinyinHitboxAdvisor.resolveLetterTarget(1f, 1f, keys, setOf('a'), 0.6f)
    }
}
