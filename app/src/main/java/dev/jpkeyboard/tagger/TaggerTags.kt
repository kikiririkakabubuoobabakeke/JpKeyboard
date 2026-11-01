package dev.jpkeyboard.tagger

import org.json.JSONObject

/**
 * zenz に渡すタグ。タガーが出力した JSON を検証したものだけを保持する。
 * 変換の必須条件ではないので、少しでも怪しければ [parseModelJson] が null を返し、タグなしで変換する。
 */
data class TaggerTags(
    val topic: String,
    val style: String,
    val preference: String,
    val confidence: Float,
) {
    fun toJson(): String = JSONObject()
        .put("topic", topic)
        .put("style", style)
        .put("preference", preference)
        .put("confidence", confidence.toDouble())
        .toString()

    companion object {
        val STYLES = setOf("丁寧", "カジュアル", "技術的", "簡潔", "感情的")
        private const val MIN_CONFIDENCE = 0.6f
        private const val MAX_TOPIC_CHARS = 60
        private const val MAX_PREFERENCE_CHARS = 30

        /** サービスの出力（検証済み JSON）を読む。壊れていれば null */
        fun parseJson(json: String): TaggerTags? = runCatching {
            val o = JSONObject(json)
            val tags = TaggerTags(
                topic = o.getString("topic"),
                style = o.getString("style"),
                preference = o.optString("preference", ""),
                confidence = o.optDouble("confidence", 0.0).toFloat(),
            )
            if (tags.style !in STYLES || tags.confidence < MIN_CONFIDENCE) null else tags
        }.getOrNull()

        /**
         * モデルが書いた JSON を検証して、zenz に渡せる形にする。
         * 説明文やコードフェンスが混ざっていても、JSON オブジェクトだけを取り出す。
         */
        fun parseModelJson(text: String): TaggerTags? {
            val json = Lfm3Prompt.extractJsonObject(text) ?: return null
            return runCatching {
                val o = JSONObject(json)
                val topic = clean(o.optString("topic"), MAX_TOPIC_CHARS)
                val style = clean(o.optString("style"), 8)
                val preference = clean(o.optString("preference"), MAX_PREFERENCE_CHARS)
                val confidence = o.optDouble("confidence", 0.0).toFloat()
                if (topic.isEmpty() || style !in STYLES || confidence < MIN_CONFIDENCE) return null
                TaggerTags(topic, style, preference, confidence.coerceIn(0f, 1f))
            }.getOrNull()
        }

        /** 制御文字・改行・余分な空白を落とす。モデルが英語を混ぜた場合の除去まではしない */
        private fun clean(value: String, maxChars: Int): String =
            value.replace(Regex("[\\u0000-\\u001f\\u007f]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(maxChars)
                .trim()
    }
}
