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

    @Test fun keepsPreviousClauseWhileItStaysAPrefix() {
        assertTrue(
            LiveText.shouldKeepPrevious(
                liveReading = "きょうは",
                kana = "きょうはいい天気",
                kanaLength = 9,
                prefixReading = "きょうは",
                hasLiveCandidates = true,
            ),
        )
        // 新しい文節が短くなっても、すでに出した文節を残す
        assertTrue(
            LiveText.shouldKeepPrevious("きょうは", "きょうはいい", 6, "きょう", true),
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
}
