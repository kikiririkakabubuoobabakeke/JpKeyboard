package dev.jpkeyboard.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalActionDetectorTest {

    @Test
    fun plainTextOffersTranslationMapSearchShare() {
        val actions = ExternalActionDetector.detect("東京都千代田区丸の内1-1")
        assertTrue(ExternalAction.TRANSLATE in actions)
        assertTrue(ExternalAction.MAP in actions)
        assertTrue(ExternalAction.SEARCH in actions)
        assertTrue(ExternalAction.SHARE in actions)
        assertFalse(ExternalAction.DIAL in actions)
        assertFalse(ExternalAction.OPEN_URL in actions)
    }

    @Test
    fun urlAddsOpen() {
        val actions = ExternalActionDetector.detect("https://example.com/a?b=1")
        assertTrue(ExternalAction.OPEN_URL in actions)
        assertEquals("https://example.com/a?b=1", ExternalActionDetector.urlIn("https://example.com/a?b=1"))
    }

    @Test
    fun wwwUrlGetsScheme() {
        assertEquals("https://www.example.com/x", ExternalActionDetector.urlIn("www.example.com/x"))
    }

    @Test
    fun phoneNumberIsDetectedAndNormalized() {
        val text = "電話: 03-1234-5678"
        assertTrue(ExternalAction.DIAL in ExternalActionDetector.detect(text))
        assertEquals("0312345678", ExternalActionDetector.phoneIn(text))
    }

    @Test
    fun emailIsDetected() {
        val text = "送信先: test@example.com"
        assertTrue(ExternalAction.EMAIL in ExternalActionDetector.detect(text))
        assertEquals("test@example.com", ExternalActionDetector.emailIn(text))
    }

    @Test
    fun emptyTextHasNoActions() {
        assertTrue(ExternalActionDetector.detect("   ").isEmpty())
    }
}
