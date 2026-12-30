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
                for (loopModel in LoopModel.entries) {
                    try {
                        measureLoop(context, loopModel, n)
                    } catch (e: Throwable) {
                        Log.e(TAG, "loop ${loopModel.name} threads=$n failed", e)
                    }
                }
                try {
                    measure(context, gpuOnly, n)
                } catch (e: Throwable) {
                    Log.e(TAG, "gpu=$gpuOnly threads=$n failed", e)
                }
            }
            Log.i(TAG, "done")
        }
    }

    private fun measureLoop(context: Context, model: LoopModel, threads: Int) {
        val t0 = SystemClock.elapsedRealtime()
        val loop = ModelFiles.withAsset(context, model.assetName) { fd, offset, length ->
            NativeLoopConverter.loadFd(fd, offset, length, threads, ConversionEngine.N_CTX, true, intArrayOf(2, 2, 2), intArrayOf(4, 4, 4), model.omitEmptyLctx)
        } ?: NativeLoopConverter.load(ModelFiles.ensureLoopModel(context, model).absolutePath, threads, ConversionEngine.N_CTX, true, intArrayOf(2, 2, 2), intArrayOf(4, 4, 4), model.omitEmptyLctx)
        Log.i(TAG, "loop ${model.name} threads=$threads load ${SystemClock.elapsedRealtime() - t0}ms ok=${loop != 0L}")
        if (loop == 0L) return
        val dictFile = ModelFiles.ensureDictionary(context)
        val dict = if (dictFile != null) NativeConverter.dictLoad(dictFile.absolutePath) else 0L
        try {
            val variants = listOf("LOOP_BEAM4", "LOOP_GREEDY4", "LOOP_DICT_LITE_A4", "LOOP_DICT_LITE_HYP_A4", "LOOP_DICT_LITE_A0", "LOOP_PREFIX2")
            val totals = variants.associateWith { ArrayList<Long>() }
            val scores = FloatArray(16)
            repeat(6) { round ->
                for (reading in READINGS) {
                    val maxTokens = (reading.length * 2 + 8).coerceAtMost(64)
                    val fromDict: Array<String> = if (dict != 0L) NativeConverter.dictConvert(dict, reading, 6, null) ?: emptyArray() else emptyArray()
                    val dictHyp = fromDict.firstOrNull().orEmpty()
                    for (v in variants) {
                        NativeLoopConverter.resetContext(loop)
                        val s0 = SystemClock.elapsedRealtime()
                        when (v) {
                            "LOOP_BEAM4" -> NativeLoopConverter.generate(loop, CONTEXT, "", reading, hyp = "", isPrefix = false, beamSize = 4, maxTokens = maxTokens, scoresOut = scores)
                            "LOOP_GREEDY4" -> NativeLoopConverter.generate(loop, CONTEXT, "", reading, hyp = "", isPrefix = false, beamSize = 1, maxTokens = maxTokens, scoresOut = scores)
                            "LOOP_DICT_LITE_A4" -> NativeLoopConverter.refine(loop, CONTEXT, "", reading, hyp = "", drafts = if (fromDict.isEmpty()) null else fromDict, isPrefix = false, nAlternatives = 4, maxTokens = maxTokens, scoresOut = scores)
                            "LOOP_DICT_LITE_HYP_A4" -> NativeLoopConverter.refine(loop, CONTEXT, "", reading, hyp = dictHyp, drafts = if (fromDict.isEmpty()) null else fromDict, isPrefix = false, nAlternatives = 4, maxTokens = maxTokens, scoresOut = scores)
                            "LOOP_DICT_LITE_A0" -> NativeLoopConverter.refine(loop, CONTEXT, "", reading, hyp = dictHyp, drafts = if (fromDict.isEmpty()) null else fromDict, isPrefix = false, nAlternatives = 0, maxTokens = maxTokens, scoresOut = scores)
                            "LOOP_PREFIX2" -> NativeLoopConverter.generate(loop, CONTEXT, "", reading, hyp = "", isPrefix = true, beamSize = 1, maxTokens = maxTokens, scoresOut = scores)
                        }
                        val dt = SystemClock.elapsedRealtime() - s0
                        if (round > 0) totals.getValue(v) += dt
                    }
                }
            }
            for (v in variants) {
                val arr = totals.getValue(v).sorted()
                Log.i(TAG, "loop ${model.name} threads=$threads $v median ${arr[arr.size / 2]}ms max ${arr.last()}ms")
            }
        } finally {
            NativeLoopConverter.free(loop)
            if (dict != 0L) NativeConverter.dictFree(dict)
        }
    }

    private fun measure(context: Context, gpu: Boolean, threads: Int) {
        val layers = if (gpu) ConversionEngine.GPU_LAYERS else 0
        var t0 = SystemClock.elapsedRealtime()
        val seqMax = ConversionEngine.SEQ_MAX
        val nCtx = ConversionEngine.N_CTX
        val xs = NativeConverter.load(ModelFiles.ensure(context, ZenzModel.XSMALL).absolutePath, threads, seqMax, nCtx, layers)
        val small = NativeConverter.load(ModelFiles.ensure(context, ZenzModel.SMALL).absolutePath, threads, seqMax, nCtx, layers)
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
                            val cands = NativeConverter.generate(xs, "", CONTEXT, "", reading, "", "", "", 4, true, maxTokens, FloatArray(16)).orEmpty().toList()
                            (cands.take(1) + fromDict + cands.drop(1)).distinct()
                        } else {
                            fromDict
                        }
                        val t1 = SystemClock.elapsedRealtime()
                        val rewriter = if (v == "DICT_SMALL_LITE") small else xs
                        NativeConverter.refine(rewriter, small, "", CONTEXT, "", reading, "", "", "", drafts.toTypedArray(), maxTokens, 4, dict, 0.05f, 2f, FloatArray(16))
                        val t2 = SystemClock.elapsedRealtime()
                        // 1周目は準備運動
                        if (round > 0) {
                            draftMs.getValue(v) += t1 - t0
                            refineMs.getValue(v) += t2 - t1
                        }
                    }
                }
            }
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
