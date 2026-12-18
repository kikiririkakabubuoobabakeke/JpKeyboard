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

        /** 2文字同時修正のペア生成に使う単一候補の上限（組み合わせ爆発を防ぐ） */
        private const val MAX_PAIR_SINGLES = 20
        /** wholeFixes で Composer を再評価する候補の上限 */
        private const val MAX_EVALUATIONS = 64

        private class Edit(
            val pos1: Int,
            val ch1: Char,
            val pos2: Int,
            val ch2: Char,
            val cost: Float,
        )

        /**
         * 位置ごとの候補を作る。
         * romaji/alts は1単位ぶん（「ko」と、k・o それぞれの隣のキー）。1文字だけ置き換えてローマ字表で引き、
         * かなの文字数が同じで1文字だけ変わるなら、その文字を候補にする
         */
        fun unitOptions(kana: String, romaji: String, alts: List<List<KeyAlt>>): List<Triple<Int, Char, Float>> {
            val len = romaji.length
            if (alts.size != len) return emptyList()
            var hasAlt = false
            for (j in 0 until len) {
                val c = romaji[j]
                if (c !in 'a'..'z') return emptyList()
                if (alts[j].isNotEmpty()) hasAlt = true
            }
            if (!hasAlt) return emptyList()
            val chars = romaji.toCharArray()
            val kanaLen = kana.length
            var out: ArrayList<Triple<Int, Char, Float>>? = null
            for (j in 0 until len) {
                val list = alts[j]
                if (list.isEmpty()) continue
                val orig = chars[j]
                for (a in list.indices) {
                    val alt = list[a]
                    if (alt.c == orig) continue
                    chars[j] = alt.c
                    val kana2 = RomajiTable.map[String(chars)]
                    if (kana2 != null && kana2.length == kanaLen && kana2 != kana) {
                        var diffPos = -1
                        var diffCount = 0
                        for (k in 0 until kanaLen) {
                            if (kana[k] != kana2[k]) {
                                diffPos = k
                                if (++diffCount > 1) break
                            }
                        }
                        if (diffCount == 1) {
                            val ch = kana2[diffPos]
                            val results = out ?: ArrayList<Triple<Int, Char, Float>>(4).also { out = it }
                            var merged = false
                            for (r in results.indices) {
                                val cur = results[r]
                                if (cur.first == diffPos && cur.second == ch) {
                                    if (alt.cost < cur.third) results[r] = Triple(diffPos, ch, alt.cost)
                                    merged = true
                                    break
                                }
                            }
                            if (!merged) results += Triple(diffPos, ch, alt.cost)
                        }
                    }
                }
                chars[j] = orig
            }
            return out ?: emptyList()
        }

        /**
         * 読み全体の直し方。letters は打った英字と、その隣のキー（隣のキーが分からない文字は空）。
         * editable の位置の文字だけを [MAX_EDITS] 文字まで置き換えて打ち直し、英字が残らないものを、起きやすい順に返す
         */
        fun wholeFixes(letters: List<Pair<Char, List<KeyAlt>>>, editable: Set<Int>): List<Pair<String, Float>> {
            if (editable.isEmpty()) return emptyList()
            val sortedEditable = if (editable.size <= 1) editable.toList() else editable.sorted()
            val singles = ArrayList<Pair<Int, KeyAlt>>()
            for (i in sortedEditable) {
                val entry = letters.getOrNull(i) ?: continue
                val orig = entry.first
                val alts = entry.second
                for (k in alts.indices) {
                    val alt = alts[k]
                    // 指がキーの境目寄りに落ちた打鍵だけを、隣のキーの押し間違いとして扱う
                    if (alt.c != orig && alt.cost <= MAX_KEY_COST) singles += i to alt
                }
            }
            if (singles.isEmpty()) return emptyList()
            val edits = ArrayList<Edit>(singles.size)
            for (k in singles.indices) {
                val s = singles[k]
                edits += Edit(s.first, s.second.c, -1, '\u0000', s.second.cost)
            }
            if (MAX_EDITS >= 2 && singles.size >= 2) {
                val pool = if (singles.size > MAX_PAIR_SINGLES) {
                    singles.sortedBy { it.second.cost }.take(MAX_PAIR_SINGLES)
                } else {
                    singles
                }
                for (a in pool.indices) {
                    val x = pool[a]
                    for (b in a + 1 until pool.size) {
                        val y = pool[b]
                        if (x.first == y.first) continue
                        edits += Edit(x.first, x.second.c, y.first, y.second.c, x.second.cost + y.second.cost)
                    }
                }
            }
            edits.sortBy { it.cost }
            val out = LinkedHashMap<String, Float>(MAX_FIXES * 2)
            val composer = Composer()
            val limit = minOf(edits.size, MAX_EVALUATIONS)
            for (eIdx in 0 until limit) {
                val edit = edits[eIdx]
                composer.clear()
                for (i in letters.indices) {
                    val ch = when (i) {
                        edit.pos1 -> edit.ch1
                        edit.pos2 -> edit.ch2
                        else -> letters[i].first
                    }
                    composer.type(ch)
                }
                val reading = composer.reading
                var hasAsciiLower = false
                for (k in 0 until reading.length) {
                    if (reading[k] in 'a'..'z') {
                        hasAsciiLower = true
                        break
                    }
                }
                if (hasAsciiLower) continue
                if (reading !in out) out[reading] = edit.cost
                if (out.size >= MAX_FIXES) break
            }
            return out.toList()
        }
    }
}
