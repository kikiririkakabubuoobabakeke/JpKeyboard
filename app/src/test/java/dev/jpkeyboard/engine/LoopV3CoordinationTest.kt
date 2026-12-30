package dev.jpkeyboard.engine

import dev.jpkeyboard.input.UserWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopV3CoordinationTest {

    @Test
    fun filterLoopEntriesMatchesSubstringAndNormalizesKatakana() {
        val userWords = listOf(
            UserWord("ささき", "佐々木"),
            UserWord("ゾーブラックス", "Zorblax"),
            UserWord("ぜんぜんちがう", "全然違う"),
            UserWord("きょ", "許"),
            UserWord("きょうと", "京都"),
        )
        // Final pass: only substring matches (katakana normalized to hiragana), longer readings first
        val matched = ConversionEngine.filterLoopEntries(userWords, "ぞーぶらっくすをささきにわたす", isPrefix = false)
        assertEquals(listOf(UserWord("ゾーブラックス", "Zorblax"), UserWord("ささき", "佐々木")), matched)
    }

    @Test
    fun filterLoopEntriesMatchesComposingPrefixOnlyWhenPrefixAndAtLeastTwoChars() {
        val userWords = listOf(
            UserWord("ぞーぶらっくす", "Zorblax"),
            UserWord("たなか", "田中"),
            UserWord("さとう", "佐藤"),
        )
        // Composing tail "ぞーぶ" (>=2 chars) matches prefix of "ぞーぶらっくす"
        val prefixMatched = ConversionEngine.filterLoopEntries(userWords, "あたらしいぞーぶ", isPrefix = true)
        assertEquals(listOf(UserWord("ぞーぶらっくす", "Zorblax")), prefixMatched)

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
            UserWord("きょうとだいがく", "京都大学"),
            UserWord("きょうと", "京都"),
            UserWord("きょう", "今日"),
        )
        val matched = ConversionEngine.filterLoopEntries(userWords, "きょうと", isPrefix = true, limit = 2)
        // Exact substrings ("きょうと", "きょう") come before partial prefix ("きょうとだいがく")
        assertEquals(listOf(UserWord("きょうと", "京都"), UserWord("きょう", "今日")), matched)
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

    @Test
    fun faithfulnessGuardrailPreventsOverCorrectionButKeepsNeuralAsSecondChoice() {
        // Clean input "それは": neural hallucinated "彼は" by +0.6 (< 2.5 margin)
        val reranked = ConversionEngine.applyLoopFaithfulnessGuardrail(
            candidates = listOf("彼は", "それは", "其れは"),
            scores = listOf(-1.2f, -1.8f, -4.5f),
            reading = "それは",
            dictCandidates = listOf("それは", "其れは"),
            dictScores = floatArrayOf(-10.0f, -13.5f),
            hasActiveUserEntry = false,
            softUncertainty = 0f,
        )
        assertEquals(listOf("それは", "彼は", "其れは"), reranked)
    }

    @Test
    fun faithfulnessGuardrailAllowsHighConfidenceGenuineTypoRepair() {
        // Genuine typo "ゆいつのほうほう": neural "唯一の方法" beats broken dict "結角方法" by +9.42 (>= 2.5)
        val reranked = ConversionEngine.applyLoopFaithfulnessGuardrail(
            candidates = listOf("唯一の方法", "唯角方法", "ゆいつの方法", "結角方法"),
            scores = listOf(-0.06f, -6.66f, -6.75f, -9.48f),
            reading = "ゆいつのほうほう",
            dictCandidates = listOf("結角方法"),
            dictScores = floatArrayOf(-28.0f),
            hasActiveUserEntry = false,
            softUncertainty = 0f,
        )
        assertEquals("唯一の方法", reranked[0])
    }

    @Test
    fun faithfulnessGuardrailScalesDownWithSoftUncertaintyUserEntryAndGibberishDictCost() {
        // 1. Active user entry disables guardrail
        val withEnt = ConversionEngine.applyLoopFaithfulnessGuardrail(
            candidates = listOf("Antigravityを使う", "アンティグラビティを使う"),
            scores = listOf(-0.5f, -1.2f),
            reading = "あんてぃぐらびてぃをつかう",
            dictCandidates = listOf("アンティグラビティを使う"),
            dictScores = floatArrayOf(-30.0f),
            hasActiveUserEntry = true,
            softUncertainty = 0f,
        )
        assertEquals("Antigravityを使う", withEnt[0])

        // 2. Soft keystroke uncertainty (1.0f) scales margin to 0.0f
        val withSoft = ConversionEngine.applyLoopFaithfulnessGuardrail(
            candidates = listOf("彼は", "それは"),
            scores = listOf(-1.2f, -1.8f),
            reading = "それは",
            dictCandidates = listOf("それは"),
            dictScores = floatArrayOf(-10.0f),
            hasActiveUserEntry = false,
            softUncertainty = 1.0f,
        )
        assertEquals("彼は", withSoft[0])

        // 3. Gibberish dict Viterbi cost disables guardrail
        val withBadDict = ConversionEngine.applyLoopFaithfulnessGuardrail(
            candidates = listOf("いい天気", "意位天鬼"),
            scores = listOf(-1.2f, -1.8f),
            reading = "いいてんき",
            dictCandidates = listOf("意位天鬼"),
            dictScores = floatArrayOf(-80.0f),
            hasActiveUserEntry = false,
            softUncertainty = 0f,
        )
        assertEquals("いい天気", withBadDict[0])

        // 4. Pure hiragana/katakana of input is never penalized as unfaithful
        val kanaFaithful = ConversionEngine.applyLoopFaithfulnessGuardrail(
            candidates = listOf("パイトーチ", "PyTorch"),
            scores = listOf(-0.5f, -1.1f),
            reading = "ぱいとーち",
            dictCandidates = listOf("PyTorch"),
            dictScores = floatArrayOf(-12.0f),
            hasActiveUserEntry = false,
            softUncertainty = 0f,
        )
        assertEquals("パイトーチ", kanaFaithful[0])
    }

    @Test
    fun sanitizeLoopRightContextTrimsAtNewlineAndCapsToMaxChars() {
        assertEquals("", ConversionEngine.sanitizeLoopRightContext(""))
        assertEquals("", ConversionEngine.sanitizeLoopRightContext("\n次の行のテキスト"))
        assertEquals("の選択肢", ConversionEngine.sanitizeLoopRightContext("の選択肢\n別の段落"))
        assertEquals("な結果。", ConversionEngine.sanitizeLoopRightContext("な結果。\r\n次行"))
        val longLine = "あ".repeat(50)
        assertEquals("あ".repeat(ConversionEngine.LOOP_MAX_RIGHT_CONTEXT_CHARS), ConversionEngine.sanitizeLoopRightContext(longLine))
    }

    @Test
    fun loopEntriesCarryClassRelatedWordsAndExample() {
        val e = LoopEntries(listOf(UserWord("みなと", "湊", "人名", listOf("友達", "同僚"), "湊と帰った"), UserWord("そら", "蒼空")))
        assertEquals(listOf("湊", "蒼空"), e.surfaces!!.toList())
        assertEquals(listOf("人名", "その他"), e.classes!!.toList())
        assertEquals(listOf("友達\n同僚", ""), e.related!!.toList())
        assertEquals(listOf("湊と帰った", ""), e.examples!!.toList())
        assertEquals(listOf(0, 1), e.slots!!.toList())
        // 登録語がない普段の変換では、何も渡さない
        assertEquals(null, LoopEntries(emptyList()).surfaces)
    }

    @Test
    fun loopMaxTokensLeavesRoomForLongReadings() {
        assertEquals(12, ConversionEngine.loopMaxTokens(2))
        // 90文字の読み。以前の上限 64 では文の途中で切れていた
        assertEquals(188, ConversionEngine.loopMaxTokens(90))
        assertEquals(256, ConversionEngine.loopMaxTokens(400))
    }

    @Test
    fun fitLoopEntriesDropsDetailsBeforeWords() {
        val rich = UserWord("みなと", "湊", "人名", listOf("友達", "同僚"), "湊と一緒に帰った")
        assertEquals(listOf(rich), ConversionEngine.fitLoopEntries(listOf(rich)))
        // 8 文字で読みと語、6 文字で関連語まで入り、例文は入らない
        assertEquals(listOf(rich.copy(example = "")), ConversionEngine.fitLoopEntries(listOf(rich), budget = 15))
        assertEquals(listOf(rich.copy(related = emptyList(), example = "")), ConversionEngine.fitLoopEntries(listOf(rich), budget = 8))
        assertTrue(ConversionEngine.fitLoopEntries(listOf(rich), budget = 7).isEmpty())
        // 長すぎる例文は、途中で切らずに使わない
        assertEquals("", ConversionEngine.fitLoopEntries(listOf(rich.copy(example = "あ".repeat(41))))[0].example)
    }
}
