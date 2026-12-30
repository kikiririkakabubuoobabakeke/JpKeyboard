package dev.jpkeyboard.engine

import dev.jpkeyboard.input.KeyTypos
import dev.jpkeyboard.input.TrailingMarks

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import dev.jpkeyboard.input.UserWord
import dev.jpkeyboard.tagger.TaggerTags
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
        /**
         * 打っている途中のすき間に、読みの先頭から確かめ直した途中の結果なら true（[request] の chunked）。
         * reading は確かめ直した先頭の部分だけで、candidates はその部分の表記1つ
         */
        val partial: Boolean = false,
    )

    /**
     * 打っている途中の確かめ直しの進み具合（推論のスレッドだけで触る）。
     * 読みの先頭から文節ごとに確かめ直した表記を、つながった区間（start から end まで）の並びで持つ
     */
    private class Chunks(val left: String) {
        val starts = ArrayList<Int>()
        val ends = ArrayList<Int>()
        val surfaces = ArrayList<String>()
        /** 次に確かめ直す位置 */
        var pos = 0
        /** 先頭から何周したか */
        var rounds = 0

        /** 先頭からつながっている区間の終わり */
        fun coveredEnd(): Int {
            var e = 0
            for (i in starts.indices) {
                if (starts[i] != e) break
                e = ends[i]
            }
            return e
        }

        /** 先頭から pos までの表記（pos が区間の切れ目に当たらなければ null） */
        fun surfaceUpTo(pos: Int): String? {
            if (pos == 0) return ""
            val b = StringBuilder()
            var e = 0
            for (i in starts.indices) {
                if (starts[i] != e) return null
                b.append(surfaces[i])
                e = ends[i]
                if (e == pos) return b.toString()
                if (e > pos) return null
            }
            return null
        }

        /** [start, end) を表記 surface で置き換える。後ろの区間は、end でつながるものだけ残す */
        fun put(start: Int, end: Int, surface: String) {
            val keepBefore = starts.indices.filter { ends[it] <= start }
            val keepAfter = starts.indices.filter { starts[it] >= end }.sortedBy { starts[it] }
            val ns = ArrayList<Int>()
            val ne = ArrayList<Int>()
            val nv = ArrayList<String>()
            for (i in keepBefore) { ns += starts[i]; ne += ends[i]; nv += surfaces[i] }
            ns += start; ne += end; nv += surface
            var e = end
            for (i in keepAfter) {
                if (starts[i] != e) break
                ns += starts[i]; ne += ends[i]; nv += surfaces[i]
                e = ends[i]
            }
            starts.clear(); starts.addAll(ns)
            ends.clear(); ends.addAll(ne)
            surfaces.clear(); surfaces.addAll(nv)
        }

        /** 読みが短くなったときに、limit を越える区間を捨てる */
        fun trim(limit: Int) {
            val keep = starts.indices.filter { ends[it] <= limit }
            val ns = keep.map { starts[it] }
            val ne = keep.map { ends[it] }
            val nv = keep.map { surfaces[it] }
            starts.clear(); starts.addAll(ns)
            ends.clear(); ends.addAll(ne)
            surfaces.clear(); surfaces.addAll(nv)
            if (pos > limit) pos = 0
        }
    }

    /** 打っている途中の確かめ直しの進み具合と、そのときの読み（推論のスレッドだけで触る） */
    private var chunks: Chunks? = null
    private var chunksReading: String = String()
    /** Looped KKC の直前打鍵結果（推論スレッド専用。次打鍵の投機的ドラフトに使う） */
    private var lastLoopLeft: String = ""
    private var lastLoopRight: String = ""
    private var lastLoopReading: String = ""
    private var lastLoopTop: String = ""

    /**
     * ライブ変換の最初の文節：文節の切れ目までの読みと、その読みを辞書だけで変換した候補。
     * 切れ目は、表示する変換結果を辞書の語の並びとして読んで決める（読めなければ、辞書だけで変換したときの切れ目）。
     * [modelSurfaces] は、文全体の候補（[Result.candidates] の上位）から、その候補のうちこの文節に当たる部分への対応。
     * 文全体の変換で表示している表記を、文節の候補の先頭に出すのに使う。対応が付かなかった候補は入らない
     */
    data class Clause(
        val reading: String,
        val candidates: List<String>,
        val modelSurfaces: Map<String, String> = emptyMap(),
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
     * 打ち間違い（隣のキーを押した）を直した候補も出す。辞書が同梱されているときだけ働く。
     * 直す根拠が強ければ1位に、弱ければ2番目に出す
     */
    @Volatile var typoCorrection: Boolean = true

    /** 登録した語（読みはひらがなのものだけ）。入れ替えると次の変換から使われる */
    @Volatile private var userWordsVersion: Long = 0L
    var userWords: List<UserWord> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            userWordsVersion++
            worker.execute { applyUserWords(value) }
        }

    /** 結果を決める入力の組。同じなら結果も同じになる */
    private data class RequestKey(
        val reading: String, val left: String, val right: String, val branches: Int, val dictionaryFirst: Boolean,
        val tags: TaggerTags?, val clauseOf: String?, val config: EngineConfig, val useDictionary: Boolean,
        val typoCorrection: Boolean, val userWordsVersion: Long, val dictionaryLoaded: Boolean,
        val keyTypos: KeyTypos?, val draftForVerifierOnly: Boolean,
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

    private val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "JpKbd.Engine") }.apply {
        removeOnCancelPolicy = true
    }
    private val main = Handler(Looper.getMainLooper())
    private val latest = AtomicLong(0)
    private val handleLock = Any()
    private val timerLock = Any()
    private var pendingRerank: ScheduledFuture<*>? = null
    private var pendingChunkCancel: Runnable? = null
    private val handles = ConcurrentHashMap<ZenzModel, Long>()
    @Volatile private var loopHandle: Long = 0L
    /**
     * 打鍵のすき間の確かめ直し（[runChunk]）に使う、同じモデルの重みを共有した別コンテキスト（[NativeConverter.fork]）。
     * 文全体の確かめ直しと同じコンテキストを使うと、前の打鍵の計算結果（プロンプトの使い回し）を文節の計算で上書きしてしまい、
     * 文全体の確かめ直しが3割ほど遅くなる。重みを共有し KV キャッシュだけ分離することでメモリ重複をなくしつつ速さを保つ
     */
    private val chunkHandles = ConcurrentHashMap<ZenzModel, Long>()
    @Volatile private var config: EngineConfig = EngineConfig.DEFAULT
    /** 辞書のハンドル。同梱されていない・読めないときは 0 のまま */
    @Volatile private var dictionary: Long = 0
    private var dictionaryTried = false
    private var loadedWithGpu = false
    private var loadedLoopModel: LoopModel? = null
    private var hasSystemDictionary = false

    /** 構成を切り替え、必要なモデルを読み込む。初回はモデルの書き出しがあるので時間がかかる。 */
    fun prepare(newConfig: EngineConfig) {
        worker.execute {
            val needed = newConfig.models
            val gpu = useGpu
            val loopAlreadyReady = newConfig.useLoopModel && loopHandle != 0L && loadedLoopModel == newConfig.loopModel && handles.isEmpty()
            val zenzAlreadyReady = !newConfig.useLoopModel && loopHandle == 0L && needed == handles.keys && gpu == loadedWithGpu
            if ((loopAlreadyReady || zenzAlreadyReady) && newConfig == config && isReady) return@execute
            isReady = false
            val toFree = ArrayList<Long>()
            var loopToFree = 0L
            synchronized(handleLock) {
                toFree.addAll(chunkHandles.values)
                chunkHandles.clear()
                if (loopHandle != 0L && (!newConfig.useLoopModel || loadedLoopModel != newConfig.loopModel)) {
                    loopToFree = loopHandle
                    loopHandle = 0L
                    loadedLoopModel = null
                }
                val it = handles.entries.iterator()
                while (it.hasNext()) {
                    val (model, h) = it.next()
                    // GPU を使うかどうかが変わったら、全部読み込み直す
                    if (model !in needed || gpu != loadedWithGpu) {
                        it.remove()
                        toFree.add(h)
                    }
                }
            }
            // ロック外で解放（cancel() は handleLock 内でマップ参照するため UAF が起きない）
            for (h in toFree) NativeConverter.free(h)
            if (loopToFree != 0L) NativeLoopConverter.free(loopToFree)
            var allDirect = true
            try {
                if (newConfig.useLoopModel) {
                    if (loopHandle == 0L) {
                        val loopModel = newConfig.loopModel
                        val assetName = loopModel.assetName
                        val t0 = SystemClock.elapsedRealtime()
                        val direct = ModelFiles.withAsset(context, assetName) { fd, offset, length ->
                            NativeLoopConverter.loadFd(
                                fd, offset, length, threads, N_CTX,
                                fp16Kv = true, prefixBits = LOOP_PREFIX_BITS, finalBits = LOOP_FINAL_BITS,
                                omitEmptyLctx = loopModel.omitEmptyLctx,
                            )
                        } ?: 0L
                        if (direct == 0L) allDirect = false
                        val h = if (direct != 0L) {
                            direct
                        } else {
                            NativeLoopConverter.load(
                                ModelFiles.ensureLoopModel(context, loopModel).absolutePath,
                                threads, N_CTX,
                                fp16Kv = true, prefixBits = LOOP_PREFIX_BITS, finalBits = LOOP_FINAL_BITS,
                                omitEmptyLctx = loopModel.omitEmptyLctx,
                            )
                        }
                        check(h != 0L) { "failed to load $assetName" }
                        synchronized(handleLock) {
                            loopHandle = h
                            loadedLoopModel = loopModel
                        }
                        lastLoopLeft = ""
                        lastLoopRight = ""
                        lastLoopReading = ""
                        lastLoopTop = ""
                        Log.i(TAG, "loaded LOOP_MATQUANT ($assetName) in ${SystemClock.elapsedRealtime() - t0}ms direct=${direct != 0L} threads=$threads")
                    }
                } else {
                    for (model in needed) {
                        if (handles.containsKey(model)) continue
                        val t0 = SystemClock.elapsedRealtime()
                        val layers = if (gpu) GPU_LAYERS else 0
                        // APK の中のモデルを直接読む。読めなければ、書き出したファイルを使う
                        val direct = ModelFiles.withAsset(context, model.assetName) { fd, offset, _ ->
                            NativeConverter.loadFd(fd, offset, threads, SEQ_MAX, N_CTX, layers, MAIN_N_OUTPUTS_MAX)
                        } ?: 0L
                        if (direct == 0L) allDirect = false
                        val h = if (direct != 0L) {
                            direct
                        } else {
                            NativeConverter.load(
                                ModelFiles.ensure(context, model).absolutePath,
                                threads, SEQ_MAX, N_CTX, layers, MAIN_N_OUTPUTS_MAX,
                            )
                        }
                        check(h != 0L) { "failed to load ${model.name}" }
                        synchronized(handleLock) { handles[model] = h }
                        Log.i(TAG, "loaded ${model.name} in ${SystemClock.elapsedRealtime() - t0}ms gpu=$gpu direct=${direct != 0L}")
                    }
                }
                loadedWithGpu = gpu
                config = newConfig
                isReady = true
                main.post { finished.clear() }
            } catch (e: Exception) {
                Log.e(TAG, "prepare failed", e)
            }
            // 辞書はなくても変換できるので、モデルの準備ができてから読む
            if (!dictionaryTried) {
                dictionaryTried = true
                val t0 = SystemClock.elapsedRealtime()
                // 辞書も APK の中のものを直接使う。使えなければ書き出したファイル、同梱されていなければ空の辞書
                val direct = ModelFiles.withAsset(context, ModelFiles.DICTIONARY_ASSET) { fd, offset, length ->
                    NativeConverter.dictLoadFd(fd, offset, length)
                } ?: 0L
                if (direct != 0L) {
                    hasSystemDictionary = true
                    dictionary = direct
                } else {
                    val file = ModelFiles.ensureDictionary(context)
                    hasSystemDictionary = file != null
                    if (file != null) allDirect = false
                    // 辞書が同梱されていなくても、登録した語は使えるよう空の辞書を作る
                    dictionary = NativeConverter.dictLoad(file?.absolutePath ?: "")
                }
                applyUserWords(userWords)
                Log.i(TAG, "dictionary ${if (hasSystemDictionary) "loaded" else "not bundled"} in ${SystemClock.elapsedRealtime() - t0}ms direct=${direct != 0L}")
                // すべて APK から直接読めたら、以前の版が書き出したファイルはもう要らない
                if (isReady && allDirect) {
                    val removed = ModelFiles.removeExtracted(context)
                    if (removed > 0) Log.i(TAG, "removed $removed extracted files")
                }
            }
        }
    }

    /**
     * 候補を求める。前の要求はすぐ打ち切る。結果は onResult に最大2回（下書きと確かめ直し後）届く。
     * 打ち切られた要求の結果は届かない。
     * clauseOf を渡すと、そのかなの最初の文節（[Result.clause]）も求める。画面のスレッドで辞書を引かずに済むよう、ここで行う。
     * 文節は表示する変換結果から決めるので、確かめ直しがある構成では、確かめ直したあとの結果にだけ入る。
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
        /** 隣のキーを押したかもしれない打ち間違いの候補（キーボードで押した位置から） */
        keyTypos: KeyTypos? = null,
        /**
         * 下書きの結果を表示に使わず、確かめ直しの下書きにだけ使う（ライブ変換で、変換一覧を開いていないとき）。
         * このときは、モデルで下書きを書かずに辞書の候補を下書きにする（[DRAFT_FROM_DICTIONARY] を参照）
         */
        draftForVerifierOnly: Boolean = false,
        /**
         * 打っている途中（ライブ変換）。読みが長いときは、打鍵のすき間に、打っている位置から [CHUNK_DISTANCE] 文字より
         * 離れた部分を、先頭から文節ごとに確かめ直す（途中の結果は [Result.partial]）。端まで来たら先頭からもう一度。
         * 文全体の確かめ直しは、指が止まるのを待ってから行う
         */
        chunked: Boolean = false,
        onResult: (Result) -> Unit,
    ) {
        val key = RequestKey(
            reading, leftContext, rightContext, branches, dictionaryFirst, tags, clauseOf, config, useDictionary,
            typoCorrection, userWordsVersion, dictionary != 0L, keyTypos, draftForVerifierOnly,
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
            if (cfg.useLoopModel) {
                runLoopRequest(
                    id, requestedAt, key, reading, leftContext, rightContext, branches, dictionaryFirst,
                    clauseOf, immediate, keyTypos, draftForVerifierOnly, onResult,
                )
                return@execute
            }
            val maxTokens = (reading.length * 2 + 8).coerceAtMost(64)
            val topic = tags?.topic.orEmpty()
            val style = tags?.style.orEmpty()
            val preference = tags?.preference.orEmpty()
            val dict = dictionary
            val systemDict = useDictionary && hasSystemDictionary
            // 辞書の候補（辞書の点数の高い順）。下書きにも、候補の後ろに並べるのにも使う
            val dictScores = FloatArray(DICTIONARY_LISTED)
            // 下書きを見せないときは、モデルで下書きを書かない。辞書の候補を下書きにして、食い違った位置からだけ書き直す
            val skipModelDraft = DRAFT_FROM_DICTIONARY && draftForVerifierOnly && cfg.verifier != null &&
                cfg.drafter.model != null && hasSystemDictionary && dict != 0L
            val draftWithDict = (cfg.drafter == Drafter.DICTIONARY || skipModelDraft) && hasSystemDictionary
            val allFromDict = if (dict != 0L && (systemDict || draftWithDict || userWords.isNotEmpty())) {
                NativeConverter.dictConvert(dict, reading, DICTIONARY_LISTED, dictScores)?.toList().orEmpty()
            } else {
                emptyList()
            }

            val t0 = SystemClock.elapsedRealtime()
            val draftModel = if (skipModelDraft) null else cfg.drafter.model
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
            Log.d(TAG, "draft ${if (skipModelDraft) "DICTIONARY(live)" else cfg.drafter.name} ${genMs}ms len=${reading.length} ctx=${leftContext.length} right=${rightContext.length} branches=$branches n=${cands.size} dictFirst=$useDictFirst")
            // ライブ変換で確かめ直しがあるときは下書き結果を表示に使わないので、不要な UI ポストを省く
            if (!draftForVerifierOnly || cfg.verifier == null) {
                val draftClause = if (cfg.verifier == null) liveClause(dict, clauseOf, reading, cands) else null
                deliver(id, Result(reading, cands, reranked = false, clause = draftClause), onResult, if (cfg.verifier == null) key else null)
            }

            val verifierModel = cfg.verifier ?: return@execute
            // 下書きが0件でも確かめ直す（1文字の助詞などは xsmall が終端を出さず、候補が出ないことがある）
            val scorer = handles[verifierModel] ?: return@execute
            val rewriter = handles[cfg.rewriter] ?: scorer
            // 読みが長いときは、打鍵のすき間に遠い部分から確かめ直し、文全体の確かめ直しは指が止まるのを待つ
            val useChunks = chunked && !immediate && reading.length > CHUNK_DISTANCE + MIN_CHUNK && dict != 0L
            val fullStarted = AtomicBoolean(false)
            val rewriterModel = if (handles.containsKey(cfg.rewriter)) cfg.rewriter else verifierModel
            val chunkJob = ChunkJob(
                id, fullStarted, rewriterModel, verifierModel, dict, reading, leftContext, topic, style, preference, systemDict, onResult,
            )
            if (useChunks) worker.execute { runChunk(chunkJob) }
            val delay = if (useChunks) maxOf(rerankDelayMs, FULL_VERIFY_PAUSE_MS) else rerankDelayMs
            val wait = if (immediate) 0L else (delay - (SystemClock.elapsedRealtime() - requestedAt)).coerceAtLeast(0L)
            if (useChunks) {
                // 文全体の確かめ直しの時間になったら、走っている文節の確かめ直しをすぐ打ち切る
                // （推論のスレッドは1本なので、打ち切らないと終わるまで文全体の確かめ直しが待たされる）
                val cancelChunks = Runnable {
                    if (latest.get() == id && fullStarted.compareAndSet(false, true)) {
                        cancelChunkHandles()
                    }
                }
                synchronized(timerLock) {
                    pendingChunkCancel?.let { main.removeCallbacks(it) }
                    pendingChunkCancel = cancelChunks
                }
                main.postDelayed(cancelChunks, wait)
            }
            val future = worker.schedule({
                if (latest.get() != id) return@schedule
                if (fullStarted.compareAndSet(false, true)) cancelChunkHandles()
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
                    kept = withTypoCorrection(id, kept, top, rewriter, scorer, dict, reading, leftContext, rightContext, topic, style, preference, maxTokens, keyTypos)
                    if (latest.get() != id) return@schedule
                }
                // 同じ読みの語を選べるよう、辞書の候補の残りを後ろに並べる（順位は変えない）。
                // 辞書の1位から点数が離れたものは、文字の区切りを誤った崩れた候補が多いので出さない
                val listed = if (systemDict) dictListed(allFromDict, dictScores) else emptyList()
                val candidates = (kept + listed).distinct()
                // 最初の文節の切れ目と候補は、確かめ直した候補（確率の高い順）から決める
                val refinedClause = liveClause(dict, clauseOf, reading, kept)
                deliver(id, Result(reading, candidates, reranked = true, clause = refinedClause), onResult, key)
            }, wait, TimeUnit.MILLISECONDS)
            synchronized(timerLock) {
                if (latest.get() == id) {
                    pendingRerank?.cancel(false)
                    pendingRerank = future
                } else {
                    future.cancel(false)
                }
            }
        }
    }

    /**
     * 打鍵のすき間の確かめ直しに使うコンテキスト（[chunkHandles]）。
     * 既に読み込んだ [handles] から重みを共有して fork するだけなので、ファイル読み込みや重みの二重保持は起きない。
     * 失敗すれば 0（そのときは打鍵のすき間の確かめ直しはしない）
     */
    private fun chunkHandle(model: ZenzModel): Long {
        chunkHandles[model]?.let { return it }
        val base = handles[model] ?: return 0L
        val t0 = SystemClock.elapsedRealtime()
        val h = runCatching {
            NativeConverter.fork(base, threads, CHUNK_SEQ_MAX, CHUNK_N_CTX, CHUNK_N_OUTPUTS_MAX)
        }.getOrDefault(0L)
        if (h != 0L) {
            synchronized(handleLock) { chunkHandles[model] = h }
            Log.i(TAG, "forked ${model.name} for chunks in ${SystemClock.elapsedRealtime() - t0}ms")
        }
        return h
    }

    /**
     * 候補を、前後の文脈つきで確かめ役（small）に並べ直させる。結果は onResult に、よい順で届く。
     *
     * 文節の候補は辞書だけで作るので、辞書の順（語の出やすさ）のままだと、文脈に合う語が下のほうに埋もれる
     * （「隣の客はよく｜かき｜食う客だ」で「柿」は辞書の14番目。並べ直すと4番目。「はしを｜渡る」なら「橋を」が1番目）。
     * 1回 20〜40ms（Mac）かかるので、打っている間は呼ばず、候補を選び始めたとき・変換一覧を開いたときにだけ呼ぶ。
     * 新しい変換の要求が来たら打ち切られ、結果は届かない
     *
     * @param left 読みの前の文字、right 読みの後ろの文字（文全体の変換のうち、この文節より後ろの部分など）
     * @param addDictionary 辞書の候補も足して並べる（読み全体を選んでいるとき）。確かめ直しのときは辞書の上位3件しか
     *   確かめ役に見せておらず、残りは「辞書の1位から点数が近いもの」だけを後ろに並べている。その決め方だと、
     *   辞書の点数は低いが文脈には合う語（「隣の客はよく」のあとの「かき」→「柿」）が候補に入らない。
     *   足した候補のうち、確かめ役の点数がいちばんよい候補から [RANK_ADD_MARGIN] より低いもの（崩れた候補）は出さない
     */
    fun rankCandidates(
        reading: String, left: String, right: String, candidates: List<String>, addDictionary: Boolean,
        onResult: (List<String>) -> Unit,
    ) {
        if (candidates.isEmpty() || (candidates.size < 2 && !addDictionary)) return
        val id = latest.get()
        worker.execute {
            if (latest.get() != id) return@execute
            val isLoop = config.useLoopModel
            val lh = loopHandle
            val scorer = if (isLoop) 0L else (handles[config.verifier ?: return@execute] ?: return@execute)
            if (isLoop && lh == 0L) return@execute
            val dict = dictionary
            val extra = if (addDictionary && !(isLoop && config.loopModel.standalone) && dict != 0L && useDictionary && hasSystemDictionary) {
                NativeConverter.dictConvert(dict, reading, DICTIONARY_LISTED, null)?.filter { it !in candidates }.orEmpty()
            } else {
                emptyList()
            }
            // 1回の推論でまとめて採点できるのは SEQ_MAX 個かつ N_CTX に収まる範囲まで。長文でも溢れないようトークン見積で分割する
            val pool = (candidates + extra).take(RANK_MAX)
            val scores = FloatArray(pool.size)
            val t0 = SystemClock.elapsedRealtime()
            if (isLoop) {
                val loopRight = if (config.loopModel.supportsRightContext) sanitizeLoopRightContext(right) else ""
                // 登録語を渡すと、モデルは登録語を強く選び、ほかの候補をほとんど区別しなくなる。候補を選び直すときに
                // 同じ読みの別の語が埋もれないよう、登録語を含む候補だけを登録語つきで、残りは登録語なしで採点する
                val matched = filterLoopEntries(userWords, reading, isPrefix = false)
                val (withEntry, plain) = pool.indices.partition { i -> matched.any { it.word in pool[i] } }
                for ((group, entries) in listOf(withEntry to LoopEntries(matched), plain to LoopEntries(emptyList()))) {
                    if (group.isEmpty()) continue
                    if (latest.get() != id) return@execute
                    val part = NativeLoopConverter.score(
                        lh, left, loopRight, reading, "",
                        entries.surfaces, entries.readings, entries.classes, entries.related, entries.examples, entries.slots,
                        Array(group.size) { pool[group[it]] },
                    ) ?: return@execute
                    group.forEachIndexed { k, i -> if (k < part.size) scores[i] = part[k] }
                }
            } else {
                val promptEst = minOf(left.length, 40) + minOf(right.length, 40) + reading.length + 24
                val tokenBudget = (N_CTX - promptEst - 16).coerceAtLeast(32)
                var start = 0
                while (start < pool.size) {
                    if (latest.get() != id) return@execute
                    var end = start
                    var used = 0
                    while (end < pool.size && end - start < SEQ_MAX) {
                        // UTF-8 やトークン分割の余裕を見て文字数+4で安全側に見積もる
                        val est = pool[end].length + 4
                        if (end > start && used + est > tokenBudget) break
                        used += est
                        end++
                    }
                    val chunk = pool.subList(start, end)
                    val part = NativeConverter.score(scorer, "", left, right, reading, chunk.toTypedArray()) ?: return@execute
                    part.copyInto(scores, start)
                    start = end
                }
            }
            val best = scores.max()
            val original = candidates.toHashSet()
            val ranked = pool.indices
                .filter { pool[it] in original || scores[it] >= best - RANK_ADD_MARGIN }
                .sortedByDescending { scores[it] }
                .map { pool[it] } + candidates.drop(RANK_MAX)
            Log.d(TAG, "rank ${SystemClock.elapsedRealtime() - t0}ms n=${pool.size} added=${ranked.size - candidates.size} len=${reading.length} ctx=${left.length} right=${right.length}")
            main.post { if (latest.get() == id) onResult(ranked) }
        }
    }

    private fun cancelChunkHandles() {
        synchronized(handleLock) {
            for (h in chunkHandles.values) NativeConverter.cancel(h)
        }
    }

    private fun cancelPendingTimers() {
        synchronized(timerLock) {
            pendingRerank?.cancel(false)
            pendingRerank = null
            pendingChunkCancel?.let { main.removeCallbacks(it) }
            pendingChunkCancel = null
        }
    }

    /** 走っている推論を打ち切る。戻り値は新しい要求番号。 */
    fun cancel(): Long {
        val id = latest.incrementAndGet()
        cancelPendingTimers()
        synchronized(handleLock) {
            for (h in handles.values) NativeConverter.cancel(h)
            for (h in chunkHandles.values) NativeConverter.cancel(h)
            if (loopHandle != 0L) NativeLoopConverter.cancel(loopHandle)
        }
        return id
    }

    fun release() {
        cancel()
        worker.execute {
            isReady = false
            val toFree = ArrayList<Long>()
            var loopToFree = 0L
            synchronized(handleLock) {
                // 子コンテキストを先にリストへ詰める（shared_ptr により順序は任意だが明示的に片付ける）
                toFree.addAll(chunkHandles.values)
                chunkHandles.clear()
                toFree.addAll(handles.values)
                handles.clear()
                loopToFree = loopHandle
                loopHandle = 0L
                loadedLoopModel = null
            }
            for (h in toFree) NativeConverter.free(h)
            if (loopToFree != 0L) NativeLoopConverter.free(loopToFree)
            if (dictionary != 0L) NativeConverter.dictFree(dictionary)
            dictionary = 0
        }
        worker.shutdown()
    }

    /**
     * Looped Transformer MatQuant（v2.1 / v3 辞書協調対応）による変換：
     * 1. 打鍵直後：軽量ビットスケジュール [2,2,2] + <prefix>（<hyp> 省略で <lctx>+<in> KV 再利用を最大化）
     * 2. 指が止まったら（または immediate）：高精度 [4,4,4] + <final> + <hyp>（辞書 1-best）＋
     *    共有 KV による辞書 N-best 一括採点・再ランク（v3 辞書協調）
     * 登録語（userWords）は読み一致のものだけに絞り <ent> スロットとして、2D タッチ近傍候補（keyTypos）は
     * soft keystroke 分布として渡す。
     */
    private fun runLoopRequest(
        id: Long,
        requestedAt: Long,
        key: RequestKey,
        reading: String,
        leftContext: String,
        rightContext: String,
        branches: Int,
        dictionaryFirst: Boolean,
        clauseOf: String?,
        immediate: Boolean,
        keyTypos: KeyTypos?,
        draftForVerifierOnly: Boolean,
        onResult: (Result) -> Unit,
    ) {
        val lh = loopHandle
        if (lh == 0L || latest.get() != id) return
        val loopModel = config.loopModel
        val isStandalone = loopModel.standalone
        val maxTokens = loopMaxTokens(reading.length)
        val dict = dictionary
        val systemDict = !isStandalone && useDictionary && hasSystemDictionary
        val dictScores = FloatArray(DICTIONARY_LISTED)
        val allFromDict = if (!isStandalone && dict != 0L && (systemDict || userWords.isNotEmpty())) {
            NativeConverter.dictConvert(dict, reading, DICTIONARY_LISTED, dictScores)?.toList().orEmpty()
        } else {
            emptyList()
        }
        val listedDict = if (allFromDict.isNotEmpty()) dictListed(allFromDict, dictScores) else emptyList()

        // 登録語のうち、今回の読みに一致するものだけを <ent> スロットに詰める（v3 reading_filter_ent 相当）
        val prefixEntries = filterLoopEntries(userWords, reading, isPrefix = true)
        val finalEntries = filterLoopEntries(userWords, reading, isPrefix = false)
        val packedPrefix = LoopEntries(prefixEntries)
        val packedFinal = LoopEntries(finalEntries)

        // 2D タッチ近傍キー（KeyTypos）を soft keystroke 分布（位置ごと最大3候補）へ変換
        var softPositions: IntArray? = null
        var softChars: Array<String>? = null
        var softWeights: FloatArray? = null
        if (typoCorrection && keyTypos != null && keyTypos.positions.isNotEmpty()) {
            val byPos = LinkedHashMap<Int, ArrayList<Pair<Char, Float>>>()
            for (i in keyTypos.positions.indices) {
                val pos = keyTypos.positions[i]
                val cost = keyTypos.costs[i]
                if (pos !in reading.indices || cost > KeyTypos.MAX_KEY_COST) continue
                val altCh = keyTypos.chars[i].toChar()
                if (altCh == reading[pos]) continue
                byPos.getOrPut(pos) { ArrayList(3) }.add(altCh to cost)
            }
            if (byPos.isNotEmpty()) {
                val nSoft = byPos.size
                val posArr = IntArray(nSoft)
                val chArr = Array(nSoft * 3) { "" }
                val wArr = FloatArray(nSoft * 3)
                var si = 0
                for ((pos, alts) in byPos) {
                    alts.sortBy { it.second }
                    posArr[si] = pos
                    chArr[si * 3] = reading[pos].toString()
                    wArr[si * 3] = 1.0f
                    var j = 1
                    for ((ch, cost) in alts) {
                        if (j >= 3) break
                        chArr[si * 3 + j] = ch.toString()
                        wArr[si * 3 + j] = kotlin.math.exp(-cost * 0.5f)
                        j++
                    }
                    si++
                }
                softPositions = posArr
                softChars = chArr
                softWeights = wArr
            }
        }

        val loopRight = if (loopModel.supportsRightContext) sanitizeLoopRightContext(rightContext) else ""
        // 直前打鍵の変換結果（同じ文脈で読みが伸びているときは投機的ドラフトとして 0ms で使える）
        val prevDraft = if (lastLoopLeft == leftContext && lastLoopRight == loopRight && lastLoopTop.isNotEmpty() &&
            lastLoopReading.isNotEmpty() && reading.startsWith(lastLoopReading)
        ) {
            lastLoopTop
        } else {
            null
        }
        val dictHyp = if (isStandalone) "" else allFromDict.firstOrNull().orEmpty()

        // 1. 下書き（高速 [2,2,2] prefix、専用 prefix_session で <hyp> なし KV キャッシュ維持）。
        //    immediate / ライブ変換の下書き非表示時は省く（v5 standalone は辞書下書きを使わずモデル単体）
        var stage1Top: String? = null
        if (!immediate && !draftForVerifierOnly) {
            val t0 = SystemClock.elapsedRealtime()
            val draftScores = FloatArray(MAX_CANDIDATES)
            val initDrafts = if (isStandalone) {
                listOfNotNull(prevDraft)
            } else {
                listOfNotNull(prevDraft).ifEmpty { allFromDict.take(1) }
            }
            val raw = NativeLoopConverter.refine(
                lh, leftContext, "", reading, "",
                packedPrefix.surfaces, packedPrefix.readings, packedPrefix.classes,
                packedPrefix.related, packedPrefix.examples, packedPrefix.slots,
                softPositions, softChars, softWeights,
                drafts = if (initDrafts.isEmpty()) null else initDrafts.toTypedArray(),
                isPrefix = true, nAlternatives = 0, maxTokens = maxTokens, scoresOut = draftScores,
            ) ?: return
            if (latest.get() != id) return
            val best = if (raw.isEmpty()) 0f else draftScores.take(raw.size).max()
            val kept = raw.filterIndexed { i, _ -> draftScores[i] >= best - DROP_MARGIN }
            stage1Top = kept.firstOrNull()
            if (stage1Top != null) {
                lastLoopLeft = leftContext
                lastLoopRight = loopRight
                lastLoopReading = reading
                lastLoopTop = stage1Top
            }
            val draftCands = when {
                isStandalone -> kept.ifEmpty { listOf(reading) }
                dictionaryFirst && listedDict.isNotEmpty() -> (listedDict.take(DICTIONARY_FIRST_CANDIDATES) + kept).distinct()
                kept.isNotEmpty() -> kept
                else -> listedDict.ifEmpty { listOf(reading) }
            }
            Log.d(TAG, "loop draft [2,2,2] standalone=$isStandalone ${SystemClock.elapsedRealtime() - t0}ms len=${reading.length} ctx=${leftContext.length} rctx=${loopRight.length} soft=${softPositions?.size ?: 0} ent=${prefixEntries.size} n=${draftCands.size}")
            deliver(id, Result(reading, draftCands, reranked = false), onResult)
        }

        // 2. 確定変換（v5 standalone は <hyp> なし・辞書リランキングなしのモデル単体デコード @ [4,4,4]、
        //    v3.2 は辞書 1-best を <hyp> へ注入し辞書 N-best＋ニューラル候補を共有 KV 上で一括検証・再ランク）
        val wait = if (immediate) 0L else (rerankDelayMs - (SystemClock.elapsedRealtime() - requestedAt)).coerceAtLeast(0L)
        val future = worker.schedule({
            if (latest.get() != id) return@schedule
            val curLh = loopHandle
            if (curLh == 0L) return@schedule
            val t1 = SystemClock.elapsedRealtime()
            val nAlts = if (branches > BRANCHES) 6 else ALTERNATIVES
            val refineDrafts = if (isStandalone) {
                listOfNotNull(stage1Top, prevDraft).distinct()
            } else {
                buildLoopDictRerankDrafts(reading, allFromDict, stage1Top, prevDraft)
            }
            val finalScores = FloatArray(MAX_CANDIDATES)
            val raw = NativeLoopConverter.refine(
                curLh, leftContext, loopRight, reading, dictHyp,
                packedFinal.surfaces, packedFinal.readings, packedFinal.classes,
                packedFinal.related, packedFinal.examples, packedFinal.slots,
                softPositions, softChars, softWeights,
                drafts = if (refineDrafts.isEmpty()) null else refineDrafts.toTypedArray(),
                isPrefix = false, nAlternatives = nAlts, maxTokens = maxTokens, scoresOut = finalScores,
            ) ?: return@schedule
            if (latest.get() != id) return@schedule
            val best = if (raw.isEmpty()) 0f else finalScores.take(raw.size).max()
            val keptPairs = raw.indices
                .filter { finalScores[it] >= best - DROP_MARGIN }
                .map { raw[it] to finalScores[it] }
            val softUncertainty = if (softPositions != null && softPositions.isNotEmpty()) 1f else 0f
            val kept = if (isStandalone) {
                keptPairs.map { it.first }
            } else {
                applyLoopFaithfulnessGuardrail(
                    candidates = keptPairs.map { it.first },
                    scores = keptPairs.map { it.second },
                    reading = reading,
                    dictCandidates = if (systemDict) allFromDict else emptyList(),
                    dictScores = if (systemDict) dictScores else FloatArray(0),
                    hasActiveUserEntry = finalEntries.isNotEmpty(),
                    softUncertainty = softUncertainty,
                )
            }
            if (kept.isNotEmpty()) {
                lastLoopLeft = leftContext
                lastLoopRight = loopRight
                lastLoopReading = reading
                lastLoopTop = kept[0]
            }
            val candidates = if (isStandalone) {
                kept.ifEmpty { listOf(reading) }.distinct()
            } else if (dictionaryFirst && listedDict.isNotEmpty()) {
                (listedDict.take(DICTIONARY_FIRST_CANDIDATES) + kept).distinct()
            } else {
                (kept + if (systemDict) listedDict else emptyList()).ifEmpty { listOf(reading) }.distinct()
            }
            Log.d(TAG, "loop refine [4,4,4] standalone=$isStandalone hyp=${dictHyp.length} rctx=${loopRight.length} alts=$nAlts drafts=${refineDrafts.size} ent=${finalEntries.size} ${SystemClock.elapsedRealtime() - t1}ms len=${reading.length} ctx=${leftContext.length} n=${candidates.size}")
            val refinedClause = liveClause(dict, clauseOf, reading, kept.ifEmpty { candidates })
            deliver(id, Result(reading, candidates, reranked = true, clause = refinedClause), onResult, key)
        }, wait, TimeUnit.MILLISECONDS)
        synchronized(timerLock) {
            if (latest.get() == id) {
                pendingRerank?.cancel(false)
                pendingRerank = future
            } else {
                future.cancel(false)
            }
        }
    }

    /**
     * 辞書で見て、打ち間違いを直した読みのほうがよければ、直した読みでもう一度変換して候補に足す。
     * 直す根拠が強ければ（[TYPO_CONFIDENT_MARGIN] 以上）1位に、弱ければ2番目に入れる。
     */
    private fun withTypoCorrection(
        id: Long, candidates: List<String>, topScore: Float, gen: Long, scorer: Long, dict: Long,
        reading: String, leftContext: String, rightContext: String,
        topic: String, style: String, preference: String, maxTokens: Int, keyTypos: KeyTypos?,
    ): List<String> {
        val margin = FloatArray(1)
        val fixed = correctReading(dict, reading, keyTypos, margin) ?: return candidates
        if (latest.get() != id) return candidates
        // 根拠が弱いときは、直した読みで変換し直さない（確かめ直しがもう1回走って、結果が出るのが遅くなるため）
        if (margin[0] < TYPO_MIN_MARGIN) {
            Log.d(TAG, "typo skipped margin=${margin[0]}")
            return candidates
        }
        val t0 = SystemClock.elapsedRealtime()
        val drafts = NativeConverter.dictConvert(dict, fixed, DICTIONARY_CANDIDATES, null) ?: emptyArray()
        // ここで確かめ直しがもう1回走るぶん、結果が出るのは遅くなる。迷った位置からの別候補（ALTERNATIVES）を省けば
        // 1割ほど速くなるが、1位の正解が下がる（辞書を下書きにした確かめ直しで、AJIMEE-Bench 172 → 168 / 200、
        // 短文 411 → 410 / 500）ので省かない。直した読みが見つかるのは、隣のキーの打ち間違いらしいときだけ
        val correctedScores = FloatArray(MAX_CANDIDATES)
        val corrected = NativeConverter.refine(
            gen, scorer, "", leftContext, rightContext, fixed, topic, style, preference,
            drafts, maxTokens, ALTERNATIVES, dict, DICTIONARY_WEIGHT, USER_WORD_BONUS, correctedScores,
        )
        if (corrected.isNullOrEmpty()) {
            Log.d(TAG, "typo refine ${SystemClock.elapsedRealtime() - t0}ms margin=${margin[0]} n=${corrected?.size ?: -1}")
            return candidates
        }
        // 1位に出すのは、辞書で見て直す根拠が強く、しかも確かめ役（モデル）から見ても直した読みの変換のほうが
        // 確からしいときだけ。辞書の点数だけで決めると、正しく打った語が、隣のキーのよくある語に置き換わることがある
        val gain = correctedScores[0] - topScore
        val first = margin[0] >= TYPO_CONFIDENT_MARGIN && gain >= TYPO_MODEL_GAIN
        Log.d(TAG, "typo refine ${SystemClock.elapsedRealtime() - t0}ms margin=${margin[0]} gain=$gain first=$first n=${corrected.size}")
        val head = if (first) listOf(corrected[0]) else candidates.take(1) + corrected[0]
        return (head + candidates + corrected.drop(1).take(2)).distinct()
    }

    /**
     * 打ち間違いを直した読み。隣のキーの押し間違い（[keyTypos]）を辞書で比べる。
     * ローマ字にならない英字が残っているとき（「kpんにちは」）は、打ち直した読みのうち辞書の点数から起きにくさを
     * 引いたものが一番よいものを、根拠が強いものとして使う
     */
    private fun correctReading(dict: Long, reading: String, keyTypos: KeyTypos?, margin: FloatArray): String? {
        if (keyTypos != null && keyTypos.fixes.isNotEmpty() && reading.any { it in 'a'..'z' }) {
            val score = FloatArray(1)
            var best: String? = null
            var bestScore = Float.NEGATIVE_INFINITY
            for ((fix, cost) in keyTypos.fixes) {
                if (NativeConverter.dictConvert(dict, fix, 1, score).isNullOrEmpty()) continue
                val s = score[0] - cost
                if (s > bestScore) {
                    bestScore = s
                    best = fix
                }
            }
            if (best != null) {
                margin[0] = TYPO_CONFIDENT_MARGIN
                Log.d(TAG, "key typo whole fix n=${keyTypos.fixes.size}")
                return best
            }
        }
        // 直し方は隣のキーの候補だけ。濁点などの付け忘れの表（azooKey と同じもの）は、かなを直接打つフリック入力で
        // 起きる打ち間違いのためのもので、このキーボードのローマ字入力では起きず（「か」と「が」は k と g）、
        // 打ち間違いのない入力の正解を減らすだけだった（AJIMEE-Bench で 174 → 170問）ので使わない
        if (keyTypos == null) return null
        // 隣のキーの候補は、指がキーの境目寄りに落ちたもの（重みが小さいもの）だけを使う。
        // 真ん中を押したキーまで「隣だったかもしれない」と見ると、正しく打った語が置き換わる（[KeyTypos.MAX_KEY_COST]）
        val use = keyTypos.positions.indices.filter { keyTypos.costs[it] <= KeyTypos.MAX_KEY_COST }
        if (use.isEmpty()) return null
        return NativeConverter.dictCorrectReadingEx(
            dict, reading,
            IntArray(use.size) { keyTypos.positions[use[it]] },
            IntArray(use.size) { keyTypos.chars[use[it]] },
            FloatArray(use.size) { keyTypos.costs[use[it]] },
            false, margin,
        )
    }

    /** 打鍵のすき間の確かめ直しに要るもの（1回の [request] ごと） */
    private class ChunkJob(
        val id: Long, val fullStarted: AtomicBoolean, val rewriterModel: ZenzModel, val scorerModel: ZenzModel, val dict: Long,
        val reading: String, val left: String, val topic: String, val style: String, val preference: String,
        val systemDict: Boolean, val onResult: (Result) -> Unit,
    )

    /**
     * 打鍵のすき間の確かめ直しを1文節ぶん進める。打っている位置から [CHUNK_DISTANCE] 文字より離れた部分だけを、
     * 先頭から順に、前の部分の確かめ直した表記を左の文脈にして確かめ直す。端まで来たら先頭に戻ってもう一周する
     * （後ろの読みが増えた分、右の文脈が変わるので）。新しい打鍵・文全体の確かめ直しが始まったら止まる
     */
    private fun runChunk(job: ChunkJob) {
        if (latest.get() != job.id || job.fullStarted.get()) return
        val scorer = chunkHandle(job.scorerModel).takeIf { it != 0L } ?: return
        val rewriter = if (job.rewriterModel == job.scorerModel) scorer else chunkHandle(job.rewriterModel).takeIf { it != 0L } ?: return
        // 読むのに時間がかかったときは、そのあいだに次の打鍵が来ているかもしれない
        if (latest.get() != job.id || job.fullStarted.get()) return
        val reading = job.reading
        val limit = reading.length - CHUNK_DISTANCE
        if (limit < MIN_CHUNK) return
        // 左の文脈が変わった、または読みの前のほうが変わったら、はじめから
        var st = chunks
        if (st == null || st.left != job.left || !reading.startsWith(chunksReading.take(st.coveredEnd()))) {
            st = Chunks(job.left)
        }
        st.trim(limit)
        chunks = st
        chunksReading = reading
        if (st.pos >= limit) {
            st.pos = 0
            st.rounds++
        }
        if (st.rounds >= MAX_CHUNK_ROUNDS) return
        val start = st.pos
        // 文節の終わり（辞書の切れ目）。短すぎれば次の切れ目までつなげる。limit を越えるなら、この周はここまで
        var end = start
        while (end - start < MIN_CHUNK) {
            val rest = reading.substring(end)
            val cut = NativeConverter.dictFirstClauseEnd(job.dict, rest)
            val next = if (cut in 1 until rest.length) end + cut else reading.length
            if (next > limit) break
            end = next
        }
        if (end <= start) {
            st.pos = limit
            worker.execute { runChunk(job) }
            return
        }
        val before = st.surfaceUpTo(start)
        if (before == null) {
            st.pos = 0
            return
        }
        val piece = reading.substring(start, end)
        val right = reading.substring(end, minOf(reading.length, end + CHUNK_RIGHT_CONTEXT))
        val t0 = SystemClock.elapsedRealtime()
        val drafts = NativeConverter.dictConvert(job.dict, piece, DICTIONARY_CANDIDATES, null)?.toList().orEmpty()
        val scores = FloatArray(MAX_CANDIDATES)
        val refined = NativeConverter.refine(
            rewriter, scorer, "", job.left + before, right, piece, job.topic, job.style, job.preference,
            drafts.ifEmpty { listOf(piece) }.toTypedArray(), (piece.length * 2 + 8).coerceAtMost(64), 0,
            job.dict, if (job.systemDict) DICTIONARY_WEIGHT else 0f, USER_WORD_BONUS, scores,
        )
        if (latest.get() != job.id || job.fullStarted.get()) return
        val surface = refined?.firstOrNull()?.let { TrailingMarks.strip(it, piece) } ?: return
        st.put(start, end, surface)
        st.pos = end
        val covered = st.coveredEnd()
        Log.d(TAG, "chunk ${SystemClock.elapsedRealtime() - t0}ms at=$start..$end covered=$covered len=${reading.length} round=${st.rounds}")
        st.surfaceUpTo(covered)?.let { shown ->
            deliver(job.id, Result(reading.substring(0, covered), listOf(shown), reranked = true, partial = true), job.onResult)
        }
        worker.execute { runChunk(job) }
    }

    /** 辞書の候補のうち、辞書の1位から点数が離れすぎていないもの（文字の区切りを誤った崩れた候補を除く） */
    private fun dictListed(all: List<String>, scores: FloatArray): List<String> =
        all.filterIndexed { i, _ -> scores[i] >= scores[0] - DICTIONARY_LISTED_MARGIN }

    /** 辞書で見た、読みの最初の文節の終わり。切れ目がなければ 0（文全体を使う） */
    fun firstClauseEnd(reading: String): Int {
        val dict = dictionary
        return if (dict != 0L) NativeConverter.dictFirstClauseEnd(dict, reading) else 0
    }

    /**
     * ライブ変換の最初の文節（[request] の clauseOf に対するもの）。
     * 切れ目は、仮表示のもとになる候補（candidates のうち [TrailingMarks.shown]）を辞書の語の並びとして読んで決める。
     * 辞書だけで変換したときの切れ目を使うと、表示している語の途中で切れることがある（表示が「今日歯医者に行く」なのに
     * 切れ目が「きょうは」）。語の並びとして読めないとき（辞書にない語を含む）だけ、辞書だけの切れ目を使う
     */
    private fun liveClause(dict: Long, clauseOf: String?, reading: String, candidates: List<String>): Clause? {
        if (clauseOf == null || dict == 0L) return null
        val shown = if (clauseOf == reading) TrailingMarks.shown(candidates, reading) else null
        val end = if (shown != null) NativeConverter.dictFirstClauseEndOf(dict, reading, shown) else -1
        val clause = if (end < 0) firstClause(dict, clauseOf) else clauseAt(dict, clauseOf, end)
        Log.d(TAG, "clause end=$end len=${reading.length} fromShown=${end >= 0} prefix=${clause?.reading?.length ?: 0}")
        return alignClause(dict, clause, clauseOf, reading, candidates)
    }

    /** kana の最初の文節（辞書だけで変換したときの切れ目まで）と、その読みの辞書の候補 */
    private fun firstClause(dict: Long, kana: String): Clause? = clauseAt(dict, kana, NativeConverter.dictFirstClauseEnd(dict, kana))

    /** kana の先頭 end 文字を文節にする（読み全体より短いときだけ）。候補は、その読みを辞書だけで変換したもの */
    private fun clauseAt(dict: Long, kana: String, end: Int): Clause? {
        if (end !in 1 until kana.length) return null
        val prefix = kana.substring(0, end)
        val candidates = NativeConverter.dictConvert(dict, prefix, CLAUSE_CANDIDATES, null)?.toList().orEmpty()
        return Clause(prefix, candidates)
    }

    /**
     * 文全体の候補（candidates。よい順）の上位について、最初の文節に当たる部分を辞書で対応付けて [Clause.modelSurfaces] に入れる。
     * 文節の候補は辞書だけで作っているので、そのままだと先頭が「いま表示している文全体の変換」と違う表記になることがある。
     * 文節の切れ目を求めた読み（clauseOf）と変換した読み（reading）が違うときは、位置が合わないので何もしない
     */
    private fun alignClause(dict: Long, clause: Clause?, clauseOf: String?, reading: String, candidates: List<String>): Clause? {
        if (clause == null || dict == 0L || clauseOf != reading || candidates.isEmpty()) return clause
        // 仮表示のもとになる候補は必ず含める
        val top = (listOfNotNull(TrailingMarks.shown(candidates, reading)) + candidates).distinct().take(CLAUSE_MODEL_CANDIDATES)
        val surfaces = NativeConverter.dictAlignPrefix(dict, reading, clause.reading.length, top.toTypedArray()) ?: return clause
        val map = LinkedHashMap<String, String>()
        top.forEachIndexed { i, text -> surfaces.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { map[text] = it } }
        Log.d(TAG, "clause align n=${top.size} aligned=${map.size} prefix=${clause.reading.length}")
        return if (map.isEmpty()) clause else clause.copy(modelSurfaces = map)
    }

    /** 辞書で見た、読みの最初の語の終わり。切れ目がなければ 0 */
    fun firstWordEnd(reading: String): Int {
        val dict = dictionary
        if (dict == 0L || reading.isEmpty()) return 0
        return NativeConverter.dictWordEnd(dict, reading, 0, IntArray(0), FloatArray(0))
    }

    private fun applyUserWords(words: List<UserWord>) {
        val dict = dictionary
        if (dict == 0L) return
        val n = NativeConverter.dictSetUserWords(dict, words.map { it.reading }.toTypedArray(), words.map { it.word }.toTypedArray())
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
        /**
         * ライブ変換の最初の文節に出す、辞書の候補の数。12 だと、「かき」の「柿」（辞書の14番目）のような語が
         * 候補に入らなかった。選び始めたときに確かめ役が文脈つきで並べ直す（[rankCandidates]）ので、数を増やしても
         * 上のほうに文脈に合わない語が並ぶことはない
         */
        private const val CLAUSE_CANDIDATES = 24
        /** 文節に当たる部分を求める、文全体の候補の数（上位から） */
        private const val CLAUSE_MODEL_CANDIDATES = 6
        const val MAX_CANDIDATES = 16
        /** 覚えておく最近の最終結果の数 */
        private const val RESULT_CACHE = 64
        /** 採点役が迷った位置から作る別候補の数 */
        private const val ALTERNATIVES = 4
        /** GPU を使うときに載せる層の数（全部） */
        const val GPU_LAYERS = 99
        /** 確かめ直しに足す、辞書だけで変換した候補の数 */
        private const val DICTIONARY_CANDIDATES = 3
        /** 打っている途中の確かめ直しは、打っている位置からこの文字数より前の部分だけ */
        const val CHUNK_DISTANCE = 8
        /** 打っている途中の確かめ直しの、1回の最小の長さ（これより短い文節は次とつなげる） */
        private const val MIN_CHUNK = 3
        /** 打っている途中の確かめ直しで、右の文脈として見せる後ろの読みの長さ */
        private const val CHUNK_RIGHT_CONTEXT = 12
        /** 先頭から確かめ直す周の上限（同じ打鍵のすき間で、何度も同じ所を確かめ直さない） */
        private const val MAX_CHUNK_ROUNDS = 3
        /** 打っている途中の確かめ直しを使うとき、文全体を確かめ直すまでに待つ時間 */
        private const val FULL_VERIFY_PAUSE_MS = 150L
        /** 打鍵のすき間の確かめ直し用のコンテキスト設定（単一文節・辞書下書き上位3件のため小さく抑える） */
        private const val CHUNK_SEQ_MAX = 8
        private const val CHUNK_N_CTX = 256
        private const val CHUNK_N_OUTPUTS_MAX = 128
        /** メインコンテキストの同時出力上限（これを超える採点は自動で分割実行される） */
        private const val MAIN_N_OUTPUTS_MAX = 256
        /** ライブ変換の最初の文節で、辞書のN-bestから下書きに使う数 */
        private const val DICTIONARY_FIRST_CANDIDATES = 12
        /** 辞書優先のとき、補助として足すモデル候補の数 */
        private const val DICTIONARY_FIRST_MODEL = 4
        /** 候補の後ろに並べる辞書の候補の数の上限と、辞書の1位から許す点数の差 */
        private const val DICTIONARY_LISTED = 32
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
        /**
         * 打ち間違いを直した候補を出すのに必要な、辞書の点数の差。これより小さければ、直した読みでの変換し直しをしない。
         * 実機では、確かめ直し58回のうち11回で変換し直しが走り（1回 19〜64ms の上乗せ）、差は 0.07〜3.9 で、
         * どれも1位に出す基準（[TYPO_CONFIDENT_MARGIN]）に届いていなかった。
         * キーの配置から打鍵を模擬して測ると（指の位置のばらつきは仮定。Anthy と短文の読み約1400文）、
         * 下限 0 / 3 / 6 のとき、打ち間違いのない文で変換し直しが走る割合は 12.5% / 6.3% / 3.9%、
         * 隣のキーを1つ押し間違えた文を正しい読みに直せる割合は 78.3% / 74.2% / 70.7%。
         * 打ち間違いのない文のほうがずっと多いので、弱い根拠で走るものはほとんどが無駄になる
         */
        private const val TYPO_MIN_MARGIN = 3f
        /**
         * 直した読みの変換を1位に出すのに必要な、確かめ役の点数（対数確率）の差：直した読みの1位 − 打ったままの読みの1位。
         * 模擬した打鍵では、誤作動（正しく打ったのに置き換わる）で中央値 -0.03、正しい訂正で中央値 0.79 だった。
         * [KeyTypos.MAX_KEY_COST] で対象を絞ったうえでこの確認を重ねると、1位の正解率は正しく打った文で 74.3%（訂正しないのと同じ）、
         * 隣のキーを1つ押し間違えた文で 40.0%。
         * 届かなければ2番目に出す
         */
        private const val TYPO_MODEL_GAIN = 0f
        /**
         * 下書きを表示しないとき（ライブ変換）は、モデルで下書きを書かずに辞書の候補を下書きにする。
         * 下書きは確かめ直しを速くするためのもので、1位は確かめ役が決めるので、ほとんど変わらない。
         * Mac（4スレッド）で xsmall の下書き（枝分かれ4）と比べると、1位の正解は AJIMEE-Bench 172 → 172 / 200、
         * Anthy コーパス 1230 → 1229 / 1745、短文 412 → 411 / 500。1回の変換の時間（下書き＋確かめ直し）は
         * 112 → 72ms、69 → 46ms、93 → 52ms。1文字ずつ打ったときの1文の合計は 3.6 → 1.9秒、1.15 → 0.68秒。
         * 候補のどこかに正解がある割合は少し下がる（Anthy 1517 → 1500、短文 469 → 465）ので、
         * 候補を多く見せる変換一覧を開いているときは、これまでどおりモデルで下書きを書く
         */
        private const val DRAFT_FROM_DICTIONARY = true
        /** 先頭の候補との対数確率の差がこれより大きい候補は捨てる */
        const val DROP_MARGIN = 10f
        /**
         * [rankCandidates] で辞書から足す候補に許す、いちばんよい候補との点数（対数確率）の差。
         * 「隣の客はよく」のあとの「かき」で、「柿」は差 2.6（文脈なしで 3.7）。10 まで許すと「家き」「か気」のような
         * 崩れた候補（差 6.5 以上）が入る
         */
        private const val RANK_ADD_MARGIN = 6f
        /** [rankCandidates] で採点する候補の数の上限（推論3回ぶん） */
        private const val RANK_MAX = 3 * SEQ_MAX
        /** Looped MatQuant の入力途中（prefix）と確定変換（final）のビットスケジュール */
        private val LOOP_PREFIX_BITS = intArrayOf(2, 2, 2)
        private val LOOP_FINAL_BITS = intArrayOf(4, 4, 4)
        /** Looped v3 の <ent> スロット上限（読み一致のみ注入するため通常 0〜3 件） */
        internal const val LOOP_MAX_ENTRIES = 8
        /**
         * Looped の1候補の長さの上限。「・」のように語彙にない文字は1文字で3トークン使う。上限に当たると文が途中で切れるので、
         * 長い読みでも読みの2倍を残す（文脈長 [N_CTX] に入る分にはエンジン側で切り詰める）
         */
        internal fun loopMaxTokens(readingLength: Int): Int = (readingLength * 2 + 8).coerceAtMost(256)
        /** <ent> 全体の文字数の目安。文脈（左40・右32）、読み、辞書の候補、出力と合わせて [N_CTX] に収まるように決めた */
        internal const val LOOP_ENTRY_BUDGET = 128
        internal const val LOOP_MAX_RELATED = 5
        internal const val LOOP_MAX_EXAMPLE_CHARS = 40
        /** Looped v3 の共有 KV 一括再ランクへ渡す候補上限（上位の多様な辞書 N-best 3〜4 件をバッチ採点） */
        internal const val LOOP_DICT_RERANK_CANDS = 4
        /**
         * 読み忠実性ガードレール（v3.1）：
         * 明確な入力（soft keystroke 不確実性なし・登録語なし・辞書コスト正常）で、
         * 辞書候補にもひらがな／カタカナにも含まれない別読み候補がわずかな対数確率差で 1 位を奪う
         * 過剰訂正を防ぐための必要マージン。本物の誤打訂正（+5〜+10）は余裕で通過する。
         */
        internal const val LOOP_FAITHFULNESS_MARGIN = 2.5f
        /** 辞書 1 位の Viterbi 点数がこれ未満なら「崩れた／未知語まみれ」とみなしガードレールを外す */
        private const val LOOP_DICT_NORMAL_COST_PER_CHAR = -8.5f
        private const val LOOP_DICT_NORMAL_COST_BASE = -10.0f

        /** Looped v4 `<rctx>` 右文脈の最大文字数（`getTextAfterCursor(32, 0)` 相当・C++ 側 48 tok 上限以内） */
        internal const val LOOP_MAX_RIGHT_CONTEXT_CHARS = 32

        /**
         * Looped v4 `<rctx>` 用に右文脈を整形する。
         * 改行以降（別段落）は切り捨て、最大 [maxChars] 文字までに収める。空または改行のみなら `""`。
         */
        internal fun sanitizeLoopRightContext(right: String, maxChars: Int = LOOP_MAX_RIGHT_CONTEXT_CHARS): String {
            if (right.isEmpty() || maxChars <= 0) return ""
            val nl = right.indexOfAny(charArrayOf('\n', '\r'))
            val line = if (nl >= 0) right.substring(0, nl) else right
            if (line.isEmpty()) return ""
            return if (line.length > maxChars) line.substring(0, maxChars) else line
        }

        internal fun normalizeKanaToHiragana(s: String): String {
            val sb = StringBuilder(s.length)
            for (ch in s) {
                sb.append(if (ch in '\u30A1'..'\u30F6') (ch.code - 0x60).toChar() else ch)
            }
            return sb.toString()
        }

        internal fun hiraganaToKatakana(s: String): String {
            val sb = StringBuilder(s.length)
            for (ch in s) {
                sb.append(if (ch in '\u3041'..'\u3096') (ch.code + 0x60).toChar() else ch)
            }
            return sb.toString()
        }

        /**
         * v3 `reading_filter_ent=True` 相当のユーザー辞書フィルタ。
         * - 読みが `<in>` の部分文字列として一致する語を最優先（priority 0）
         * - 入力途中（`isPrefix=true`）では、`<in>` 末尾 2 文字以上が登録語の読みの前方一致になる語も候補に含める（priority 1）
         */
        internal fun filterLoopEntries(
            userWords: List<UserWord>,
            reading: String,
            isPrefix: Boolean,
            limit: Int = LOOP_MAX_ENTRIES,
        ): List<UserWord> {
            if (userWords.isEmpty() || reading.isEmpty() || limit <= 0) return emptyList()
            val normReading = normalizeKanaToHiragana(reading)
            val matched = ArrayList<Triple<Int, Int, UserWord>>()
            for (pair in userWords) {
                val yomi = pair.reading
                val surf = pair.word
                if (yomi.isEmpty() || surf.isEmpty()) continue
                val normYomi = normalizeKanaToHiragana(yomi)
                if (normReading.contains(normYomi)) {
                    matched.add(Triple(0, -normYomi.length, pair))
                } else if (isPrefix && normYomi.length >= 2 && normReading.length >= 2) {
                    val maxLen = minOf(normReading.length, normYomi.length)
                    var hit = false
                    for (len in maxLen downTo 2) {
                        if (normReading.regionMatches(normReading.length - len, normYomi, 0, len)) {
                            hit = true
                            break
                        }
                    }
                    if (hit) matched.add(Triple(1, -normYomi.length, pair))
                }
            }
            if (matched.isEmpty()) return emptyList()
            matched.sortWith(compareBy<Triple<Int, Int, UserWord>> { it.first }.thenBy { it.second })
            return fitLoopEntries(matched.take(limit).map { it.third })
        }

        /**
         * 登録語が長くなりすぎて文脈長（[N_CTX]）からあふれないようにする。1語ごとに関連語と例文を切り詰め、
         * 全体で [budget] 文字を超える語は、例文、関連語の順に省く。読みと語も入らなければ、その語から後ろは渡さない
         */
        internal fun fitLoopEntries(entries: List<UserWord>, budget: Int = LOOP_ENTRY_BUDGET): List<UserWord> {
            var left = budget
            val out = ArrayList<UserWord>(entries.size)
            for (e in entries) {
                val base = e.word.length + e.reading.length + 4
                if (base > left) break
                left -= base
                val related = e.related.take(LOOP_MAX_RELATED)
                val relatedCost = related.sumOf { it.length + 1 }
                val keepRelated = related.isNotEmpty() && relatedCost <= left
                if (keepRelated) left -= relatedCost
                // 途中で切れた例文は手がかりとして崩れるので、長すぎるものは使わない
                val keepExample = e.example.isNotEmpty() && e.example.length <= LOOP_MAX_EXAMPLE_CHARS && e.example.length + 1 <= left
                if (keepExample) left -= e.example.length + 1
                out += e.copy(related = if (keepRelated) related else emptyList(), example = if (keepExample) e.example else "")
            }
            return out
        }

        /**
         * 確定変換の共有 KV 再ランク（`NativeLoopConverter.refine`）へ渡す候補リストを組み立てる。
         * 先頭候補（[stage1Top] または辞書 1-best）を投機的検証ドラフトとし、上位の多様な辞書 N-best、
         * 直前結果、純ひらがな／カタカナフォールバックを重複排除して [maxDrafts] 件まで収める。
         */
        internal fun buildLoopDictRerankDrafts(
            reading: String,
            dictCandidates: List<String>,
            stage1Top: String?,
            prevDraft: String?,
            maxDrafts: Int = LOOP_DICT_RERANK_CANDS,
        ): List<String> {
            if (maxDrafts <= 0) return emptyList()
            val out = LinkedHashSet<String>(maxDrafts + 2)
            fun tryAdd(s: String?) {
                if (!s.isNullOrEmpty() && out.size < maxDrafts) out.add(s)
            }
            tryAdd(stage1Top)
            // 辞書 N-best 上位（多様な同音異義語・複合語を確実に共有 KV バッチ採点へ載せる）
            val dictCap = minOf(dictCandidates.size, maxOf(3, maxDrafts - 1))
            for (i in 0 until dictCap) {
                tryAdd(dictCandidates[i])
            }
            tryAdd(prevDraft)
            if (reading.isNotEmpty() && out.size < maxDrafts) {
                tryAdd(reading)
                if (reading.length <= 6 && out.size < maxDrafts) {
                    val kata = hiraganaToKatakana(reading)
                    if (kata != reading) tryAdd(kata)
                }
            }
            return out.toList()
        }

        /**
         * v3.1 読み忠実性ガードレール。
         * - 登録語（`<ent>`）が有効なとき、辞書候補が空／異常コストのとき、または soft keystroke の不確実性があるときは
         *   マージンを自動的に下げる（`softUncertainty >= 1f` で `0f`）。
         * - それ以外の通常入力では、読み忠実な候補（正常な辞書候補、純ひらがな／カタカナ）に含まれないニューラル候補へ
         *   `-effectiveMargin` を課して再順位付けする（候補自体は削除せず 2 位等に残す）。
         */
        internal fun applyLoopFaithfulnessGuardrail(
            candidates: List<String>,
            scores: List<Float>,
            reading: String,
            dictCandidates: List<String>,
            dictScores: FloatArray,
            hasActiveUserEntry: Boolean,
            softUncertainty: Float = 0f,
            margin: Float = LOOP_FAITHFULNESS_MARGIN,
        ): List<String> {
            if (candidates.size <= 1 || scores.size < candidates.size) return candidates
            if (hasActiveUserEntry || reading.isEmpty() || dictCandidates.isEmpty() || margin <= 0f) return candidates

            val effectiveMargin = margin * (1f - softUncertainty.coerceIn(0f, 1f))
            if (effectiveMargin <= 1e-4f) return candidates

            // 辞書の 1 位コストが未知語ペナルティ等で異常に低い場合は誤打入力とみなしガードレールを外す
            if (dictScores.isNotEmpty()) {
                val minNormalCost = LOOP_DICT_NORMAL_COST_PER_CHAR * reading.length + LOOP_DICT_NORMAL_COST_BASE
                if (dictScores[0] < minNormalCost) return candidates
            }

            // 読みに忠実な候補集合（辞書上位＋純ひらがな／カタカナ）
            val faithful = HashSet<String>(dictCandidates.size + 4)
            if (dictScores.size >= dictCandidates.size && dictScores.isNotEmpty()) {
                val topDictScore = dictScores[0]
                for (i in dictCandidates.indices) {
                    if (dictScores[i] >= topDictScore - DICTIONARY_LISTED_MARGIN) {
                        faithful.add(dictCandidates[i])
                    }
                }
            } else {
                faithful.addAll(dictCandidates)
            }
            faithful.add(reading)
            faithful.add(normalizeKanaToHiragana(reading))
            faithful.add(hiraganaToKatakana(reading))

            // 読み忠実な候補が 1 件もニューラル候補に無い場合は並べ替えても変わらない
            if (candidates.none { it in faithful }) return candidates

            return candidates.indices
                .sortedByDescending { idx ->
                    val c = candidates[idx]
                    if (c in faithful) scores[idx] else scores[idx] - effectiveMargin
                }
                .map { candidates[it] }
        }
    }
}

/** 登録語を NativeLoopConverter に渡す形（語がなければすべて null） */
internal class LoopEntries(entries: List<UserWord>) {
    private val list = entries.takeIf { it.isNotEmpty() }
    val surfaces: Array<String>? = list?.map { it.word }?.toTypedArray()
    val readings: Array<String>? = list?.map { it.reading }?.toTypedArray()
    val classes: Array<String>? = list?.map { it.cls.ifEmpty { "その他" } }?.toTypedArray()
    val related: Array<String>? = list?.map { it.related.joinToString("\n") }?.toTypedArray()
    val examples: Array<String>? = list?.map { it.example }?.toTypedArray()
    val slots: IntArray? = list?.let { IntArray(it.size) { i -> i } }
}
