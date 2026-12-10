package dev.jpkeyboard.tagger

import dev.jpkeyboard.otp.OneTimeCode
import org.json.JSONObject

/**
 * LFM3 に、メッセージから認証コードを1つだけ取り出させる。英字まじりのコード（K7P2QX など）はルールでは拾えないので、
 * LFM3 が読み込まれているときだけこちらを使う。答えは必ず元の文に出てくる文字列かを確かめてから使う。
 */
object OneTimeCodePrompt {

    /** LFM3 に渡す文の長さ。文脈長に収まるよう、キーワードの周りだけを切り出す */
    const val MAX_CHARS = 400

    private val SYSTEM = """
        あなたは認証コードの抽出器です。メッセージから、ユーザーが入力欄に打つワンタイムの認証コード（確認コード・セキュリティコード・OTP）を1つだけ取り出し、JSON で答えます。
        コードは数字だけのことも、英字と数字が混ざることもあります。
        電話番号・金額・日付・時刻・注文番号・郵便番号・有効期限はコードではありません。
        「G-123456」のように英字1文字とハイフンが前に付くものは、数字の部分だけを答えます。
        コードがなければ code を null にします。JSON 以外を出力してはいけません。
        例: {"code":"482913"}
        例: {"code":"K7P2QX"}
        例: {"code":null}
    """.trimIndent()

    fun build(text: String): String = Lfm3Prompt.chat(
        listOf(
            Lfm3Prompt.system(SYSTEM),
            Lfm3Prompt.user("メッセージ: " + OneTimeCode.excerpt(text, MAX_CHARS)),
        ),
    )

    /**
     * モデルの出力からコードを取り出す。元の文に出てこない・数字を含まない・長さがおかしいものは捨てる
     * （モデルが作り出したコードや、「Google」のような語を入力しないため）
     */
    fun parse(raw: String, source: String): String? {
        val json = Lfm3Prompt.extractJsonObject(Lfm3Prompt.stripThinking(raw)) ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (obj.isNull("code")) return null
        var code = obj.optString("code").trim()
        // 「G-123456」の形で返ってきたら数字の部分だけにする
        Regex("^[A-Za-z]-(\\d{4,8})$").matchEntire(code)?.let { code = it.groupValues[1] }
        if (code.length !in 4..12 || !code.all { it.isLetterOrDigit() && it.code < 0x80 || it == '-' }) return null
        if (code.none { it.isDigit() }) return null
        // 文の中にひとつのかたまりとしてあり、キーワードの近くにあるものだけ（長い番号の一部や、離れた番号を通さない）
        if (!OneTimeCode.isStandaloneNearKeyword(source, code)) return null
        // 数字だけの答えは、ルールで取り出したものと同じときだけ使う（ルールが除いた電話番号・日付などを LFM3 が拾わないように）
        if (code.all { it.isDigit() } && OneTimeCode.extract(source) != code) return null
        return code
    }
}
