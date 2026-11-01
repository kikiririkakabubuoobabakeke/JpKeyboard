package dev.jpkeyboard.ime

/**
 * ライブ変換の表示・候補選択のうち、状態を持たない判定。
 * IME のサービスから切り離して単体テストできるようにしている。
 */
object LiveText {

    private const val MARKS = "。、！？!?.,"

    /**
     * 入力していない末尾の句読点を候補から外す。
     * 例: 読み「こんにちは」に対する「こんにちは。」→「こんにちは」
     * 自分で「こんにちは。」と打っていれば、その「。」は残す。
     */
    fun stripUnrequestedPunctuation(candidate: String, reading: String): String {
        val candidateMarks = candidate.takeLastWhile { it in MARKS }
        if (candidateMarks.isEmpty()) return candidate
        val readingMarks = reading.takeLastWhile { it in MARKS }
        val keep = readingMarks.length.coerceAtMost(candidateMarks.length)
        return candidate.dropLast(candidateMarks.length - keep)
    }

    /**
     * ライブ変換の仮表示に使う候補。
     * 入力していない句読点が付いていない候補を優先し、全部付いていれば句読点を外す。
     */
    fun provisional(candidates: List<String>, reading: String): String? {
        for (c in candidates) {
            if (stripUnrequestedPunctuation(c, reading) == c) return c
        }
        return candidates.firstOrNull()?.let { stripUnrequestedPunctuation(it, reading) }
    }

    /**
     * 表示のうち、いま確定対象にしている最初の文節の長さ。
     * 仮表示はモデル出力なので辞書候補と表記が違うことがあるため、仮表示のときは文節の文字数で強調する。
     */
    fun focusLength(display: String, surface: String?, hasProvisional: Boolean): Int {
        if (surface.isNullOrEmpty()) return 0
        if (hasProvisional) return surface.length.coerceAtMost(display.length)
        return if (display.startsWith(surface)) surface.length else 0
    }

    /**
     * すでに出している文節候補を残すか。
     * 文節（読み全体より短い）で、読みがまだ同じ先頭から始まっていて、
     * 新しい文節が同じか短いときだけ残す。文全体の候補には使わない。
     */
    fun shouldKeepPrevious(
        liveReading: String,
        kana: String,
        kanaLength: Int,
        prefixReading: String,
        hasLiveCandidates: Boolean,
    ): Boolean = liveReading.isNotEmpty() &&
        liveReading.length < kanaLength &&
        kana.startsWith(liveReading) &&
        prefixReading.length <= liveReading.length &&
        hasLiveCandidates
}
