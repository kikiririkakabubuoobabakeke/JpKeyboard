package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyTypoTest {
    private fun alts(vararg pairs: Pair<Char, Float>) = pairs.map { KeyAlt(it.first, it.second) }

    @Test fun unitOptionsReplaceOneKana() {
        // 「mo」の m は隣の k・n かもしれない → 「こ」「の」
        val opts = KeyTypos.unitOptions("も", "mo", listOf(alts('k' to 3f, 'n' to 7f), emptyList()))
        assertEquals(setOf(Triple(0, 'こ', 3f), Triple(0, 'の', 7f)), opts.toSet())
    }

    @Test fun unitOptionsSkipLengthChanges() {
        // 「ko」→「jo」は「じょ」で2文字になるので位置ごとの候補にはしない。「lo」は「ぉ」
        val opts = KeyTypos.unitOptions("こ", "ko", listOf(alts('j' to 3f, 'l' to 4f), emptyList()))
        assertEquals(listOf(Triple(0, 'ぉ', 4f)), opts)
    }

    @Test fun unitOptionsSmallKanaInsideYoon() {
        // 「kya」の a を s と打っても表にないが、o なら「きょ」→ 2文字目だけ変わる
        val opts = KeyTypos.unitOptions("きゃ", "kya", listOf(emptyList(), emptyList(), alts('o' to 5f)))
        assertEquals(listOf(Triple(1, 'ょ', 5f)), opts)
    }

    @Test fun composerCarriesAltsIntoChunks() {
        val c = Composer()
        c.type('m', alts('k' to 3f))
        c.type('o')
        val t = c.keyTypos(c.kana.length)
        assertNotNull(t)
        assertEquals(listOf(0), t!!.positions)
        assertEquals(listOf('こ'.code), t.chars)
    }

    @Test fun noAltsMeansNull() {
        val c = Composer()
        "konnichiha".forEach { c.type(it) }
        assertNull(c.keyTypos(c.kana.length))
    }

    @Test fun leftoverLettersAreFixedByRetyping() {
        // 「kpre」：o の隣の p を押した → 「kpれ」。p を o に直して「これ」
        val c = Composer()
        c.type('k')
        c.type('p', alts('o' to 3f, 'l' to 5f))
        "re".forEach { c.type(it) }
        assertTrue(c.kana.startsWith("kp"))
        val t = c.keyTypos(c.kana.length)!!
        assertEquals("これ", t.fixes.first().first)
    }

    @Test fun backspaceKeepsAltsAligned() {
        val c = Composer()
        c.type('k')
        c.type('x', alts('z' to 3f))
        c.backspace()
        c.type('o', alts('i' to 3f))
        val t = c.keyTypos(c.kana.length)!!
        assertEquals(listOf(0), t.positions)
        assertEquals(listOf('き'.code), t.chars)
    }
    @Test fun leftoverLettersTypedOnKeyCentersAreNotFixed() {
        // 「kp」の p をキーの真ん中で押している（隣のキーの重みが大きい）：かな入力のまま英字を打ったとみなし、直さない
        val c = Composer()
        c.type('k', alts('j' to 7f, 'l' to 7f))
        c.type('p', alts('o' to 7f, 'l' to 8f))
        "re".forEach { c.type(it) }
        assertTrue(c.keyTypos(c.kana.length)?.fixes.orEmpty().isEmpty())
    }

    @Test fun leftoverLettersNearAKeyBorderAreFixed() {
        // p を o との境目寄りで押している：o の押し間違いとして直す。真ん中寄りの候補（l）は使わない
        val c = Composer()
        c.type('k', alts('j' to 7f, 'l' to 7f))
        c.type('p', alts('o' to 3f, 'l' to 8f))
        "re".forEach { c.type(it) }
        assertEquals(listOf("これ"), c.keyTypos(c.kana.length)!!.fixes.map { it.first })
    }
}
