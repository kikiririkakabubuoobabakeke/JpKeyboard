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

    @Test fun ignoresNumbersThatAreNotCodes() {
        // URL の中の数字
        assertNull(OneTimeCode.extract("Verify your account: https://example.com/verify?id=482913&t=1"))
        // クーポン・バーコード・QR コード
        assertNull(OneTimeCode.extract("クーポンコード 5531 を使うと10%オフ"))
        assertNull(OneTimeCode.extract("Use promo code 2024 at checkout"))
        assertNull(OneTimeCode.extract("QRコードを読み取ってください 店舗番号 4412"))
        // 「ログイン」「セキュリティ」だけのお知らせ
        assertNull(OneTimeCode.extract("ログインボーナス！今日は 1500 ポイント"))
        assertNull(OneTimeCode.extract("新しい端末からログインがありました。IP 10.6.116.21"))
        // 日付・時刻・注文番号
        assertNull(OneTimeCode.extract("認証のお知らせ 2026/12/10 10:21 に送信"))
        assertNull(OneTimeCode.extract("確認コードのご案内 ご注文番号 55667788"))
        // キーワードから離れた数字
        assertNull(OneTimeCode.extract("認証コードは別途お送りします。" + "なお、".repeat(20) + "お客様の会員ランクは 3344 ポイントです"))
        // 英字の語の一部
        assertNull(OneTimeCode.extract("Unicode 1234 shopping pins 5678"))
    }

    @Test fun pinAsWord() {
        assertEquals("4721", OneTimeCode.extract("Your PIN is 4721"))
    }

    @Test fun analyzeSinglePassMatchesExtractAndHasKeyword() {
        val hit = OneTimeCode.analyze("認証コードは 654321 です")
        assertEquals(true, hit.hasKeyword)
        assertEquals("654321", hit.code)
        assertEquals(true, OneTimeCode.hasKeyword("認証コードは 654321 です"))

        val kwOnly = OneTimeCode.analyze("認証コードは AB12CD です")
        assertEquals(true, kwOnly.hasKeyword)
        assertNull(kwOnly.code)

        val none = OneTimeCode.analyze("クーポンコード 5531 を使うと10%オフ")
        assertEquals(false, none.hasKeyword)
        assertNull(none.code)
        assertEquals(false, OneTimeCode.hasKeyword("クーポンコード 5531 を使うと10%オフ"))
    }

    @Test fun gmailBoundedReadCapsLargeStream() {
        val hugeBody = "A".repeat(50_000)
        val mime = javax.mail.internet.MimeBodyPart().apply {
            setText(hugeBody, "UTF-8")
        }
        val read = GmailImap.readBoundedText(mime)!!
        assertEquals(12_000, read.length)
    }
}
