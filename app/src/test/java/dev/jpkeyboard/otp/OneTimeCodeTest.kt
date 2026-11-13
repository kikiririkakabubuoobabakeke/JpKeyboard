package dev.jpkeyboard.otp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OneTimeCodeTest {

    @Test fun japaneseSms() {
        assertEquals("482913", OneTimeCode.extract("【楽天】認証コード：482913 このコードを他人に教えないでください。"))
        assertEquals("4821", OneTimeCode.extract("確認コードは 4821 です。有効期限は10分です。"))
    }

    @Test fun englishAndGoogle() {
        assertEquals("123456", OneTimeCode.extract("G-123456 is your Google verification code."))
        assertEquals("998877", OneTimeCode.extract("Your login code: 998877. Don't share it."))
    }

    @Test fun separatedDigits() {
        assertEquals("123456", OneTimeCode.extract("Your verification code is 123 456"))
        assertEquals("654321", OneTimeCode.extract("コード 654-321 を入力してください"))
    }

    @Test fun fullWidthDigits() {
        assertEquals("1234", OneTimeCode.extract("ワンタイムパスワード：１２３４"))
    }

    @Test fun picksDigitsNearestKeyword() {
        assertEquals(
            "735102",
            OneTimeCode.extract("2026年11月2日 ご注文番号 99887766 について。認証コード 735102 を入力してください"),
        )
    }

    @Test fun ignoresPhoneNumbersPricesAndPlainMessages() {
        assertNull(OneTimeCode.extract("お問い合わせは 090-1234-5678 まで。コードは後ほどお送りします"))
        assertNull(OneTimeCode.extract("ログインありがとうございます。今月のご利用は 12000円 です"))
        assertNull(OneTimeCode.extract("明日 1230 に駅で待ち合わせね"))
        assertNull(OneTimeCode.extract("Security update: version 2.4.1023 is available"))
    }
}
