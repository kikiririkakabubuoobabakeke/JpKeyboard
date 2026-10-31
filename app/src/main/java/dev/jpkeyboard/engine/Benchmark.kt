package dev.jpkeyboard.engine

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlin.concurrent.thread

/**
 * 実機で CPU と GPU（Vulkan）の速さを比べる。結果は adb logcat -s JpKbd.Bench に出る。
 *
 *   adb shell am start -n <アプリID>/dev.jpkeyboard.settings.SettingsActivity --ez bench true
 *
 * キーボードとは別にモデルを読み込むので、メモリを余分に使う。測るときだけ使う。
 */
internal object Benchmark {
    private const val TAG = "JpKbd.Bench"

    private val READINGS = listOf(
        "きょうはいしゃにいく", "あしたのかいぎのしりょうをおくります", "ありがとうございます",
        "でんしゃがおくれているのですこしおそくなります", "おつかれさまです", "たいせいよくさんかい",
        "らいしゅうのきんようびはあいていますか", "かくにんしてごれんらくします",
    )
    private const val CONTEXT = "お世話になっております。先日の件ですが、"

    /**
     * @param env GPU の機能を個別に止める環境変数（「名前=値;名前=値」）。相性の悪い機能を探すときに使う（--es bench_env ...）
     * @param gpuOnly CPU ではなく GPU で測る（--ez bench_gpu_only true）
     * @param threads 試すスレッド数（--es bench_threads 2,4,6）
     */
    fun run(context: Context, env: String? = null, gpuOnly: Boolean = false, threads: List<Int> = listOf(4)) {
        thread(name = "JpKbd.Bench") {
            for (pair in env.orEmpty().split(';')) {
                val kv = pair.split('=', limit = 2)
                if (kv.size == 2) NativeConverter.setEnv(kv[0], kv[1])
            }
            Log.i(TAG, "env=${env.orEmpty()}")
            // GPU は Vulkan を組み込んだビルドで、--ez bench_gpu_only true を付けたときだけ測る
            for (n in threads) {
                try {
                    measure(context, gpuOnly, n)
                } catch (e: Throwable) {
                    Log.e(TAG, "gpu=$gpuOnly threads=$n failed", e)
                }
            }
            Log.i(TAG, "done")
        }
    }

    /** 予測変換のモデルを比べるときの、左文脈と打ちかけの読み（アプリで文節ごとに確定しながら打つ形） */
    private val PREDICT_INPUTS = listOf(
        "今日はいい" to "てん", "" to "はいけ", "お疲れ様です。明日の会議の" to "しりょ", "" to "こうい",
        "昨日の夜は" to "りょう", "" to "しんじゅくぎょ", "" to "ありが", "来週の" to "きんよ",
    )

