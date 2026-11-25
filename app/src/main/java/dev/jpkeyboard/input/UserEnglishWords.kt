package dev.jpkeyboard.input

/**
 * 使う人の英単語。登録した語（設定で足したもの）と、打って覚えた語（使った回数つき）。
 * 予測では、辞書の語より先に、登録した語・よく使った語の順に出す。
 */
object UserEnglishWords {
    /** 覚える語の形（英字とアポストロフィ、2文字以上） */
    fun learnable(word: String): Boolean =
        word.length in 2..40 && word.all { it in 'a'..'z' || it in 'A'..'Z' || it == '\'' } && word.any { it.isLetter() }

    /**
     * prefix で始まる語。登録した語、覚えた語（回数の多い順）、辞書の語の順に、重ならないよう max 個まで。
     * 大文字・小文字は打った形に合わせる（登録した語は登録した形のまま。ただし打ち始めが大文字なら頭を大文字に）
     */
    fun complete(
        prefix: String,
        registered: List<String>,
        learned: Map<String, Int>,
        dictionary: List<String>,
        max: Int,
    ): List<String> {
        if (prefix.isEmpty()) return emptyList()
        val key = prefix.lowercase()
        val out = LinkedHashMap<String, String>()   // 小文字 → 出す形
        fun add(w: String) {
            val k = w.lowercase()
            if (k == key || !k.startsWith(key) || k in out) return
            out[k] = w
        }
        registered.filter { it.lowercase().startsWith(key) }.forEach {
            add(if (prefix.first().isUpperCase()) it.replaceFirstChar { c -> c.uppercaseChar() } else it)
        }
        learned.entries.filter { it.key.lowercase().startsWith(key) }
            .sortedByDescending { it.value }
            .forEach { add(EnglishWords.fitCase(it.key, prefix)) }
        dictionary.forEach(::add)
        return out.values.take(max)
    }
}
