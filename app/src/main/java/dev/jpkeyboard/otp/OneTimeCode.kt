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

    /** 単語境界キーワードの事前コンパイル済み正規表現 */
    private val wordKeywordRegexes: List<Regex> =
        wordKeywords.map { Regex("(?<![a-z])${Regex.escape(it)}(?![a-z])") }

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

    internal data class Analysis(val hasKeyword: Boolean, val code: String?)

    /** 認証コードの話をしている文か（キーワードがあるか） */
    fun hasKeyword(text: String): Boolean {
        val lower = text.lowercase()
        for (k in keywords) {
            var i = lower.indexOf(k)
            while (i >= 0) {
                if (isValidKeywordHit(lower, i, k)) return true
                i = lower.indexOf(k, i + k.length)
            }
        }
        for (re in wordKeywordRegexes) {
            if (re.containsMatchIn(lower)) return true
        }
        return false
    }

    private fun isValidKeywordHit(lower: String, index: Int, keyword: String): Boolean {
        if (keyword[0].isLetter() && keyword[0].code < 0x80 && index > 0 && lower[index - 1].isLetter()) {
            return false
        }
        for (prefix in notCodePrefixes) {
            val start = index - prefix.length
            if (start >= 0 && lower.regionMatches(start, prefix, 0, prefix.length)) {
                return false
            }
        }
        return true
    }

    private fun containsInRange(text: String, start: Int, end: Int, needle: String): Boolean {
        val len = needle.length
        val maxStart = end - len
        if (maxStart < start) return false
        val first = needle[0]
        var i = start
        while (i <= maxStart) {
            if (text[i] == first && text.regionMatches(i, needle, 0, len)) return true
            i++
        }
        return false
    }

    private fun keywordHitsFromLower(lower: String): List<Int> {
        val hits = ArrayList<Int>()
        for (k in keywords) {
            var i = lower.indexOf(k)
            while (i >= 0) {
                if (isValidKeywordHit(lower, i, k)) hits += i
                i = lower.indexOf(k, i + k.length)
            }
        }
        for (re in wordKeywordRegexes) {
            re.findAll(lower).forEach { hits += it.range.first }
        }
        if (hits.size > 1) hits.sort()
        return hits
    }

    private fun keywordHits(text: String): List<Int> = keywordHitsFromLower(text.lowercase())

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

    /** キーワード有無とルール抽出を1パスで行う（重複解析の回避用） */
    internal fun analyze(source: String): Analysis {
        val text = blankUrls(source)
        val lower = text.lowercase()
        val hits = keywordHitsFromLower(lower)
        if (hits.isEmpty()) return Analysis(hasKeyword = false, code = null)
        return Analysis(hasKeyword = true, code = extractWithHits(text, lower, hits))
    }

    fun extract(source: String): String? = analyze(source).code

    private fun extractWithHits(text: String, lower: String, hits: List<Int>): String? {
        var best: String? = null
        var bestDistance = Int.MAX_VALUE
        for (m in digitRun.findAll(text)) {
            val raw = m.value
            var separators = 0
            for (k in 0 until raw.length) {
                if (!raw[k].isDigit()) separators++
            }
            if (separators > 1) continue
            val codeBuilder = StringBuilder(raw.length)
            for (k in 0 until raw.length) {
                val c = raw[k]
                if (c.isDigit()) {
                    codeBuilder.append(if (c in '０'..'９') '0' + (c - '０') else c)
                }
            }
            val code = codeBuilder.toString()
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
            val headStart = (m.range.first - 12).coerceAtLeast(0)
            var excluded = false
            for (label in notCodeLabels) {
                if (containsInRange(lower, headStart, m.range.first, label)) {
                    excluded = true
                    break
                }
            }
            if (excluded) continue
            var distance = Int.MAX_VALUE
            for (h in hits) {
                val d = if (h < m.range.first) m.range.first - h else h - m.range.last
                if (d < distance) distance = d
            }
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
