package dev.jpkeyboard.input

import org.junit.Assert.assertEquals
import org.junit.Test

class CharFormsTest {
    @Test fun katakana() = assertEquals("カタカナー、ヴ", CharForms.toKatakana("かたかなー、ゔ"))
    @Test fun halfWidth() = assertEquals("abc123", CharForms.toHalfWidthAlnum("ａｂｃ１２３"))
    @Test fun fullWidthAlnum() = assertEquals("ｔｏｋｙｏ１！", CharForms.toFullWidthAlnum("tokyo1!"))
    @Test fun fullWidthDigits() = assertEquals("１２３a", CharForms.toFullWidthDigits("123a"))
}
