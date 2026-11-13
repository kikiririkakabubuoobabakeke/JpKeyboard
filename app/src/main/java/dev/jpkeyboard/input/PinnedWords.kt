package dev.jpkeyboard.input

/**
 * 登録した語を、読みの前方一致で候補の先頭に出す。
 * 「ななしたろう 名無し太郎」なら「な」と打った時点で出し、「0901111111 0901111111」なら「0」でも「０」でも出す。
 * 比べるときは、全角英数字を半角に、カタカナをひらがなに、英字を小文字にそろえる。
 */
object PinnedWords {
    /** 一度に出す数の上限 */
    const val MAX = 5

    fun normalize(s: String): String {
        val b = StringBuilder(s.length)
        for (c in s) {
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
        val key = normalize(input)
        if (key.isEmpty()) return emptyList()
        val exact = ArrayList<String>()
        val longer = ArrayList<String>()
        for ((reading, word) in words) {
            val r = normalize(reading)
            when {
                r == key -> exact += word
                r.startsWith(key) -> longer += word
            }
        }
        return (exact + longer).distinct().take(max)
    }
}
