package dev.jpkeyboard.otp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri

/**
 * 受信した SMS から、最近届いた認証コードを探す。SMS を読む許可があるときだけ。
 * 通知が見えない（Android が認証コードを含む通知を隠す）ときの代わりに使う。
 */
object SmsCodeReader {

    private val INBOX: Uri = Uri.parse("content://sms/inbox")

    fun hasPermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    /** 最近の SMS を新しい順に見て、最初に見つかったコードを渡す */
    fun scan(context: Context) {
        if (!hasPermission(context)) return
        val since = System.currentTimeMillis() - OneTimeCodeStore.LIFETIME_MS
        runCatching {
            context.contentResolver.query(
                INBOX, arrayOf("_id", "body"), "date > ?", arrayOf(since.toString()), "date DESC",
            )?.use { c ->
                // ルールでコードが取れた SMS を新しい順に探す。どれにもなければ、キーワードのある最新の SMS を
                // LFM3 に任せる（英字まじりのコードなど）
                var fallback: Pair<String, Long>? = null
                var n = 0
                while (c.moveToNext() && n++ < 5) {
                    val body = c.getString(1) ?: continue
                    if (!OneTimeCode.hasKeyword(body)) continue
                    if (OneTimeCode.extract(body) != null) {
                        OneTimeCodeStore.report(body, "sms", "s:${c.getLong(0)}")
                        return
                    }
                    if (fallback == null) fallback = body to c.getLong(0)
                }
                fallback?.let { (body, id) -> OneTimeCodeStore.report(body, "sms", "s:$id") }
            }
        }
    }
}
