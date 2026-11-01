package dev.jpkeyboard.tagger

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.TextView

/**
 * デバッグ専用。IME と同じ経路（bind → AIDL → :tagger プロセス）でタグを作る。
 *
 *   adb shell am start -n dev.jpkeyboard.dev/dev.jpkeyboard.tagger.TaggerServiceProbeActivity
 */
class TaggerServiceProbeActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var client: TaggerClient
    private lateinit var view: TextView
    private val startedAt = SystemClock.elapsedRealtime()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // ロック中でも adb から検証できるようにする（デバッグ専用）
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        view = TextView(this).apply {
            textSize = 13f
            setPadding(32, 32, 32, 32)
            text = "タガーサービスを待っています…"
        }
        setContentView(view)
        client = TaggerClient(this)
        client.start()
        waitForReady(0)
    }

    private fun waitForReady(attempt: Int) {
        if (client.isReady()) {
            analyze()
            return
        }
        if (attempt >= 60) {
            finishWith("タガーが準備できませんでした（30秒）")
            return
        }
        handler.postDelayed({ waitForReady(attempt + 1) }, 500)
    }

    private fun analyze() {
        view.text = "タグを生成中…"
        val t0 = SystemClock.elapsedRealtime()
        val id = client.analyze(
            "お世話になっております。明日の会議の資料を送ります。",
            "かくにんしてください",
            timeoutMs = 10_000,
        ) { tags ->
            val ms = SystemClock.elapsedRealtime() - t0
            val tagText = if (tags == null) "タグなし（${ms}ms）" else "タグ（${ms}ms）\n${tags.toJson()}"
            view.text = "$tagText\n\nエージェントを実行中…"
            analyzeAgent()
        }
        if (id == null) finishWith("analyze を開始できませんでした")
    }

    private fun analyzeAgent() {
        val t0 = SystemClock.elapsedRealtime()
        client.agent(
            "敬語にしてください。",
            "明日の会議、行けません。",
            timeoutMs = 15_000,
        ) { call ->
            val ms = SystemClock.elapsedRealtime() - t0
            val agentText = if (call == null) "ツール呼び出しなし（${ms}ms）" else "ツール（${ms}ms）\n${call.toJson()}"
            finishWith("${view.text}\n\n$agentText")
        }
    }

    private fun finishWith(message: String) {
        Log.i(TAG, "total=${SystemClock.elapsedRealtime() - startedAt}ms $message")
        view.text = message
        client.stop()
    }

    override fun onDestroy() {
        client.stop()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private companion object {
        const val TAG = "JpKbd.TaggerServiceProbe"
    }
}
