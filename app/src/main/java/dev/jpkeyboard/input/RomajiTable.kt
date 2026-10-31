package dev.jpkeyboard.input

/**
 * ローマ字→ひらがなの対応表。
 * 「n」単体と促音（子音の重ね打ち）は表ではなく [RomajiConverter] 側で扱う。
 */
internal object RomajiTable {

    val map: Map<String, String> = buildMap {
        fun row(consonant: String, kana: String) {
            // kana は あいうえお の順に5文字
            "aiueo".forEachIndexed { i, v -> put(consonant + v, kana[i].toString()) }
        }
        fun yRow(prefix: String, base: String) {
            // base + ゃ/ぃ/ゅ/ぇ/ょ
            put(prefix + "a", base + "ゃ")
            put(prefix + "i", base + "ぃ")
            put(prefix + "u", base + "ゅ")
            put(prefix + "e", base + "ぇ")
            put(prefix + "o", base + "ょ")
        }

        row("", "あいうえお")
        row("k", "かきくけこ")
        row("s", "さしすせそ")
        row("t", "たちつてと")
        row("n", "なにぬねの")
        row("h", "はひふへほ")
        row("m", "まみむめも")
        put("ya", "や"); put("yu", "ゆ"); put("yo", "よ"); put("yi", "い"); put("ye", "いぇ")
        row("r", "らりるれろ")
        put("wa", "わ"); put("wi", "うぃ"); put("wu", "う"); put("we", "うぇ"); put("wo", "を")
        put("nn", "ん"); put("n'", "ん"); put("xn", "ん")

        row("g", "がぎぐげご")
        row("z", "ざじずぜぞ")
        row("d", "だぢづでど")
        row("b", "ばびぶべぼ")
        row("p", "ぱぴぷぺぽ")
        put("va", "ゔぁ"); put("vi", "ゔぃ"); put("vu", "ゔ"); put("ve", "ゔぇ"); put("vo", "ゔぉ")

        // ヘボン式・訓令式の別綴り
        put("shi", "し"); put("si", "し")
        put("chi", "ち"); put("ti", "ち")
        put("tsu", "つ"); put("tu", "つ")
        put("fu", "ふ"); put("hu", "ふ")
        put("ji", "じ"); put("zi", "じ")
        put("ca", "か"); put("cu", "く"); put("co", "こ"); put("ci", "し"); put("ce", "せ")
        put("qa", "くぁ"); put("qi", "くぃ"); put("qu", "く"); put("qe", "くぇ"); put("qo", "くぉ")

        yRow("ky", "き"); yRow("sy", "し"); yRow("ty", "ち"); yRow("ny", "に")
        yRow("hy", "ひ"); yRow("my", "み"); yRow("ry", "り"); yRow("gy", "ぎ")
        yRow("zy", "じ"); yRow("jy", "じ"); yRow("dy", "ぢ"); yRow("by", "び")
        yRow("py", "ぴ"); yRow("cy", "ち")
        put("sha", "しゃ"); put("shu", "しゅ"); put("she", "しぇ"); put("sho", "しょ")
        put("cha", "ちゃ"); put("chu", "ちゅ"); put("che", "ちぇ"); put("cho", "ちょ")
        put("ja", "じゃ"); put("ju", "じゅ"); put("je", "じぇ"); put("jo", "じょ")
        put("fa", "ふぁ"); put("fi", "ふぃ"); put("fe", "ふぇ"); put("fo", "ふぉ"); put("fyu", "ふゅ")
        put("tha", "てゃ"); put("thi", "てぃ"); put("thu", "てゅ"); put("the", "てぇ"); put("tho", "てょ")
        put("dha", "でゃ"); put("dhi", "でぃ"); put("dhu", "でゅ"); put("dhe", "でぇ"); put("dho", "でょ")
        put("twu", "とぅ"); put("dwu", "どぅ")
        put("tsa", "つぁ"); put("tsi", "つぃ"); put("tse", "つぇ"); put("tso", "つぉ")
        put("wha", "うぁ"); put("whi", "うぃ"); put("whe", "うぇ"); put("who", "うぉ")

        // 小書き
        for (p in listOf("x", "l")) {
            put(p + "a", "ぁ"); put(p + "i", "ぃ"); put(p + "u", "ぅ"); put(p + "e", "ぇ"); put(p + "o", "ぉ")
            put(p + "ya", "ゃ"); put(p + "yu", "ゅ"); put(p + "yo", "ょ")
            put(p + "tu", "っ"); put(p + "tsu", "っ"); put(p + "wa", "ゎ")
            put(p + "ka", "ゕ"); put(p + "ke", "ゖ")
        }

        // 記号
        put("-", "ー"); put(",", "、"); put(".", "。")
        put("?", "？"); put("!", "！"); put("~", "〜")
        put("[", "「"); put("]", "」")
        put("z/", "・"); put("z.", "…"); put("z,", "‥"); put("zh", "←"); put("zj", "↓"); put("zk", "↑"); put("zl", "→")
        put("z-", "〜"); put("z[", "『"); put("z]", "』")
    }

    /** どれかのキーの真の接頭辞になっている文字列（入力待ちにするかの判定）。 */
    private val properPrefixes: Set<String> = buildSet {
        for (key in map.keys) for (i in 1 until key.length) add(key.substring(0, i))
    }

    /** s より長いキーで s から始まるものがあるか。 */
    fun hasLonger(s: String): Boolean = s in properPrefixes
}
