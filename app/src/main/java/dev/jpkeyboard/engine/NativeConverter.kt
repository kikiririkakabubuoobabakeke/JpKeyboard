package dev.jpkeyboard.engine

/** 変換の中核（C++）の呼び口。1つのハンドルが1つのモデルを持つ。 */
internal object NativeConverter {
    init {
        System.loadLibrary("jpconv_jni")
    }

    /** gpuLayers：GPU（Vulkan）に載せる層の数。0 なら CPU だけ */
    external fun load(path: String, threads: Int, seqMax: Int, nCtx: Int, gpuLayers: Int): Long
    external fun free(handle: Long)
    external fun cancel(handle: Long)

    /** GPU の機能を個別に止める環境変数を入れる（GGML_VK_DISABLE_... など）。モデルを読み込む前に呼ぶ */
    external fun setEnv(name: String, value: String)

    external fun generate(
        handle: Long, profile: String, left: String, right: String, reading: String,
        branches: Int, includeNoContext: Boolean, maxTokens: Int, scoresOut: FloatArray,
    ): Array<String>?

    external fun score(
        handle: Long, profile: String, left: String, right: String, reading: String,
        candidates: Array<String>,
    ): FloatArray?

    /**
     * 打ちかけの読みの続きを予想した読み（カタカナ）。予想できなければ空文字列、失敗・打ち切りなら null。
     * firstOptions を渡すと、続きの書き出しをそのどれか（打ちかけのローマ字から入りうるかな）に限る。
     * confidenceOut[i] に、続きの i 文字目を選んだときの確率が入る（語の切れ目の直後で下がる）
     */
    external fun predictReading(
        handle: Long, profile: String, left: String, right: String, reading: String,
        firstOptions: Array<String>, maxChars: Int, confidenceOut: FloatArray?,
    ): String?

    /**
     * 語の残りの候補（予測変換の語まで専用のモデルで使う）。1文字目で枝分かれさせて、それぞれ語の終わりまで書いたものを
     * 確率の高い順に最大 nWords 個（カタカナ）。scoresOut に対数確率、endProbOut[0] に「打った読みのままで語が終わる確率」
     */
    external fun predictWords(
        handle: Long, profile: String, left: String, right: String, reading: String,
        firstOptions: Array<String>, nWords: Int, maxChars: Int, scoresOut: FloatArray, endProbOut: FloatArray,
    ): Array<String>?

    /**
     * hint（すでにある変換結果）を下書きにして reading を変換する。下書きと合っている部分はまとめて確かめるので速い。
     * 予測変換で、伸ばした読みを変換するときに使う。失敗・打ち切りなら null
     */
    external fun convertWithHint(
        handle: Long, profile: String, left: String, right: String, reading: String, hint: String, maxTokens: Int,
    ): String?

    /**
     * 予測変換をどこまで出すか。reading を辞書で区切り、from 文字目（打ち終えた位置）を含む語の終わり（文字数）を返す。
     * 打った読みですでに語が完結していれば from。cuts（zenz が次の文字を決めかねた位置）と、その位置の確率 cutConfidence を
     * 渡すと、辞書で見て不自然でなければそこで止める（「りょうり｜にん」→「料理」）
     */
    external fun dictWordEnd(handle: Long, reading: String, from: Int, cuts: IntArray, cutConfidence: FloatArray): Int

    /** reading を辞書で区切ったときの、最後の文節の手前の切れ目（文字数）。なければ 0 */
    external fun dictLastClauseEnd(handle: Long, reading: String): Int

    /** reading を辞書で区切ったときの、最初の文節の終わり（文字数）。切れ目がなければ 0 */
    external fun dictFirstClauseEnd(handle: Long, reading: String): Int

    /**
     * 下書き（drafts）を verifier で確かめて直す。結果は点数の高い順。
     * dict が 0 でなければ、verifier の確率に辞書の点数（重み dictWeight）と、登録した語の加点（userWordBonus）を足して並べる
     */
    external fun refine(
        drafter: Long, verifier: Long, profile: String, left: String, right: String, reading: String,
        drafts: Array<String>, maxTokens: Int, alternatives: Int,
        dict: Long, dictWeight: Float, userWordBonus: Float, scoresOut: FloatArray,
    ): Array<String>?

    /** 辞書（tools/pack_dictionary.py でまとめたファイル）を読み込む。失敗なら 0。path が空なら、登録した語だけの空の辞書 */
    external fun dictLoad(path: String): Long

    /** 登録した語を入れ替える。読みはひらがな */
    external fun dictSetUserWords(handle: Long, readings: Array<String>, words: Array<String>): Int
    external fun dictFree(handle: Long)

    /**
     * 打ち間違い（濁点・半濁点・小書きの付け忘れ）を直した読み（カタカナ）。直す必要がなければ null。
     * marginOut[0] に、直した読みが打ったままの読みより辞書の点数でどれだけよいかが入る
     */
    external fun dictCorrectReading(handle: Long, reading: String, marginOut: FloatArray): String?

    /** 辞書だけで変換した候補（辞書の点数の高い順）。scoresOut を渡すと、各候補の辞書の点数が入る */
    external fun dictConvert(handle: Long, reading: String, maxCandidates: Int, scoresOut: FloatArray?): Array<String>?
}
