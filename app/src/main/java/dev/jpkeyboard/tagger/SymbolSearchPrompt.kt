package dev.jpkeyboard.tagger

import org.json.JSONObject

/**
 * LFM3 に、絵文字・顔文字・記号を探す言葉を考えさせる。検索欄に打った自然文（「うれしくて泣いてる顔」など）から、
 * 文字に付いていそうな短い言葉（ひらがな・漢字・英語）を並べさせ、IME 側でタグと突き合わせる
 */
object SymbolSearchPrompt {

    const val MAX_QUERY_CHARS = 100
    private const val MAX_WORDS = 12

    private val SYSTEM = """
        あなたは絵文字・顔文字・記号の検索を手伝います。ユーザーが探しているものを表す短い言葉を、ひらがなの読み・漢字・英単語で合わせて8個から12個、JSON で答えます。
        言葉は1語ずつにし、文にしてはいけません。気持ちや様子なら、それを表す顔や動作の言葉も入れます。JSON 以外を出力してはいけません。
        例: 入力「うれしい」→ {"words":["うれしい","嬉しい","にこにこ","えがお","笑顔","わーい","happy","smile"]}
        例: 入力「右向きの矢印」→ {"words":["みぎ","右","やじるし","矢印","みぎや","right","arrow"]}
        例: 入力「ごめんなさいって感じ」→ {"words":["ごめん","すみません","あやまる","謝る","ぺこり","おじぎ","sorry","bow"]}
    """.trimIndent()

    fun build(query: String): String = Lfm3Prompt.chat(
        listOf(
            Lfm3Prompt.system(SYSTEM),
            Lfm3Prompt.user("入力「" + query.take(MAX_QUERY_CHARS) + "」"),
        ),
    )

    fun parse(raw: String): List<String> {
        val json = Lfm3Prompt.extractJsonObject(Lfm3Prompt.stripThinking(raw)) ?: return emptyList()
        val a = runCatching { JSONObject(json).getJSONArray("words") }.getOrNull() ?: return emptyList()
        return List(a.length()) { a.optString(it).trim() }
            .filter { it.isNotEmpty() && it.length <= 20 }
            .distinct()
            .take(MAX_WORDS)
    }
}
