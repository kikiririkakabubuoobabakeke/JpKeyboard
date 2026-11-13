package dev.jpkeyboard.input

/**
 * 変換結果の末尾に、モデルが勝手に足した句読点（「こんにちは。」の「。」）の扱い。
 * ライブ変換の表示（ime）と、文節の切れ目を決める変換エンジン（engine）の両方で、同じ決め方を使う。
 */
object TrailingMarks {

    private const val MARKS = "。、！？!?.,"

    /**
     * 入力していない末尾の句読点を候補から外す。
     * 例: 読み「こんにちは」に対する「こんにちは。」→「こんにちは」
     * 自分で「こんにちは。」と打っていれば、その「。」は残す。
     */
    fun strip(candidate: String, reading: String): String {
        val candidateMarks = candidate.takeLastWhile { it in MARKS }
        if (candidateMarks.isEmpty()) return candidate
        val readingMarks = reading.takeLastWhile { it in MARKS }
        val keep = readingMarks.length.coerceAtMost(candidateMarks.length)
        return candidate.dropLast(candidateMarks.length - keep)
    }

    /**
     * ライブ変換の仮表示のもとにする候補。入力していない句読点が付いていない候補を優先し、
     * 全部付いていれば先頭の候補（表示するときに [strip] で句読点を外す）
     */
    fun shown(candidates: List<String>, reading: String): String? =
        candidates.firstOrNull { strip(it, reading) == it } ?: candidates.firstOrNull()
}
