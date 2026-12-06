package dev.jpkeyboard.otp

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * いちばん新しい認証コードを、届いてから少しの間だけメモリーに持つ。ファイルには書かない。
 * 通知を読むサービスとキーボードは同じプロセスなので、ここを通して受け渡す。
 */
object OneTimeCodeStore {

    /** 届いてからこの時間を過ぎたコードは出さない */
    const val LIFETIME_MS = 5 * 60 * 1000L

    /**
     * キーボードを出したとき、この時間前までに届いていた知らせを見る（それより前のものは拾わない）。
     * 残り続けている通知の更新や、前に届いた SMS の読み直しで、古いコードを拾わないため
     */
    const val LOOKBACK_MS = 30 * 1000L

    /** キーボードを出してから、この時間は SMS・メール・通知の新着を見続ける（閉じても） */
    const val WATCH_MS = 3 * 60 * 1000L

    data class Code(val code: String, val source: String, val receivedAt: Long, val key: String, val sentAt: Long)

    /** 見る範囲の始め（端末の時計の時刻）。キーボードを出したときの [LOOKBACK_MS] 前 */
    @Volatile var windowStart = Long.MAX_VALUE
        private set
    /** 新着を見る終わり（端末の時計の時刻）。キーボードを出したときの [WATCH_MS] 後 */
    @Volatile var watchUntil = 0L
        private set

    /** 見ていないあいだに届いた知らせ。キーボードを出したときに、見る範囲に入るものだけ読み直す */
    private class Pending(val text: String, val source: String, val key: String, val sentAt: Long)
    private val pending = ArrayList<Pending>()

    private val main = Handler(Looper.getMainLooper())
    private var latest: Code? = null
    /** 使った・閉じたコード。同じ SMS を読み直しても、もう出さない */
    private val dismissed = LinkedHashSet<String>()
    private val listeners = LinkedHashSet<() -> Unit>()
    /** LFM3 に聞いた知らせ */
    private val asked = LinkedHashSet<String>()

    /**
     * LFM3 にコードを聞く。IME が LFM3 を読み込んでいる間だけ置く（読み込まれていなければ null を返す）。
     * 答えはメインスレッドで done に渡す
     */
    @Volatile var refiner: ((text: String, done: (String?) -> Unit) -> Unit)? = null

    /**
     * 届いた文を見る。まずルールで取り出してすぐ出し、LFM3 が動いていれば聞き直す。
     * LFM3 の答え（英字まじりのコードも拾える）が返ってきたら、同じ知らせのコードを置き換える
     */
    fun report(text: String, source: String, key: String, sentAt: Long = System.currentTimeMillis()) {
        if (!OneTimeCode.hasKeyword(text)) return
        val now = System.currentTimeMillis()
        // 見ていないあいだ（キーボードを出してから 3 分より後）に届いたものは、次にキーボードを出したときまで取っておく
        if (now > watchUntil) {
            synchronized(pending) {
                pending.removeAll { now - it.sentAt > LOOKBACK_MS }
                pending += Pending(text, source, key, sentAt)
                while (pending.size > 10) pending.removeAt(0)
            }
            return
        }
        // 見る範囲より前に届いたものは拾わない（届いた時刻は知らせ・SMS・メールそれぞれの時刻。端末の時計の時刻）
        if (sentAt < windowStart) return
        val age = now - sentAt
        OneTimeCode.extract(text)?.let { offer(it, source, key, age = age, sentAt = sentAt) }
        main.post {
            val ask = refiner ?: return@post
            // キーボードを出すたびに同じ SMS を読み直すので、同じ知らせは 1 度だけ聞く
            if (!asked.add(key)) return@post
            while (asked.size > 100) asked.remove(asked.first())
            ask(text) { code -> if (code != null) offer(code, source, key, replace = true, age = age, sentAt = sentAt) }
        }
    }

    /**
     * キーボードを出した。見ていなかったなら、見る範囲を [LOOKBACK_MS] 前からにして、そこから [WATCH_MS] 後まで見る
     * （見ている途中に出し直したときは、範囲の始めはそのまま、終わりだけ延ばす）。範囲より前のコードは捨てる
     */
    fun open() {
        val now = System.currentTimeMillis()
        if (now > watchUntil) windowStart = now - LOOKBACK_MS
        watchUntil = now + WATCH_MS
        val start = windowStart
        main.post {
            if ((latest?.sentAt ?: Long.MAX_VALUE) < start) {
                latest = null
                listeners.forEach { it() }
            }
        }
        val replay = synchronized(pending) { pending.filter { it.sentAt >= start }.also { pending.clear() } }
        replay.forEach { report(it.text, it.source, it.key, it.sentAt) }
    }

    /**
     * 新しいコードを置く。key は同じ知らせを 2 度出さないためのもの（通知のキーや SMS の id）。
     * replace なら、同じ知らせから先に出したコードを置き換える（届いた時刻は変えない）
     */
    fun offer(code: String, source: String, key: String, replace: Boolean = false, age: Long = 0, sentAt: Long = System.currentTimeMillis()) = main.post {
        // 通知と SMS の両方から同じコードが来ることがあるので、コードの値でも見分ける
        if (key in dismissed || code in dismissed || latest?.code == code) return@post
        val prev = latest
        latest = if (replace && prev?.key == key) {
            prev.copy(code = code)
        } else {
            Code(code, source, SystemClock.elapsedRealtime() - age.coerceAtLeast(0), key, sentAt)
        }
        listeners.forEach { it() }
    }

    /** まだ使えるコード。古ければ null */
    fun current(): Code? {
        val c = latest ?: return null
        if (SystemClock.elapsedRealtime() - c.receivedAt > LIFETIME_MS) {
            latest = null
            return null
        }
        return c
    }

    /** 使った・閉じた：もう出さない */
    fun dismiss() {
        val c = latest ?: return
        dismissed += c.key
        dismissed += c.code
        while (dismissed.size > 100) dismissed.remove(dismissed.first())
        latest = null
        listeners.forEach { it() }
    }

    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }
}
