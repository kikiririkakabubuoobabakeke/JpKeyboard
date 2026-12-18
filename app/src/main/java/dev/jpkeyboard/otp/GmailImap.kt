package dev.jpkeyboard.otp

import android.os.SystemClock
import android.text.Html
import android.util.Log
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import java.nio.charset.Charset
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.mail.AuthenticationFailedException
import javax.mail.FetchProfile
import javax.mail.Folder
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.UIDFolder
import javax.mail.internet.ContentType

/**
 * Gmail の受信トレイを IMAP（アプリパスワード）で見て、届いたばかりのメールから認証コードを拾う。
 *
 * キーボードを出したら接続し、しばらく（WATCH_MS）は IMAP IDLE で新着を待つ。コードを頼んでから
 * メールが届くまでの間もキーボードを出しっぱなしにしていることが多いので、出した瞬間だけでは足りない。
 * メールの中身は記録せず、見つけたコードだけを OneTimeCodeStore に渡す。
 */
object GmailImap {

    data class Account(val address: String, val password: String)

    private const val HOST = "imap.gmail.com"
    /** キーボードを最後に出してから、この間は新着を見続ける */
    private const val WATCH_MS = OneTimeCodeStore.WATCH_MS
    /** IDLE 非対応サーバー向けフォールバック間隔 */
    private const val FALLBACK_POLL_MS = 30_000L
    /** IDLE 待機時のソケットタイムアウト（WATCH_MS より長めに設定し、終了時刻はタイマーで抜ける） */
    private const val IDLE_SOCKET_TIMEOUT_MS = 300_000L
    /** 一時的ネットワーク例外時の指数バックオフ（ms） */
    private val RETRY_BACKOFF_MS = longArrayOf(5_000L, 15_000L, 30_000L)
    /** 新着を見るときにさかのぼる通数 */
    private const val RECENT = 10
    /** 本文はこの長さまでしか見ない（フッターの住所や電話番号を拾いにくくする） */
    private const val MAX_BODY = 3000
    /** 本文ストリームから読み込む最大バイト数（数 MB の HTML 全量ダウンロードを防ぐ） */
    private const val MAX_BODY_BYTES = MAX_BODY * 4
    private const val TAG = "JpKbd.Imap"

    private val HTML_NOISE_REGEX = Regex("(?is)<(style|script|head)[^>]*>.*?</\\1>")

