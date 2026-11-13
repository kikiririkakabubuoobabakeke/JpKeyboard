package dev.jpkeyboard.input

/**
 * 入力中（未確定）の文字列を持つ。
 *
 * ローマ字を1文字ずつ受け取り、確定したかなは [chunks] に、まだ決まらないローマ字は [pending] に置く。
 * 各チャンクは元のローマ字も覚えておき、文字種ボタンの「英数」で打ったとおりの文字に戻せるようにする。
 */
class Composer {

    /**
     * 変換済みの1単位。kana は「きゃ」のように複数文字のこともある。
     * tentative は、次に打った文字が合わなかったせいで決まった単位（「ml」の m、「nl」の ん、「tt」の っ）。
     * その次の文字を消したら、ローマ字の途中の状態に戻す。
     */
    data class Chunk(
        val kana: String,
        val romaji: String,
        val tentative: Boolean = false,
        /** romaji の各文字について、隣のキーを押したかもしれない候補。分からなければ空 */
        val alts: List<List<KeyAlt>> = emptyList(),
    )

    private val chunks = ArrayList<Chunk>()
    private var pending = StringBuilder()
    /** pending の各文字の、隣のキーの候補 */
    private val pendingAlts = ArrayList<List<KeyAlt>>()

    val isEmpty: Boolean get() = chunks.isEmpty() && pending.isEmpty()

    /** ローマ字の途中（「k」だけ打った状態など）なら true */
    val hasPending: Boolean get() = pending.isNotEmpty()

    /** 表示用：変換済みのかな＋未確定のローマ字。 */
    val display: String get() = chunks.joinToString("") { it.kana } + pending

    /** 確定したかなだけ（ローマ字の途中は含まない）。ライブ変換の読みに使う */
    val kana: String get() = chunks.joinToString("") { it.kana }

    /** 未確定のローマ字。ライブ変換の表示で末尾に足す */
    val pendingText: String get() = pending.toString()

    /**
     * 打ちかけが「n」1文字だけか。続けて母音などを打たなければ「ん」になる（「nihon」の最後の n）。
     * [reading] はこの n を「ん」として数える
     */
    val pendingIsFinalN: Boolean get() = pending.length == 1 && pending[0] == 'n'

    /**
     * 確定したかなに、打ちかけが「n」だけならその「ん」を足したもの。それ以外の打ちかけ（「k」など）は含めない。
     * ライブ変換は、これを変換の対象にする（「nihon」と打ったところで「にほん」を変換する）
     */
    val kanaWithFinalN: String get() = if (pendingIsFinalN) kana + "ん" else kana

    /** 先頭から kanaChars 文字ぶんのかなを除いた、残りのかな＋ローマ字 */
    fun displayAfterKana(kanaChars: Int): String {
        val kanaText = kana
        val tail = if (kanaChars in 0..kanaText.length) kanaText.substring(kanaChars) else kanaText
        return tail + pending
    }

    /** 確定時の読み：末尾の「n」は「ん」として扱う。 */
    val reading: String
        get() = chunks.joinToString("") { it.kana } + finalizePending(pending.toString())

    /** 打ったとおりのローマ字。 */
    val romaji: String get() = chunks.joinToString("") { it.romaji } + pending

    /** 変換済みのかなの文字数（未確定のローマ字は含まない）。範囲を決めて変換するときの上限 */
    val kanaLength: Int get() = chunks.sumOf { it.kana.length }

