package dev.jpkeyboard.input

import java.io.InputStream

/**
 * 英単語の予測（打ちかけの語の続き）。辞書は tools/pack_english_words.py で作る（AOSP LatinIME の英語の単語一覧）。
 *
 * 1行に「語<TAB>頻度」で、小文字にした語の順に並んでいる。打ちかけの語で前方一致する範囲を二分探索で求め、
 * その中から頻度の高い順に出す。大文字・小文字は区別せずに引き、表記は打ち方に合わせる（[fitCase]）。
 *
 * 16万語を1語ずつ文字列にするとメモリを多く使う（文字列1つごとに管理用の領域が要る）ので、
 * 語はつなげて1つの文字列にし、各語の始まりの位置だけを持つ
 */
class EnglishWords private constructor(
    private val wordsBytes: ByteArray, // 辞書の表記（UTF-8）をつなげたもの（小文字の辞書順）
    private val starts: IntArray,      // wordsBytes の中の各語の始まり。最後に全体のバイト長
    private val freqs: ByteArray,      // 頻度 0〜255
) {
    val size: Int get() = freqs.size

    /**
     * prefix で始まる語を、頻度の高い順に最大 max 個。打った語そのもの（大文字・小文字も同じ）は含めない。
     * 打った語と大文字・小文字だけが違う語（iphone → iPhone）は含める
     */
    fun complete(prefix: String, max: Int): List<String> {
        if (prefix.isEmpty() || max <= 0 || size == 0) return emptyList()
        val key = prefix.lowercase()
        var keyAscii = true
        for (idx in 0 until key.length) {
            if (key[idx].code >= 0x80) {
                keyAscii = false
                break
            }
        }
        val keyBytes = if (keyAscii) ByteArray(key.length) { key[it].code.toByte() } else EMPTY_BYTES
        // 1文字目だけだと範囲が1万語ほどになるので、全部は並べ替えずに上位だけを選ぶ（キーを押すたびに画面のスレッドで呼ぶ）。
        // 打った語そのものや重複を除いたあとで max 個残るよう、少し多めに取る
        val room = max + 4
        val top = IntArray(room)
        var count = 0
        var i = lowerBound(key, keyBytes, keyAscii)
        while (i < size && keyStartsWith(i, key, keyBytes, keyAscii)) {
            val f = freqs[i].toInt() and 0xFF
            if (count < room || f > (freqs[top[count - 1]].toInt() and 0xFF)) {
                var pos = if (count < room) count++ else room - 1
                while (pos > 0 && (freqs[top[pos - 1]].toInt() and 0xFF) < f) {
                    top[pos] = top[pos - 1]
                    pos--
                }
                top[pos] = i
            }
            i++
        }
        val out = ArrayList<String>(max)
        for (k in 0 until count) {
            val w = fitCase(word(top[k]), prefix)
            if (w != prefix && w !in out) out += w
            if (out.size == max) break
        }
        return out
    }

    private fun word(i: Int): String =
        String(wordsBytes, starts[i], starts[i + 1] - starts[i], Charsets.UTF_8)

    /** i 番目の語（小文字）が key で始まるか */
    private fun keyStartsWith(i: Int, key: String, keyBytes: ByteArray, keyAscii: Boolean): Boolean {
        if (!keyAscii) return word(i).lowercase().startsWith(key)
        val start = starts[i]
        val byteLen = starts[i + 1] - start
        val keyLen = keyBytes.size
        if (byteLen < keyLen) return false
        for (k in 0 until keyLen) {
            val raw = wordsBytes[start + k].toInt()
            if (raw < 0) return word(i).lowercase().startsWith(key)
            val lc = if (raw in ASCII_UPPER_A..ASCII_UPPER_Z) raw + ASCII_CASE_DELTA else raw
            if (lc != keyBytes[k].toInt()) return false
        }
        return true
    }

    /** i 番目の語（小文字）と key を辞書順で比べる（String.compareTo と同じ順） */
    private fun compareKey(i: Int, key: String, keyBytes: ByteArray, keyAscii: Boolean): Int {
        if (!keyAscii) return word(i).lowercase().compareTo(key)
        val start = starts[i]
        val byteLen = starts[i + 1] - start
        val keyLen = keyBytes.size
        val limit = if (byteLen < keyLen) byteLen else keyLen
        for (k in 0 until limit) {
            val raw = wordsBytes[start + k].toInt()
            if (raw < 0) return word(i).lowercase().compareTo(key)
            val lc = if (raw in ASCII_UPPER_A..ASCII_UPPER_Z) raw + ASCII_CASE_DELTA else raw
            val diff = lc - keyBytes[k].toInt()
            if (diff != 0) return diff
        }
        return byteLen - keyLen
    }

    private fun lowerBound(key: String, keyBytes: ByteArray, keyAscii: Boolean): Int {
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (compareKey(mid, key, keyBytes, keyAscii) < 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        private const val ASCII_UPPER_A = 'A'.code
        private const val ASCII_UPPER_Z = 'Z'.code
        private const val ASCII_CASE_DELTA = 'a'.code - 'A'.code
        private const val READ_BUF_SIZE = 8192
        private val EMPTY_BYTES = ByteArray(0)

        fun load(input: InputStream): EnglishWords {
            val avail = runCatching { input.available() }.getOrDefault(0).coerceAtLeast(0)
            var wordsBuf = ByteArray(maxOf(256, avail.coerceAtMost(1 shl 22)))
            var starts = IntArray(maxOf(64, (avail / 9).coerceAtMost(1 shl 18)))
            var freqs = ByteArray(starts.size)
            var bytePos = 0
            var n = 0

            val readBuf = ByteArray(READ_BUF_SIZE)
            var lineWordStart = 0
            var wordLen = 0
            var inWord = true
            var freq = 0
            var hasFreqDigit = false
            var validFreq = true

            fun finishLine() {
                if (!inWord && wordLen > 0) {
                    if (n + 1 >= starts.size) {
                        starts = starts.copyOf(starts.size * 2)
                        freqs = freqs.copyOf(freqs.size * 2)
                    }
                    starts[n] = lineWordStart
                    freqs[n] = (if (validFreq && hasFreqDigit) freq.coerceIn(0, 255) else 0).toByte()
                    n++
                } else {
                    bytePos = lineWordStart
                }
                lineWordStart = bytePos
                wordLen = 0
                inWord = true
                freq = 0
                hasFreqDigit = false
                validFreq = true
            }

            input.use { stream ->
                while (true) {
                    val read = stream.read(readBuf)
                    if (read <= 0) break
                    for (idx in 0 until read) {
                        val b = readBuf[idx]
                        when (b.toInt()) {
                            '\n'.code -> finishLine()
                            '\r'.code -> {}
                            '\t'.code -> {
                                if (inWord) {
                                    inWord = false
                                } else {
                                    validFreq = false
                                }
                            }
                            else -> {
                                if (inWord) {
                                    if (bytePos >= wordsBuf.size) {
                                        wordsBuf = wordsBuf.copyOf(wordsBuf.size * 2)
                                    }
                                    wordsBuf[bytePos++] = b
                                    wordLen++
                                } else if (validFreq) {
                                    val c = b.toInt()
                                    if (c in '0'.code..'9'.code) {
                                        if (freq < 256) freq = freq * 10 + (c - '0'.code)
                                        hasFreqDigit = true
                                    } else {
                                        validFreq = false
                                    }
                                }
                            }
                        }
                    }
                }
            }
            finishLine()
            starts[n] = bytePos
            return EnglishWords(
                wordsBytes = if (wordsBuf.size == bytePos) wordsBuf else wordsBuf.copyOf(bytePos),
                starts = starts.copyOf(n + 1),
                freqs = freqs.copyOf(n),
            )
        }

        /**
         * 表記を打ち方に合わせる。全部大文字で2文字以上打っていれば全部大文字、先頭だけ大文字なら先頭を大文字、
         * 小文字なら辞書の表記のまま（固有名詞の大文字は残す）
         */
        fun fitCase(word: String, typed: String): String = when {
            typed.length >= 2 && typed.all { !it.isLetter() || it.isUpperCase() } -> word.uppercase()
            typed.first().isUpperCase() -> word.replaceFirstChar { it.uppercaseChar() }
            else -> word
        }

        /** カーソルの前の文字から、打ちかけの英単語（英字とアポストロフィ）を取り出す。なければ空 */
        fun currentWord(before: CharSequence): String {
            var i = before.length
            while (i > 0 && (before[i - 1].isAsciiLetter() || before[i - 1] == '\'')) i--
            // 先頭のアポストロフィ（引用符として打ったもの）は語に含めない
            while (i < before.length && before[i] == '\'') i++
            return before.substring(i)
        }

        /**
         * カーソルの後ろが英単語の続き（英字・アポストロフィ）なら true（語の途中なので予測を出さない）。
         * 日本語の文字は語の続きとみなさない（日本語の文の途中で英単語を打つときにも予測を出す）
         */
        fun continuesWord(after: CharSequence): Boolean =
            after.isNotEmpty() && (after[0].isAsciiLetter() || after[0] == '\'')

        private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'
    }
}
