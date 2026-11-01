package dev.jpkeyboard.tagger

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.TextView
import dev.jpkeyboard.engine.NativeConverter
import java.io.File
import java.util.concurrent.Executors

/**
 * デバッグ専用。adb push した LFM3 を読み、タガーのプロンプトで1回生成する。
 *
 *   adb push LFM3.gguf /sdcard/Android/data/dev.jpkeyboard.dev/files/lfm3-1.7b-q4_k_m.gguf
 *   adb shell am start -n dev.jpkeyboard.dev/dev.jpkeyboard.tagger.TaggerProbeActivity
 */
class TaggerProbeActivity : Activity() {

    private val worker = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val view = TextView(this).apply {
            textSize = 13f
            setPadding(32, 32, 32, 32)
            text = "LFM3 を読み込み中…"
        }
        setContentView(view)
        worker.execute {
            val out = StringBuilder()
            var handle = 0L
            try {
                val file = File(getExternalFilesDir(null), MODEL)
                out.append("model: ${file.absolutePath}\n")
                out.append("size: ${file.length() / (1024 * 1024)} MB\n")
                if (!file.isFile) {
                    out.append("モデルがありません。adb push してください。")
                    return@execute
                }
                val t0 = SystemClock.elapsedRealtime()
                handle = NativeConverter.loadRaw(file.absolutePath, 6, 1, 768, 0)
                out.append("load: ${SystemClock.elapsedRealtime() - t0}ms handle=$handle\n\n")
                if (handle == 0L) {
                    out.append("読み込みに失敗しました。logcat を見てください。")
                    return@execute
                }
                val prompt = TaggerPrompt.build(
                    "お世話になっております。明日の会議の資料を送ります。",
                    "かくにんしてください",
                )
                val t1 = SystemClock.elapsedRealtime()
                val raw = NativeConverter.generateRaw(handle, prompt, 96)
                val ms = SystemClock.elapsedRealtime() - t1
                out.append("generate: ${ms}ms\n\nraw:\n")
                out.append(raw ?: "(null)")
                out.append("\n\nthinking を除去:\n")
                val clean = raw?.let { Lfm3Prompt.stripThinking(it) } ?: ""
                out.append(clean)
                out.append("\n\nJSON:\n")
                out.append(Lfm3Prompt.extractJsonObject(clean) ?: "(なし)")
                out.append("\n\nタグ:\n")
                out.append(TaggerTags.parseModelJson(clean)?.toJson() ?: "(不採用)")
            } catch (e: Exception) {
                out.append("\n例外: $e")
                Log.e("JpKbd.TaggerProbe", "probe failed", e)
            } finally {
                if (handle != 0L) NativeConverter.free(handle)
                val result = out.toString()
                Log.i("JpKbd.TaggerProbe", result)
                runOnUiThread { view.text = result }
            }
        }
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private companion object {
        const val MODEL = "lfm3-1.7b-q4_k_m.gguf"
    }
}
