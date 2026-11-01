package dev.jpkeyboard.tagger

/**
 * LFM3 エージェントのプロンプト。
 *
 * モデルにツール呼び出しの JSON を書かせるのではなく、「書き換えた文章だけ」を書かせる。
 * アプリ側がその本文を replace_text のツール呼び出しに包むので、JSON の閉じ忘れや
 * 思考の混入でツール実行が止まらない。
 */
object AgentPrompt {

    private const val MAX_INSTRUCTION_CHARS = 500
    /** エージェントに渡す本文の上限。置換で長文を失わないよう、モデルが扱える長さに抑える */
    const val MAX_TARGET_CHARS = 100
    const val MAX_OUTPUT_CHARS = 300

    private val SYSTEM = """
        あなたは日本語の文章を直すアシスタントです。指示に従って文章を書き換え、書き換えた文章だけを出力してください。
        説明、思考、引用符、コードブロックは書かないでください。元の文章をそのままコピーしないでください。
        例の文章をそのまま出力しないでください。
        例:
        指示: 短くしてください
        文章: 現在、システムの動作確認を実施しているところです。
        現在、システムを動作確認中です。
        例:
        指示: 敬語にしてください
        文章: この件、無理です。
        この件は難しいです。
    """.trimIndent()

    /** 対象が日本語か。英語だけの文章は、このエージェントの想定外なので呼び出さない */
    fun isJapanese(text: String): Boolean = text.any { c ->
        c in '\u3040'..'\u30ff' || c in '\u3400'..'\u9fff'
    }

    fun build(instruction: String, text: String): String {
        val ins = instruction.take(MAX_INSTRUCTION_CHARS).trim()
        val target = text.take(MAX_TARGET_CHARS).trim().ifBlank { "なし" }
        return Lfm3Prompt.chat(
            listOf(
                Lfm3Prompt.system(SYSTEM),
                Lfm3Prompt.user("指示: $ins\n文章: $target\n書き換え後:"),
            ),
        )
    }

    /** モデルの出力から、本文だけを取り出す。前置き・コードフェンス・閉じタグを落とす */
    fun cleanOutput(raw: String): String {
        var text = Lfm3Prompt.stripThinking(raw).trim()
        // ```text ... ``` のようなフェンスを外す
        if (text.startsWith("```")) {
            val firstNewline = text.indexOf('\n')
            if (firstNewline >= 0) text = text.substring(firstNewline + 1)
            if (text.endsWith("```")) text = text.dropLast(3)
        }
        text = text.trim()
        // モデルがプロンプトを復唱した場合は、最後の「書き換え後:」より後ろを使う
        text = afterLastMarker(text, "書き換え後:", "書き換え後：")
        // 「指示: ... 文章: ...」が残った場合も、本文だけにする
        if (text.startsWith("指示:") || text.startsWith("指示：")) {
            text = afterLastMarker(text, "文章:", "文章：")
        }
        text = text.trim()
        // 「返信案:」「書き換え:」のような見出しを落とす
        for (label in LABELS) {
            if (text.startsWith(label)) {
                text = text.removePrefix(label).trim()
                break
            }
        }
        // 全体を囲む引用符だけを外す（文中の引用符は残す）
        for ((open, close) in QUOTES) {
            if (text.length >= 2 && text.startsWith(open) && text.endsWith(close)) {
                text = text.substring(1, text.length - 1).trim()
                break
            }
        }
        return text.trim()
    }

    /** 同じ語句を繰り返すループ出力か。置換すると文章が壊れるので拒否する */
    fun looksRepetitive(text: String): Boolean {
        if (text.length < 40) return false
        val window = 8
        val counts = HashMap<String, Int>()
        for (i in 0..text.length - window) {
            val gram = text.substring(i, i + window)
            val n = (counts[gram] ?: 0) + 1
            if (n >= 3) return true
            counts[gram] = n
        }
        return false
    }

    /** 対象の長さに対する出力上限 */
    fun maxOutputChars(targetLength: Int): Int = (targetLength * 3 + 20).coerceIn(40, MAX_OUTPUT_CHARS)

    /** 置換に使えない出力か。長すぎる、または同じ語句のループ */
    fun outputTooLong(text: String, target: String): Boolean =
        text.length > maxOutputChars(target.length) || looksRepetitive(text)

    private fun afterLastMarker(text: String, vararg markers: String): String {
        var index = -1
        var length = 0
        for (marker in markers) {
            val i = text.lastIndexOf(marker)
            if (i > index) {
                index = i
                length = marker.length
            }
        }
        return if (index >= 0) text.substring(index + length).trim() else text
    }

    private val LABELS = listOf("返信案:", "返信案：", "書き換え:", "書き換え：", "回答:", "回答：", "結果:", "結果：", "文章:")
    private val QUOTES = listOf("\"" to "\"", "「" to "」", "『" to "』")
}
