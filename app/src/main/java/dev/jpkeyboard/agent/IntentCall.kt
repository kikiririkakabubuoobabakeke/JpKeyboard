package dev.jpkeyboard.agent

import dev.jpkeyboard.tagger.Lfm3Prompt
import org.json.JSONObject

/**
 * LFM3 が返す「外部アプリ操作」の命令。
 * 文章を生成させるのではなく、どの操作をどの引数で呼ぶかだけを持つ。
 */
sealed interface IntentCall {

    data class External(val action: ExternalAction, val text: String) : IntentCall

    data class Calendar(
        val title: String,
        val start: String?,
        val end: String?,
    ) : IntentCall

    data class None(val message: String) : IntentCall

    fun toJson(): String = when (this) {
        is External -> JSONObject()
            .put("action", action.name.lowercase())
            .put("text", text)
            .toString()
        is Calendar -> JSONObject()
            .put("action", "calendar")
            .put("title", title)
            .put("start", start ?: "")
            .put("end", end ?: "")
            .toString()
        is None -> JSONObject().put("action", "none").put("message", message).toString()
    }

    companion object {
        private const val MAX_TEXT = 4000

        fun parse(raw: String): IntentCall? {
            val clean = Lfm3Prompt.stripThinking(raw)
            val json = Lfm3Prompt.extractJsonObject(clean) ?: return null
            return runCatching {
                val o = JSONObject(json)
                when (o.optString("action").lowercase()) {
                    "translate" -> external(ExternalAction.TRANSLATE, o.string("text", "query"))
                    "map" -> external(ExternalAction.MAP, o.string("query", "text", "address"))
                    "search" -> external(ExternalAction.SEARCH, o.string("query", "text"))
                    "dial" -> external(ExternalAction.DIAL, o.string("number", "text"))
                    "email" -> external(ExternalAction.EMAIL, o.string("address", "text"))
                    "open_url" -> external(ExternalAction.OPEN_URL, o.string("url", "text"))
                    "share" -> external(ExternalAction.SHARE, o.string("text"))
                    "calendar" -> calendar(o)
                    "none" -> None(o.optString("message").ifBlank { "実行できる操作がありません" })
                    else -> null
                }
            }.getOrNull()
        }

        private fun external(action: ExternalAction, text: String): IntentCall? {
            val value = text.trim()
            if (value.isEmpty() || value.length > MAX_TEXT) return null
            return External(action, value)
        }

        private fun calendar(o: JSONObject): IntentCall? {
            val title = o.optString("title").trim()
            if (title.isEmpty()) return null
            return Calendar(
                title = title.take(200),
                start = o.optString("start").trim().ifEmpty { null },
                end = o.optString("end").trim().ifEmpty { null },
            )
        }

        private fun JSONObject.string(vararg keys: String): String {
            for (key in keys) {
                val value = optString(key).trim()
                if (value.isNotEmpty()) return value
            }
            return ""
        }
    }
}
