package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerTest {

    private fun typed(s: String) = Composer().apply { s.forEach(::type) }

    @Test fun basic() {
        assertEquals("きょうはつかれた", typed("kyouhatukareta").reading)
        assertEquals("はなしたい", typed("hanasitai").reading)
        assertEquals("しゃしん", typed("shashin").reading)
    }

    @Test fun sokuon() {
        assertEquals("きって", typed("kitte").reading)
        assertEquals("まっちゃ", typed("maccha").reading)
        assertEquals("ざっし", typed("zasshi").reading)
    }

    @Test fun n() {
        assertEquals("かんじ", typed("kanji").reading)
        assertEquals("こんにちは", typed("konnnitiha").reading)
        assertEquals("きんえん", typed("kin'en").reading)
        assertEquals("ほん", typed("hon").reading)      // 末尾の n は確定時に ん
        assertEquals("ほn", typed("hon").display)       // 入力中は n のまま見せる
        assertEquals("あんない", typed("annnai").reading)   // nn で ん（Google日本語入力と同じ）
        assertEquals("あんあい", typed("annai").reading)
    }

    @Test fun symbolsAndSmall() {
        assertEquals("らーめん", typed("ra-men").reading)
        assertEquals("はい、そう。", typed("hai,sou.").reading)
        assertEquals("ぁっ", typed("xaltu").reading)
        assertEquals("ゔぁいおりん", typed("vaiorin").reading)
    }

    @Test fun uppercaseAndDigits() {
        val c = Composer()
        "Ok".forEach(c::type)
        c.typeLiteral("2")
        assertEquals("Ok2", c.reading)
    }

    @Test fun backspace() {
        val c = typed("kya")
        assertEquals("きゃ", c.display)
        c.backspace()
        assertEquals("き", c.display)
        c.backspace()
        assertTrue(c.isEmpty)

        val d = typed("ky")
        d.backspace()
        assertEquals("k", d.display)
    }

    @Test fun romajiKeptForAlphanumericButton() {
        assertEquals("tokyo", typed("tokyo").romaji)
    }

    /** 打ち間違いを消してから打ち直したとき */
    private fun typedWithBackspace(s: String) = Composer().apply {
        for (c in s) if (c == '<') backspace() else type(c)
    }

    @Test fun fixTypoAfterConsonant() {
        // doum + l（打ち間違い）→ l を消して o →「どうも」
        assertEquals("どうも", typedWithBackspace("douml<o").reading)
        assertEquals("どうm", typedWithBackspace("douml<").display)
    }

    @Test fun fixTypoAfterN() {
        // n + l → l を消して o →「の」（「んお」にならない）
        assertEquals("の", typedWithBackspace("nl<o").reading)
        assertEquals("かの", typedWithBackspace("kanl<o").reading)
    }

    @Test fun fixTypoAfterDoubleConsonant() {
        // tt で っ が出たあと、2つ目の t を消すと t の途中に戻る
        assertEquals("t", typedWithBackspace("tt<").display)
        assertEquals("た", typedWithBackspace("tt<a").reading)
        assertEquals("った", typedWithBackspace("tta").reading)
    }

    @Test fun deletingKanaRestoresSingleN() {
        // n 1つで決まった「ん」は、次の字を消すと n に戻る
        assertEquals("かn", typedWithBackspace("kanbo<").display)
        assertEquals("かな", typedWithBackspace("kanbo<a").reading)
        // nn で打った「ん」は戻さない
        assertEquals("かん", typedWithBackspace("kannbo<").reading)
        // っ は戻さない
        assertEquals("かっ", typedWithBackspace("kakko<").reading)
    }

    @Test fun fixTypoAfterDeletingKana() {
        // なんでだrpね → ね と p を消して o →「なんでだろ」
        assertEquals("なんでだr", typedWithBackspace("nandedarpne<<").display)
        assertEquals("なんでだろね", typedWithBackspace("nandedarpne<<one").reading)
    }

    @Test fun prefixOfReadingAndRomaji() {
        val c = typed("kyouha")
        assertEquals("きょう", c.readingPrefix(3))
        assertEquals("kyou", c.romajiPrefix(3))
        // 「きょ」の途中で分けると、元のローマ字はわからないのでかなになる
        assertEquals("き", c.readingPrefix(1))
        assertEquals("きょうは", c.reading)
    }

    @Test fun dropPrefixKeepsTheRest() {
        val c = typed("kyouhaiik")
        c.dropPrefix(4)
        assertEquals("いいk", c.display)
        assertEquals(2, c.kanaLength)
    }

    @Test fun deleteCharInTheMiddle() {
        val c = typed("kyouha")
        c.deleteCharAt(2)
        assertEquals("きょは", c.reading)
        c.deleteCharAt(9)
        assertEquals("きょは", c.reading)
    }

    @Test fun pendingOptions() {
        // 「りょうr」の r からは、ら行・りゃ行・っ が入りうる
        val r = typed("ryour").pendingOptions()
        assertEquals(true, r.containsAll(listOf("ら", "り", "る", "れ", "ろ", "りゃ", "りょ", "っ")))
        assertEquals(false, r.contains("か"))
        // 「ky」なら きゃ・きゅ・きょ など。「n」なら な行と ん
        assertEquals(true, typed("ky").pendingOptions().containsAll(listOf("きゃ", "きゅ", "きょ")))
        assertEquals(false, typed("ky").pendingOptions().contains("か"))
        assertEquals(true, typed("n").pendingOptions().containsAll(listOf("な", "に", "ん")))
        assertEquals(emptyList<String>(), typed("ryouri").pendingOptions())
    }
    @Test fun lastNCountsAsKanaForLiveConversion() {
        val c = Composer()
        "nihon".forEach { c.type(it) }
        // 表示は打ったとおり。ライブ変換の対象は「ん」まで含める
        assertEquals("にほn", c.display)
        assertEquals("にほ", c.kana)
        assertTrue(c.pendingIsFinalN)
        assertEquals("にほん", c.kanaWithFinalN)
        assertEquals("にほん", c.reading)
        // 続けて母音を打てば「な」行になる
        c.type('a')
        assertFalse(c.pendingIsFinalN)
        assertEquals("にほな", c.kanaWithFinalN)
    }

    @Test fun otherPendingLettersAreNotCounted() {
        val c = Composer()
        "kak".forEach { c.type(it) }
        assertFalse(c.pendingIsFinalN)
        assertEquals("か", c.kanaWithFinalN)
        val d = Composer()
        "kany".forEach { d.type(it) }
        // 「ny」は「にゃ」などの途中で、「ん」とは決まらない
        assertFalse(d.pendingIsFinalN)
        assertEquals("か", d.kanaWithFinalN)
    }

    @Test fun pendingLetterReturnsAfterDeletingALiteral() {
        // 「k」のあとに間違えて Shift で「A」を打った。A を消せば k は打ちかけに戻り、a で「か」になる
        val c = typed("sak")
        c.typeLiteral("A")
        assertEquals("さkA", c.display)
        c.backspace()
        assertEquals("さk", c.display)
        c.type('a')
        assertEquals("さか", c.display)

        // n のあとに記号などを打ってから消すと、n は打ちかけに戻る（o で「の」）
        val d = typed("kan")
        d.typeLiteral("B")
        d.backspace()
        d.type('o')
        assertEquals("かの", d.display)
    }

    @Test fun insertInMiddle() {
        val c = typed("kyouhaatui")       // きょうはあつい
        c.beginInsert(4)                  // 「きょうは」のあと
        assertTrue(c.isInserting)
        "totemo".forEach(c::type)
        assertEquals("きょうはとてもあつい", c.display)
        assertEquals("きょうはとてもあつい", c.reading)
        assertEquals(7, c.insertPoint)
        c.endInsert()
        assertFalse(c.isInserting)
        "yo".forEach(c::type)             // 挿入をやめたら末尾に足す
        assertEquals("きょうはとてもあついよ", c.reading)
    }

    @Test fun insertPendingStaysAtCursor() {
        val c = typed("aiu")
        c.beginInsert(1)
        c.type('k')
        assertEquals("あkいう", c.display)
        assertEquals(2, c.insertPoint)
        c.type('a')
        assertEquals("あかいう", c.display)
        c.beginInsert(0)
        "hon".forEach(c::type)            // 打ちかけの n は、挿入をやめると ん
        assertEquals("ほnあかいう", c.display)
        assertEquals("ほんあかいう", c.reading)
        assertEquals("ほんあかいう", c.kanaWithFinalN)
        c.endInsert()
        assertEquals("ほんあかいう", c.display)
    }

    @Test fun backspaceWhileInserting() {
        val c = typed("kyouha")            // きょうは
        c.beginInsert(2)                    // 「きょ」のあと（「きょ」は1単位のまま、「う」の前）
        c.backspace()                       // 「ょ」を消す
        assertEquals("きうは", c.display)
        assertEquals(1, c.insertPoint)
        "ma".forEach(c::type)
        assertEquals("きまうは", c.display)
        c.backspace()
        c.backspace()
        c.backspace()                       // 先頭まで来たら、それ以上は消さない
        assertEquals("うは", c.display)
        assertEquals(0, c.insertPoint)
    }

    @Test fun dropPrefixEndsInsert() {
        val c = typed("aiueo")
        c.beginInsert(2)
        "ka".forEach(c::type)
        c.dropPrefix(2)
        assertFalse(c.isInserting)
        assertEquals("かうえお", c.reading)
    }

    @Test fun insertEndsWhenEmptied() {
        val c = typed("ai")
        c.beginInsert(2)
        c.backspace()
        c.backspace()
        assertFalse(c.isInserting)
        "u".forEach(c::type)
        assertFalse(c.isInserting)
        assertEquals("う", c.display)
    }
}
