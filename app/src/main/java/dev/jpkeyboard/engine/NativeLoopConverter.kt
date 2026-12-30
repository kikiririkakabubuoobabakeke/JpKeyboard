package dev.jpkeyboard.engine

/**
 * Looped Transformer KKC エンジン（.kkcl / MatQuant bit-plane）の JNI 呼び口。
 *
 * APK 内に無圧縮配置した `.kkcl` を [loadFd] で直接 mmap 読み込みでき（16 KB ページ対応）、
 * 入力途中（[isPrefix] = true）は軽量ビットスケジュール（例: `[2, 2, 2]`）、
 * 確定変換（[isPrefix] = false）は高精度スケジュール（例: `[4, 4, 4]` / `[3, 2, 4]`）を
 * 単一モデル重みからゼロ追加メモリで動的切替できる。
 */
internal object NativeLoopConverter {
    init {
        System.loadLibrary("jpconv_jni")
    }

    external fun load(
        path: String,
        threads: Int = 4,
        maxCtx: Int = 512,
        fp16Kv: Boolean = true,
        prefixBits: IntArray = intArrayOf(2, 2, 2),
        finalBits: IntArray = intArrayOf(4, 4, 4),
        omitEmptyLctx: Boolean = false,
    ): Long

    /**
     * APK 内の無圧縮 `.kkcl`（AssetFileDescriptor）を書き出さずに直接 mmap 読み込みする。
     * fd の所有権は呼び出し側に残る（呼び出し直後に閉じてよい）。失敗時は 0。
     */
    external fun loadFd(
        fd: Int,
        offset: Long,
        length: Long,
        threads: Int = 4,
        maxCtx: Int = 512,
        fp16Kv: Boolean = true,
        prefixBits: IntArray = intArrayOf(2, 2, 2),
        finalBits: IntArray = intArrayOf(4, 4, 4),
        omitEmptyLctx: Boolean = false,
    ): Long

    external fun free(handle: Long)
    external fun cancel(handle: Long)
    external fun resetContext(handle: Long)

    /**
     * 登録語（entry*）は `<ent> ⟨Ek⟩ 表記 <yomi> 読み [<sub> 関連語] [<ex> 例文] <cls:分類>` としてモデルに渡る。
     * entryRelated は関連語を改行でつないだもの。関連語・例文は、なければ空文字
     */
    external fun generate(
        handle: Long,
        left: String,
        right: String = "",
        reading: String,
        hyp: String = "",
        entrySurfaces: Array<String>? = null,
        entryReadings: Array<String>? = null,
        entryClasses: Array<String>? = null,
        entryRelated: Array<String>? = null,
        entryExamples: Array<String>? = null,
        entrySlots: IntArray? = null,
        softPositions: IntArray? = null,
        softChars: Array<String>? = null,
        softWeights: FloatArray? = null,
        isPrefix: Boolean = false,
        beamSize: Int = 1,
        maxTokens: Int = 48,
        scoresOut: FloatArray,
    ): Array<String>?

    /**
     * zenz の jpconv_refine にならった投機的下書き検証＋一括別候補抽出（v3/v4 <hyp> 辞書協調＋<rctx> 右文脈対応）：
     * 辞書 1-best（[hyp]）と右文脈（[right]）をプロンプトへ注入しつつ、辞書 N-best や直前打鍵結果（[drafts]）を
     * 共有 KV 上で一括検証・採点し、ニューラル生成候補と対数確率順に統合して返す。
     */
    external fun refine(
        handle: Long,
        left: String,
        right: String = "",
        reading: String,
        hyp: String = "",
        entrySurfaces: Array<String>? = null,
        entryReadings: Array<String>? = null,
        entryClasses: Array<String>? = null,
        entryRelated: Array<String>? = null,
        entryExamples: Array<String>? = null,
        entrySlots: IntArray? = null,
        softPositions: IntArray? = null,
        softChars: Array<String>? = null,
        softWeights: FloatArray? = null,
        drafts: Array<String>? = null,
        isPrefix: Boolean = false,
        nAlternatives: Int = 4,
        maxTokens: Int = 48,
        scoresOut: FloatArray,
    ): Array<String>?

    external fun score(
        handle: Long,
        left: String,
        right: String = "",
        reading: String,
        hyp: String = "",
        entrySurfaces: Array<String>? = null,
        entryReadings: Array<String>? = null,
        entryClasses: Array<String>? = null,
        entryRelated: Array<String>? = null,
        entryExamples: Array<String>? = null,
        entrySlots: IntArray? = null,
        candidates: Array<String>,
    ): FloatArray?
}
