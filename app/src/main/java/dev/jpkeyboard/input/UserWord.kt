package dev.jpkeyboard.input

/**
 * 登録した語。読みと語のほかは省ける。
 * 分類・関連語・例文は、新しい語をどんな場面で使うかを変換モデル（Looped）に伝える手がかり。
 */
data class UserWord(
    val reading: String,
    val word: String,
    /** [CLASSES] のどれか。決めていなければ空 */
    val cls: String = "",
    val related: List<String> = emptyList(),
    val example: String = "",
) {
    val hasDetails: Boolean get() = cls.isNotEmpty() || related.isNotEmpty() || example.isNotEmpty()

    /** 保存とテキスト編集の1行。「よみ 語」で、詳しい情報があればタブ区切りで「分類・関連語・例文」が続く */
    fun toLine(): String {
        val base = "${clean(reading)} ${clean(word)}"
        if (!hasDetails) return base
        return listOf(base, clean(cls), related.joinToString("、") { clean(it) }, clean(example)).joinToString("\t").trimEnd('\t')
    }

    companion object {
        /** 変換モデルが知っている分類（モデルの cls_ids と同じ） */
        val CLASSES = listOf("人名", "地名", "社名", "製品", "サービス", "作品", "専門語", "その他")

        private val SEP = Regex("[\\s\u3000]+")
        private val RELATED_SEP = Regex("[、,，\n]+")

        private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

        fun splitRelated(text: String): List<String> =
            text.split(RELATED_SEP).map { clean(it) }.filter { it.isNotEmpty() }.distinct()

        /** [toLine] の逆。読みと語がそろっていなければ null */
        fun parseLine(line: String): UserWord? {
            // 読みと語の間はタブでもよいので、先に読みを切り離してから、残りをタブで分ける
            val parts = line.trim().split(SEP, limit = 2)
            if (parts.size != 2 || parts[0].isEmpty()) return null
            val fields = parts[1].split('\t').map { it.trim() }
            if (fields[0].isEmpty()) return null
            return UserWord(
                parts[0], fields[0],
                cls = fields.getOrElse(1) { "" }.takeIf { it in CLASSES }.orEmpty(),
                related = splitRelated(fields.getOrElse(2) { "" }),
                example = fields.getOrElse(3) { "" },
            )
        }

        /**
         * いまの一覧に足す。読みと語が同じものは増やさず、足すほうに分類などがあれば、それに直す。
         */
        fun merge(now: List<UserWord>, added: List<UserWord>): List<UserWord> {
            val out = LinkedHashMap<Pair<String, String>, UserWord>()
            val rest = ArrayList<UserWord>(now)
            for (a in added) {
                val key = a.reading to a.word
                val i = rest.indexOfFirst { it.reading == a.reading && it.word == a.word }
                if (i >= 0) {
                    if (a.hasDetails) rest[i] = a
                } else if (out[key] == null || a.hasDetails) {
                    out[key] = a
                }
            }
            return rest + out.values
        }
    }
}
