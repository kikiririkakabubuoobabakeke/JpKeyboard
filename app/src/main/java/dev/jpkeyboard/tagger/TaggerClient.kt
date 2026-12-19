package dev.jpkeyboard.tagger

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.jpkeyboard.agent.IntentCall

/**
 * IME 側からタガー・エージェントを使うためのクライアント。
 *
 * - bind は IME の onCreate で1回だけ。キーボードの表示/非表示では切らない
 * - 要求は非同期。timeoutMs を過ぎたら null で返し、サービス側の生成も止める
 * - サービスの生死で IME を落とさない。死んだら次の要求は即 null
 */
class TaggerClient(private val context: Context) {

    private val main = Handler(Looper.getMainLooper())
    private val pending = HashMap<Int, Pending>()
    private var nextRequestId = 1
    private var bound = false
    private val crashTimes = ArrayDeque<Long>()
    private var autoRestartStopped = false
    private var retryRunnable: Runnable? = null

    @Volatile private var service: ITaggerService? = null
    private var deathRecipient: IBinder.DeathRecipient? = null

    /** 結果は検証済みの JSON（失敗なら null） */
    private data class Pending(val timeout: Runnable, val onJson: (String?) -> Unit)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null) return
            val iface = ITaggerService.Stub.asInterface(binder)
            service = iface
            runCatching {
                val recipient = IBinder.DeathRecipient {
                    Log.w(TAG, "tagger binder died")
                    service = null
                }
                binder.linkToDeath(recipient, 0)
                deathRecipient = recipient
            }
            runCatching { iface.preload() }
                .onFailure { Log.w(TAG, "preload failed", it) }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }

        override fun onBindingDied(name: ComponentName?) {
            // プロセスが落ちた。unbind してから指数バックオフで再接続する（短時間に繰り返す場合は自動再起動を止める）
            Log.w(TAG, "tagger binding died")
            service = null
            if (bound) {
                runCatching { context.unbindService(this) }
                bound = false
            }
            failAllPending()
            scheduleReconnect()
        }
    }

    private fun pruneCrashes(now: Long) {
        while (crashTimes.isNotEmpty() && now - crashTimes.first() > CRASH_WINDOW_MS) {
            crashTimes.removeFirst()
        }
    }

    private fun scheduleReconnect() {
        val now = SystemClock.elapsedRealtime()
        pruneCrashes(now)
        crashTimes.addLast(now)
        retryRunnable?.let { main.removeCallbacks(it) }
        retryRunnable = null
        if (crashTimes.size >= MAX_CRASHES_IN_WINDOW) {
            autoRestartStopped = true
            Log.w(TAG, "tagger crashed ${crashTimes.size} times within 5m; auto-restart stopped")
            return
        }
        val delayMs = BACKOFF_MS[(crashTimes.size - 1).coerceIn(0, BACKOFF_MS.lastIndex)]
        Log.w(TAG, "restarting tagger in ${delayMs}ms (crash #${crashTimes.size})")
        val r = Runnable {
            retryRunnable = null
            if (!bound && !autoRestartStopped) bindInternal()
        }
        retryRunnable = r
        main.postDelayed(r, delayMs)
    }

    private fun failAllPending() {
        val dropped = synchronized(pending) {
            val copy = pending.values.toList()
            pending.clear()
            copy
        }
        for (p in dropped) {
            main.removeCallbacks(p.timeout)
            main.post { p.onJson(null) }
        }
    }

    private fun bindInternal() {
        if (bound) return
        bound = try {
            context.bindService(Intent(context, TaggerService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Log.w(TAG, "bind failed", e)
            false
        }
    }

    /** IME の onCreate で呼ぶ。二重 bind しない */
    fun start() {
        if (bound || retryRunnable != null) return
        if (autoRestartStopped) {
            val now = SystemClock.elapsedRealtime()
            pruneCrashes(now)
            if (crashTimes.size >= MAX_CRASHES_IN_WINDOW) return
            autoRestartStopped = false
        }
        bindInternal()
    }

    /** 明示的な再操作でクラッシュ停止状態を解除して再接続する */
    fun forceStart() {
        retryRunnable?.let { main.removeCallbacks(it) }
        retryRunnable = null
        crashTimes.clear()
        autoRestartStopped = false
        bindInternal()
    }

    val isBound: Boolean get() = bound

    fun stop() {
        retryRunnable?.let { main.removeCallbacks(it) }
        retryRunnable = null
        if (bound) {
            runCatching { context.unbindService(connection) }
            bound = false
        }
        val recipient = deathRecipient
        deathRecipient = null
        if (recipient != null) {
            runCatching { service?.asBinder()?.unlinkToDeath(recipient, 0) }
        }
        val svc = service
        service = null
        synchronized(pending) {
            for (id in pending.keys) runCatching { svc?.cancel(id) }
            for (p in pending.values) main.removeCallbacks(p.timeout)
            pending.clear()
        }
    }

    /** モデルが読み込み済みか。binder 呼び出しなので、失敗したら false */
    fun isReady(): Boolean = runCatching { service?.isReady == true }.getOrDefault(false)

    /** モデルの読み込みを促す。ダウンロード後に呼ぶと、未読み込みなら読み直す */
    fun preload() {
        runCatching { service?.preload() }
            .onFailure { Log.w(TAG, "preload failed", it) }
    }

    /** 指定した要求だけを取り消す。結果は届かない */
    fun cancel(requestId: Int) {
        runCatching { service?.cancel(requestId) }
        val p = synchronized(pending) { pending.remove(requestId) }
        if (p != null) main.removeCallbacks(p.timeout)
    }

    /**
     * タグを作る。結果はメインスレッドの onResult に1回だけ届く。
     * サービス未接続・モデル未準備・タイムアウト・JSON 不正は null。
     */
    fun analyze(
        leftContext: String,
        reading: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        onResult: (TaggerTags?) -> Unit,
    ): Int? = start(timeoutMs, onResult = { json -> onResult(json?.let { TaggerTags.parseJson(it) }) }) { svc, id, cb ->
        svc.analyze(id, leftContext, reading, cb)
    }

    /**
     * エージェントに文章を直させる。結果は検証済みのツール呼び出し。
     * タイムアウト・JSON 不正・知らないツールは null。
     */
    fun command(
        text: String,
        timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        onResult: (IntentCall?) -> Unit,
    ): Int? = start(timeoutMs, onResult = { json -> onResult(json?.let { IntentCall.parse(it) }) }) { svc, id, cb ->
        svc.intent(id, text, cb)
    }

    /** 認証コードを取り出させる。モデルが読み込まれていない・見つからない・タイムアウトは null */
    fun oneTimeCode(
        text: String,
        timeoutMs: Long = DEFAULT_CODE_TIMEOUT_MS,
        onResult: (String?) -> Unit,
    ): Int? = start(
        timeoutMs,
        onResult = { json -> onResult(json?.let { runCatching { org.json.JSONObject(it).getString("code") }.getOrNull() }) },
    ) { svc, id, cb -> svc.oneTimeCode(id, text, cb) }

    /** 絵文字・顔文字・記号を探す言葉を考えさせる。モデルがない・タイムアウトは null */
    fun symbolWords(
        query: String,
        timeoutMs: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        onResult: (List<String>?) -> Unit,
    ): Int? = start(
        timeoutMs,
        onResult = { json ->
            onResult(json?.let { j -> runCatching { org.json.JSONObject(j).getJSONArray("words").let { a -> List(a.length()) { a.getString(it) } } }.getOrNull() })
        },
    ) { svc, id, cb -> svc.symbolWords(id, query, cb) }

    private fun start(
        timeoutMs: Long,
        onResult: (String?) -> Unit,
        invoke: (ITaggerService, Int, ITaggerCallback) -> Unit,
    ): Int? {
        val svc = service ?: run {
            onResult(null)
            return null
        }
        val id = nextRequestId++
        val callback = object : ITaggerCallback.Stub() {
            override fun onResult(requestId: Int, json: String?) {
                if (requestId != id) return
                main.post { finish(id, json) }
            }

            override fun onError(requestId: Int, message: String?) {
                main.post { finish(id, null) }
            }
        }
        val timeout = Runnable {
            finish(id, null)
            runCatching { service?.cancel(id) }
        }
        synchronized(pending) { pending[id] = Pending(timeout, onResult) }
        main.postDelayed(timeout, timeoutMs)
        try {
            invoke(svc, id, callback)
        } catch (e: Exception) {
            Log.w(TAG, "request failed", e)
            finish(id, null)
            return null
        }
        return id
    }

    private fun finish(id: Int, json: String?) {
        val p = synchronized(pending) { pending.remove(id) } ?: return
        main.removeCallbacks(p.timeout)
        p.onJson(json)
    }

    companion object {
        private const val TAG = "JpKbd.TaggerClient"

        /** タグ生成のタイムアウト。実機で生成時間を見て調整する */
        const val DEFAULT_TIMEOUT_MS = 3500L

        /** エージェントは明示操作なので、少し長めに待つ */
        const val DEFAULT_COMMAND_TIMEOUT_MS = 10_000L

        /** 認証コードはルールの結果を先に出しているので、待てるだけ待つ */
        const val DEFAULT_CODE_TIMEOUT_MS = 8_000L

        /** クラッシュ回数を数える時間窓（5分） */
        private const val CRASH_WINDOW_MS = 5 * 60 * 1000L

        /** 時間窓内にこの回数以上クラッシュしたら自動再起動を停止する */
        private const val MAX_CRASHES_IN_WINDOW = 3

        /** onBindingDied 後の指数バックオフ（ms） */
        private val BACKOFF_MS = longArrayOf(5_000L, 15_000L, 45_000L)
    }
}
