package dev.jpkeyboard.engine

/** 変換の中核（C++）の呼び口。1つのハンドルが1つのモデルを持つ。 */
internal object NativeConverter {
    init {
        System.loadLibrary("jpconv_jni")
    }

    /** gpuLayers：GPU（Vulkan）に載せる層の数。0 なら CPU だけ */
    external fun load(path: String, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int): Long

    /** nOutputsMax（0 で自動）と KV キャッシュ量子化（kvQ8）を指定してモデルを読む */
    external fun loadEx(
        path: String, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int, nOutputsMax: Int, kvQ8: Boolean,
    ): Long

    fun load(
        path: String, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int, nOutputsMax: Int, kvQ8: Boolean = false,
    ): Long = loadEx(path, threads, seqMax, nCtx, gpuLayers, nOutputsMax, kvQ8)

    /**
     * 開いてあるファイル（fd）の offset バイト目から始まるモデルを読む。APK の中のモデルを、書き出さずに直接読むのに使う。
     * fd は閉じない（呼び出し側が閉じる）。失敗なら 0
     */
    external fun loadFd(fd: Int, offset: Long, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int): Long

    external fun loadFdEx(
        fd: Int, offset: Long, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int, nOutputsMax: Int, kvQ8: Boolean,
    ): Long

    fun loadFd(
        fd: Int, offset: Long, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int, nOutputsMax: Int, kvQ8: Boolean = false,
    ): Long = loadFdEx(fd, offset, threads, seqMax, nCtx, gpuLayers, nOutputsMax, kvQ8)

    /** zenz 以外（LFM3 など）のモデルを読む。zenz 用のトークナイザー上書きをしない */
    external fun loadRaw(path: String, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int): Long

    external fun loadRawEx(
        path: String, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int, nOutputsMax: Int, kvQ8: Boolean,
    ): Long

    fun loadRaw(
        path: String, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int, nOutputsMax: Int, kvQ8: Boolean = false,
    ): Long = loadRawEx(path, threads, seqMax, nCtx, gpuLayers, nOutputsMax, kvQ8)

    /**
     * 既存モデル（handle）の重み・語彙を共有し、新しい推論コンテキスト（KV キャッシュ）だけを作る。
     * 親と子のどちらを先に [free] しても安全に解放される。失敗なら 0
     */
    external fun fork(handle: Long, threads: Int, seqMax: Int, nCtx: Int, nOutputsMax: Int, kvQ8: Boolean): Long

    fun fork(handle: Long, threads: Int, seqMax: Int, nCtx: Int, nOutputsMax: Int = 0): Long =
        fork(handle, threads, seqMax, nCtx, nOutputsMax, false)

    external fun free(handle: Long)
    external fun cancel(handle: Long)

    /** zenz 以外のモデルに生のプロンプトを渡し、貪欲法の続きを返す */
    external fun generateRaw(handle: Long, prompt: String, maxTokens: Int): String?

    /** GPU の機能を個別に止める環境変数を入れる（GGML_VK_DISABLE_... など）。モデルを読み込む前に呼ぶ */
    external fun setEnv(name: String, value: String)

    external fun generate(
        handle: Long, profile: String, left: String, right: String, reading: String,
        topic: String, style: String, preference: String,
        branches: Int, includeNoContext: Boolean, maxTokens: Int, scoresOut: FloatArray,
    ): Array<String>?

    external fun score(
        handle: Long, profile: String, left: String, right: String, reading: String,
        candidates: Array<String>,
    ): FloatArray?

    /**
     * reading を辞書で区切り、from 文字目（打ち終えた位置）を含む語の終わり（文字数）を返す。
     * 打った読みですでに語が完結していれば from。cuts（zenz が次の文字を決めかねた位置）と、その位置の確率 cutConfidence を
     * 渡すと、辞書で見て不自然でなければそこで止める（「りょうり｜にん」→「料理」）
     */
    external fun dictWordEnd(handle: Long, reading: String, from: Int, cuts: IntArray, cutConfidence: FloatArray): Int

    /** reading を辞書で区切ったときの、最初の文節の終わり（文字数）。切れ目がなければ 0 */
    external fun dictFirstClauseEnd(handle: Long, reading: String): Int

    /**
     * [dictFirstClauseEnd] と同じだが、切れ目を text（表示している変換結果）を辞書の語の並びとして読んだものから決める。
     * 切れ目がなければ 0、text を語の並びとして読めなければ -1（そのときは [dictFirstClauseEnd] を使う）
     */
    external fun dictFirstClauseEndOf(handle: Long, reading: String, text: String): Int

    /**
     * 変換結果（texts）それぞれの、読みの先頭 prefixChars 文字ぶんに当たる部分。
     * 辞書の語の並びとして対応が付かない、またはその位置で表記を分けられないものは null
     */
    external fun dictAlignPrefix(handle: Long, reading: String, prefixChars: Int, texts: Array<String>): Array<String?>?

    /**
     * 下書き（drafts）を verifier で確かめて直す。結果は点数の高い順。
     * dict が 0 でなければ、verifier の確率に辞書の点数（重み dictWeight）と、登録した語の加点（userWordBonus）を足して並べる
     */
    external fun refine(
        drafter: Long, verifier: Long, profile: String, left: String, right: String, reading: String,
        topic: String, style: String, preference: String,
        drafts: Array<String>, maxTokens: Int, alternatives: Int,
        dict: Long, dictWeight: Float, userWordBonus: Float, scoresOut: FloatArray,
    ): Array<String>?

    /** 辞書（tools/pack_dictionary.py でまとめたファイル）を読み込む。失敗なら 0。path が空なら、登録した語だけの空の辞書 */
    external fun dictLoad(path: String): Long

    /** 開いてあるファイル（fd）の offset バイト目から length バイトを辞書として読む。fd は呼んだあと閉じてよい。失敗なら 0 */
    external fun dictLoadFd(fd: Int, offset: Long, length: Long): Long

    /** 登録した語を入れ替える。読みはひらがな */
    external fun dictSetUserWords(handle: Long, readings: Array<String>, words: Array<String>): Int
    external fun dictFree(handle: Long)

    /**
     * 打ち間違いを直した読み（カタカナ）。直す必要がなければ null。
     * 「読みの positions[k] 文字目は、本当は chars[k] だったかもしれない（重み weights[k]）」という候補（隣のキー）で直す。
     * kanaTable なら、濁点・半濁点・小書きの付け忘れの表も使う（かなを直接打つ入力用。ローマ字入力では使わない）。
     * marginOut[0] に、直した読みが打ったままの読みより辞書の点数でどれだけよいかが入る
     */
    external fun dictCorrectReadingEx(
        handle: Long, reading: String, positions: IntArray, chars: IntArray, weights: FloatArray,
        kanaTable: Boolean, marginOut: FloatArray,
    ): String?

    /** 辞書だけで変換した候補（辞書の点数の高い順）。scoresOut を渡すと、各候補の辞書の点数が入る */
    external fun dictConvert(handle: Long, reading: String, maxCandidates: Int, scoresOut: FloatArray?): Array<String>?
}