    private val controlExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "JpKbd.ImapCtl").apply { isDaemon = true }
    }

    @Volatile private var watchUntil = 0L
    @Volatile private var worker: Thread? = null
    @Volatile private var activeAccount: Account? = null
    @Volatile private var activeStore: IMAPStore? = null
    @Volatile private var activeFolder: IMAPFolder? = null
    /** 止めるたびに増やす。止めたあとも少し動いている前の見張りを、新しい見張りと取り違えないため */
    @Volatile private var generation = 0
    private var workerGeneration = -1
    private var deadlineFuture: ScheduledFuture<*>? = null

    /** 接続を確かめた結果 */
    sealed class CheckResult {
        data object Ok : CheckResult()
        /** アドレスかパスワードが違う（保存しない） */
        data class LoginFailed(val message: String) : CheckResult()
        /** ネットワークなどでつながらなかった（ログインは確かめられていないが、保存して、つながるときに読む） */
        data class Unreachable(val message: String) : CheckResult()
    }

    /** 接続を確かめる */
    fun check(account: Account): CheckResult = try {
        connect(account, forIdle = false).close()
        CheckResult.Ok
    } catch (e: AuthenticationFailedException) {
        CheckResult.LoginFailed("ログインできませんでした")
    } catch (e: Exception) {
        Log.w(TAG, "check failed: ${causes(e)}")
        CheckResult.Unreachable(
            when (rootCause(e)) {
                // 途中で切られた・つながらない：学校や会社の Wi-Fi などで、IMAP の通信が止められていることが多い
                is java.net.SocketException, is java.net.SocketTimeoutException, is java.net.UnknownHostException, is javax.net.ssl.SSLException ->
                    "つながらないので確かめずに保存しました"
                else -> "つながらないので確かめずに保存しました"
            },
        )
    }

    /** 例外のいちばん奥の原因（MessagingException は原因を nextException に入れる） */
    private fun rootCause(e: Throwable): Throwable {
        var t = e
        while (true) {
            val next = (t as? MessagingException)?.nextException ?: t.cause
            if (next == null || next === t) return t
            t = next
        }
    }

    /** 原因の連なり（種類と説明。アドレスやパスワードは説明に入らない） */
    private fun causes(e: Throwable): String {
        val out = StringBuilder()
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 6) {
            if (depth > 0) out.append(" <- ")
            out.append(t.javaClass.name).append(": ").append(t.message)
            t = (t as? MessagingException)?.nextException ?: t.cause
            depth++
        }
        return out.toString()
    }

    /**
     * 確かめ用（デバッグの版だけ）：ログインせずに接続して、サーバーのあいさつだけを読む。
     * 失敗したら原因をログに出す
     */
    fun probe() {
        try {
            val props = connectProps(forIdle = false)
            val logger = com.sun.mail.util.MailLogger(GmailImap::class.java, "IMAP", false, System.out)
            val protocol = com.sun.mail.imap.protocol.IMAPProtocol("imap", HOST, 993, props, true, logger)
            Log.i(TAG, "probe ok: ${protocol.capabilities?.keys?.take(8)}")
            protocol.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "probe failed: ${causes(e)}")
        }
    }

    /** キーボードを出した：見張りを始める（もう動いていれば延ばす） */
    @Synchronized
    fun watch(account: Account) {
        val nextUntil = SystemClock.elapsedRealtime() + WATCH_MS
        if (worker?.isAlive == true && workerGeneration == generation && activeAccount == account) {
            watchUntil = nextUntil
            return
        }
        // 別アカウントや旧ループが残っていれば世代を進めて確実に止める
        if (worker?.isAlive == true) {
            generation++
            val oldFolder = activeFolder
            val oldStore = activeStore
            activeFolder = null
            activeStore = null
            worker?.interrupt()
            closeAsync(oldFolder, oldStore)
        }
        watchUntil = nextUntil
        activeAccount = account
        val gen = generation
        workerGeneration = gen
        worker = Thread({ run(account, gen) }, "JpKbd.Imap").apply {
            isDaemon = true
            start()
        }
    }

    /** アカウントを消した・機能を切った */
    @Synchronized
    fun stop() {
        watchUntil = 0
        activeAccount = null
        generation++
        deadlineFuture?.cancel(false)
        deadlineFuture = null
        val folder = activeFolder
        val store = activeStore
        activeFolder = null
        activeStore = null
        worker?.interrupt()
        closeAsync(folder, store)
    }

    private fun closeAsync(folder: IMAPFolder?, store: IMAPStore?) {
        if (folder == null && store == null) return
        controlExecutor.execute {
            runCatching { if (folder?.isOpen == true) folder.close(false) }
            runCatching { store?.close() }
        }
    }

    @Synchronized
    private fun scheduleDeadlineWakeup(gen: Int, folder: IMAPFolder, store: IMAPStore) {
        deadlineFuture?.cancel(false)
        val remaining = watchUntil - SystemClock.elapsedRealtime()
        val delayMs = remaining.coerceAtLeast(0L)
        deadlineFuture = controlExecutor.schedule({
            if (gen != generation) return@schedule
            val left = watchUntil - SystemClock.elapsedRealtime()
            if (left > 0L) {
                // watch() で期限が延長されていたら再スケジュール
                scheduleDeadlineWakeup(gen, folder, store)
                return@schedule
            }
            // IDLE 待機を抜けるために NOOP を送る（失敗時はフォールバックで close）
            val woke = runCatching {
                if (folder.isOpen) {
                    folder.doCommand { p -> p.simpleCommand("NOOP", null); null }
                }
                true
            }.getOrDefault(false)
            if (!woke) {
                runCatching { if (folder.isOpen) folder.close(false) }
                runCatching { store.close() }
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun isActive(gen: Int): Boolean =
        gen == generation && SystemClock.elapsedRealtime() < watchUntil && !Thread.currentThread().isInterrupted

    private fun connect(account: Account, forIdle: Boolean): IMAPStore {
        val store = Session.getInstance(connectProps(forIdle)).getStore("imaps") as IMAPStore
        store.connect(HOST, 993, account.address, account.password)
        return store
    }

    private fun connectProps(forIdle: Boolean) = Properties().apply {
        put("mail.imaps.ssl.checkserveridentity", "true")
        put("mail.imaps.connectiontimeout", "10000")
        put("mail.imaps.timeout", if (forIdle) IDLE_SOCKET_TIMEOUT_MS.toString() else "15000")
        put("mail.imaps.writetimeout", "15000")
        put("mail.imaps.partialfetch", "true")
        put("mail.imaps.fetchsize", "16384")
    }

    private fun run(account: Account, gen: Int) {
        var lastUid = -1L
        var retryAttempt = 0
        while (isActive(gen)) {
            var store: IMAPStore? = null
            var inbox: IMAPFolder? = null
            try {
                store = connect(account, forIdle = true)
                synchronized(this) {
                    if (gen != generation) {
                        runCatching { store.close() }
                        return
                    }
                    activeStore = store
                }
                inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                synchronized(this) {
                    if (gen != generation) {
                        runCatching { inbox.close(false) }
                        runCatching { store.close() }
                        return
                    }
                    activeFolder = inbox
                }
                var useIdle = runCatching { store.hasCapability("IDLE") }.getOrDefault(true)
                scheduleDeadlineWakeup(gen, inbox, store)
                retryAttempt = 0

                while (isActive(gen) && inbox.isOpen) {
                    lastUid = scanByUid(inbox, lastUid)
                    if (!isActive(gen)) break
                    if (useIdle) {
                        try {
                            // サーバーからの新着通知または期限タイマーの NOOP で即座に戻る
                            inbox.idle(true)
                        } catch (e: MessagingException) {
                            val msg = e.message.orEmpty()
                            if (msg.contains("IDLE not supported", ignoreCase = true)) {
                                useIdle = false
                            } else {
                                throw e
                            }
                        }
                    } else {
                        val remaining = watchUntil - SystemClock.elapsedRealtime()
                        if (remaining <= 0L) break
                        Thread.sleep(minOf(FALLBACK_POLL_MS, remaining))
                        if (!isActive(gen)) break
                        inbox.doCommand { p -> p.simpleCommand("NOOP", null); null }
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (_: AuthenticationFailedException) {
                // 認証失敗はリトライせず即終了
                Log.w(TAG, "imap auth failed")
                break
            } catch (e: Exception) {
                if (!isActive(gen)) break
                // 中身は出さない。種類だけ
                Log.w(TAG, "imap error, will retry: ${e.javaClass.simpleName}")
                val backoff = RETRY_BACKOFF_MS[retryAttempt.coerceAtMost(RETRY_BACKOFF_MS.lastIndex)]
                retryAttempt++
                val remaining = watchUntil - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                try {
                    Thread.sleep(minOf(backoff, remaining))
                } catch (_: InterruptedException) {
                    break
                }
            } finally {
                synchronized(this) {
                    if (activeFolder === inbox) activeFolder = null
                    if (activeStore === store) activeStore = null
                    if (gen == generation && !isActive(gen)) {
                        deadlineFuture?.cancel(false)
                        deadlineFuture = null
                    }
                }
                runCatching { if (inbox?.isOpen == true) inbox.close(false) }
                runCatching { store?.close() }
            }
        }
    }

    /**
     * UID ベースで新着を検知してスキャンする（1通削除＋1通新着で messageCount が変わらない場合の取りこぼしを防ぐ）。
     * 処理済みの最大 UID を返す。
     */
    private fun scanByUid(inbox: IMAPFolder, lastUid: Long): Long {
        val messages: Array<Message>
        val candidates: List<Message>
        if (lastUid < 0L) {
            val count = inbox.messageCount
            if (count <= 0) {
                return runCatching { (inbox.uidNext - 1L).coerceAtLeast(0L) }.getOrDefault(0L)
            }
            val from = maxOf(1, count - RECENT + 1)
            messages = inbox.getMessages(from, count)
            if (messages.isEmpty()) return 0L
            inbox.fetch(messages, FetchProfile().apply {
                add(FetchProfile.Item.ENVELOPE)
                add(UIDFolder.FetchProfileItem.UID)
            })
            candidates = messages.asList()
        } else {
            messages = inbox.getMessagesByUID(lastUid + 1L, UIDFolder.LASTUID)
            if (messages.isEmpty()) return lastUid
            inbox.fetch(messages, FetchProfile().apply {
                add(FetchProfile.Item.ENVELOPE)
                add(UIDFolder.FetchProfileItem.UID)
            })
            // IMAP の UID FETCH (lastUid+1):* は該当なしでも最新1通を返す仕様のため uid > lastUid で絞る
            candidates = messages.filter { inbox.getUID(it) > lastUid }
            if (candidates.isEmpty()) return lastUid
        }

        var maxUid = lastUid.coerceAtLeast(0L)
        for (m in candidates) {
            val uid = inbox.getUID(m)
            if (uid > maxUid) maxUid = uid
        }

        // キーボードを出したときの 30 秒前から
        val since = OneTimeCodeStore.windowStart.takeIf { it != Long.MAX_VALUE } ?: return maxUid
        // 新しいものから。最初に見つかったコードを出す
        for (m in candidates.asReversed()) {
            val received = m.receivedDate?.time ?: continue
            if (received < since) break
            val text = (m.subject ?: "") + "\n" + (runCatching { textOf(m) }.getOrNull() ?: "").take(MAX_BODY)
            if (!OneTimeCode.hasKeyword(text)) continue
            OneTimeCodeStore.report(text, "gmail", "g:${inbox.getUID(m)}", received)
            return maxUid
        }
        return maxUid
    }

    /** 本文の文字。プレーンテキストがあればそれを、なければ HTML からタグを除いたもの */
    private fun textOf(part: Part): String? = when {
        part.isMimeType("text/plain") -> readBoundedText(part)
        part.isMimeType("text/html") -> readBoundedText(part)?.let(::stripHtml)
        part.isMimeType("multipart/*") -> {
            val mp = part.content as Multipart
            val parts = (0 until mp.count).map { mp.getBodyPart(it) }
            parts.firstOrNull { it.isMimeType("text/plain") }?.let(::textOf)
                ?: parts.firstNotNullOfOrNull { runCatching { textOf(it) }.getOrNull() }
        }
        part.isMimeType("message/rfc822") -> (part.content as? Message)?.let(::textOf)
        else -> null
    }

    /** MimePart の inputStream から上限バイト数（MAX_BODY * 4）だけ読み込む */
    internal fun readBoundedText(part: Part): String? {
        val charset = runCatching {
            ContentType(part.contentType).getParameter("charset")?.let { Charset.forName(it) }
        }.getOrNull() ?: Charsets.UTF_8
        val buf = ByteArray(MAX_BODY_BYTES)
        var total = 0
        part.inputStream.use { stream ->
            while (total < buf.size) {
                val n = stream.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
        }
        if (total == 0) return ""
        return String(buf, 0, total, charset)
    }

    private fun stripHtml(html: String): String {
        val noStyle = HTML_NOISE_REGEX.replace(html, " ")
        return Html.fromHtml(noStyle, Html.FROM_HTML_MODE_LEGACY).toString()
    }
}
