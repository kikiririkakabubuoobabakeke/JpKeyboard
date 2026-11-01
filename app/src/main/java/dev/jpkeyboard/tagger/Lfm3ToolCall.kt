package dev.jpkeyboard.tagger

import org.json.JSONObject

/**
 * LFM3 エージェントのツール呼び出し。
 *
 * モデルには「JSON を1つだけ」と指示するが、思考や前置きが混ざることがある。
 * [parse] は必ず [Lfm3Prompt.stripThinking] を通してから JSON を探すので、
 * ` thinking...` がツール呼び出しとして実行されることはない。
 */
data class Lfm3ToolCall(val tool: String, val args: JSONObject) {

    fun toJson(): String = JSONObject()
        .put("tool", tool)
        .put("args", args)
        .toString()

    /** replace_text / insert_text の本文。finish では空 */
    fun text(): String = args.optString("text")

    companion object {
        const val REPLACE_TEXT = "replace_text"
        const val INSERT_TEXT = "insert_text"
        const val FINISH = "finish"

        val TOOLS = setOf(REPLACE_TEXT, INSERT_TEXT, FINISH)
        private const val MAX_TEXT_CHARS = 4000

        /**
         * モデルの生出力からツール呼び出しを取り出す。
         * 思考・前置き・コードフェンスは無視する。JSON が壊れている、知らないツール、
         * 本文が空の replace/insert は null（呼び出し側は「何もしない」にフォールバックする）。
         */
        fun parse(raw: String): Lfm3ToolCall? {
            val clean = Lfm3Prompt.stripThinking(raw)
            val json = Lfm3Prompt.extractJsonObject(clean) ?: return null
            return runCatching {
                val obj = JSONObject(json)
                val tool = obj.optString("tool")
                if (tool !in TOOLS) return null
                val args = obj.optJSONObject("args") ?: JSONObject()
                val text = args.optString("text")
                if (tool != FINISH) {
                    if (text.isBlank() || text.length > MAX_TEXT_CHARS) return null
                }
                Lfm3ToolCall(tool, args)
            }.getOrNull()
        }
    }
}
