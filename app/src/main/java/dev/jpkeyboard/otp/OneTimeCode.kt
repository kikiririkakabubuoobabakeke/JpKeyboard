package dev.jpkeyboard.otp

/**
 * SMS や通知の文から認証コードを取り出す。
 * 「認証コード」「verification code」などの語があるときだけ探し、その語の近く（[NEAR] 文字以内）の 4〜8 桁の数字を選ぶ。
 * 「123 456」「123-456」のように 1 か所で区切ったものはつなげる。
 * 電話番号・金額・日付・注文番号・URL の中の数字・クーポンのコードなど、コードではない数字は除く。
 */
object OneTimeCode {

    /**
     * 認証コードの話だとわかる語。「ログイン」「セキュリティ」「login」だけではお知らせや広告でも出るので、
     * コードを指す語（コード・番号・パスワードなど）と組になったものだけにする
     */
    private val keywords = listOf(
        "認証", "確認コード", "確認番号", "ワンタイム", "パスコード", "暗証番号", "セキュリティコード", "ログインコード",
        "コード", "code", "otp", "verification", "passcode", "one-time", "2fa",
    )

    /** 英字の語は語の切れ目で探す（barcode・decode・shopping の pin などを拾わない） */
    private val wordKeywords = listOf("pin")

    /** 前に付くと、認証ではないコードになる語（クーポンコードなど） */
    private val notCodePrefixes = listOf(
        "クーポン", "プロモーション", "プロモ", "割引", "招待", "紹介", "バー", "qr", "郵便", "商品", "製品", "ギフト", "引換", "予約",
        "promo ", "promo", "coupon ", "coupon", "discount ", "referral ", "invite ", "invitation ", "zip ", "postal ",
        "qr ", "gift ", "voucher ", "product ", "tracking ", "source ", "error ",
    )

    /** 数字の前（近く）にあると、コードではない番号になる語 */
    private val notCodeLabels = listOf(
        "注文", "電話", "tel", "お問い合わせ", "問合せ", "会員", "口座", "受付", "予約", "伝票", "追跡", "お客様番号", "id:", "id：",
        "order", "invoice", "tracking", "ref", "no.",
    )

    /** 数字と、数字の間の空白・ハイフンの並び */
    private val digitRun = Regex("[0-9０-９](?:[0-9０-９]|[ \\-‐－](?=[0-9０-９]))*")

    /** URL・メールアドレス。中の数字（ID や追跡用の番号）はコードではない */
    private val urlLike = Regex("(?i)(?:https?://|www\\.)\\S+|[\\w.+-]+@[\\w-]+\\.[\\w.]+")

    /** キーワードからこの文字数より離れた数字は、別の話の数字として見ない */
    private const val NEAR = 40

    /** 数字のあとに来ると、コードではなく量や日時を表す文字 */
    private const val UNIT_AFTER = "円年月日時分秒件個回人歳%％/／:："
    private const val UNIT_BEFORE = "¥￥$＄〒/／#＃@=&_+＋"

    /** 認証コードの話をしている文か（キーワードがあるか） */
    fun hasKeyword(text: String): Boolean = keywordHits(text).isNotEmpty()

    private fun keywordHits(text: String): List<Int> {
        val lower = text.lowercase()
        val hits = ArrayList<Int>()
        for (k in keywords) {
            var i = lower.indexOf(k)
            while (i >= 0) {
                val head = lower.substring(0, i)
                if (notCodePrefixes.none { head.endsWith(it) } && !(k[0].isLetter() && k[0].code < 0x80 && head.lastOrNull()?.isLetter() == true)) {
                    hits += i
                }
                i = lower.indexOf(k, i + k.length)
            }
        }
        for (k in wordKeywords) {
            Regex("(?<![a-z])${Regex.escape(k)}(?![a-z])").findAll(lower).forEach { hits += it.range.first }
        }
        return hits.sorted()
    }

    /** 全角の英数字を半角にする */
    fun normalize(text: String): String = buildString(text.length) {
        for (c in text) append(if (c in '！'..'～') (c - 0xFEE0) else c)
    }

    /** URL とメールアドレスを、同じ長さの空白にする（位置は変えない） */
    private fun blankUrls(text: String): String = urlLike.replace(text) { " ".repeat(it.value.length) }

    /** 長い文（メール）から、最初のキーワードの周りを max 文字だけ切り出す */
    fun excerpt(text: String, max: Int): String {
        if (text.length <= max) return text
        val at = keywordHits(text).firstOrNull() ?: 0
        val start = (at - max / 3).coerceIn(0, text.length - max)
        return text.substring(start, start + max)
    }

    fun extract(source: String): String? {
        val text = blankUrls(source)
        val hits = keywordHits(text)
        if (hits.isEmpty()) return null
        val lower = text.lowercase()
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
            // 「2026-12-10」「2026.12.10」のような日付の年
            if (code.length == 4 && (code.startsWith("19") || code.startsWith("20")) && (after == '-' || after == '.')) continue
            // すぐ前に「注文番号」「TEL」などがあれば、その番号
            val head = lower.substring((m.range.first - 12).coerceAtLeast(0), m.range.first)
            if (notCodeLabels.any { head.contains(it) }) continue
            val distance = hits.minOf { h -> if (h < m.range.first) m.range.first - h else h - m.range.last }
            if (distance > NEAR) continue
            if (distance < bestDistance) {
                bestDistance = distance
                best = code
            }
        }
        return best
    }

    /**
     * LFM3 の答えが、文の中にひとつのかたまりとして（長い数字や語の一部ではなく）あり、キーワードの近くにあるか。
     * 「12345678」の中の「2345」や、離れた場所の番号を通さないため
     */
    fun isStandaloneNearKeyword(source: String, code: String): Boolean {
        val text = blankUrls(normalize(source))
        val hits = keywordHits(text)
        if (hits.isEmpty()) return false
        val re = Regex("(?<![A-Za-z0-9])${Regex.escape(code)}(?![A-Za-z0-9])")
        return re.findAll(text).any { m ->
            hits.any { h -> (if (h < m.range.first) m.range.first - h else h - m.range.last) <= NEAR }
        }
    }
}
