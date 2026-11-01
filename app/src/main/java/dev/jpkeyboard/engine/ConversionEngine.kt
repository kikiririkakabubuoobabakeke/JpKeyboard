package dev.jpkeyboard.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.jpkeyboard.tagger.TaggerTags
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
        /** [request] の clauseOf に対する、ライブ変換の最初の文節。切れ目がなければ null */
        val clause: Clause? = null,
    )

    /** ライブ変換の最初の文節：辞書で見た文節の切れ目までの読みと、その読みを辞書だけで変換した候補 */
    data class Clause(val reading: String, val candidates: List<String>)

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

    /** 登録した語（読み（ひらがな）と語）。入れ替えると次の変換から使われる */
    var userWords: List<Pair<String, String>> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            worker.execute { applyUserWords(value) }
        }

    /** 結果を決める入力の組。同じなら結果も同じになる */
    private data class RequestKey(
        val reading: String, val left: String, val right: String, val branches: Int, val dictionaryFirst: Boolean,
        val tags: TaggerTags?, val clauseOf: String?, val config: EngineConfig, val useDictionary: Boolean,
        val typoCorrection: Boolean, val userWords: List<Pair<String, String>>, val dictionaryLoaded: Boolean,
    )

    /**
     * 最近の最終結果（画面のスレッドだけで触る）。消して前の読みに戻ったときや、同じ読みを打ち直したときに、
     * 推論を待たずにすぐ出す（結果は推論し直しても同じ）
     */
    private val finished = object : LinkedHashMap<RequestKey, Result>(RESULT_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RequestKey, Result>?) = size > RESULT_CACHE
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
            val needed = newConfig.models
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
                    val h = NativeConverter.load(file.absolutePath, threads, SEQ_MAX, N_CTX, if (gpu) GPU_LAYERS else 0)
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
     * clauseOf を渡すと、そのかなの最初の文節（[Result.clause]）も辞書で求める。画面のスレッドで辞書を引かずに済むよう、ここで行う。
     * immediate なら、指が止まるのを待たずにすぐ確かめ直す（文字を消したときなど、続けて打たないことが多いとき）
     */
    fun request(
        reading: String,
        leftContext: String,
        rightContext: String = "",
        branches: Int = BRANCHES,
        dictionaryFirst: Boolean = false,
        tags: TaggerTags? = null,
        clauseOf: String? = null,
        immediate: Boolean = false,
        onResult: (Result) -> Unit,
    ) {
        val key = RequestKey(
            reading, leftContext, rightContext, branches, dictionaryFirst, tags, clauseOf, config, useDictionary,
            typoCorrection, userWords, dictionary != 0L,
        )
        val id = cancel()
        finished[key]?.let { cached ->
            main.post { if (latest.get() == id) onResult(cached) }
            return
        }
        val requestedAt = SystemClock.elapsedRealtime()
        worker.execute {
            if (latest.get() != id) return@execute
            val cfg = config
            val maxTokens = (reading.length * 2 + 8).coerceAtMost(64)
            val topic = tags?.topic.orEmpty()
            val style = tags?.style.orEmpty()
            val preference = tags?.preference.orEmpty()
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
            val clause = if (clauseOf != null && dict != 0L) firstClause(dict, clauseOf) else null

            val t0 = SystemClock.elapsedRealtime()
            val draftModel = cfg.drafter.model
            val modelCands: List<String> = if (draftModel != null) {
                val gen = handles[draftModel] ?: return@execute
                val scores = FloatArray(MAX_CANDIDATES)
                val raw = NativeConverter.generate(
                    gen, "", leftContext, rightContext, reading, topic, style, preference,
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
            deliver(id, Result(reading, cands, reranked = false, clause = clause), onResult, if (cfg.verifier == null) key else null)

            val wait = if (immediate) 0L else rerankDelayMs - (SystemClock.elapsedRealtime() - requestedAt)
            val verifierModel = cfg.verifier ?: return@execute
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
                    rewriter, scorer, "", leftContext, rightContext, reading, topic, style, preference,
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
                    kept = withTypoCorrection(id, kept, rewriter, scorer, dict, reading, leftContext, rightContext, topic, style, preference, maxTokens)
                    if (latest.get() != id) return@schedule
                }
                // 同じ読みの語を選べるよう、辞書の候補の残りを後ろに並べる（順位は変えない）。
                // 辞書の1位から点数が離れたものは、文字の区切りを誤った崩れた候補が多いので出さない
                val listed = if (systemDict) dictListed(allFromDict, dictScores) else emptyList()
                val candidates = (kept + listed).distinct()
                deliver(id, Result(reading, candidates, reranked = true, clause = clause), onResult, key)
            }, wait.coerceAtLeast(0), TimeUnit.MILLISECONDS)
        }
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
        reading: String, leftContext: String, rightContext: String,
        topic: String, style: String, preference: String, maxTokens: Int,
    ): List<String> {
        val margin = FloatArray(1)
        val fixed = NativeConverter.dictCorrectReading(dict, reading, margin) ?: return candidates
        if (latest.get() != id) return candidates
        val t0 = SystemClock.elapsedRealtime()
        val drafts = NativeConverter.dictConvert(dict, fixed, DICTIONARY_CANDIDATES, null) ?: emptyArray()
        val corrected = NativeConverter.refine(
            gen, scorer, "", leftContext, rightContext, fixed, topic, style, preference,
            drafts, maxTokens, ALTERNATIVES, dict, DICTIONARY_WEIGHT, USER_WORD_BONUS, FloatArray(MAX_CANDIDATES),
        )
        Log.d(TAG, "typo refine ${SystemClock.elapsedRealtime() - t0}ms margin=${margin[0]} n=${corrected?.size ?: -1}")
        if (corrected.isNullOrEmpty()) return candidates
        val head = if (margin[0] >= TYPO_CONFIDENT_MARGIN) listOf(corrected[0]) else candidates.take(1) + corrected[0]
        return (head + candidates + corrected.drop(1).take(2)).distinct()
    }

    /** 辞書の候補のうち、辞書の1位から点数が離れすぎていないもの（文字の区切りを誤った崩れた候補を除く） */
    private fun dictListed(all: List<String>, scores: FloatArray): List<String> =
        all.filterIndexed { i, _ -> scores[i] >= scores[0] - DICTIONARY_LISTED_MARGIN }

    /** 辞書で見た、読みの最初の文節の終わり。切れ目がなければ 0（文全体を使う） */
    fun firstClauseEnd(reading: String): Int {
        val dict = dictionary
        return if (dict != 0L) NativeConverter.dictFirstClauseEnd(dict, reading) else 0
    }

    /** kana の最初の文節（読み全体より短いときだけ）と、その読みの辞書の候補 */
    private fun firstClause(dict: Long, kana: String): Clause? {
        val end = NativeConverter.dictFirstClauseEnd(dict, kana)
        if (end !in 1 until kana.length) return null
        val prefix = kana.substring(0, end)
        val candidates = NativeConverter.dictConvert(dict, prefix, CLAUSE_CANDIDATES, null)?.toList().orEmpty()
        return Clause(prefix, candidates)
    }

    /** 辞書で見た、読みの最初の語の終わり。切れ目がなければ 0 */
    fun firstWordEnd(reading: String): Int {
        val dict = dictionary
        if (dict == 0L || reading.isEmpty()) return 0
        return NativeConverter.dictWordEnd(dict, reading, 0, IntArray(0), FloatArray(0))
    }

    private fun applyUserWords(words: List<Pair<String, String>>) {
        val dict = dictionary
        if (dict == 0L) return
        val n = NativeConverter.dictSetUserWords(dict, words.map { it.first }.toTypedArray(), words.map { it.second }.toTypedArray())
        Log.i(TAG, "user words: $n")
    }

    /** 結果を画面のスレッドに返す。key を渡したら最終結果として覚える */
    private fun deliver(id: Long, result: Result, onResult: (Result) -> Unit, key: RequestKey? = null) {
        main.post {
            if (key != null) finished[key] = result
            if (latest.get() == id) onResult(result)
        }
    }

    companion object {
        private const val TAG = "JpKbd.Engine"
        internal const val SEQ_MAX = 16
        /**
         * 全系列で共有する文脈長。KV キャッシュはこの長さぶんを読み込み時に確保する（small で 18MB、xsmall で 6MB）。
         * 1024 にしても、テスト用の51文で打鍵中（枝分かれ4）の候補は変わらず、KV キャッシュが倍になるだけだった。
         * 変換一覧を開いたとき（枝分かれ12）は、長い読みで枝分かれが収まる数に減り、下位の候補が少し減る
         */
        internal const val N_CTX = 512
        const val BRANCHES = 4
        /** 変換一覧を開いているときの枝分かれの数 */
        const val BRANCHES_EXPANDED = 12
        /** ライブ変換の最初の文節に出す、辞書の候補の数 */
        private const val CLAUSE_CANDIDATES = 12
        const val MAX_CANDIDATES = 16
        /** 覚えておく最近の最終結果の数 */
        private const val RESULT_CACHE = 64
        /** 採点役が迷った位置から作る別候補の数 */
        private const val ALTERNATIVES = 4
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