    /**
     * 予測変換のモデルの速さを、今のモデル（ZenzModel.PREDICT）と比べる。other は学習前のモデルでもよい
     * （学習前は語の終わりで止まらないので、書く文字数を 3 と 6 に固定して測る）。結果は JpKbd.Bench に出る
     */
    fun runPredict(context: Context, other: java.io.File, threads: Int) {
        thread(name = "JpKbd.Bench") {
            try {
                var t0 = SystemClock.elapsedRealtime()
                val current = NativeConverter.load(ModelFiles.ensure(context, ZenzModel.PREDICT).absolutePath, threads, 16, 1024, 0)
                val t1 = SystemClock.elapsedRealtime()
                // zenz-v2.5-medium は f16 の KV キャッシュで計算が壊れるので、比べる側だけ f32 にして読み込む
                NativeConverter.setEnv("JPCONV_KV_F32", "1")
                val big = NativeConverter.load(other.absolutePath, threads, 16, 1024, 0)
                NativeConverter.setEnv("JPCONV_KV_F32", "")
                Log.i(TAG, "predict-bench load current ${t1 - t0}ms other ${SystemClock.elapsedRealtime() - t1}ms ok=${current != 0L && big != 0L} (${other.name} ${other.length() / 1_000_000}MB)")
                if (current == 0L || big == 0L) return@thread
                fun bench(name: String, handle: Long, maxChars: Int) {
                    val ms = ArrayList<Long>()
                    val samples = ArrayList<String>()
                    repeat(6) { round ->
                        for ((left, reading) in PREDICT_INPUTS) {
                            t0 = SystemClock.elapsedRealtime()
                            val words = NativeConverter.predictWords(
                                handle, "", left, "", reading, emptyArray(), 2, maxChars, FloatArray(2), FloatArray(1),
                            ).orEmpty()
                            if (round > 0) ms += SystemClock.elapsedRealtime() - t0
                            if (round == 0) samples += "$reading→${words.joinToString("/")}"
                        }
                    }
                    ms.sort()
                    Log.i(TAG, "predict-bench $name max=$maxChars median ${ms[ms.size / 2]}ms p90 ${ms[ms.size * 9 / 10]}ms max ${ms.last()}ms")
                    Log.i(TAG, "predict-bench $name samples ${samples.joinToString(" ")}")
                }
                // 同じ条件（KV キャッシュ f32・flash attention なし）にしたときの今のモデルも測り、条件の差による遅れを切り分ける
                NativeConverter.setEnv("JPCONV_KV_F32", "1")
                val currentF32 = NativeConverter.load(ModelFiles.ensure(context, ZenzModel.PREDICT).absolutePath, threads, 16, 1024, 0)
                NativeConverter.setEnv("JPCONV_KV_F32", "")
                if (currentF32 != 0L) {
                    bench("current-kvf32", currentF32, 3)
                    bench("current-kvf32", currentF32, 6)
                    NativeConverter.free(currentF32)
                }
                bench("current", current, 10)
                bench("current", current, 3)
                bench("current", current, 6)
                bench(other.nameWithoutExtension, big, 3)
                bench(other.nameWithoutExtension, big, 6)
                NativeConverter.free(current)
                NativeConverter.free(big)
            } catch (e: Throwable) {
                Log.e(TAG, "predict-bench failed", e)
            }
            Log.i(TAG, "predict-bench done")
        }
    }

