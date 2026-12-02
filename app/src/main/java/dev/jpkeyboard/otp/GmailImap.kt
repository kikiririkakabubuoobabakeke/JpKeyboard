package dev.jpkeyboard.otp

import android.os.SystemClock
import android.text.Html
import android.util.Log
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import java.util.Properties
import javax.mail.AuthenticationFailedException
import javax.mail.FetchProfile
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.UIDFolder

/**
 * Gmail の受信トレイを IMAP（アプリパスワード）で見て、届いたばかりのメールから認証コードを拾う。
 *
 * キーボードを出したら接続し、しばらく（WATCH_MS）は数秒おきに新着を確かめる。コードを頼んでから
 * メールが届くまでの間もキーボードを出しっぱなしにしていることが多いので、出した瞬間だけでは足りない。
 * メールの中身は記録せず、見つけたコードだけを OneTimeCodeStore に渡す。
 */
object GmailImap {

    data class Account(val address: String, val password: String)

    private const val HOST = "imap.gmail.com"
    /** キーボードを最後に出してから、この間は新着を見続ける */
    private const val WATCH_MS = 3 * 60 * 1000L
    private const val POLL_MS = 5_000L
    /** 新着を見るときにさかのぼる通数 */
    private const val RECENT = 10
    /** 本文はこの長さまでしか見ない（フッターの住所や電話番号を拾いにくくする） */
    private const val MAX_BODY = 3000
    private const val TAG = "JpKbd.Imap"

    @Volatile private var watchUntil = 0L
    @Volatile private var worker: Thread? = null
    /** 止めるたびに増やす。止めたあとも少し動いている前の見張りを、新しい見張りと取り違えないため */
    @Volatile private var generation = 0
    private var workerGeneration = -1

    /** 接続を確かめる。だめなら利用者に見せる理由 */
    fun check(account: Account): String? = try {
        connect(account).close()
        null
    } catch (e: AuthenticationFailedException) {
        "ログインできませんでした。メールアドレスとアプリパスワードを確かめてください"
    } catch (e: Exception) {
        "接続できませんでした（${e.javaClass.simpleName}）"
    }

    /** キーボードを出した：見張りを始める（もう動いていれば延ばす） */
    @Synchronized
    fun watch(account: Account) {
        watchUntil = SystemClock.elapsedRealtime() + WATCH_MS
        if (worker?.isAlive == true && workerGeneration == generation) return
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
        generation++
        worker?.interrupt()
    }

    private fun connect(account: Account): IMAPStore {
        val props = Properties().apply {
            put("mail.imaps.ssl.checkserveridentity", "true")
            put("mail.imaps.connectiontimeout", "10000")
            put("mail.imaps.timeout", "15000")
        }
        val store = Session.getInstance(props).getStore("imaps") as IMAPStore
        store.connect(HOST, 993, account.address, account.password)
        return store
    }

    private fun run(account: Account, gen: Int) {
        var store: IMAPStore? = null
        try {
            store = connect(account)
            val inbox = store.getFolder("INBOX") as IMAPFolder
            inbox.open(Folder.READ_ONLY)
            var seen = 0
            while (gen == generation && SystemClock.elapsedRealtime() < watchUntil && !Thread.currentThread().isInterrupted) {
                // NOOP で新着を知らせてもらう
                inbox.doCommand { p -> p.simpleCommand("NOOP", null); null }
                val count = inbox.messageCount
                if (count != seen) {
                    scan(inbox, maxOf(seen + 1, count - RECENT + 1), count)
                    seen = count
                }
                Thread.sleep(POLL_MS)
            }
        } catch (_: InterruptedException) {
        } catch (e: Exception) {
            // 中身は出さない。種類だけ
            Log.w(TAG, "imap stopped: ${e.javaClass.simpleName}")
        } finally {
            runCatching { store?.close() }
        }
    }

    private fun scan(inbox: IMAPFolder, from: Int, to: Int) {
        if (from > to || to < 1) return
        val messages = inbox.getMessages(maxOf(from, 1), to)
        inbox.fetch(messages, FetchProfile().apply { add(FetchProfile.Item.ENVELOPE); add(UIDFolder.FetchProfileItem.UID) })
        val since = System.currentTimeMillis() - OneTimeCodeStore.LIFETIME_MS
        // 新しいものから。最初に見つかったコードを出す
        for (m in messages.reversed()) {
            val received = m.receivedDate?.time ?: continue
            if (received < since) break
            val text = (m.subject ?: "") + "\n" + (runCatching { textOf(m) }.getOrNull() ?: "").take(MAX_BODY)
            if (!OneTimeCode.hasKeyword(text)) continue
            OneTimeCodeStore.report(text, "gmail", "g:${inbox.getUID(m)}", received)
            return
        }
    }

    /** 本文の文字。プレーンテキストがあればそれを、なければ HTML からタグを除いたもの */
    private fun textOf(part: Part): String? = when {
        part.isMimeType("text/plain") -> part.content as? String
        part.isMimeType("text/html") -> (part.content as? String)?.let(::stripHtml)
        part.isMimeType("multipart/*") -> {
            val mp = part.content as Multipart
            val parts = (0 until mp.count).map { mp.getBodyPart(it) }
            parts.firstOrNull { it.isMimeType("text/plain") }?.let(::textOf)
                ?: parts.firstNotNullOfOrNull { runCatching { textOf(it) }.getOrNull() }
        }
        part.isMimeType("message/rfc822") -> (part.content as? Message)?.let(::textOf)
        else -> null
    }

    private fun stripHtml(html: String): String {
        val noStyle = html.replace(Regex("(?is)<(style|script|head)[^>]*>.*?</\\1>"), " ")
        return Html.fromHtml(noStyle, Html.FROM_HTML_MODE_LEGACY).toString()
    }
}
