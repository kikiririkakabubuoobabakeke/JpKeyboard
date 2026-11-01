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
    private val keys: String,          // 小文字にした語をつなげたもの（並びの順）
    private val keyStarts: IntArray,   // keys の中の各語の始まり。最後に全体の長さ
    private val words: String,         // 辞書の表記（iPhone、Tokyo など）をつなげたもの
    private val wordStarts: IntArray,  // words の中の各語の始まり。最後に全体の長さ
    private val freqs: ByteArray,      // 頻度 0〜255
) {
    val size: Int get() = freqs.size

    /**
     * prefix で始まる語を、頻度の高い順に最大 max 個。打った語そのもの（大文字・小文字も同じ）は含めない。
     * 打った語と大文字・小文字だけが違う語（iphone → iPhone）は含める
     */
    fun complete(prefix: String, max: Int): List<String> {
        if (prefix.isEmpty() || max <= 0) return emptyList()
        val key = prefix.lowercase()
        // 1文字目だけだと範囲が1万語ほどになるので、全部は並べ替えずに上位だけを選ぶ（キーを押すたびに画面のスレッドで呼ぶ）。
        // 打った語そのものや重複を除いたあとで max 個残るよう、少し多めに取る
        val room = max + 4
        val top = IntArray(room)
        var count = 0
        var i = lowerBound(key)
        while (i < size && keyStartsWith(i, key)) {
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

    private fun word(i: Int): String = words.substring(wordStarts[i], wordStarts[i + 1])

    /** i 番目の語（小文字）が key で始まるか */
    private fun keyStartsWith(i: Int, key: String): Boolean =
        keyStarts[i + 1] - keyStarts[i] >= key.length && keys.regionMatches(keyStarts[i], key, 0, key.length)

    /** i 番目の語（小文字）と key を辞書順で比べる（String.compareTo と同じ順） */
    private fun compareKey(i: Int, key: String): Int {
        val start = keyStarts[i]
        val length = keyStarts[i + 1] - start
        for (k in 0 until minOf(length, key.length)) {
            val diff = keys[start + k] - key[k]
            if (diff != 0) return diff
        }
        return length - key.length
    }

    private fun lowerBound(key: String): Int {
        var lo = 0
        var hi = size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (compareKey(mid, key) < 0) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        fun load(input: InputStream): EnglishWords {
            val keys = StringBuilder(1 shl 21)
            val words = StringBuilder(1 shl 21)
            var keyStarts = IntArray(1 shl 18)
            var wordStarts = IntArray(1 shl 18)
            var freqs = ByteArray(1 shl 18)
            var n = 0
            input.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val tab = line.indexOf('\t')
                    if (tab <= 0) continue
                    if (n + 1 >= keyStarts.size) {
                        keyStarts = keyStarts.copyOf(keyStarts.size * 2)
                        wordStarts = wordStarts.copyOf(wordStarts.size * 2)
                        freqs = freqs.copyOf(freqs.size * 2)
                    }
                    val word = line.substring(0, tab)
                    keyStarts[n] = keys.length
                    wordStarts[n] = words.length
                    keys.append(word.lowercase())
                    words.append(word)
                    freqs[n] = (line.substring(tab + 1).toIntOrNull() ?: 0).coerceIn(0, 255).toByte()
                    n++
                }
            }
            keyStarts[n] = keys.length
            wordStarts[n] = words.length
            return EnglishWords(
                keys.toString(), keyStarts.copyOf(n + 1), words.toString(), wordStarts.copyOf(n + 1), freqs.copyOf(n),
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
