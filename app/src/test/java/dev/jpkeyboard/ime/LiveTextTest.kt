package dev.jpkeyboard.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTextTest {

    @Test fun leavesCandidateWithoutPunctuation() {
        assertEquals("こんにちは", LiveText.stripUnrequestedPunctuation("こんにちは", "こんにちは"))
    }

    @Test fun dropsPeriodTheUserDidNotType() {
        assertEquals("こんにちは", LiveText.stripUnrequestedPunctuation("こんにちは。", "こんにちは"))
    }

    @Test fun keepsPeriodTheUserTyped() {
        assertEquals("こんにちは。", LiveText.stripUnrequestedPunctuation("こんにちは。", "こんにちは。"))
    }

    @Test fun dropsAllExtraMarks() {
        assertEquals("こんにちは", LiveText.stripUnrequestedPunctuation("こんにちは。。", "こんにちは"))
    }

    @Test fun keepsOneMarkWhenTheUserTypedOne() {
        assertEquals("！", LiveText.stripUnrequestedPunctuation("！？", "！"))
    }

    @Test fun prefersCandidateWithoutUnrequestedPunctuation() {
        assertEquals(
            "こんにちは",
            LiveText.provisional(listOf("こんにちは。", "こんにちは", "今日は"), "こんにちは"),
        )
    }

    @Test fun stripsWhenEveryCandidateHasPunctuation() {
        assertEquals("こんにちは", LiveText.provisional(listOf("こんにちは。"), "こんにちは"))
    }

    @Test fun noProvisionalForEmptyCandidates() {
        assertNull(LiveText.provisional(emptyList(), "こんにちは"))
    }

    @Test fun clauseStartsWithTheShownConversion() {
        // 仮表示は「今日歯医者に行く」。スペースで選び始めても、最初の文節は表示していた表記のまま
        val candidates = listOf("今日歯医者に行く", "今日は医者に行く")
        val surfaces = mapOf("今日歯医者に行く" to "今日歯", "今日は医者に行く" to "今日は")
        assertEquals(
            listOf("今日歯", "今日は", "教派", "きょうは"),
            LiveText.clauseCandidates(candidates, "きょうはいしゃにいく", surfaces, listOf("今日は", "教派", "きょうは")),
        )
    }

    @Test fun clauseFollowsTheCandidateUsedForProvisional() {
        // 1位に入力していない「。」が付いているときは、仮表示は2番目の候補。文節の先頭もそれに合わせる
        val candidates = listOf("京は晴れ。", "今日は晴れ")
        val surfaces = mapOf("京は晴れ。" to "京は", "今日は晴れ" to "今日は")
        assertEquals("今日は晴れ", LiveText.provisional(candidates, "きょうははれ"))
        assertEquals(
            listOf("今日は", "京は", "教派"),
            LiveText.clauseCandidates(candidates, "きょうははれ", surfaces, listOf("今日は", "教派")),
        )
    }

    @Test fun clauseSkipsCandidatesThatCouldNotBeAligned() {
        // 1位の対応が付かなければ、付いた候補の順に並べる
        val candidates = listOf("今日歯医者に行く", "今日は医者に行く")
        assertEquals(
            listOf("今日は", "教派"),
            LiveText.clauseCandidates(candidates, "きょうはいしゃにいく", mapOf("今日は医者に行く" to "今日は"), listOf("今日は", "教派")),
        )
    }

    @Test fun clauseFallsBackToDictionaryCandidates() {
        assertEquals(
            listOf("今日は", "教派"),
            LiveText.clauseCandidates(listOf("今日は医者に行く"), "きょうはいしゃにいく", emptyMap(), listOf("今日は", "教派")),
        )
    }

    @Test fun focusUsesClauseLengthForProvisional() {
        assertEquals(3, LiveText.focusLength("今日はいい天気", "今日は", hasProvisional = true))
    }

    @Test fun focusClampsToDisplayLength() {
        assertEquals(2, LiveText.focusLength("今日", "今日は", hasProvisional = true))
    }

    @Test fun focusRequiresMatchingSurfaceWithoutProvisional() {
        assertEquals(3, LiveText.focusLength("今日はいい", "今日は", hasProvisional = false))
        assertEquals(0, LiveText.focusLength("京はいい", "今日は", hasProvisional = false))
        assertEquals(0, LiveText.focusLength("今日は", null, hasProvisional = false))
    }

    @Test fun keepsPreviousClauseWhenTheNewOneIsShorter() {
        // 新しい文節が短くなっても、すでに出した文節を残す
        assertTrue(
            LiveText.shouldKeepPrevious("きょうは", "きょうはいい", 6, "きょう", true),
        )
    }

    @Test fun doesNotKeepPreviousForTheSameClause() {
        // 同じ文節なら新しい結果に入れ替える（候補の先頭と、文節より後ろの部分は、打ち進めるたびに変わる）
        assertFalse(
            LiveText.shouldKeepPrevious(
                liveReading = "きょうは",
                kana = "きょうはいい天気",
                kanaLength = 9,
                prefixReading = "きょうは",
                hasLiveCandidates = true,
            ),
        )
    }

    @Test fun doesNotKeepPreviousWhenThereIsNoClauseBoundary() {
        // 「にほ」のときの文節「に」は、「にほん」（切れ目なし）になったら残さない
        assertFalse(
            LiveText.shouldKeepPrevious("に", "にほん", 3, "", true),
        )
    }

    @Test fun doesNotKeepPreviousWhenClauseGrows() {
        assertFalse(
            LiveText.shouldKeepPrevious("きょうは", "きょうはいい天気", 9, "きょうはいい", true),
        )
    }

    @Test fun doesNotKeepPreviousForFullReadingCandidates() {
        assertFalse(
            LiveText.shouldKeepPrevious("きょうはいい天気", "きょうはいい天気", 8, "きょうは", true),
        )
    }

    @Test fun doesNotKeepPreviousWhenReadingChanged() {
        assertFalse(
            LiveText.shouldKeepPrevious("きょうは", "あしたはいい天気", 9, "あしたは", true),
        )
        assertFalse(
            LiveText.shouldKeepPrevious("きょうは", "きょうはいい", 6, "きょうは", false),
        )
    }
    @Test fun tailShowsKanaAndPendingAfterTheConvertedPart() {
        // 「にほ」まで変換済みで、続きの「んご」と打ちかけの「k」が残っている
        assertEquals("んごk", LiveText.unconvertedTail("にほ", "にほんご", "k", finalize = false))
        assertEquals("", LiveText.unconvertedTail("にほんご", "にほんご", "", finalize = false))
    }

    @Test fun tailKeepsTheTypedNWhileTyping() {
        // 「nihon」の最後の n はまだ変換に入っていない。打っている間は n のまま見せる
        assertEquals("n", LiveText.unconvertedTail("にほ", "にほ", "n", finalize = false))
    }

    @Test fun tailTurnsTheLastNIntoKanaOnCommit() {
        // 変換が間に合わずに確定するときも、「n」ではなく「ん」にする
        assertEquals("ん", LiveText.unconvertedTail("にほ", "にほ", "n", finalize = true))
        // ほかの打ちかけはそのまま
        assertEquals("k", LiveText.unconvertedTail("にほ", "にほ", "k", finalize = true))
    }

    @Test fun tailIsEmptyWhenTheConversionAlreadyIncludesTheLastN() {
        // 「にほん」として変換済み（表示は「日本」）。後ろに n を足さない
        assertEquals("", LiveText.unconvertedTail("にほん", "にほ", "n", finalize = false))
        assertEquals("", LiveText.unconvertedTail("にほん", "にほ", "n", finalize = true))
    }

    @Test fun tailIsNullWhenTheConversionNoLongerMatches() {
        // 「にほん」と変換したあとに a を打って「にほな」になった：前の変換は使えない
        assertNull(LiveText.unconvertedTail("にほん", "にほな", "", finalize = false))
        assertNull(LiveText.unconvertedTail("きょう", "にほ", "n", finalize = false))
        // 打ちかけが n でなければ、かなより長い読みには一致しない
        assertNull(LiveText.unconvertedTail("にほん", "にほ", "k", finalize = false))
    }
    @Test fun tailIsTheRestOfTheShownConversion() {
        // 表示は「今日は医者に行く」、最初の文節は「きょうは」→ 残りは「医者に行く」（いしゃにいく）
        val surfaces = mapOf("今日は医者に行く" to "今日は")
        assertEquals(
            "医者に行く" to "いしゃにいく",
            LiveText.tailAfterClause(listOf("今日は医者に行く", "京は医者に行く"), "きょうはいしゃにいく", surfaces, "きょうは"),
        )
    }

    @Test fun tailDropsPunctuationTheUserDidNotType() {
        val surfaces = mapOf("今日は晴れ。" to "今日は")
        assertEquals(
            "晴れ" to "はれ",
            LiveText.tailAfterClause(listOf("今日は晴れ。"), "きょうははれ", surfaces, "きょうは"),
        )
    }

    @Test fun tailFollowsTheCandidateUsedForDisplay() {
        // 1位に入力していない「。」が付いているので、表示は2番目の候補。残りもその候補から取る
        val candidates = listOf("京は晴れ。", "今日は晴れ")
        val surfaces = mapOf("京は晴れ。" to "京は", "今日は晴れ" to "今日は")
        assertEquals("晴れ" to "はれ", LiveText.tailAfterClause(candidates, "きょうははれ", surfaces, "きょうは"))
    }

    @Test fun noTailWhenTheClausePartIsUnknown() {
        // 表示している候補の、文節に当たる部分が分からない（辞書の語の並びとして読めなかった）
        assertNull(LiveText.tailAfterClause(listOf("今日は医者に行く"), "きょうはいしゃにいく", emptyMap(), "きょうは"))
        assertNull(
            LiveText.tailAfterClause(
                listOf("今日は医者に行く"), "きょうはいしゃにいく", mapOf("京は医者に行く" to "京は"), "きょうは",
            ),
        )
        // 文節が読み全体なら、残りはない
        assertNull(LiveText.tailAfterClause(listOf("今日は"), "きょうは", mapOf("今日は" to "今日は"), "きょうは"))
    }
    @Test fun mergeKeepsTheRankedOrderAndAddedCandidates() {
        // 並べ直したとき「柿」を辞書から足した。次の結果（辞書の順）が届いても、並べ直した順と「柿」を保つ
        val ranked = listOf("書き", "牡蠣", "柿", "下記")
        assertEquals(
            listOf("書き", "牡蠣", "柿", "下記", "夏季"),
            LiveText.mergeRanked(listOf("書き", "下記", "夏季", "牡蠣"), ranked),
        )
    }

    @Test fun mergePutsTheNewlyShownCandidateFirst() {
        // 表示している表記が変わったら、先頭はいまの表記にする
        assertEquals(
            listOf("牡蠣", "書き", "柿", "下記"),
            LiveText.mergeRanked(listOf("牡蠣", "書き", "下記"), listOf("書き", "牡蠣", "柿", "下記")),
        )
    }

    @Test fun mergeWithoutRankingReturnsCandidates() {
        assertEquals(listOf("書き", "下記"), LiveText.mergeRanked(listOf("書き", "下記"), emptyList()))
        assertEquals(emptyList<String>(), LiveText.mergeRanked(emptyList(), listOf("書き")))
    }

    @Test fun katakanaIsAddedWhenMissing() {
        // 候補にカタカナがなければ、読みをそのままカタカナにしたものを最後に足す
        assertEquals(listOf("書き", "牡蠣", "かき", "カキ"), LiveText.withKatakana(listOf("書き", "牡蠣", "かき"), "かき"))
        assertEquals(listOf("コンニチハ"), LiveText.withKatakana(emptyList(), "こんにちは"))
    }

    @Test fun katakanaIsNotDuplicated() {
        // すでに候補にあれば、位置を変えずそのまま
        assertEquals(listOf("柿", "カキ", "書き"), LiveText.withKatakana(listOf("柿", "カキ", "書き"), "かき"))
    }

    @Test fun katakanaIsNotAddedWithoutHiragana() {
        // カタカナにしても変わらない読み（英字・記号だけ）には足さない
        assertEquals(listOf("Mac"), LiveText.withKatakana(listOf("Mac"), "Mac"))
        assertEquals(listOf("。"), LiveText.withKatakana(listOf("。"), "。"))
    }
}
