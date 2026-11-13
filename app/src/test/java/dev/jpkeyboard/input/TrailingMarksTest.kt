package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrailingMarksTest {

    @Test fun shownPrefersCandidateWithoutUnrequestedMarks() {
        assertEquals("今日は晴れ", TrailingMarks.shown(listOf("京は晴れ。", "今日は晴れ"), "きょうははれ"))
    }

    @Test fun shownKeepsTheFirstWhenTheUserTypedTheMark() {
        assertEquals("京は晴れ。", TrailingMarks.shown(listOf("京は晴れ。", "今日は晴れ"), "きょうははれ。"))
    }

    @Test fun shownFallsBackToTheFirstCandidate() {
        // 全部に句読点が付いていれば先頭。表示するときに strip で外す
        assertEquals("こんにちは。", TrailingMarks.shown(listOf("こんにちは。", "今日は。"), "こんにちは"))
        assertEquals("こんにちは", TrailingMarks.strip("こんにちは。", "こんにちは"))
    }

    @Test fun shownIsNullWithoutCandidates() {
        assertNull(TrailingMarks.shown(emptyList(), "こんにちは"))
    }
}
