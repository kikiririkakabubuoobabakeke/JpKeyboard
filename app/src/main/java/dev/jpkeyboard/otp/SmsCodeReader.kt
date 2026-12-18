package dev.jpkeyboard.otp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 受信した SMS から、最近届いた認証コードを探す。SMS を読む許可があるときだけ。
 * 通知が見えない（Android が認証コードを含む通知を隠す）ときの代わりに使う。
 */
object SmsCodeReader {

    private val INBOX: Uri = Uri.parse("content://sms/inbox")
    private const val DEBOUNCE_MS = 200L

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "JpKbd.Sms").apply { isDaemon = true }
    }
    private val scheduleLock = Any()
    private var pendingScan: ScheduledFuture<*>? = null

    fun hasPermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    /**
     * SMS が届いたら（受信箱が変わったら）すぐ読み直す。キーボードを出してから 3 分見る。戻り値の observer を [unwatch] に渡して止める
     */
    fun watch(context: Context): android.database.ContentObserver? {
        if (!hasPermission(context)) return null
        val app = context.applicationContext
        val observer = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scheduleScan(app)
            }
        }
        runCatching { app.contentResolver.registerContentObserver(Uri.parse("content://sms"), true, observer) }
            .onFailure { return null }
        return observer
    }

    fun unwatch(context: Context, observer: android.database.ContentObserver?) {
        synchronized(scheduleLock) {
            pendingScan?.cancel(false)
            pendingScan = null
        }
        observer ?: return
        runCatching { context.applicationContext.contentResolver.unregisterContentObserver(observer) }
    }

    private fun scheduleScan(app: Context) {
        synchronized(scheduleLock) {
            pendingScan?.cancel(false)
            pendingScan = executor.schedule({ scan(app) }, DEBOUNCE_MS, TimeUnit.MILLISECONDS)
        }
    }

    /** キーボード表示時の即時スキャンも単一バックグラウンド実行器で直列化する */
    fun scanAsync(context: Context) {
        if (!hasPermission(context)) return
        val app = context.applicationContext
        executor.execute { scan(app) }
    }

    /** 最近の SMS を新しい順に見て、最初に見つかったコードを渡す */
    fun scan(context: Context) {
        if (!hasPermission(context)) return
        // キーボードを出したときの 30 秒前から
        val since = OneTimeCodeStore.windowStart.takeIf { it != Long.MAX_VALUE } ?: return
        runCatching {
            context.contentResolver.query(
                INBOX, arrayOf("_id", "body", "date"), "date > ?", arrayOf(since.toString()), "date DESC",
            )?.use { c ->
                // ルールでコードが取れた SMS を新しい順に探す。どれにもなければ、キーワードのある最新の SMS を
                // LFM3 に任せる（英字まじりのコードなど）
                var fallback: Triple<String, Long, Long>? = null
                var n = 0
                while (c.moveToNext() && n++ < 5) {
                    val body = c.getString(1) ?: continue
                    val analysis = OneTimeCode.analyze(body)
                    if (!analysis.hasKeyword) continue
                    val id = c.getLong(0)
                    val date = c.getLong(2)
                    val code = analysis.code
                    if (code != null) {
                        val now = System.currentTimeMillis()
                        if (OneTimeCodeStore.refiner == null && now <= OneTimeCodeStore.watchUntil && date >= since) {
                            OneTimeCodeStore.offer(code, "sms", "s:$id", age = (now - date).coerceAtLeast(0), sentAt = date)
                        } else {
                            OneTimeCodeStore.report(body, "sms", "s:$id", date)
                        }
                        return
                    }
                    if (fallback == null) fallback = Triple(body, id, date)
                }
                fallback?.let { (body, id, date) -> OneTimeCodeStore.report(body, "sms", "s:$id", date) }
            }
        }
    }
}
