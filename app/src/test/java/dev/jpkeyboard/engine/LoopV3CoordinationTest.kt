package dev.jpkeyboard.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopV3CoordinationTest {

    @Test
    fun filterLoopEntriesMatchesSubstringAndNormalizesKatakana() {
        val userWords = listOf(
            "ささき" to "佐々木",
            "ゾーブラックス" to "Zorblax",
            "ぜんぜんちがう" to "全然違う",
            "きょ" to "許",
            "きょうと" to "京都",
        )
        // Final pass: only substring matches (katakana normalized to hiragana), longer readings first
        val matched = ConversionEngine.filterLoopEntries(userWords, "ぞーぶらっくすをささきにわたす", isPrefix = false)
        assertEquals(listOf("ゾーブラックス" to "Zorblax", "ささき" to "佐々木"), matched)
    }

    @Test
    fun filterLoopEntriesMatchesComposingPrefixOnlyWhenPrefixAndAtLeastTwoChars() {
        val userWords = listOf(
            "ぞーぶらっくす" to "Zorblax",
            "たなか" to "田中",
            "さとう" to "佐藤",
        )
        // Composing tail "ぞーぶ" (>=2 chars) matches prefix of "ぞーぶらっくす"
        val prefixMatched = ConversionEngine.filterLoopEntries(userWords, "あたらしいぞーぶ", isPrefix = true)
        assertEquals(listOf("ぞーぶらっくす" to "Zorblax"), prefixMatched)

        // Final mode does NOT match partial prefix
        val finalMatched = ConversionEngine.filterLoopEntries(userWords, "あたらしいぞーぶ", isPrefix = false)
        assertTrue(finalMatched.isEmpty())

        // Single-char tail "ぞ" must NOT match (avoids noisy false-positive injections)
        val singleChar = ConversionEngine.filterLoopEntries(userWords, "あたらしいぞ", isPrefix = true)
        assertTrue(singleChar.isEmpty())
    }

    @Test
    fun filterLoopEntriesPrioritizesExactSubstringOverPrefixAndRespectsLimit() {
        val userWords = listOf(
            "きょうとだいがく" to "京都大学",
            "きょうと" to "京都",
            "きょう" to "今日",
        )
        val matched = ConversionEngine.filterLoopEntries(userWords, "きょうと", isPrefix = true, limit = 2)
        // Exact substrings ("きょうと", "きょう") come before partial prefix ("きょうとだいがく")
        assertEquals(listOf("きょうと" to "京都", "きょう" to "今日"), matched)
    }

    @Test
    fun buildLoopDictRerankDraftsDedupsAndAddsKanaFallbacksWithinCap() {
        val drafts = ConversionEngine.buildLoopDictRerankDrafts(
            reading = "はいけい",
            dictCandidates = listOf("背景", "拝啓", "配景"),
            stage1Top = "背景",
            prevDraft = null,
            maxDrafts = 6,
        )
        assertEquals(listOf("背景", "拝啓", "配景", "はいけい", "ハイケイ"), drafts)
    }

    @Test
    fun buildLoopDictRerankDraftsCapsAtMaxDraftsKeepingTopDiverseDictCands() {
        val drafts = ConversionEngine.buildLoopDictRerankDrafts(
            reading = "こうせい",
            dictCandidates = listOf("構成", "校正", "厚生", "更生", "公正", "後世"),
            stage1Top = "構成",
            prevDraft = "こうせ",
            maxDrafts = 6,
        )
        assertEquals(6, drafts.size)
        assertEquals("構成", drafts[0])
        assertTrue("校正" in drafts)
        assertTrue("厚生" in drafts)
        assertTrue("更生" in drafts)
        assertTrue("公正" in drafts)
    }
}
