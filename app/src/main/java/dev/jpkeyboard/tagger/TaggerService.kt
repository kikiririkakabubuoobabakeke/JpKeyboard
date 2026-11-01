package dev.jpkeyboard.tagger

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import dev.jpkeyboard.engine.NativeConverter
import org.json.JSONObject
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

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "JpKbd.Tagger") }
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

        override fun agent(requestId: Int, instruction: String, text: String, callback: ITaggerCallback) {
            latestRequest.set(requestId)
            val h = handle
            if (h != 0L) NativeConverter.cancel(h)
            worker.execute { runAgent(requestId, instruction, text, callback) }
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

    private fun runAgent(requestId: Int, instruction: String, text: String, callback: ITaggerCallback) {
        if (latestRequest.get() != requestId) return
        val h = handle
        if (h == 0L) {
            loadModel()
            error(callback, requestId, "not ready")
            return
        }
        if (text.length > AgentPrompt.MAX_TARGET_CHARS) {
            error(callback, requestId, "target too long")
            return
        }
        val prompt = AgentPrompt.build(instruction, text)
        val maxTokens = (text.length * 2 + 24).coerceIn(48, MAX_AGENT_TOKENS)
        val started = SystemClock.elapsedRealtime()
        val raw = try {
            NativeConverter.generateRaw(h, prompt, maxTokens)
        } catch (e: Exception) {
            Log.e(TAG, "agent generateRaw failed", e)
            null
        }
        if (latestRequest.get() != requestId) return
        if (raw == null) {
            error(callback, requestId, "generation failed")
            return
        }
        val rewritten = AgentPrompt.cleanOutput(raw)
        val ms = SystemClock.elapsedRealtime() - started
        val maxOutput = (text.length * 3 + 20).coerceIn(40, AgentPrompt.MAX_OUTPUT_CHARS)
        if (rewritten.length > maxOutput || AgentPrompt.looksRepetitive(rewritten)) {
            Log.d(TAG, "agent rejected ${ms}ms len=${rewritten.length} max=$maxOutput")
            error(callback, requestId, "invalid output")
            return
        }
        if (rewritten.isBlank()) {
            val finish = Lfm3ToolCall(Lfm3ToolCall.FINISH, JSONObject().put("message", "変更しません"))
            Log.d(TAG, "agent finish ${ms}ms")
            try {
                callback.onResult(requestId, finish.toJson())
            } catch (e: Exception) {
                Log.w(TAG, "agent callback failed", e)
            }
            return
        }
        val call = Lfm3ToolCall(Lfm3ToolCall.REPLACE_TEXT, JSONObject().put("text", rewritten))
        Log.d(TAG, "agent ok ${ms}ms tool=${call.tool} len=${rewritten.length}")
        try {
            callback.onResult(requestId, call.toJson())
        } catch (e: Exception) {
            Log.w(TAG, "agent callback failed", e)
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
        private const val SEQ_MAX = 1
        private const val N_CTX = 768
        private const val MAX_TOKENS = 80
        private const val MAX_AGENT_TOKENS = 192
    }
}
