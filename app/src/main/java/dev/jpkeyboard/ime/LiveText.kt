package dev.jpkeyboard.ime

import dev.jpkeyboard.input.CharForms
import dev.jpkeyboard.input.TrailingMarks

/**
 * ライブ変換の表示・候補選択のうち、状態を持たない判定。
 * IME のサービスから切り離して単体テストできるようにしている。
 */
object LiveText {

    /**
     * 入力していない末尾の句読点を候補から外す。
     * 例: 読み「こんにちは」に対する「こんにちは。」→「こんにちは」
     * 自分で「こんにちは。」と打っていれば、その「。」は残す。
     */
    fun stripUnrequestedPunctuation(candidate: String, reading: String): String =
        TrailingMarks.strip(candidate, reading)

    /**
     * ライブ変換の仮表示に使う候補。
     * 入力していない句読点が付いていない候補を優先し、全部付いていれば句読点を外す。
     */
    fun provisional(candidates: List<String>, reading: String): String? =
        TrailingMarks.shown(candidates, reading)?.let { stripUnrequestedPunctuation(it, reading) }

    /**
     * 変換済みの読み（converted）の表記のあとに続けて見せる、まだ変換していない部分。
     * converted がいまの読みの先頭でなければ null（その変換結果はもう使えない）。
     *
     * 打ちかけが「n」1文字だけのとき、ライブ変換はそれを「ん」として変換の対象にしている（「nihon」→「にほん」）。
     * - converted が「ん」まで含んでいれば、残りはない
     * - 含んでいなければ、残りのかなと打ちかけ。打っている間は「n」のまま見せ、確定するとき（finalize）は「ん」にする
     *
     * @param kana 確定したかな（打ちかけは含まない）
     * @param pending 打ちかけのローマ字
     */
    fun unconvertedTail(converted: String, kana: String, pending: String, finalize: Boolean): String? {
        val finalN = pending == "n"
        if (converted.length <= kana.length) {
            if (!kana.startsWith(converted)) return null
            return kana.substring(converted.length) + if (finalN && finalize) "ん" else pending
        }
        return if (finalN && converted == kana + "ん") "" else null
    }

    /**
     * 最初の文節の候補。先頭は「いま仮表示している文全体の変換のうち、この文節に当たる部分」にする
     * （スペースで選び始めたときに、表示していた表記が辞書だけの1位に入れ替わらないように）。
     * 続けて、文全体のほかの候補の同じ部分（モデルの確率の高い順）、辞書の候補を並べる。
     *
     * @param candidates 文全体の候補（よい順）
     * @param modelSurfaces 文全体の候補から、その候補のうちこの文節に当たる部分への対応。対応が付かなかった候補は入っていない
     * @param dictCandidates 文節の読みを辞書だけで変換した候補
     */
    fun clauseCandidates(
        candidates: List<String>,
        reading: String,
        modelSurfaces: Map<String, String>,
        dictCandidates: List<String>,
    ): List<String> {
        if (modelSurfaces.isEmpty()) return dictCandidates
        // 仮表示に使う候補（[provisional] と同じ選び方）を先頭にする
        val shown = TrailingMarks.shown(candidates, reading)
        val fromModel = (listOfNotNull(shown) + candidates).mapNotNull { modelSurfaces[it]?.takeIf { s -> s.isNotEmpty() } }
        return (fromModel + dictCandidates).distinct()
    }

    /**
     * 文全体の仮表示のうち、最初の文節より後ろの部分。表記と、その読みの組で返す。
     * 文節を選んでいる間と、文節だけを確定した直後に、残りをかなに戻さずに見せ続けるのに使う。
     * 仮表示のもとの候補について、文節に当たる部分（modelSurfaces）が分かっているときだけ求まる
     *
     * @param candidates 文全体の候補（よい順）
     * @param reading 文全体の読み
     * @param clauseReading 最初の文節の読み（reading の先頭）
     */
    fun tailAfterClause(
        candidates: List<String>,
        reading: String,
        modelSurfaces: Map<String, String>,
        clauseReading: String,
    ): Pair<String, String>? {
        val shown = TrailingMarks.shown(candidates, reading) ?: return null
        val head = modelSurfaces[shown]?.takeIf { it.isNotEmpty() } ?: return null
        val text = stripUnrequestedPunctuation(shown, reading)
        if (!text.startsWith(head) || !reading.startsWith(clauseReading) || clauseReading.length >= reading.length) return null
        val tail = text.substring(head.length)
        return if (tail.isEmpty()) null else tail to reading.substring(clauseReading.length)
    }

    /**
     * 文脈つきで並べ直した順（ranked）を保ったまま、新しく届いた候補（candidates）を反映する。
     * 先頭は必ず新しい候補の先頭（いま表示している表記）。並べ直しのときに足した候補（辞書から足したもの）は残し、
     * 新しく増えた候補は後ろに足す
     */
    fun mergeRanked(candidates: List<String>, ranked: List<String>): List<String> {
        if (candidates.isEmpty() || ranked.isEmpty()) return candidates
        val first = candidates[0]
        return (listOf(first) + ranked + candidates).distinct()
    }

    /**
     * 読みをそのままカタカナにしたものを、候補になければ最後に足す。
     * 辞書にもモデルの結果にもないカタカナ語でも、候補から必ず選べるようにする。
     * 読みにひらがながなければ（カタカナにしても変わらなければ）足さない
     */
    fun withKatakana(candidates: List<String>, reading: String): List<String> {
        val katakana = CharForms.toKatakana(reading)
        return if (katakana == reading || katakana in candidates) candidates else candidates + katakana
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
     * 新しい文節のほうが短いときだけ残す（一度出した文節より短い文節には戻さない）。文全体の候補には使わない。
     * 次のときは残さず、新しい結果に入れ替える：
     * - 同じ文節のとき。候補の先頭と、文節より後ろの部分は文全体の変換から決まるので、打ち進めるたびに変わる
     *   （残すと、文節を選んだときに後ろの部分が古い変換のままになる）
     * - 新しい結果に文節の切れ目がないとき（prefixReading が空）。前の文節は、いまの変換では語の途中で切れる
     *   （「にほ」のときの「に」を残すと、「にほん」＝「日本」の途中で切れる）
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
        prefixReading.isNotEmpty() &&
        prefixReading.length < liveReading.length &&
        hasLiveCandidates
}
