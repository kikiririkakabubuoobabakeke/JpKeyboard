package dev.jpkeyboard.otp

import dev.jpkeyboard.tagger.OneTimeCodePrompt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OneTimeCodePromptTest {

    private val mail = "Your Microsoft security code is K7P2QX. If you didn't request it, ignore this email."

    @Test fun acceptsAlphanumericCodeFromText() {
        assertEquals("K7P2QX", OneTimeCodePrompt.parse("{\"code\":\"K7P2QX\"}", mail))
    }

    @Test fun stripsGooglePrefix() {
        assertEquals("123456", OneTimeCodePrompt.parse("{\"code\":\"G-123456\"}", "G-123456 is your Google verification code."))
    }

    @Test fun rejectsCodeNotInText() {
        assertNull(OneTimeCodePrompt.parse("{\"code\":\"A1B2C3\"}", mail))
    }

    @Test fun rejectsWordsWithoutDigits() {
        assertNull(OneTimeCodePrompt.parse("{\"code\":\"Microsoft\"}", mail))
    }

    @Test fun nullMeansNoCode() {
        assertNull(OneTimeCodePrompt.parse("{\"code\":null}", mail))
        assertNull(OneTimeCodePrompt.parse("わかりません", mail))
    }

    @Test fun fullWidthTextStillMatches() {
        assertEquals("AB12CD", OneTimeCodePrompt.parse("{\"code\":\"AB12CD\"}", "認証コード：ＡＢ１２ＣＤ"))
    }

    @Test fun excerptKeepsKeywordArea() {
        val long = "あ".repeat(1000) + "認証コード 482913 " + "い".repeat(1000)
        val cut = OneTimeCode.excerpt(long, 400)
        assertEquals(400, cut.length)
        assertTrue(cut.contains("482913"))
    }

    @Test fun rejectsPartOfLongerNumber() {
        assertNull(OneTimeCodePrompt.parse("{\"code\":\"2345\"}", "認証コード 12345678"))
    }

    @Test fun rejectsDigitsTheRulesSkipped() {
        assertNull(OneTimeCodePrompt.parse("{\"code\":\"55667788\"}", "確認コードのご案内 ご注文番号 55667788"))
    }
}
