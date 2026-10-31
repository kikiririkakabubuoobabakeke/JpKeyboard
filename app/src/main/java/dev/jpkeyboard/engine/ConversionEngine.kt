package dev.jpkeyboard.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.jpkeyboard.input.CharForms
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 打鍵中の流れ（仕様「モデル構成」）：
 * 1. 打つたびに候補を出す役（xsmall）を走らせ、すぐに候補を出す
 * 2. 指が少し止まったら（[rerankDelayMs]）、採点する役（small）で確かめ直す。
 *    xsmall の候補を下書きにして、small が食い違った位置から書き直す（azooKey の Zenzai と同じ流れ）。
 *    small が迷った位置からは別候補も作る。結果は small の確率の高い順に並ぶ
 * 3. 新しい打鍵が来たら、走っている推論はすぐ打ち切る
 *
 * 推論は専用の1本のスレッドで直列に行う。結果はメインスレッドに返す。
 * 入力の中身はログに出さない（時間と文字数だけ）。
 */
class ConversionEngine(private val context: Context) {

    data class Result(
        val reading: String,
        val candidates: List<String>,
        /** 採点役で確かめ直した後の結果なら true */
        val reranked: Boolean,
        /** 予測変換（打ちかけの読みの続きを予想して変換したもの）。候補の前に出す。確かめ直しのあとに届く */
        val predictions: List<String> = emptyList(),
    )

    var rerankDelayMs: Long = 100
    /**
     * 推論に使うスレッドの数。Galaxy S25 Edge で測ると、8（全コア）は極端に遅く（候補出しが10倍以上）、2 以下は 4 の約2倍かかる。
     * 4〜6 は本体の温まり具合による差のほうが大きいが、6 が最も安定して速かった
     * （温まった状態の確かめ直しが 4 で約78ms、6 で約53ms）。発熱と電池への影響は測っていない
     */
    var threads: Int = 6
    /** 確かめ直しのときに、辞書だけで変換した候補も small に見せる（zenz が知らない固有名詞などを拾う） */
    @Volatile var useDictionary: Boolean = true

    /**
     * GPU（Vulkan）で推論する。Vulkan を組み込んでいないビルドでは CPU のまま。変えたら [prepare] で読み込み直す。
     * 設定画面には出していない：Galaxy S25 Edge（Adreno 830）では、zenz の配布モデル（Q5_K_M）に含まれる Q6_K の重みの
     * シェーダーをドライバが作れず、最初の計算で落ちる
     */
    @Volatile var useGpu: Boolean = false

    /**
     * 打ち間違い（濁点・半濁点・小書きの付け忘れ）を直した候補も出す。辞書が同梱されているときだけ働く。
     * 直す根拠が強ければ1位に、弱ければ2番目に出す
     */
    @Volatile var typoCorrection: Boolean = true

    /**
     * 予測変換。確かめ直しのあと確かめ直したモデルに（確かめ直さない構成なら、指が止まったら下書きのモデルに）
     * 読みの続きを予想させ、「語の終わりまで」と「続きまで」の2つを出す
     * （予測は Mac で1回 30〜40ms。確かめ直しのあとに走るので、普通の候補は遅れない）
     */
    @Volatile var prediction: Boolean = true

    /**
     * 予測変換に使うモデル。PREDICT（small を語の残りの予測用に学習したもの）か MEDIUM（zenz-v2.5-medium、学習前）。
     * 変えたら [prepare] で読み込み直す
     */
    @Volatile var predictModel: ZenzModel = ZenzModel.PREDICT