    private fun measure(context: Context, gpu: Boolean, threads: Int) {
        val layers = if (gpu) ConversionEngine.GPU_LAYERS else 0
        var t0 = SystemClock.elapsedRealtime()
        val xs = NativeConverter.load(ModelFiles.ensure(context, ZenzModel.XSMALL).absolutePath, threads, 16, 1024, layers)
        val small = NativeConverter.load(ModelFiles.ensure(context, ZenzModel.SMALL).absolutePath, threads, 16, 1024, layers)
        Log.i(TAG, "gpu=$gpu load ${SystemClock.elapsedRealtime() - t0}ms ok=${xs != 0L && small != 0L}")
        if (xs == 0L || small == 0L) return
        val dictFile = ModelFiles.ensureDictionary(context)
        val dict = if (dictFile != null) NativeConverter.dictLoad(dictFile.absolutePath) else 0L
        try {
            // 設定画面の「変換の構成」の3つ。下書き（打つたびに出す候補）と確かめ直しの時間を別に測る
            val variants = listOf("XSMALL_SMALL", "DICT_SMALL", "DICT_SMALL_LITE")
            val draftMs = variants.associateWith { ArrayList<Long>() }
            val refineMs = variants.associateWith { ArrayList<Long>() }
            repeat(6) { round ->
                for (reading in READINGS) {
                    val maxTokens = (reading.length * 2 + 8).coerceAtMost(64)
                    for (v in variants) {
                        t0 = SystemClock.elapsedRealtime()
                        val fromDict = if (dict != 0L) NativeConverter.dictConvert(dict, reading, 3, null).orEmpty().toList() else emptyList()
                        val drafts = if (v == "XSMALL_SMALL") {
                            val cands = NativeConverter.generate(xs, "", CONTEXT, "", reading, 4, true, maxTokens, FloatArray(16)).orEmpty().toList()
                            (cands.take(1) + fromDict + cands.drop(1)).distinct()
                        } else {
                            fromDict
                        }
                        val t1 = SystemClock.elapsedRealtime()
                        val rewriter = if (v == "DICT_SMALL_LITE") small else xs
                        NativeConverter.refine(rewriter, small, "", CONTEXT, "", reading, drafts.toTypedArray(), maxTokens, 4, dict, 0.05f, 2f, FloatArray(16))
                        val t2 = SystemClock.elapsedRealtime()
                        // 1周目は準備運動
                        if (round > 0) {
                            draftMs.getValue(v) += t1 - t0
                            refineMs.getValue(v) += t2 - t1
                        }
                    }
                }
            }
            // 予測変換：打ちかけ（読みの6割）を確かめ直したあとに、続きを予想して2つ変換する（アプリと同じ流れ）
            val predictMs = ArrayList<Long>()
            // 語までは専用のモデル（アプリと同じ）
            val predictor = NativeConverter.load(ModelFiles.ensure(context, ZenzModel.PREDICT).absolutePath, threads, 16, 1024, layers)
            repeat(4) { round ->
                for (whole in READINGS) {
                    val reading = whole.take((whole.length * 0.6).toInt().coerceAtLeast(2))
                    val maxTokens = (reading.length * 2 + 8).coerceAtMost(64)
                    val fromDict = if (dict != 0L) NativeConverter.dictConvert(dict, reading, 3, null) ?: emptyArray<String>() else emptyArray<String>()
                    val refined = NativeConverter.refine(xs, small, "", CONTEXT, "", reading, fromDict, maxTokens, 4, dict, 0.05f, 2f, FloatArray(16))
                    t0 = SystemClock.elapsedRealtime()
                    val more = NativeConverter.predictReading(small, "", CONTEXT, "", reading, emptyArray(), 8, null).orEmpty()
                    val outs = ArrayList<String>()
                    if (more.isNotEmpty()) {
                        val full = reading + more
                        val end = (if (dict != 0L) NativeConverter.dictWordEnd(dict, full, reading.length, IntArray(0), FloatArray(0)) else full.length).coerceIn(reading.length, full.length)
                        var phraseEnd = full.length
                        if (dict != 0L && more.length >= 8) {
                            phraseEnd = NativeConverter.dictLastClauseEnd(dict, full).coerceAtLeast(end)
                        }
                        // アプリと同じく、続きまで → 語まで の順に、すでにある結果を下書きにして変換する
                        var hint = refined?.firstOrNull().orEmpty()
                        val word = if (predictor != 0L) {
                            NativeConverter.predictReading(predictor, "", CONTEXT, "", reading, emptyArray(), 10, null)
                                ?.takeIf { it.isNotEmpty() }?.let { reading + it }
                        } else {
                            full.take(end)
                        }
                        for (r in listOfNotNull(full.take(phraseEnd), word).distinct()) {
                            NativeConverter.convertWithHint(small, "", CONTEXT, "", r, hint, 64)?.let { outs.add(0, it); hint = it }
                        }
                    }
                    if (round > 0) predictMs += SystemClock.elapsedRealtime() - t0
                    if (round == 0) Log.i(TAG, "predict sample: ${reading.length}文字 → $outs")
                }
            }
            if (predictor != 0L) NativeConverter.free(predictor)
            predictMs.sort()
            Log.i(TAG, "gpu=$gpu threads=$threads predict median ${predictMs[predictMs.size / 2]}ms max ${predictMs.last()}ms")
            for (v in variants) {
                val d = draftMs.getValue(v).sorted()
                val r = refineMs.getValue(v).sorted()
                val total = draftMs.getValue(v).zip(refineMs.getValue(v)) { a, b -> a + b }.sorted()
                Log.i(TAG, "gpu=$gpu threads=$threads $v draft median ${d[d.size / 2]}ms / refine median ${r[r.size / 2]}ms max ${r.last()}ms / total median ${total[total.size / 2]}ms")
            }
        } finally {
            NativeConverter.free(xs)
            NativeConverter.free(small)
            if (dict != 0L) NativeConverter.dictFree(dict)
        }
    }
}
