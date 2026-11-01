package dev.jpkeyboard.tagger

import dev.jpkeyboard.agent.ExternalAction
import dev.jpkeyboard.agent.IntentCall

/** LFM3 に外部アプリ操作の JSON だけを書かせるプロンプト。文章生成はさせない。 */
object IntentPrompt {

    const val MAX_COMMAND_CHARS = 200

    private val SYSTEM = """
        あなたはキーボードのコマンド解析器です。ユーザーの文章を、外部アプリを開くための JSON 1つに変換します。
        文章を要約・翻訳・推敲・生成してはいけません。JSON 以外を出力してはいけません。
        使える action:
        - translate: text（翻訳したい文章）
        - map: query（住所・場所）
        - search: query（検索語）
        - dial: number（電話番号）
        - email: address（メールアドレス）
        - open_url: url
        - share: text
        - calendar: title, start, end（start/end は 2026-11-02T15:00 の形式。省略可）
        - none: message（実行できる操作がないとき）
        例: {"action":"map","query":"東京都千代田区"}
        例: {"action":"calendar","title":"田中さんと会議","start":"2026-11-02T15:00","end":"2026-11-02T16:00"}
        例: {"action":"search","query":"明日の天気"}
    """.trimIndent()

    fun build(command: String): String = Lfm3Prompt.chat(
        listOf(
            Lfm3Prompt.system(SYSTEM),
            Lfm3Prompt.user("文章: " + command.take(MAX_COMMAND_CHARS).trim()),
        ),
    )

    /** 表示用の短い説明 */
    fun describe(call: IntentCall): String = when (call) {
        is IntentCall.External -> when (call.action) {
            ExternalAction.TRANSLATE -> "翻訳: ${call.text}"
            ExternalAction.MAP -> "地図: ${call.text}"
            ExternalAction.SEARCH -> "検索: ${call.text}"
            ExternalAction.DIAL -> "電話: ${call.text}"
            ExternalAction.EMAIL -> "メール: ${call.text}"
            ExternalAction.OPEN_URL -> "URLを開く: ${call.text}"
            ExternalAction.SHARE -> "共有: ${call.text}"
            ExternalAction.CALENDAR -> "予定: ${call.text}"
        }
        is IntentCall.Calendar -> buildString {
            append("予定: ").append(call.title)
            calendarRange(call.start, call.end)?.let { append('\n').append(it) }
        }
        is IntentCall.None -> call.message
    }

    /** 開始・終了を1行にまとめる。同じ日なら終了側は時刻だけにする */
    private fun calendarRange(start: String?, end: String?): String? {
        val s = start?.replace('T', ' ')
        val e = end?.replace('T', ' ')
        if (s == null && e == null) return null
        if (s != null && e != null) {
            val date = s.substringBefore(' ')
            val endText = if (e.startsWith("$date ")) e.substringAfter(' ') else e
            return "$s - $endText"
        }
        return s ?: "終了 $e"
    }
}
