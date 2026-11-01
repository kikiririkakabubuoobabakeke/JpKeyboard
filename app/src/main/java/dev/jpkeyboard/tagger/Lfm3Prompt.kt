package dev.jpkeyboard.tagger

/**
 * LFM3 の ChatML プロンプトと、生成結果の後始末。
 *
 * LFM3 のチャットテンプレートは `enable_thinking=false` のとき、assistant の直後に
 * `<think></think>` を入れる。これが無いとモデルは思考を書き始め、JSON やツール呼び出しまで
 * 到達しないことがある（max_tokens を使い切って止まる）。
 *
 * 生成側でも念のため [stripThinking] を通し、思考が UI や JSON パーサに漏れないようにする。
 */
object Lfm3Prompt {

    const val NO_THINK_SUFFIX = "<think></think>"

    data class Message(val role: String, val content: String)

    /**
     * ChatML のプロンプトを組み立てる。最後に assistant の生成開始（と空の思考ブロック）を足す。
     * content の末尾の改行は落とす（テンプレート側が `<|im_end|>` の前に改行を入れないため）。
     */
    fun chat(messages: List<Message>): String = buildString {
        for (message in messages) {
            append("<|im_start|>").append(message.role).append('\n')
            append(message.content.trimEnd('\n'))
            append("<|im_end|>\n")
        }
        append("<|im_start|>assistant\n")
        append(NO_THINK_SUFFIX)
    }

    fun system(content: String): Message = Message("system", content)
    fun user(content: String): Message = Message("user", content)

    /**
     * 思考ブロックを落とす。
     *
     * - `<think>...</think>` / `<thinking>...</thinking>` は中身ごと消す
     * - 閉じタグが無い（生成が途中で切れた）場合は、開いた所から後ろを全部捨てる。
     *   思考の途中を JSON として読んでしまうより、タグ無しにフォールバックするほうが安全
     * - `<|im_end|>` などの特殊トークンも落とす
     */
    fun stripThinking(raw: String): String {
        var text = raw
        // 大文字小文字を無視して、閉じている思考ブロックを消す
        text = THINK_BLOCK.replace(text, "")
        text = THINKING_BLOCK.replace(text, "")
        text = START_THINKING_BLOCK.replace(text, "")
        // 閉じていない思考ブロックが残っていたら、そこから後ろは出力として使わない。
        // 種類が混在していても、最も早い開始位置で打ち切る
        val open = listOfNotNull(
            THINK_OPEN.find(text),
            THINKING_OPEN.find(text),
            START_THINKING.find(text),
        ).minByOrNull { it.range.first }
        if (open != null) text = text.substring(0, open.range.first)
        // 特殊トークンが混ざった場合の後始末（閉じタグだけが漏れることがある）
        for (token in SPECIAL_TOKENS) text = text.replace(token, "", ignoreCase = true)
        return text.trim()
    }

    /**
     * 最初の JSON オブジェクトを取り出す。文字列の中の `{` `}` とエスケープを数えない。
     * 前後に説明文が混ざっていても、最初の完全なオブジェクトを返す。見つからなければ null。
     */
    fun extractJsonObject(text: String): String? {
        for (start in text.indices) {
            if (text[start] != '{') continue
            val end = balancedEnd(text, start)
            if (end != null) return text.substring(start, end + 1)
        }
        return null
    }

    /** start の `{` に対応する `}` の位置。閉じていなければ null（文字列の中の波括弧は数えない）。 */
    private fun balancedEnd(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return null
    }

    private val THINK_BLOCK = Regex("<think>.*?</think>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val THINKING_BLOCK =
        Regex("<thinking>.*?</thinking>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val START_THINKING_BLOCK =
        Regex("\\[start thinking\\].*?\\[end thinking\\]", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val THINK_OPEN = Regex("<think>", RegexOption.IGNORE_CASE)
    private val THINKING_OPEN = Regex("<thinking>", RegexOption.IGNORE_CASE)
    private val START_THINKING = Regex("\\[start thinking\\]", RegexOption.IGNORE_CASE)
    private val SPECIAL_TOKENS = listOf(
        "</think>", "</thinking>", "<think>", "<thinking>", "[end thinking]",
        "<|im_end|>", "<|im_start|>", "<|endoftext|>", "<|startoftext|>",
        "<|tool_call_start|>", "<|tool_call_end|>", "<|tool_list_start|>", "<|tool_list_end|>",
        "<|text_start|>", "<|text_end|>", "<|mixed_start|>", "<|mixed_end|>", "<|pad|>",
    )
}
