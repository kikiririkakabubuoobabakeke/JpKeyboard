package dev.jpkeyboard.otp

/**
 * SMS や通知の文から認証コードを取り出す。
 * 「認証」「コード」「code」などの語があるときだけ探し、その語にいちばん近い 4〜8 桁の数字を選ぶ。
 * 「123 456」「123-456」のように 1 か所で区切ったものはつなげる。電話番号・金額・日付らしいものは除く。
 */
object OneTimeCode {

    private val keywords = listOf(
        "認証", "確認コード", "コード", "ワンタイム", "パスコード", "暗証", "ログイン", "セキュリティ",
        "code", "otp", "verification", "verify", "passcode", "pin", "login", "sign-in", "security",
    )

    /** 数字と、数字の間の空白・ハイフンの並び */
    private val digitRun = Regex("[0-9０-９](?:[0-9０-９]|[ \\-‐－](?=[0-9０-９]))*")

    /** 数字のあとに来ると、コードではなく量や日時を表す文字 */
    private const val UNIT_AFTER = "円年月日時分秒件個回人歳%％"
    private const val UNIT_BEFORE = "¥￥$＄〒"

    /** 認証コードの話をしている文か（キーワードがあるか） */
    fun hasKeyword(text: String): Boolean = keywordHits(text).isNotEmpty()

    private fun keywordHits(text: String): List<Int> {
        val lower = text.lowercase()
        return keywords.flatMap { k -> Regex(Regex.escape(k)).findAll(lower).map { it.range.first }.toList() }.sorted()
    }

    /** 全角の英数字を半角にする */
    fun normalize(text: String): String = buildString(text.length) {
        for (c in text) append(if (c in '！'..'～') (c - 0xFEE0) else c)
    }

    /** 長い文（メール）から、最初のキーワードの周りを max 文字だけ切り出す */
    fun excerpt(text: String, max: Int): String {
        if (text.length <= max) return text
        val at = keywordHits(text).firstOrNull() ?: 0
        val start = (at - max / 3).coerceIn(0, text.length - max)
        return text.substring(start, start + max)
    }

    fun extract(text: String): String? {
        val hits = keywordHits(text)
        if (hits.isEmpty()) return null
        var best: String? = null
        var bestDistance = Int.MAX_VALUE
        for (m in digitRun.findAll(text)) {
            val raw = m.value
            val separators = raw.count { !it.isDigit() }
            if (separators > 1) continue
            val code = raw.filter { it.isDigit() }.map { if (it in '０'..'９') '0' + (it - '０') else it }.joinToString("")
            if (code.length !in 4..8) continue
            val before = text.getOrNull(m.range.first - 1)
            val after = text.getOrNull(m.range.last + 1)
            // 英字に続く数字（型番など）や、小数・桁区切りの一部は除く。ただし Google の「G-123456」は通す
            if (before != null && before.isLetterOrDigit()) continue
            if (before == '.' || before == ',' || after == '.' && text.getOrNull(m.range.last + 2)?.isDigit() == true) continue
            if (after == ',' && text.getOrNull(m.range.last + 2)?.isDigit() == true) continue
            if (after != null && (after in UNIT_AFTER || after.isLetterOrDigit() && after.code < 0x80)) continue
            if (before != null && before in UNIT_BEFORE) continue
            val distance = hits.minOf { h -> if (h < m.range.first) m.range.first - h else h - m.range.last }
            if (distance < bestDistance) {
                bestDistance = distance
                best = code
            }
        }
        return best
    }
}
