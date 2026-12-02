package dev.jpkeyboard.tagger

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.jpkeyboard.agent.IntentCall
import dev.jpkeyboard.engine.NativeConverter
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * LFM3 を常駐させるタガー。`android:process=":tagger"` で IME 本体から隔離する。
 *
 * - モデルは初回の bind でバックグラウンド読み込みする（キーボードは待たせない）
 * - analyze は最新の要求だけを処理し、古い生成は jpconv_cancel で止める
 * - 出力は必ず [Lfm3Prompt.stripThinking] を通し、思考を JSON として読まない
 * - 失敗・タイムアウト時は IME 側がタグなしで変換を続ける
 */
class TaggerService : Service() {

    /**
     * LFM3 を動かすスレッド。優先度を少し下げておく（[WORKER_NICE]）。
     * LFM3 も変換（zenz）も6本のスレッドで計算するので、同時に走るとコアを取り合う（8コアの端末で、8本で計算すると
     * 変換が10倍以上遅くなった）。タグ作りは打鍵で止めているが、認証コードの取り出しとエージェントのコマンドは
     * 打っている最中にも走る。優先度を下げておくと、重なったときだけ変換が優先され、重なっていなければ速さは変わらない。
     * 計算用のスレッドは llama.cpp が推論のたびにこのスレッドから作るので、ここで決めた優先度を引き継ぐ
     */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(WORKER_NICE)
            r.run()
        }, "JpKbd.Tagger")
    }
    private val latestRequest = AtomicInteger(0)
    @Volatile private var handle = 0L
    @Volatile private var loading = false
    @Volatile private var destroyed = false

    private val binder = object : ITaggerService.Stub() {
        override fun preload() {
            loadModel()
        }

        override fun isReady(): Boolean = handle != 0L

        override fun analyze(requestId: Int, leftContext: String, reading: String, callback: ITaggerCallback) {
            latestRequest.set(requestId)
            // 走っている生成があれば止める（同じモデルの推論は1本だけ）
            val h = handle
            if (h != 0L) NativeConverter.cancel(h)
            worker.execute { runAnalysis(requestId, leftContext, reading, callback) }
        }

        override fun intent(requestId: Int, command: String, callback: ITaggerCallback) {
            latestRequest.set(requestId)
            val h = handle
            if (h != 0L) NativeConverter.cancel(h)
            worker.execute { runIntent(requestId, command, callback) }
        }

        override fun oneTimeCode(requestId: Int, text: String, callback: ITaggerCallback) {
            latestRequest.set(requestId)
            val h = handle
            if (h != 0L) NativeConverter.cancel(h)
            worker.execute { runOneTimeCode(requestId, text, callback) }
        }

        override fun symbolWords(requestId: Int, query: String, callback: ITaggerCallback) {
            latestRequest.set(requestId)
            val h = handle
            if (h != 0L) NativeConverter.cancel(h)
            worker.execute { runSymbolWords(requestId, query, callback) }
        }

        override fun cancel(requestId: Int) {
            if (latestRequest.get() != requestId) return
            latestRequest.incrementAndGet()
            val h = handle
            if (h != 0L) NativeConverter.cancel(h)
        }
    }

    override fun onCreate() {
        super.onCreate()
        loadModel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        destroyed = true
        latestRequest.incrementAndGet()
        val h = handle
        handle = 0
        if (h != 0L) {
            NativeConverter.cancel(h)
            NativeConverter.free(h)
        }
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun loadModel() {
        if (handle != 0L || loading) return
        loading = true
        worker.execute {
            try {
                if (destroyed) return@execute
                val file = resolveModelFile()
                if (file == null) {
                    Log.w(TAG, "LFM3 model not found")
                    return@execute
                }
                val started = SystemClock.elapsedRealtime()
                val h = NativeConverter.loadRaw(
                    file.absolutePath,
                    THREADS,
                    SEQ_MAX,
                    N_CTX,
                    0,
                )
                if (destroyed) {
                    if (h != 0L) NativeConverter.free(h)
                    return@execute
                }
                if (h == 0L) {
                    Log.e(TAG, "failed to load LFM3: ${file.name}")
                    return@execute
                }
                handle = h
                Log.i(TAG, "loaded LFM3 in ${SystemClock.elapsedRealtime() - started}ms (${file.length() / (1024 * 1024)}MB)")
            } catch (e: Exception) {
                Log.e(TAG, "LFM3 load failed", e)
            } finally {
                loading = false
            }
        }
    }

    private fun runAnalysis(requestId: Int, leftContext: String, reading: String, callback: ITaggerCallback) {
        if (latestRequest.get() != requestId) return
        val h = handle
        if (h == 0L) {
            loadModel()
            error(callback, requestId, "not ready")
            return
        }
        val prompt = TaggerPrompt.build(leftContext, reading)
        val started = SystemClock.elapsedRealtime()
        val raw = try {
            NativeConverter.generateRaw(h, prompt, MAX_TOKENS)
        } catch (e: Exception) {
            Log.e(TAG, "generateRaw failed", e)
            null
        }
        if (latestRequest.get() != requestId) return
        if (raw == null) {
            error(callback, requestId, "generation failed")
            return
        }
        val clean = Lfm3Prompt.stripThinking(raw)
        val tags = TaggerTags.parseModelJson(clean)
        val ms = SystemClock.elapsedRealtime() - started
        if (tags == null) {
            Log.d(TAG, "tag rejected ${ms}ms len=${raw.length}")
            error(callback, requestId, "invalid JSON")
            return
        }
        Log.d(TAG, "tag ok ${ms}ms confidence=${tags.confidence} style=${tags.style} len=${raw.length}")
        try {
            callback.onResult(requestId, tags.toJson())
        } catch (e: Exception) {
            Log.w(TAG, "callback failed", e)
        }
    }

    private fun runIntent(requestId: Int, command: String, callback: ITaggerCallback) {
        if (latestRequest.get() != requestId) return
        val h = handle
        if (h == 0L) {
            loadModel()
            error(callback, requestId, "not ready")
            return
        }
        if (command.isBlank() || command.length > IntentPrompt.MAX_COMMAND_CHARS) {
            error(callback, requestId, "invalid command")
            return
        }
        val prompt = IntentPrompt.build(command)
        val started = SystemClock.elapsedRealtime()
        val raw = try {
            NativeConverter.generateRaw(h, prompt, MAX_INTENT_TOKENS)
        } catch (e: Exception) {
            Log.e(TAG, "intent generateRaw failed", e)
            null
        }
        if (latestRequest.get() != requestId) return
        if (raw == null) {
            error(callback, requestId, "generation failed")
            return
        }
        val call = IntentCall.parse(raw)
        val ms = SystemClock.elapsedRealtime() - started
        if (call == null) {
            Log.d(TAG, "intent rejected ${ms}ms len=${raw.length}")
            error(callback, requestId, "invalid intent")
            return
        }
        val action = when (call) {
            is IntentCall.External -> call.action.name
            is IntentCall.Calendar -> "calendar"
            is IntentCall.None -> "none"
        }
        Log.d(TAG, "intent ok ${ms}ms action=$action")
        try {
            callback.onResult(requestId, call.toJson())
        } catch (e: Exception) {
            Log.w(TAG, "intent callback failed", e)
        }
    }

    /** 認証コードの取り出し。モデルが読み込まれていなければ読み込まずに諦める（IME 側はルールの結果を使う） */
    private fun runOneTimeCode(requestId: Int, text: String, callback: ITaggerCallback) {
        if (latestRequest.get() != requestId) return
        val h = handle
        if (h == 0L) {
            error(callback, requestId, "not ready")
            return
        }
        val started = SystemClock.elapsedRealtime()
        val raw = try {
            NativeConverter.generateRaw(h, OneTimeCodePrompt.build(text), MAX_CODE_TOKENS)
        } catch (e: Exception) {
            Log.e(TAG, "code generateRaw failed", e)
            null
        }
        if (latestRequest.get() != requestId) return
        val code = raw?.let { OneTimeCodePrompt.parse(it, text) }
        // コードも本文も記録しない。見つかったかと時間だけ
        Log.d(TAG, "code ${if (code != null) "found" else "none"} ${SystemClock.elapsedRealtime() - started}ms")
        if (code == null) {
            error(callback, requestId, "no code")
            return
        }
        try {
            callback.onResult(requestId, org.json.JSONObject().put("code", code).toString())
        } catch (e: Exception) {
            Log.w(TAG, "code callback failed", e)
        }
    }

    /** 絵文字・顔文字・記号を探す言葉を考える。モデルがまだなら読み込みを始めて諦める（IME 側は打った言葉だけで探す） */
    private fun runSymbolWords(requestId: Int, query: String, callback: ITaggerCallback) {
        if (latestRequest.get() != requestId) return
        val h = handle
        if (h == 0L) {
            loadModel()
            error(callback, requestId, "not ready")
            return
        }
        val started = SystemClock.elapsedRealtime()
        val raw = try {
            NativeConverter.generateRaw(h, SymbolSearchPrompt.build(query), MAX_SYMBOL_TOKENS)
        } catch (e: Exception) {
            Log.e(TAG, "symbol generateRaw failed", e)
            null
        }
        if (latestRequest.get() != requestId) return
        val words = raw?.let { SymbolSearchPrompt.parse(it) }.orEmpty()
        Log.d(TAG, "symbol words ${words.size} ${SystemClock.elapsedRealtime() - started}ms")
        if (words.isEmpty()) {
            error(callback, requestId, "no words")
            return
        }
        try {
            callback.onResult(requestId, org.json.JSONObject().put("words", org.json.JSONArray(words)).toString())
        } catch (e: Exception) {
            Log.w(TAG, "symbol callback failed", e)
        }
    }

    private fun error(callback: ITaggerCallback, requestId: Int, message: String) {
        try {
            callback.onError(requestId, message)
        } catch (e: Exception) {
            Log.w(TAG, "error callback failed", e)
        }
    }

    /** 内部領域、なければデバッグ用に adb push した外部領域 */
    private fun resolveModelFile(): File? = Lfm3Model.find(this)

    companion object {
        private const val TAG = "JpKbd.Tagger"
        private const val THREADS = 6
        /**
         * LFM3 のスレッドの nice 値。0（ふつう）より低く、10（バックグラウンド。使えるコアまで制限される）よりは高くする
         */
        private const val WORKER_NICE = 5
        private const val SEQ_MAX = 1
        private const val N_CTX = 768
        private const val MAX_TOKENS = 80
        private const val MAX_INTENT_TOKENS = 96
        private const val MAX_CODE_TOKENS = 32
        private const val MAX_SYMBOL_TOKENS = 96
    }
}