    /** 登録した語（読み（ひらがな）と語）。入れ替えると次の変換から使われる */
    var userWords: List<Pair<String, String>> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            worker.execute { applyUserWords(value) }
        }

    @Volatile var isReady: Boolean = false
        private set

    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "JpKbd.Engine") }
    private val main = Handler(Looper.getMainLooper())
    private val latest = AtomicLong(0)
    private val handles = ConcurrentHashMap<ZenzModel, Long>()
    @Volatile private var config: EngineConfig = EngineConfig.DEFAULT
    /** 辞書のハンドル。同梱されていない・読めないときは 0 のまま */
    @Volatile private var dictionary: Long = 0
    private var dictionaryTried = false
    private var loadedWithGpu = false
    private var hasSystemDictionary = false

    /** 構成を切り替え、必要なモデルを読み込む。初回はモデルの書き出しがあるので時間がかかる。 */
    fun prepare(newConfig: EngineConfig) {
        worker.execute {
            // 予測変換を使うなら、予測のモデルも読み込む
            val needed = newConfig.models + listOfNotNull(predictModel.takeIf { prediction })
            val gpu = useGpu
            if (needed == handles.keys && gpu == loadedWithGpu && newConfig == config && isReady) return@execute
            isReady = false
            for ((model, h) in handles) {
                // GPU を使うかどうかが変わったら、全部読み込み直す
                if (model !in needed || gpu != loadedWithGpu) {
                    handles.remove(model)
                    NativeConverter.free(h)
                }
            }
            try {
                for (model in needed) {
                    if (handles.containsKey(model)) continue
                    val t0 = SystemClock.elapsedRealtime()
                    val file = ModelFiles.ensure(context, model)
                    if (model.kvF32) NativeConverter.setEnv("JPCONV_KV_F32", "1")
                    val nCtx = if (model.nCtx > 0) model.nCtx else N_CTX
                    val h = NativeConverter.load(file.absolutePath, threads, SEQ_MAX, nCtx, if (gpu) GPU_LAYERS else 0)
                    if (model.kvF32) NativeConverter.setEnv("JPCONV_KV_F32", "")
                    check(h != 0L) { "failed to load ${model.name}" }
                    handles[model] = h
                    Log.i(TAG, "loaded ${model.name} in ${SystemClock.elapsedRealtime() - t0}ms gpu=$gpu")
                }
                loadedWithGpu = gpu
                config = newConfig
                isReady = true
            } catch (e: Exception) {
                Log.e(TAG, "prepare failed", e)
            }
            // 辞書はなくても変換できるので、モデルの準備ができてから読む
            if (!dictionaryTried) {
                dictionaryTried = true
                val t0 = SystemClock.elapsedRealtime()
                val file = ModelFiles.ensureDictionary(context)
                hasSystemDictionary = file != null
                // 辞書が同梱されていなくても、登録した語は使えるよう空の辞書を作る
                dictionary = NativeConverter.dictLoad(file?.absolutePath ?: "")
                applyUserWords(userWords)
                Log.i(TAG, "dictionary ${if (hasSystemDictionary) "loaded" else "not bundled"} in ${SystemClock.elapsedRealtime() - t0}ms")
            }
        }
    }

    /**
     * 候補を求める。前の要求はすぐ打ち切る。結果は onResult に最大2回（下書きと確かめ直し後）届く。
     * 打ち切られた要求の結果は届かない。
     */
    fun request(
        reading: String,
        leftContext: String,
        rightContext: String = "",
        branches: Int = BRANCHES,
        predict: Boolean = true,
        dictionaryFirst: Boolean = false,
        onResult: (Result) -> Unit,
    ) {
        val id = cancel()
        val requestedAt = SystemClock.elapsedRealtime()
        worker.execute {
            if (latest.get() != id) return@execute
            val cfg = config
            val maxTokens = (reading.length * 2 + 8).coerceAtMost(64)
            val dict = dictionary
            val systemDict = useDictionary && hasSystemDictionary
            // 辞書の候補（辞書の点数の高い順）。下書きにも、候補の後ろに並べるのにも使う
            val dictScores = FloatArray(DICTIONARY_LISTED)
            val draftWithDict = cfg.drafter == Drafter.DICTIONARY && hasSystemDictionary
            val allFromDict = if (dict != 0L && (systemDict || draftWithDict || userWords.isNotEmpty())) {
                NativeConverter.dictConvert(dict, reading, DICTIONARY_LISTED, dictScores)?.toList().orEmpty()
            } else {
                emptyList()
            }

            val t0 = SystemClock.elapsedRealtime()
            val draftModel = cfg.drafter.model
            val modelCands: List<String> = if (draftModel != null) {
                val gen = handles[draftModel] ?: return@execute
                val scores = FloatArray(MAX_CANDIDATES)
                val raw = NativeConverter.generate(
                    gen, "", leftContext, rightContext, reading,
                    branches, true, maxTokens, scores,
                ) ?: return@execute
                // 先頭よりはるかに確率の低い候補（崩れた文字列になりやすい）は出さない
                val best = if (raw.isEmpty()) 0f else scores.take(raw.size).max()
                raw.filterIndexed { i, _ -> scores[i] >= best - DROP_MARGIN }
            } else {
                emptyList()
            }
            val listedDict = if (allFromDict.isNotEmpty()) dictListed(allFromDict, dictScores) else emptyList()
            // ライブ変換の最初の文節は、辞書のN-bestを候補の土台にする。モデル候補は補助。
            val useDictFirst = dictionaryFirst && listedDict.isNotEmpty()
            val cands: List<String> = when {
                useDictFirst -> listedDict.take(DICTIONARY_FIRST_CANDIDATES)
                modelCands.isNotEmpty() -> modelCands
                else -> listedDict.ifEmpty { listOf(reading) }
            }
            val genMs = SystemClock.elapsedRealtime() - t0
            if (latest.get() != id) return@execute
            Log.d(TAG, "draft ${cfg.drafter.name} ${genMs}ms len=${reading.length} ctx=${leftContext.length} right=${rightContext.length} branches=$branches n=${cands.size} dictFirst=$useDictFirst")
            deliver(id, Result(reading, cands, reranked = false), onResult)

            val wait = rerankDelayMs - (SystemClock.elapsedRealtime() - requestedAt)
            val verifierModel = cfg.verifier
            if (verifierModel == null) {
                // 確かめ直さない構成でも、指が止まったら下書きのモデルで予測変換を出す（辞書だけの下書きなら出さない）
                val drafter = draftModel?.let { handles[it] }
                if (drafter != null && predict && prediction && reading.length >= MIN_PREDICT_CHARS) {
                    worker.schedule({
                        if (latest.get() != id) return@schedule
                        val predictions = predictions(id, drafter, dict, reading, leftContext, rightContext, maxTokens, cands)
                        if (predictions.isNotEmpty() && latest.get() == id) {
                            deliver(id, Result(reading, cands, reranked = true, predictions = predictions), onResult)
                        }
                    }, wait.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                }
                return@execute
            }
            // 下書きが0件でも確かめ直す（1文字の助詞などは xsmall が終端を出さず、候補が出ないことがある）
            val scorer = handles[verifierModel] ?: return@execute
            val rewriter = handles[cfg.rewriter] ?: scorer
            worker.schedule({
                if (latest.get() != id) return@schedule
                val t1 = SystemClock.elapsedRealtime()
                val refinedScores = FloatArray(MAX_CANDIDATES)
                // 確かめ直しに渡せる数には限りがあるので、辞書の候補は上位だけ、モデルの下書きの1位のすぐ後ろに入れる
                // 辞書を使わない設定でも、登録した語があれば辞書の変換（登録した語が入る）は通す
                val fromDict = if (systemDict || draftWithDict || userWords.isNotEmpty()) {
                    allFromDict.take(if (useDictFirst) DICTIONARY_FIRST_CANDIDATES else DICTIONARY_CANDIDATES)
                } else {
                    emptyList()
                }
                val drafts = if (useDictFirst) {
                    // 辞書のN-bestを先に、モデル候補は語彙の補助として後ろに足す
                    (fromDict + modelCands.take(DICTIONARY_FIRST_MODEL)).distinct().toTypedArray()
                } else if (draftModel != null) {
                    (cands.take(1) + fromDict + cands.drop(1)).distinct().toTypedArray()
                } else {
                    fromDict.toTypedArray()
                }
                val refined = NativeConverter.refine(
                    rewriter, scorer, "", leftContext, rightContext, reading,
                    drafts, maxTokens, ALTERNATIVES,
                    if (fromDict.isEmpty()) 0L else dict,
                    if (systemDict) DICTIONARY_WEIGHT else 0f, USER_WORD_BONUS, refinedScores,
                ) ?: return@schedule
                Log.d(TAG, "refine ${verifierModel.name} rewrite=${cfg.rewriter.name} ${SystemClock.elapsedRealtime() - t1}ms drafts=${drafts.size} dict=${fromDict.size} n=${refined.size}")
                if (refined.isEmpty()) return@schedule
                // 結果は確率の高い順。先頭よりはるかに確率の低い候補は出さない
                val top = refinedScores[0]
                var kept = refined.filterIndexed { i, _ -> refinedScores[i] >= top - DROP_MARGIN }
                if (typoCorrection && systemDict) {
                    kept = withTypoCorrection(id, kept, rewriter, scorer, dict, reading, leftContext, rightContext, maxTokens)
                    if (latest.get() != id) return@schedule
                }
                // 同じ読みの語を選べるよう、辞書の候補の残りを後ろに並べる（順位は変えない）。
                // 辞書の1位から点数が離れたものは、文字の区切りを誤った崩れた候補が多いので出さない
                val listed = if (systemDict) dictListed(allFromDict, dictScores) else emptyList()
                val candidates = (kept + listed).distinct()
                deliver(id, Result(reading, candidates, reranked = true), onResult)
                if (predict && prediction && reading.length >= MIN_PREDICT_CHARS) {
                    val predictions = predictions(id, scorer, dict, reading, leftContext, rightContext, maxTokens, candidates)
                    if (predictions.isNotEmpty() && latest.get() == id) {
                        deliver(id, Result(reading, candidates, reranked = true, predictions = predictions), onResult)
                    }
                }
            }, wait.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 打ちかけのローマ字があるとき（「りょうr」）の予測変換。reading は確定したかなの部分（「りょう」）、
     * firstOptions はローマ字から入りうるかな（ら・り・る…）。続きの書き出しをその中に限って予想する（「料理」）。
     * 普通の変換はしないので、candidates（いま出している候補）はそのまま。結果は onResult に予測だけ届く
     */
    fun requestPendingPrediction(
        reading: String,
        firstOptions: List<String>,
        leftContext: String,
        rightContext: String,
        candidates: List<String>,
        onResult: (List<String>) -> Unit,
    ) {
        val id = cancel()
        if (!prediction || reading.isEmpty() || firstOptions.isEmpty()) return
        worker.schedule({
            if (latest.get() != id) return@schedule
            val cfg = config
            // 確かめ直すモデルがあればそれで、なければ下書きのモデルで予想する
            val model = (cfg.verifier ?: cfg.drafter.model)?.let { handles[it] } ?: return@schedule
            val maxTokens = (reading.length * 2 + 12).coerceAtMost(64)
            val out = predictions(id, model, dictionary, reading, leftContext, rightContext, maxTokens, candidates, firstOptions)
            if (out.isNotEmpty() && latest.get() == id) main.post { if (latest.get() == id) onResult(out) }
        }, rerankDelayMs, TimeUnit.MILLISECONDS)
    }

    /** 走っている推論を打ち切る。戻り値は新しい要求番号。 */
    fun cancel(): Long {
        val id = latest.incrementAndGet()
        for (h in handles.values) NativeConverter.cancel(h)
        return id
    }

    fun release() {
        cancel()
        worker.execute {
            isReady = false
            for (h in handles.values) NativeConverter.free(h)
            handles.clear()
            if (dictionary != 0L) NativeConverter.dictFree(dictionary)
            dictionary = 0
        }
        worker.shutdown()
    }

    /**
     * 辞書で見て、打ち間違いを直した読みのほうがよければ、直した読みでもう一度変換して候補に足す。
     * 直す根拠が強ければ（[TYPO_CONFIDENT_MARGIN] 以上）1位に、弱ければ2番目に入れる。
     */
    private fun withTypoCorrection(
        id: Long, candidates: List<String>, gen: Long, scorer: Long, dict: Long,
        reading: String, leftContext: String, rightContext: String, maxTokens: Int,
    ): List<String> {
        val margin = FloatArray(1)
        val fixed = NativeConverter.dictCorrectReading(dict, reading, margin) ?: return candidates
        if (latest.get() != id) return candidates
        val t0 = SystemClock.elapsedRealtime()
        val drafts = NativeConverter.dictConvert(dict, fixed, DICTIONARY_CANDIDATES, null) ?: emptyArray()
        val corrected = NativeConverter.refine(
            gen, scorer, "", leftContext, rightContext, fixed,
            drafts, maxTokens, ALTERNATIVES, dict, DICTIONARY_WEIGHT, USER_WORD_BONUS, FloatArray(MAX_CANDIDATES),
        )
        Log.d(TAG, "typo refine ${SystemClock.elapsedRealtime() - t0}ms margin=${margin[0]} n=${corrected?.size ?: -1}")
        if (corrected.isNullOrEmpty()) return candidates
        val head = if (margin[0] >= TYPO_CONFIDENT_MARGIN) listOf(corrected[0]) else candidates.take(1) + corrected[0]
        return (head + candidates + corrected.drop(1).take(2)).distinct()
    }

    /**
     * 予測変換。読みの続きを予想し、辞書で語の終わりまでに区切ったものと、予想した続きまでのものを変換する。
     * 候補にすでにあるもの・同じものは出さない
     */
    private fun predictions(
        id: Long, model: Long, dict: Long, reading: String,
        leftContext: String, rightContext: String, maxTokens: Int, candidates: List<String>,
        firstOptions: List<String> = emptyList(),
    ): List<String> {
        val t0 = SystemClock.elapsedRealtime()
        // 語まで専用のモデルがあれば、予測は2つとも「語」にする（1文字目で枝分かれさせた別の語。「背景」「拝見」）
        if (predictModel == ZenzModel.PREDICT) handles[ZenzModel.PREDICT]?.let { predictor ->
            return wordPredictions(id, predictor, model, reading, leftContext, rightContext, maxTokens, candidates, firstOptions, t0)
        }
        if (predictModel == ZenzModel.MEDIUM) handles[ZenzModel.MEDIUM]?.let { medium ->
            return mediumPredictions(id, medium, model, dict, reading, leftContext, rightContext, maxTokens, candidates, firstOptions, t0)
        }
        val confidence = FloatArray(PREDICT_CHARS)
        val more = NativeConverter.predictReading(
            model, "", leftContext, rightContext, reading, firstOptions.toTypedArray(), PREDICT_CHARS, confidence,
        )
        if (more.isNullOrEmpty() || latest.get() != id) return emptyList()
        val full = reading + more
        val fullLength = full.codePointCount(0, full.length)
        // 打ちかけのローマ字があるときは、そこから入ったかな（書き出し）までは打ったものとして扱う。
        // 予測を選んだときに、打ちかけのローマ字が消えないように
        val first = firstOptions.map { CharForms.toKatakana(it) }.filter { more.startsWith(it) }.maxByOrNull { it.length }.orEmpty()
        val typed = reading.codePointCount(0, reading.length) + first.codePointCount(0, first.length)
        // zenz が次の文字を決めかねた位置は語の切れ目らしい（「料理」の次は「の・を・に・は」がどれも 0.1 ほど）。
        // 辞書だけだと「料理｜人」のようにまとまりで伸びることがあるので、区切りの手がかりとして渡す
        val readingLength = reading.codePointCount(0, reading.length)
        val firstLength = first.codePointCount(0, first.length)
        val moreLength = more.codePointCount(0, more.length)
        val cutAt = (firstLength until moreLength).filter { confidence[it] < CUT_CONFIDENCE }
        val end = (
            if (dict != 0L) {
                NativeConverter.dictWordEnd(
                    dict, full, typed,
                    cutAt.map { readingLength + it }.toIntArray(), cutAt.map { confidence[it] }.toFloatArray(),
                )
            } else {
                fullLength
            }
            ).coerceIn(typed, fullLength)
        // 2つ目（続きまで）は、予想が文字数の上限で止まったなら語の途中で切れているので、最後の文節の終わりまでにする
        var phraseEnd = fullLength
        if (dict != 0L && more.codePointCount(0, more.length) >= PREDICT_CHARS) {
            phraseEnd = NativeConverter.dictLastClauseEnd(dict, full).coerceAtLeast(end)
        }
        fun prefix(chars: Int) = full.substring(0, full.offsetByCodePoints(0, chars))
        val wordReading = prefix(end)
        // 続きまで → 語まで の順に変換する。続きまでは今の1位を、語までは続きまでの結果を下書きにする
        // （下書きと合っている部分はまとめて確かめるので、一から書くより速い。Mac で変換2回が 64ms → 30ms）
        val converted = ArrayList<String>()
        var hint = candidates.firstOrNull().orEmpty()
        for (r in listOf(prefix(phraseEnd), wordReading).distinct()) {
            // 打った読みのままのものは普通の変換と同じなので出さない（打ちかけのローマ字があるときは、それを含めば出す）
            if ((r == reading && firstOptions.isEmpty()) || latest.get() != id) continue
            val maxT = (r.length * 2 + 8).coerceAtMost(64).coerceAtLeast(maxTokens)
            val text = NativeConverter.convertWithHint(model, "", leftContext, rightContext, r, hint, maxT) ?: continue
            converted += text
            hint = text
        }
        // 出すのは語まで → 続きまで の順
        val out = converted.reversed().filter { it !in candidates }.distinct()
        Log.d(TAG, "predict ${SystemClock.elapsedRealtime() - t0}ms more=${more.length} word=${wordReading.length - reading.length} phrase=${phraseEnd - typed} n=${out.size}")
        return out
    }

    /**
     * 語まで専用のモデル（ZenzModel.PREDICT）での予測変換。語の残りを1文字目で枝分かれさせて書かせ、確率の高い語を2つまで出す。
     * 語の残りを書いて自分で止まるので、辞書や確信度で区切らなくてよい。語を打ち終えていれば（「こういう」）、続きの語の確率が
     * どれも低いので何も出さない。読みの変換は model（確かめ直しのモデル）で、今の1位を下書きにして行う
     */
    private fun wordPredictions(
        id: Long, predictor: Long, model: Long, reading: String,
        leftContext: String, rightContext: String, maxTokens: Int, candidates: List<String>,
        firstOptions: List<String>, t0: Long,
    ): List<String> {
        val scores = FloatArray(WORD_BRANCHES)
        val endProb = FloatArray(1)
        val words = NativeConverter.predictWords(
            predictor, "", leftContext, "", reading, firstOptions.toTypedArray(), WORD_BRANCHES, WORD_CHARS, scores, endProb,
        ) ?: return emptyList()
        if (latest.get() != id || words.isEmpty()) return emptyList()
        // 確率の低い語は出さない（1位の1割未満、または2%未満）
        val top = kotlin.math.exp(scores[0])
        val kept = words.indices.filter { kotlin.math.exp(scores[it]).let { p -> p >= MIN_WORD_PROB && p >= top * MIN_WORD_RATIO } }
            .map { words[it] }.take(WORD_PREDICTIONS)
        val out = ArrayList<String>()
        val hint = candidates.firstOrNull().orEmpty()
        for (w in kept) {
            if (latest.get() != id) return emptyList()
            val r = reading + w
            val maxT = (r.length * 2 + 8).coerceAtMost(64).coerceAtLeast(maxTokens)
            val text = NativeConverter.convertWithHint(model, "", leftContext, rightContext, r, hint, maxT) ?: continue
            if (text !in candidates && text !in out) out += text
        }
        Log.d(TAG, "predict words ${SystemClock.elapsedRealtime() - t0}ms n=${words.size} kept=${kept.size} end=${"%.2f".format(endProb[0])} out=${out.size}")
        return out
    }

    /**
     * zenz-v2.5-medium（学習前）での予測変換。1文字目で枝分かれさせて続きを書かせ、辞書で語の終わりに区切って2つまで出す。
     * v2.5 は左文脈を読みの後ろに置く形で学習しているので、続きを書かせるときは左文脈を渡せない（読みで終わるプロンプトにする）。
     * 読みの変換は model（確かめ直しのモデル、左文脈あり）で行う
     */
    private fun mediumPredictions(
        id: Long, medium: Long, model: Long, dict: Long, reading: String,
        leftContext: String, rightContext: String, maxTokens: Int, candidates: List<String>,
        firstOptions: List<String>, t0: Long,
    ): List<String> {
        val scores = FloatArray(WORD_BRANCHES)
        val words = NativeConverter.predictWords(
            medium, "", "", "", reading, firstOptions.toTypedArray(), WORD_BRANCHES, MEDIUM_CHARS, scores, FloatArray(1),
        ) ?: return emptyList()
        if (latest.get() != id || words.isEmpty()) return emptyList()
        val first = firstOptions.map { CharForms.toKatakana(it) }
        val typed = reading.codePointCount(0, reading.length)
        val top = kotlin.math.exp(scores[0])
        val out = ArrayList<String>()
        val hint = candidates.firstOrNull().orEmpty()
        for (i in words.indices) {
            if (out.size >= WORD_PREDICTIONS || latest.get() != id) break
            if (kotlin.math.exp(scores[i]) < top * MIN_WORD_RATIO) continue
            val full = reading + words[i]
            val fullLength = full.codePointCount(0, full.length)
            // 打ちかけのローマ字があるときは、そこから入ったかなまでは打ったものとして扱う
            val forced = first.filter { words[i].startsWith(it) }.maxByOrNull { it.length }?.length ?: 0
            val from = typed + forced
            val end = (if (dict != 0L) NativeConverter.dictWordEnd(dict, full, from, IntArray(0), FloatArray(0)) else fullLength)
                .coerceIn(from, fullLength)
            if (end == typed) continue
            val r = full.substring(0, full.offsetByCodePoints(0, end))
            val maxT = (r.length * 2 + 8).coerceAtMost(64).coerceAtLeast(maxTokens)
            val text = NativeConverter.convertWithHint(model, "", leftContext, rightContext, r, hint, maxT) ?: continue
            if (text !in candidates && text !in out) out += text
        }
        Log.d(TAG, "predict medium ${SystemClock.elapsedRealtime() - t0}ms n=${words.size} out=${out.size}")
        return out
    }

    /** 辞書の候補のうち、辞書の1位から点数が離れすぎていないもの（文字の区切りを誤った崩れた候補を除く） */
    private fun dictListed(all: List<String>, scores: FloatArray): List<String> =
        all.filterIndexed { i, _ -> scores[i] >= scores[0] - DICTIONARY_LISTED_MARGIN }

    /** 辞書で見た、読みの最初の文節の終わり。切れ目がなければ 0（文全体を使う） */
    fun firstClauseEnd(reading: String): Int {
        val dict = dictionary
        return if (dict != 0L) NativeConverter.dictFirstClauseEnd(dict, reading) else 0
    }

    /** 辞書で見た、読みの最初の語の終わり。切れ目がなければ 0 */
    fun firstWordEnd(reading: String): Int {
        val dict = dictionary
        if (dict == 0L || reading.isEmpty()) return 0
        return NativeConverter.dictWordEnd(dict, reading, 0, IntArray(0), FloatArray(0))
    }

    /** 辞書だけで変換した候補。ライブ変換の最初の文節の候補に使う */
    fun dictionaryCandidates(reading: String, maxCandidates: Int): List<String> {
        val dict = dictionary
        if (dict == 0L || reading.isEmpty() || maxCandidates <= 0) return emptyList()
        return NativeConverter.dictConvert(dict, reading, maxCandidates, null)?.toList().orEmpty()
    }

    private fun applyUserWords(words: List<Pair<String, String>>) {
        val dict = dictionary
        if (dict == 0L) return
        val n = NativeConverter.dictSetUserWords(dict, words.map { it.first }.toTypedArray(), words.map { it.second }.toTypedArray())
        Log.i(TAG, "user words: $n")
    }

    private fun deliver(id: Long, result: Result, onResult: (Result) -> Unit) {
        main.post { if (latest.get() == id) onResult(result) }
    }

    companion object {
        private const val TAG = "JpKbd.Engine"
        private const val SEQ_MAX = 16
        private const val N_CTX = 1024
        const val BRANCHES = 4
        /** 変換一覧を開いているときの枝分かれの数 */
        const val BRANCHES_EXPANDED = 12
        const val MAX_CANDIDATES = 16
        /** 採点役が迷った位置から作る別候補の数 */
        private const val ALTERNATIVES = 4
        /** 予測変換で予想させる読みの文字数の上限と、予測を出し始める読みの長さ */
        private const val PREDICT_CHARS = 8
        private const val MIN_PREDICT_CHARS = 2
        /** 予想した続きのうち、zenz がこの確率未満で選んだ文字の手前を語の切れ目の候補にする */
        private const val CUT_CONFIDENCE = 0.45f
        /** 語まで専用のモデルに書かせる文字数の上限（ふつうは語の終わりで自分で止まる） */
        private const val WORD_CHARS = 10
        /** 語まで専用のモデルで、枝分かれさせる数・出す語の数・出す語の確率の下限（絶対値と1位との比） */
        private const val WORD_BRANCHES = 4
        private const val WORD_PREDICTIONS = 2
        private const val MIN_WORD_PROB = 0.02
        private const val MIN_WORD_RATIO = 0.1
        /** zenz-v2.5-medium（学習前）に書かせる文字数。語の終わりで止まらないので、語が収まる程度に短く */
        private const val MEDIUM_CHARS = 6
        /** GPU を使うときに載せる層の数（全部） */
        const val GPU_LAYERS = 99
        /** 確かめ直しに足す、辞書だけで変換した候補の数 */
        private const val DICTIONARY_CANDIDATES = 3
        /** ライブ変換の最初の文節で、辞書のN-bestから下書きに使う数 */
        private const val DICTIONARY_FIRST_CANDIDATES = 12
        /** 辞書優先のとき、補助として足すモデル候補の数 */
        private const val DICTIONARY_FIRST_MODEL = 4
        /** 候補の後ろに並べる辞書の候補の数の上限と、辞書の1位から許す点数の差 */
        private const val DICTIONARY_LISTED = 24
        private const val DICTIONARY_LISTED_MARGIN = 8f
        /**
         * 候補を並べるときの辞書の点数の重み。AJIMEE-Bench で 0.02〜0.2 のどれでも1位の正解が増え、
         * 0.05〜0.1 では悪くなった問題がなかった
         */
        private const val DICTIONARY_WEIGHT = 0.05f
        /**
         * 登録した語を含む候補に足す点。大きくすると登録した語が1位に出やすくなるが、
         * 読みが同じ別の語を打ちたいときにも登録した語が出てしまう（2 でテストの10語中4語が1位、合わない場面での誤りは62問中5問）
         */
        private const val USER_WORD_BONUS = 2f
        /**
         * 打ち間違いを直した候補を1位に出すのに必要な、辞書の点数の差。
         * AJIMEE-Bench（1問が長い）で 6 のとき、打ち間違いのない入力の1位正解は 174 → 170問、
         * 濁点などを1つ落とした入力は 22 → 122問。小さくすると後者が増えて前者が減る
         */
        private const val TYPO_CONFIDENT_MARGIN = 6f
        /** 先頭の候補との対数確率の差がこれより大きい候補は捨てる */
        const val DROP_MARGIN = 10f
    }
}
