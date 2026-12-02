package dev.jpkeyboard.keyboard

import android.content.Context

/**
 * 絵文字・顔文字・記号をタグで探す。タグは、もとから付いているもの（[SymbolCatalog.defaultTags]）と、
 * 使う人が付けたもの。探す言葉は、検索欄に打った言葉と、LFM3 がそこから考えた言葉。
 * かたかなはひらがなに、英字は小文字にそろえて比べる
 */
object SymbolSearch {

    private const val MAX_RESULTS = 240

    /**
     * words に合う文字を、合い方の強い順に返す。items は探す対象（一覧の並び順）。
     * strong は打った言葉そのもの（LFM3 が考えた言葉より重く見る）
     */
    fun search(
        context: Context,
        items: List<String>,
        userTags: Map<String, List<String>>,
        strong: List<String>,
        weak: List<String> = emptyList(),
    ): List<String> {
        val s = strong.map(::normalize).filter { it.isNotEmpty() }.distinct()
        val w = weak.map(::normalize).filter { it.isNotEmpty() && it !in s }.distinct()
        if (s.isEmpty() && w.isEmpty()) return emptyList()
        val scored = ArrayList<Pair<String, Int>>()
        for (item in items) {
            val user = userTags[item].orEmpty().map(::normalize)
            val tags = SymbolCatalog.defaultTags(context, item).map(::normalize)
            var score = 0
            for (q in s) score += 3 * (match(q, user) * 2 + match(q, tags))
            for (q in w) score += match(q, user) * 2 + match(q, tags)
            if (score > 0) scored += item to score
        }
        // 同じ点なら一覧の並び順のまま（sortedBy は安定）
        return scored.sortedByDescending { it.second }.map { it.first }.take(MAX_RESULTS)
    }

    /** 言葉とタグの合い方。同じなら 4、タグがその言葉で始まるなら 2、含むなら 1。英語の名前は語の単位で見る */
    private fun match(q: String, tags: List<String>): Int {
        var best = 0
        for (t in tags) {
            val m = when {
                t == q -> 4
                t.startsWith(q) -> 2
                q.length >= 2 && t.contains(q) -> 1
                // 打った言葉が文のとき（「にこにこしてるかお」）は、言葉の中にタグがあれば合うとする
                t.length >= 3 && q.contains(t) -> 1
                else -> 0
            }
            if (m > best) best = m
            if (best == 4) break
        }
        return best
    }

    /** かたかなをひらがなに、英字を小文字に、全角の英数字を半角にそろえ、空白を除く */
    fun normalize(s: String): String {
        val b = StringBuilder(s.length)
        for (c in s) {
            when {
                c in 'ァ'..'ヶ' -> b.append(c - 0x60)
                c in '！'..'～' -> b.append((c - 0xFEE0).lowercaseChar())
                c.isWhitespace() || c == '　' -> Unit
                else -> b.append(c.lowercaseChar())
            }
        }
        return b.toString()
    }
}
