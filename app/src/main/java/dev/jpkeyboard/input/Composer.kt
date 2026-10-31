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
    data class Chunk(val kana: String, val romaji: String, val tentative: Boolean = false)

    private val chunks = ArrayList<Chunk>()
    private var pending = StringBuilder()

    val isEmpty: Boolean get() = chunks.isEmpty() && pending.isEmpty()

    /** ローマ字の途中（「k」だけ打った状態など）なら true */
    val hasPending: Boolean get() = pending.isNotEmpty()

    /** 表示用：変換済みのかな＋未確定のローマ字。 */
    val display: String get() = chunks.joinToString("") { it.kana } + pending

    /** 確定したかなだけ（ローマ字の途中は含まない）。ライブ変換の読みに使う */
    val kana: String get() = chunks.joinToString("") { it.kana }

    /** 未確定のローマ字。ライブ変換の表示で末尾に足す */
    val pendingText: String get() = pending.toString()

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
    }

    /** ローマ字や記号を1文字入れる。大文字はかなにせず英字のまま入れる。 */
    fun type(c: Char) {
        if (c in 'A'..'Z') {
            typeLiteral(c.toString())
            return
        }
        pending.append(c)
        drain()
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
        while (true) {
            val last = chunks.lastOrNull() ?: break
            if (!last.tentative || (lettersOnly && last.kana != last.romaji)) break
            back.insert(0, chunks.removeAt(chunks.lastIndex).romaji)
        }
        if (back.isEmpty()) return
        pending.append(back)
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
        chunks.add(Chunk(kana, romajiUsed, tentative))
        pending.delete(0, romajiUsed.length)
    }

    private fun flushPending() {
        val p = pending.toString()
        if (p.isNotEmpty()) {
            chunks.add(Chunk(finalizePending(p), p))
            pending.clear()
        }
    }

    private fun finalizePending(p: String): String = if (p == "n") "ん" else p

    private fun Char.isAsciiConsonant() = this in 'a'..'z' && this !in "aiueo"
}
