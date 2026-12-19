package dev.jpkeyboard.input

/**
 * 登録した語を、読みの前方一致で候補の先頭に出す。
 * 「ななしたろう 名無し太郎」なら「な」と打った時点で出し、「0901111111 0901111111」なら「0」でも「０」でも出す。
 * 比べるときは、全角英数字を半角に、カタカナをひらがなに、英字を小文字にそろえる。
 */
object PinnedWords {
    /** 一度に出す数の上限 */
    const val MAX = 5

    /** 事前に読みを正規化しておき、打鍵ごとの正規化アロケーションを省く索引 */
    class Index(words: List<Pair<String, String>>) {
        private val normalizedReadings: Array<String> = Array(words.size) { normalize(words[it].first) }
        private val words: Array<String> = Array(words.size) { words[it].second }

        val size: Int get() = words.size
        val isEmpty: Boolean get() = words.isEmpty()

        /**
         * [input] で始まる読みの語。読みがちょうど同じものを先に、あとは登録順。
         * 同じ語は1回だけ出す。
         */
        fun match(input: String, max: Int = MAX): List<String> {
            if (max <= 0 || words.isEmpty() || input.isEmpty()) return emptyList()
            val key = normalize(input)
            if (key.isEmpty()) return emptyList()
            var exact: ArrayList<String>? = null
            var longer: ArrayList<String>? = null
            val keyLen = key.length
            for (i in normalizedReadings.indices) {
                val r = normalizedReadings[i]
                if (r.length < keyLen || !r.startsWith(key)) continue
                val w = words[i]
                if (r.length == keyLen) {
                    val list = exact ?: ArrayList<String>(minOf(max, 4)).also { exact = it }
                    if (w !in list) list += w
                } else {
                    val list = longer ?: ArrayList<String>(minOf(max, 4)).also { longer = it }
                    if (w !in list) list += w
                }
            }
            if (exact == null && longer == null) return emptyList()
            val out = ArrayList<String>(max)
            exact?.let { list ->
                for (w in list) {
                    out += w
                    if (out.size >= max) return out
                }
            }
            longer?.let { list ->
                for (w in list) {
                    if (w !in out) {
                        out += w
                        if (out.size >= max) return out
                    }
                }
            }
            return out
        }
    }

    /** 登録した語から事前正規化済みの [Index] を作る */
    fun compile(words: List<Pair<String, String>>): Index = Index(words)

    fun normalize(s: String): String {
        var needsChange = false
        for (i in 0 until s.length) {
            val c = s[i]
            if (c in '！'..'～' || c == '　' || c in 'ァ'..'ヶ' || c.isUpperCase()) {
                needsChange = true
                break
            }
        }
        if (!needsChange) return s
        val b = StringBuilder(s.length)
        for (i in 0 until s.length) {
            val c = s[i]
            val n = when (c) {
                in '！'..'～' -> c - 0xFEE0
                '　' -> ' '
                in 'ァ'..'ヶ' -> c - 0x60
                else -> c
            }
            b.append(n.lowercaseChar())
        }
        return b.toString()
    }

    /**
     * [input] で始まる読みの語。読みがちょうど同じものを先に、あとは登録順。
     * 同じ語は1回だけ出す。
     */
    fun match(words: List<Pair<String, String>>, input: String, max: Int = MAX): List<String> {
        if (max <= 0 || words.isEmpty() || input.isEmpty()) return emptyList()
        val key = normalize(input)
        if (key.isEmpty()) return emptyList()
        var exact: ArrayList<String>? = null
        var longer: ArrayList<String>? = null
        val keyLen = key.length
        for ((reading, word) in words) {
            val r = normalize(reading)
            if (r.length < keyLen || !r.startsWith(key)) continue
            if (r.length == keyLen) {
                val list = exact ?: ArrayList<String>(minOf(max, 4)).also { exact = it }
                if (word !in list) list += word
            } else {
                val list = longer ?: ArrayList<String>(minOf(max, 4)).also { longer = it }
                if (word !in list) list += word
            }
        }
        if (exact == null && longer == null) return emptyList()
        val out = ArrayList<String>(max)
        exact?.let { list ->
            for (w in list) {
                out += w
                if (out.size >= max) return out
            }
        }
        longer?.let { list ->
            for (w in list) {
                if (w !in out) {
                    out += w
                    if (out.size >= max) return out
                }
            }
        }
        return out
    }
}
