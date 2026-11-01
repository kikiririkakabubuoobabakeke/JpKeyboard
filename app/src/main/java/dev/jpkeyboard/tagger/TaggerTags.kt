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
        private const val MAX_TOPIC_WORDS = 4
        private const val MAX_TOPIC_TOKEN_CHARS = 12
        private const val MAX_PREFERENCE_CHARS = 30

        private val WORD_SEPARATOR = Regex("[\\s、。,.!?！？/]+")
        private val PARTICLE = Regex("[はがをにでとへもやの]")
        private val PARTICLES = setOf("は", "が", "を", "に", "で", "と", "へ", "も", "や", "の")
        private val KEYWORD_CHAR = Regex("[\\u3400-\\u9fff\\u30a0-\\u30ff\\uff66-\\uff9f]")
        private val VERB_ENDINGS = listOf(
            "する", "した", "して", "します", "です", "ます", "ない", "たい",
            "れる", "られる", "った", "いて", "いで", "ので", "から", "けど", "のに",
            "だ", "た", "る", "う", "く", "い",
        )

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
                val topic = cleanTopic(o.optString("topic"))
                val style = clean(o.optString("style"), 8)
                val preference = clean(o.optString("preference"), MAX_PREFERENCE_CHARS)
                val confidence = o.optDouble("confidence", 0.0).toFloat()
                if (topic.isEmpty() || style !in STYLES || confidence < MIN_CONFIDENCE) return null
                TaggerTags(topic, style, preference, confidence.coerceIn(0f, 1f))
            }.getOrNull()
        }

        /**
         * LFM3 は topic に文をそのままコピーすることがある。そのまま zenz に渡すと変換が悪くなるので、
         * 名詞らしい断片だけを残す。2語未満、または2文字以上の語が1つもなければ空（タグなし）にする。
         */
        private fun cleanTopic(raw: String): String {
            val out = LinkedHashSet<String>()
            for (word in raw.split(WORD_SEPARATOR)) {
                for (part in word.split(PARTICLE)) {
                    val token = part.trim()
                    if (token.isEmpty() || token in PARTICLES) continue
                    if (!KEYWORD_CHAR.containsMatchIn(token)) continue
                    if (VERB_ENDINGS.any { token.endsWith(it) }) continue
                    if (token.length > MAX_TOPIC_TOKEN_CHARS) continue
                    out.add(token)
                    if (out.size >= MAX_TOPIC_WORDS) break
                }
                if (out.size >= MAX_TOPIC_WORDS) break
            }
            val list = out.toList()
            if (list.size < 2 || list.none { it.length >= 2 }) return ""
            return list.joinToString(" ")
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
