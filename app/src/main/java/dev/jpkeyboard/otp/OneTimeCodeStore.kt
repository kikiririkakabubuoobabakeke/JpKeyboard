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
     * 届いた時刻（送られた時刻）からこの時間より古い知らせのコードは拾わない。
     * 残り続けている通知が更新されたときや、前に届いた SMS を読み直したときに、古いコードを拾わないため
     */
    const val MAX_AGE_MS = 3 * 60 * 1000L

    /**
     * LFM3 に読ませるのは、届いてからこの時間以内の知らせだけ（それより古いものはルールで取り出すだけ）。
     * 打とうとしているコードは、たいていいま届いたものなので、古い知らせで LFM3 を動かさない
     */
    const val LFM_MAX_AGE_MS = 30 * 1000L

    data class Code(val code: String, val source: String, val receivedAt: Long, val key: String)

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
        // 古い知らせは拾わない（届いた時刻は知らせ・SMS・メールそれぞれの時刻。端末の時計の時刻）
        val age = System.currentTimeMillis() - sentAt
        if (age > MAX_AGE_MS) return
        if (!OneTimeCode.hasKeyword(text)) return
        OneTimeCode.extract(text)?.let { offer(it, source, key, age = age) }
        if (age > LFM_MAX_AGE_MS) return
        main.post {
            val ask = refiner ?: return@post
            // キーボードを出すたびに同じ SMS を読み直すので、同じ知らせは 1 度だけ聞く
            if (!asked.add(key)) return@post
            while (asked.size > 100) asked.remove(asked.first())
            ask(text) { code -> if (code != null) offer(code, source, key, replace = true, age = age) }
        }
    }

    /**
     * 新しいコードを置く。key は同じ知らせを 2 度出さないためのもの（通知のキーや SMS の id）。
     * replace なら、同じ知らせから先に出したコードを置き換える（届いた時刻は変えない）
     */
    fun offer(code: String, source: String, key: String, replace: Boolean = false, age: Long = 0) = main.post {
        // 通知と SMS の両方から同じコードが来ることがあるので、コードの値でも見分ける
        if (key in dismissed || code in dismissed || latest?.code == code) return@post
        val prev = latest
        latest = if (replace && prev?.key == key) {
            prev.copy(code = code)
        } else {
            Code(code, source, SystemClock.elapsedRealtime() - age.coerceAtLeast(0), key)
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
