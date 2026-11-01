package dev.jpkeyboard.agent

/** 選択テキストから呼び出せる外部アプリの操作 */
enum class ExternalAction(val label: String) {
    TRANSLATE("翻訳"),
    MAP("地図"),
    SEARCH("検索"),
    DIAL("電話"),
    EMAIL("メール"),
    OPEN_URL("URLを開く"),
    SHARE("共有"),
    CALENDAR("予定"),
}

/**
 * 選択テキストの種類を見て、出すべき固定アクションを決める。
 * URL・メール・電話番号は中身から判定し、翻訳・地図・検索・共有は常に出す。
 */
object ExternalActionDetector {

    private val URL = Regex("""(?i)\b(?:https?://|www\.)[^\s<>"']+""")
    private val EMAIL = Regex("""[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}""")
    private val PHONE = Regex("""(?<!\d)0\d{1,4}[- ]?\d{1,4}[- ]?\d{3,4}(?!\d)""")

    fun detect(text: String): List<ExternalAction> {
        val value = text.trim()
        if (value.isEmpty()) return emptyList()
        val out = LinkedHashSet<ExternalAction>()
        if (URL.containsMatchIn(value)) out += ExternalAction.OPEN_URL
        if (EMAIL.containsMatchIn(value)) out += ExternalAction.EMAIL
        if (PHONE.containsMatchIn(value)) out += ExternalAction.DIAL
        out += ExternalAction.TRANSLATE
        out += ExternalAction.MAP
        out += ExternalAction.SEARCH
        out += ExternalAction.SHARE
        return out.toList()
    }

    fun urlIn(text: String): String? = URL.find(text)?.value?.let {
        if (it.startsWith("www.", ignoreCase = true)) "https://$it" else it
    }

    fun emailIn(text: String): String? = EMAIL.find(text)?.value

    fun phoneIn(text: String): String? = PHONE.find(text)?.value?.filter { it.isDigit() || it == '+' }
}
