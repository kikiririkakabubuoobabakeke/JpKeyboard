package dev.jpkeyboard.tagger

/** タガーのプロンプト。PC の実験とアプリで同じ文面を使うため、1か所にまとめる。 */
object TaggerPrompt {

    const val MAX_CONTEXT_CHARS = 400
    const val MAX_READING_CHARS = 64

    private val SYSTEM = """
        あなたは日本語入力のタガーです。左文脈と読みから、変換に使うタグを JSON で1つだけ返します。
        topic は話題を表す日本語の名詞を2〜4個、空白で区切ってください。英語・記号・説明は禁止です。
        style は 丁寧 / カジュアル / 技術的 / 簡潔 / 感情的 のいずれかです。
        preference は「漢字多め」「ですます調」のような短い日本語です。
        confidence は 0.0〜1.0 の数値です。
        説明、思考、コードブロックは書かず、JSON オブジェクトだけを出力してください。
        例: {"topic":"会議 資料 確認","style":"丁寧","preference":"ですます調","confidence":0.8}
    """.trimIndent()

    fun build(leftContext: String, reading: String): String {
        // 文脈は長くても直近だけで足りる。プロンプトを膨らませず、KV キャッシュも効きやすくする
        val context = leftContext.takeLast(MAX_CONTEXT_CHARS).ifBlank { "なし" }
        val input = reading.takeLast(MAX_READING_CHARS)
        return Lfm3Prompt.chat(
            listOf(
                Lfm3Prompt.system(SYSTEM),
                Lfm3Prompt.user("左文脈: $context\n読み: $input"),
            ),
        )
    }
}
