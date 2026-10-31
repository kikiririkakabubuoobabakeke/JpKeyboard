package dev.jpkeyboard.input

/** 文字種ボタン用の変換。どの入力でも同じ結果になる純粋な関数だけを置く。 */
object CharForms {

    fun toKatakana(s: String): String = buildString(s.length) {
        for (c in s) append(if (c in 'ぁ'..'ゖ') c + 0x60 else c)
    }

    /** 全角英数字を半角に。かなはそのまま。 */
    fun toHalfWidthAlnum(s: String): String = buildString(s.length) {
        for (c in s) append(if (c in '！'..'～') c - 0xFEE0 else c)
    }

    /** 半角英数字・記号を全角に */
    fun toFullWidthAlnum(s: String): String = buildString(s.length) {
        for (c in s) append(if (c in '!'..'~') c + 0xFEE0 else c)
    }

    fun toFullWidthDigits(s: String): String = buildString(s.length) {
        for (c in s) append(if (c in '0'..'9') c + 0xFEE0 else c)
    }
}
