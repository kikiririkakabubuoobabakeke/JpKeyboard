package dev.jpkeyboard.input

/**
 * 隣のキーを押したかもしれない、という打ち間違いの候補。
 * [cost] は起きにくさ（大きいほど起きにくい）。押した位置がキーの真ん中なら大きく、境目なら小さい。
 * 辞書の打ち間違い補正の重み（濁点の付け忘れで 3.5〜7）と同じ尺度。
 */
data class KeyAlt(val c: Char, val cost: Float)

/**
 * 変換に渡す読みについての、隣のキーの打ち間違いの候補。
 * - 位置ごとの候補（positions[k] 文字目は、本当は chars[k] だったかもしれない。重みは costs[k]）。
 *   かなの文字数が変わらない間違い（「ko」を「mo」、「ki」を「ko」）はこちらで、辞書の中で直す
 * - 読み全体の直し方（[fixes]）。ローマ字にならない英字が残ったとき（「kpんにちは」）は、
 *   ローマ字から打ち直さないと直せないので、直した読みそのものを渡す
 */
data class KeyTypos(
    val positions: List<Int>,
    val chars: List<Int>,
    val costs: List<Float>,
    val fixes: List<Pair<String, Float>>,
) {
    val isEmpty: Boolean get() = positions.isEmpty() && fixes.isEmpty()

    companion object {
        /** 読み全体の直し方を、いくつまで辞書で比べるか */
        const val MAX_FIXES = 6
        /** 読み全体の直し方を探すときに、まとめて直してよい文字数 */
        const val MAX_EDITS = 2

        /**
         * 打ち間違いの訂正に使う、隣のキーの候補の重みの上限。重みは指が落ちた位置から決まり、キーの真ん中なら 7 前後、
         * 境目なら 3 前後（KeyboardView.neighborAlternatives）。5 は、キーの中心から隣のキーのほうへ幅の4分の1以上
         * ずれていたとき。真ん中を押したキーまで「隣だったかもしれない」と見ると、正しく打った語が置き換わる。
         *
         * 上限なしだと、正しく打った文でも 4.4% で1位が別の読みの変換に置き換わっていた。キーの配置から打鍵を模擬して
         * 実モデルで測ると（Anthy と短文の約1400文。指の位置のばらつきは仮定）、1位の正解率は
         * 「訂正しない 74.3% → 上限なし 71.4% → 上限5 74.1%」。隣のキーを1つ押し間違えた文（622文）を直せる割合は
         * 「0.5% → 51.6% → 42.0%」。
         *
         * ローマ字にならない英字が残ったときの直し方（[wholeFixes]）にも同じ上限を使う。かな入力のまま英字の語を
         * 打ったとき（真ん中を押している）まで、隣のキーのかなに「直して」しまわないため。実機では、英字が残った入力に
         * 対して、直した読みの変換が続けて1位に出ていた（3分で26回）
         */
        const val MAX_KEY_COST = 5f

        /**
         * 位置ごとの候補を作る。
         * romaji/alts は1単位ぶん（「ko」と、k・o それぞれの隣のキー）。1文字だけ置き換えてローマ字表で引き、
         * かなの文字数が同じで1文字だけ変わるなら、その文字を候補にする
         */
        fun unitOptions(kana: String, romaji: String, alts: List<List<KeyAlt>>): List<Triple<Int, Char, Float>> {
            if (alts.size != romaji.length || romaji.any { it !in 'a'..'z' }) return emptyList()
            val out = ArrayList<Triple<Int, Char, Float>>()
            for (j in romaji.indices) {
                for (alt in alts[j]) {
                    if (alt.c == romaji[j]) continue
                    val replaced = romaji.substring(0, j) + alt.c + romaji.substring(j + 1)
                    val kana2 = RomajiTable.map[replaced] ?: continue
                    if (kana2.length != kana.length || kana2 == kana) continue
                    val diff = kana.indices.filter { kana[it] != kana2[it] }
                    if (diff.size != 1) continue
                    out += Triple(diff[0], kana2[diff[0]], alt.cost)
                }
            }
            // 同じ位置・同じ文字は、起きやすいほうだけ
            return out.groupBy { it.first to it.second }.map { (_, v) -> v.minBy { it.third } }
        }

        /**
         * 読み全体の直し方。letters は打った英字と、その隣のキー（隣のキーが分からない文字は空）。
         * editable の位置の文字だけを [MAX_EDITS] 文字まで置き換えて打ち直し、英字が残らないものを、起きやすい順に返す
         */
        fun wholeFixes(letters: List<Pair<Char, List<KeyAlt>>>, editable: Set<Int>): List<Pair<String, Float>> {
            if (editable.isEmpty()) return emptyList()
            val singles = ArrayList<Pair<Int, KeyAlt>>()
            for (i in editable.sorted()) {
                for (alt in letters.getOrNull(i)?.second.orEmpty()) {
                    // 指がキーの境目寄りに落ちた打鍵だけを、隣のキーの押し間違いとして扱う
                    if (alt.c != letters[i].first && alt.cost <= MAX_KEY_COST) singles += i to alt
                }
            }
            val edits = ArrayList<Pair<Map<Int, Char>, Float>>()
            for (s in singles) edits += mapOf(s.first to s.second.c) to s.second.cost
            if (MAX_EDITS >= 2 && singles.size <= 48) {
                for (a in singles.indices) for (b in a + 1 until singles.size) {
                    val x = singles[a]
                    val y = singles[b]
                    if (x.first == y.first) continue
                    edits += mapOf(x.first to x.second.c, y.first to y.second.c) to (x.second.cost + y.second.cost)
                }
            }
            val out = LinkedHashMap<String, Float>()
            for ((edit, cost) in edits.sortedBy { it.second }) {
                val c = Composer()
                letters.forEachIndexed { i, (ch, _) -> c.type(edit[i] ?: ch) }
                val reading = c.reading
                if (reading.any { it in 'a'..'z' }) continue
                if (reading !in out) out[reading] = cost
                if (out.size >= MAX_FIXES) break
            }
            return out.toList()
        }
    }
}