    /**
     * 打ちかけのローマ字（「k」「ky」など）から入りうるかな（ひらがな）。打ちかけがなければ空。
     * 予測変換で、続きの書き出しをこのどれかに限るのに使う
     */
    fun pendingOptions(): List<String> {
        val p = pending.toString()
        if (p.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        for ((key, kana) in RomajiTable.map) {
            if (key.startsWith(p) && kana.all { it in 'ぁ'..'ゖ' || it == 'ー' }) out += kana
        }
        // 「n」だけなら「ん」、子音の重ね打ちなら「っ」にもなる
        if (p == "n") out += "ん"
        if (p.length == 1 && p[0] in 'a'..'z' && p[0] !in "aiueon") out += "っ"
        return out.toList()
    }

    /** 先頭から n 文字ぶんの読み */
    fun readingPrefix(n: Int): String = chunks.subList(0, splitAt(n)).joinToString("") { it.kana }

    /** 先頭から n 文字ぶんの、打ったとおりのローマ字 */
    fun romajiPrefix(n: Int): String = chunks.subList(0, splitAt(n)).joinToString("") { it.romaji }

    /** 先頭から n 文字を取り除く（その部分だけ確定したとき） */
    fun dropPrefix(n: Int) {
        chunks.subList(0, splitAt(n)).clear()
    }

    /** 先頭から数えて index 番目（0始まり）のかなを1文字消す */
    fun deleteCharAt(index: Int) {
        if (index < 0 || index >= kanaLength) return
        splitAt(index + 1)
        chunks.removeAt(splitAt(index))
    }

    /**
     * 先頭から n 文字のところが単位の境目になるようにして、その境目の位置（単位の数）を返す。
     * 「きゃ」のような複数文字の単位の途中なら、単位を分ける。分けた単位の元のローマ字はわからないので、かなを入れておく
     */
    private fun splitAt(n: Int): Int {
        var seen = 0
        for (i in chunks.indices) {
            if (seen >= n) return i
            val kana = chunks[i].kana
            if (seen + kana.length > n) {
                val head = kana.substring(0, n - seen)
                val tail = kana.substring(n - seen)
                chunks[i] = Chunk(head, head)
                chunks.add(i + 1, Chunk(tail, tail))
                return i + 1
            }
            seen += kana.length
        }
        return chunks.size
    }

    fun clear() {
        chunks.clear()
        pending.clear()
        pendingAlts.clear()
    }

    /**
     * ローマ字や記号を1文字入れる。大文字はかなにせず英字のまま入れる。
     * alts は、隣のキーを押したかもしれない候補（打ち間違いの補正に使う）
     */
    fun type(c: Char, alts: List<KeyAlt> = emptyList()) {
        if (c in 'A'..'Z') {
            typeLiteral(c.toString())
            return
        }
        pending.append(c)
        pendingAlts.add(alts)
        drain()
    }

    /**
     * 先頭から読み length 文字ぶんについての、隣のキーの打ち間違いの候補。なければ null。
     * 単位の途中で切れるときは、その単位は使わない
     */
    fun keyTypos(length: Int): KeyTypos? {
        val positions = ArrayList<Int>()
        val chars = ArrayList<Int>()
        val costs = ArrayList<Float>()
        val letters = ArrayList<Pair<Char, List<KeyAlt>>>()
        val editable = HashSet<Int>()
        var hasAlts = false
        var pos = 0
        for (chunk in chunks) {
            if (pos + chunk.kana.length > length) break
            val known = chunk.alts.size == chunk.romaji.length
            if (known && chunk.alts.any { it.isNotEmpty() }) hasAlts = true
            for ((q, ch, cost) in KeyTypos.unitOptions(chunk.kana, chunk.romaji, chunk.alts)) {
                positions += pos + q
                chars += ch.code
                costs += cost
            }
            // ローマ字にならずに残った英字（「kp」の k・p）は、読み全体を打ち直して直す
            val leftover = chunk.tentative && chunk.kana == chunk.romaji && chunk.romaji.all { it in 'a'..'z' }
            chunk.romaji.forEachIndexed { j, ch ->
                if (leftover) editable += letters.size
                letters += ch to (if (known) chunk.alts[j] else emptyList())
            }
            pos += chunk.kana.length
        }
        if (!hasAlts) return null
        val fixes = if (editable.isEmpty()) emptyList() else KeyTypos.wholeFixes(letters, editable)
        return KeyTypos(positions, chars, costs, fixes).takeIf { !it.isEmpty }
    }

    /** かな変換を通さずにそのまま入れる（数字など）。 */
    fun typeLiteral(text: String) {
        flushPending()
        chunks.add(Chunk(text, text))
    }

    /** 1文字消す。未確定のローマ字があればそれを、なければ最後のかなを1文字。 */
    fun backspace() {
        if (pending.isNotEmpty()) {
            pending.setLength(pending.length - 1)
            if (pendingAlts.isNotEmpty()) pendingAlts.removeAt(pendingAlts.lastIndex)
            // 打ち間違いを消したときは、その文字のせいで決まった単位をローマ字の途中に戻す
            // （「doum」→「doum」+「l」→ l を消す →「m」が途中のまま残り、o で「も」になる）
            if (pending.isEmpty()) restoreTentative()
            return
        }
        val last = if (chunks.isEmpty()) return else chunks.removeAt(chunks.lastIndex)
        if (last.kana.length > 1) {
            val rest = last.kana.dropLast(1)
            // 「きゃ」→「き」のように一部だけ残る場合、元のローマ字はわからないのでかなを入れておく
            chunks.add(Chunk(rest, rest))
            return
        }
        // かなを消したあとに、打ち間違いで残った英字が出てきたら、それもローマ字の途中に戻す
        // （「なんでだrpね」で ね と p を消す → r が途中に戻り、o で「ろ」になる）。
        // 「ん」「っ」は戻さない（「かんぼ」の ぼ を消したら「かん」のまま）
        restoreTentative(lettersOnly = true)
    }

    private fun restoreTentative(lettersOnly: Boolean = false) {
        val back = StringBuilder()
        val backAlts = ArrayList<List<KeyAlt>>()
        while (true) {
            val last = chunks.lastOrNull() ?: break
            if (!last.tentative || (lettersOnly && last.kana != last.romaji)) break
            val removed = chunks.removeAt(chunks.lastIndex)
            back.insert(0, removed.romaji)
            backAlts.addAll(0, removed.alts.takeIf { it.size == removed.romaji.length } ?: List(removed.romaji.length) { emptyList() })
        }
        if (back.isEmpty()) return
        // pending は空のはずだが、念のため長さをそろえる
        while (pendingAlts.size < pending.length) pendingAlts.add(emptyList())
        pending.append(back)
        pendingAlts.addAll(backAlts)
        drain()
    }

    private fun drain() {
        while (pending.isNotEmpty()) {
            val p = pending.toString()
            val exact = RomajiTable.map[p]
            if (exact != null && !RomajiTable.hasLonger(p)) {
                emit(exact, p)
                continue
            }
            if (exact != null || RomajiTable.hasLonger(p) || p == "n") return // 続きを待つ

            // ここに来たら p は表のどのキーの頭にもならない
            val c0 = p[0]
            when {
                p.length >= 2 && c0 == p[1] && c0.isAsciiConsonant() && c0 != 'n' -> emit("っ", c0.toString(), tentative = true)
                c0 == 'n' -> emit("ん", "n", tentative = true)
                else -> emit(c0.toString(), c0.toString(), tentative = c0 in 'a'..'z')
            }
        }
    }

    /** pending の先頭から romajiUsed の長さ分を消費して chunk を足す。 */
    private fun emit(kana: String, romajiUsed: String, tentative: Boolean = false) {
        chunks.add(Chunk(kana, romajiUsed, tentative, takeAlts(romajiUsed.length)))
        pending.delete(0, romajiUsed.length)
    }

    /** pending の先頭 n 文字ぶんの隣のキーの候補を取り出す。長さが合わなければ空 */
    private fun takeAlts(n: Int): List<List<KeyAlt>> {
        if (pendingAlts.size != pending.length) {
            pendingAlts.clear()
            return emptyList()
        }
        val out = pendingAlts.subList(0, n).toList()
        pendingAlts.subList(0, n).clear()
        return out
    }

    private fun flushPending() {
        val p = pending.toString()
        if (p.isNotEmpty()) {
            // 打ちかけの英字は、あとに入れた文字を消したらローマ字の途中に戻せるようにしておく
            // （「k」のあとに間違えて Shift で「A」→ A を消す → k が途中に戻り、a で「か」になる）
            val letters = p != "n" && p.all { it in 'a'..'z' }
            chunks.add(Chunk(finalizePending(p), p, tentative = letters, alts = takeAlts(p.length)))
            pending.clear()
        }
    }

    private fun finalizePending(p: String): String = if (p == "n") "ん" else p

    private fun Char.isAsciiConsonant() = this in 'a'..'z' && this !in "aiueo"
}
