package dev.jpkeyboard.input

/**
 * 読みから出す記号（「みぎ」→「→」「⇒」など）。辞書にもモデルにもない記号を、変換候補に混ぜて出す。
 * 読みはひらがなで、変換の対象の読み全体が一致したときだけ出す。
 */
object SymbolReadings {

    /** 変換候補の何番目から記号を入れるか（上位の変換候補は動かさない） */
    private const val INSERT_AT = 3

    private val TABLE: Map<String, List<String>> = buildMap {
        fun add(readings: String, symbols: String) {
            val list = symbols.split(' ').filter { it.isNotEmpty() }
            for (r in readings.split(' ')) put(r, (get(r).orEmpty() + list).distinct())
        }
        // 矢印
        add("みぎ やじるし", "→ ⇒ ➡ ⇨ ▶ ▷ ☞")
        add("ひだり やじるし", "← ⇐ ⬅ ⇦ ◀ ◁ ☜")
        add("うえ やじるし", "↑ ⇑ ⬆ ⇧ ▲ △")
        add("した やじるし", "↓ ⇓ ⬇ ⇩ ▼ ▽")
        add("やじるし", "↔ ↕ ↗ ↘ ↙ ↖ ⇔ ⇄ ⇆ ↩ ↪ ⤴ ⤵")
        add("みぎうえ", "↗ ⇗")
        add("みぎした", "↘ ⇘")
        add("ひだりうえ", "↖ ⇖")
        add("ひだりした", "↙ ⇙")
        add("さゆう", "↔ ⇔ ⇄")
        add("じょうげ", "↕ ⇕ ⇅")
        add("ならば", "⇒ →")
        add("どうち", "⇔ ≡")
        // 数学
        add("にあり にありーいこーる ほぼ ほぼひとしい", "≒ ≈ ≃ ≅")
        add("いこーる ひとしい", "＝ = ≡ ≒")
        add("のっといこーる ひとしくない", "≠")
        add("ごうどう", "≡ ≅")
        add("だいなり", "＞ > ≧ ≫")
        add("しょうなり", "＜ < ≦ ≪")
        add("いじょう", "≧ ≥")
        add("いか", "≦ ≤")
        add("ぷらす たす", "＋ + ±")
        add("まいなす ひく", "－ − ∓")
        add("ぷらすまいなす", "± ∓")
        add("かける", "× ・ ⋅")
        add("わる", "÷ ／")
        add("むげん むげんだい", "∞")
        add("るーと", "√ ∛")
        add("しぐま", "Σ σ ∑")
        add("ぱい", "π Π ∏")
        add("でるた", "Δ δ")
        add("あるふぁ", "α Α")
        add("べーた", "β Β")
        add("がんま", "γ Γ")
        add("しーた", "θ Θ")
        add("らむだ", "λ Λ")
        add("みゅー", "μ")
        add("ふぁい", "φ Φ")
        add("おめが", "ω Ω")
        add("せきぶん", "∫ ∬ ∮")
        add("びぶん", "∂ ∇")
        add("ゆえに", "∴")
        add("なぜなら", "∵")
        add("すべての", "∀")
        add("そんざい", "∃ ∄")
        add("ぶぶんしゅうごう", "⊂ ⊃ ⊆ ⊇")
        add("ぞくする", "∈ ∋ ∉")
        add("かつ", "∧ ∩")
        add("または", "∨ ∪")
        add("ひてい", "¬")
        add("くうしゅうごう", "∅")
        add("すいちょく", "⊥")
        add("へいこう", "∥")
        add("かく かくど", "∠ °")
        add("ど", "°")
        add("せっし", "℃")
        add("かし", "℉")
        add("ぱーせんと", "％ % ‰")
        add("ぱーみる", "‰")
        add("にじょう", "²")
        add("さんじょう", "³")
        add("ぶんすう", "½ ⅓ ¼ ¾")
        add("はんぶん", "½")
        // 図形・しるし
        add("ほし", "★ ☆ ＊ ✩ ✪")
        add("まる", "○ ● ◎ ◯ ⚪ ⚫")
        add("しかく", "□ ■ ◇ ◆ ▢")
        add("さんかく", "△ ▲ ▽ ▼")
        add("ばつ", "× ✕ ✖ ☓")
        add("ちぇっく", "✓ ✔ ☑")
        add("こめ", "※")
        add("はーと", "♡ ♥ ❤")
        add("おんぷ", "♪ ♫ ♬ ♩")
        add("ゆうびん", "〒")
        add("でんわ", "☎ ℡")
        add("から", "〜 ～")
        add("てん", "・ … ‥")
        add("さんてん てんてん", "… ‥")
        add("かっこ", "「」 『』 （） 【】 ［］ 〈〉 《》 〔〕 ｛｝")
        add("えん", "¥ ￥")
        add("どる", "$ ＄ ¢")
        add("ゆーろ", "€")
        add("ぽんど", "£")
        add("だんらく", "§ ¶")
        add("だがー", "† ‡")
        add("ちょさくけん", "©")
        add("とうろくしょうひょう", "®")
        add("しょうひょう", "™")
        add("おす", "♂")
        add("めす", "♀")
        add("はれ たいよう", "☀ ☼")
        add("くもり", "☁")
        add("あめ", "☂ ☔")
        add("ゆき", "☃ ❄")
        add("かみなり", "⚡")
        add("しょうぎ", "☖ ☗")
        add("とらんぷ", "♠ ♥ ♦ ♣ ♤ ♡ ♢ ♧")
        add("ゆび", "☞ ☜ ☝ ☟")
        add("けいさん", "＋ － × ÷ ＝")
        add("たんい", "㎜ ㎝ ㎞ ㎎ ㎏ ㏄ ㎡ ℓ")
        // 丸数字
        val digits = listOf("いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう", "じゅう")
        val circled = "①②③④⑤⑥⑦⑧⑨⑩"
        val roman = "ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ"
        digits.forEachIndexed { i, d ->
            add("まる$d", circled[i].toString())
            add("ろーま$d", roman[i].toString())
        }
        add("まるすうじ", circled.map { it.toString() }.joinToString(" "))
        add("ろーますうじ", roman.map { it.toString() }.joinToString(" "))
    }

    /** reading（ひらがな）で出す記号。なければ空 */
    fun lookup(reading: String): List<String> = TABLE[reading].orEmpty()

    /** 変換候補に、reading で出す記号を混ぜる。上位の変換候補はそのまま、その後ろに入れる */
    fun mixIn(candidates: List<String>, reading: String): List<String> {
        val symbols = lookup(reading).filter { it !in candidates }
        if (symbols.isEmpty()) return candidates
        val at = INSERT_AT.coerceAtMost(candidates.size)
        return candidates.take(at) + symbols + candidates.drop(at)
    }
}
