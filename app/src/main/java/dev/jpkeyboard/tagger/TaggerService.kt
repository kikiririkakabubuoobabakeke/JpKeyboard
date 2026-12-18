package dev.jpkeyboard.tagger

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.jpkeyboard.agent.IntentCall
import dev.jpkeyboard.engine.NativeConverter
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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
    private val handleLock = Any()
    private val activeRequest = AtomicReference<PendingRequest?>(null)
    @Volatile private var handle = 0L
    @Volatile private var loading = false
    @Volatile private var busy = false
    @Volatile private var destroyed = false
    @Volatile private var memoryUnsupported = false

    private class PendingRequest(val id: Int, val callback: ITaggerCallback) {
        private val finished = AtomicBoolean(false)

        fun result(json: String) {
            if (!finished.compareAndSet(false, true)) return
            try {
                callback.onResult(id, json)
            } catch (e: Exception) {
                Log.w(TAG, "callback failed", e)
            }
        }

        fun error(message: String) {
            if (!finished.compareAndSet(false, true)) return
            try {
                callback.onError(id, message)
            } catch (e: Exception) {
                Log.w(TAG, "error callback failed", e)
            }
        }
    }

    private fun enqueueRequest(requestId: Int, callback: ITaggerCallback, task: (PendingRequest) -> Unit) {
        val req = PendingRequest(requestId, callback)
        if (destroyed) {
            req.error("destroyed")
            return
        }
        latestRequest.set(requestId)
        // 古い要求を飛ばす際に即座に cancelled を通知して、クライアント側の pending に残留させない
        val prev = activeRequest.getAndSet(req)
        if (prev != null && prev.id != requestId) {
            prev.error("cancelled")
        }
        // 走っている生成があれば止める（同じモデルの推論は1本だけ）
        cancelActiveHandle()
        try {
            worker.execute { task(req) }
        } catch (_: Exception) {
            activeRequest.compareAndSet(req, null)
            req.error("cancelled")
        }
    }

    private val binder = object : ITaggerService.Stub() {
        override fun preload() {
            loadModel()
        }

        override fun isReady(): Boolean = handle != 0L

        override fun analyze(requestId: Int, leftContext: String, reading: String, callback: ITaggerCallback) {
            enqueueRequest(requestId, callback) { req -> runAnalysis(req, leftContext, reading) }
        }

        override fun intent(requestId: Int, command: String, callback: ITaggerCallback) {
            enqueueRequest(requestId, callback) { req -> runIntent(req, command) }
        }

        override fun oneTimeCode(requestId: Int, text: String, callback: ITaggerCallback) {
            enqueueRequest(requestId, callback) { req -> runOneTimeCode(req, text) }
        }

        override fun symbolWords(requestId: Int, query: String, callback: ITaggerCallback) {
            enqueueRequest(requestId, callback) { req -> runSymbolWords(req, query) }
        }

        override fun cancel(requestId: Int) {
            if (latestRequest.get() != requestId) return
            latestRequest.incrementAndGet()
            val cur = activeRequest.get()
            if (cur != null && cur.id == requestId && activeRequest.compareAndSet(cur, null)) {
                cur.error("cancelled")
            }
            cancelActiveHandle()
        }
    }

    override fun onCreate() {
        super.onCreate()
        loadModel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            -> unloadModel(force = true)
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                if (!busy) unloadModel(force = false)
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        latestRequest.incrementAndGet()
        activeRequest.getAndSet(null)?.error("cancelled")
        // メインスレッドでは cancel のみ行い、実際の NativeConverter.free は worker 上で直列実行して
        // 推論タスクとの UAF およびメインスレッドでの m->mutex デッドロックを防ぐ
        cancelActiveHandle()
        runCatching {
            worker.execute {
                freeHandleOnWorker()
            }
        }
        worker.shutdown()
        super.onDestroy()
    }

    private fun cancelActiveHandle() {
        synchronized(handleLock) {
            val h = handle
            if (h != 0L) NativeConverter.cancel(h)
        }
    }

    /** 必ず worker スレッドから呼ぶこと */
    private fun freeHandleOnWorker() {
        val h = synchronized(handleLock) {
            val cur = handle
            handle = 0L
            cur
        }
        if (h != 0L) NativeConverter.free(h)
    }

    private fun unloadModel(force: Boolean) {
        if (handle == 0L || destroyed) return
        if (force) {
            latestRequest.incrementAndGet()
            activeRequest.getAndSet(null)?.error("cancelled")
            cancelActiveHandle()
        }
        runCatching {
            worker.execute {
                if (!force && busy) return@execute
                if (handle == 0L) return@execute
                Log.i(TAG, "unloading LFM3 due to memory trim (force=$force)")
                freeHandleOnWorker()
            }
        }
    }

    private fun hasEnoughMemory(): Boolean {
        if (memoryUnsupported) return false
        val am = getSystemService(ActivityManager::class.java) ?: return false
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        if (info.totalMem < MIN_TOTAL_MEM_BYTES) {
            memoryUnsupported = true
            Log.w(TAG, "LFM3 disabled: totalMem=${info.totalMem / (1024 * 1024)}MB < ${MIN_TOTAL_MEM_BYTES / (1024 * 1024)}MB")
            return false
        }
        if (info.lowMemory || info.availMem < MIN_AVAIL_MEM_BYTES) {
            Log.w(TAG, "LFM3 load skipped: lowMemory=${info.lowMemory} availMem=${info.availMem / (1024 * 1024)}MB")
            return false
        }
        return true
    }

    private fun loadModel() {
        if (destroyed || handle != 0L || loading || memoryUnsupported) return
        if (!hasEnoughMemory()) return
        loading = true
        try {
            worker.execute {
                try {
                    if (destroyed || handle != 0L) return@execute
                    if (!hasEnoughMemory()) return@execute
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
                    synchronized(handleLock) {
                        if (destroyed) {
                            NativeConverter.free(h)
                            return@execute
                        }
                        handle = h
                    }
                    Log.i(TAG, "loaded LFM3 in ${SystemClock.elapsedRealtime() - started}ms (${file.length() / (1024 * 1024)}MB)")
                } catch (e: Exception) {
                    Log.e(TAG, "LFM3 load failed", e)
                } finally {
                    loading = false
                }
            }
        } catch (_: Exception) {
            loading = false
        }
    }

    private fun runGenerate(h: Long, prompt: String, maxTokens: Int, label: String): String? {
        busy = true
        return try {
            NativeConverter.generateRaw(h, prompt, maxTokens)
        } catch (e: Exception) {
            Log.e(TAG, "$label generateRaw failed", e)
            null
        } finally {
            busy = false
        }
    }

    private fun runAnalysis(req: PendingRequest, leftContext: String, reading: String) {
        try {
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            val h = handle
            if (h == 0L) {
                loadModel()
                req.error("not ready")
                return
            }
            val prompt = TaggerPrompt.build(leftContext, reading)
            val started = SystemClock.elapsedRealtime()
            val raw = runGenerate(h, prompt, MAX_TOKENS, "tag")
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            if (raw == null) {
                req.error("generation failed")
                return
            }
            val clean = Lfm3Prompt.stripThinking(raw)
            val tags = TaggerTags.parseModelJson(clean)
            val ms = SystemClock.elapsedRealtime() - started
            if (tags == null) {
                Log.d(TAG, "tag rejected ${ms}ms len=${raw.length}")
                req.error("invalid JSON")
                return
            }
            Log.d(TAG, "tag ok ${ms}ms confidence=${tags.confidence} style=${tags.style} len=${raw.length}")
            req.result(tags.toJson())
        } finally {
            activeRequest.compareAndSet(req, null)
        }
    }

    private fun runIntent(req: PendingRequest, command: String) {
        try {
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            val h = handle
            if (h == 0L) {
                loadModel()
                req.error("not ready")
                return
            }
            if (command.isBlank() || command.length > IntentPrompt.MAX_COMMAND_CHARS) {
                req.error("invalid command")
                return
            }
            val prompt = IntentPrompt.build(command)
            val started = SystemClock.elapsedRealtime()
            val raw = runGenerate(h, prompt, MAX_INTENT_TOKENS, "intent")
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            if (raw == null) {
                req.error("generation failed")
                return
            }
            val call = IntentCall.parse(raw)
            val ms = SystemClock.elapsedRealtime() - started
            if (call == null) {
                Log.d(TAG, "intent rejected ${ms}ms len=${raw.length}")
                req.error("invalid intent")
                return
            }
            val action = when (call) {
                is IntentCall.External -> call.action.name
                is IntentCall.Calendar -> "calendar"
                is IntentCall.None -> "none"
            }
            Log.d(TAG, "intent ok ${ms}ms action=$action")
            req.result(call.toJson())
        } finally {
            activeRequest.compareAndSet(req, null)
        }
    }

    /** 認証コードの取り出し。モデルが読み込まれていなければ読み込まずに諦める（IME 側はルールの結果を使う） */
    private fun runOneTimeCode(req: PendingRequest, text: String) {
        try {
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            val h = handle
            if (h == 0L) {
                req.error("not ready")
                return
            }
            val started = SystemClock.elapsedRealtime()
            val raw = runGenerate(h, OneTimeCodePrompt.build(text), MAX_CODE_TOKENS, "code")
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            val code = raw?.let { OneTimeCodePrompt.parse(it, text) }
            // コードも本文も記録しない。見つかったかと時間だけ
            Log.d(TAG, "code ${if (code != null) "found" else "none"} ${SystemClock.elapsedRealtime() - started}ms")
            if (code == null) {
                req.error("no code")
                return
            }
            req.result(org.json.JSONObject().put("code", code).toString())
        } finally {
            activeRequest.compareAndSet(req, null)
        }
    }

    /** 絵文字・顔文字・記号を探す言葉を考える。モデルがまだなら読み込みを始めて諦める（IME 側は打った言葉だけで探す） */
    private fun runSymbolWords(req: PendingRequest, query: String) {
        try {
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            val h = handle
            if (h == 0L) {
                loadModel()
                req.error("not ready")
                return
            }
            val started = SystemClock.elapsedRealtime()
            val raw = runGenerate(h, SymbolSearchPrompt.build(query), MAX_SYMBOL_TOKENS, "symbol")
            if (destroyed || latestRequest.get() != req.id) {
                req.error("cancelled")
                return
            }
            val words = raw?.let { SymbolSearchPrompt.parse(it) }.orEmpty()
            Log.d(TAG, "symbol words ${words.size} ${SystemClock.elapsedRealtime() - started}ms")
            if (words.isEmpty()) {
                req.error("no words")
                return
            }
            req.result(org.json.JSONObject().put("words", org.json.JSONArray(words)).toString())
        } finally {
            activeRequest.compareAndSet(req, null)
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
        /** seq 0: 可変推論用、seq 1: LFM3 固定 system プロンプト KV/再帰状態キャッシュ用 */
        private const val SEQ_MAX = 2
        private const val N_CTX = 768
        private const val MAX_TOKENS = 80
        private const val MAX_INTENT_TOKENS = 96
        private const val MAX_CODE_TOKENS = 32
        private const val MAX_SYMBOL_TOKENS = 96
        /** 総 RAM 8GB 未満の端末では LFM3（約 1.4GB）を無効化する（8GB 端末の実効報告値 7.3〜7.6GB を考慮） */
        private const val MIN_TOTAL_MEM_BYTES = 7_000_000_000L
        /** ロード開始時に必要な空きメモリ下限 */
        private const val MIN_AVAIL_MEM_BYTES = 1_800_000_000L
    }
}
