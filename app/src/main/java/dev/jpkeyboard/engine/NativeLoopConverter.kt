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
    ): Long

    external fun free(handle: Long)
    external fun cancel(handle: Long)
    external fun resetContext(handle: Long)

    external fun generate(
        handle: Long,
        left: String,
        reading: String,
        entrySurfaces: Array<String>? = null,
        entryReadings: Array<String>? = null,
        entryClasses: Array<String>? = null,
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
     * zenz の jpconv_refine にならった投機的下書き検証＋一括別候補抽出：
     * 辞書候補または直前打鍵結果（[drafts]）を1回のバッチ順伝播で検証し、
     * 迷った位置から [nAlternatives] 個の別候補を抽出・採点して対数確率順に返す。
     */
    external fun refine(
        handle: Long,
        left: String,
        reading: String,
        entrySurfaces: Array<String>? = null,
        entryReadings: Array<String>? = null,
        entryClasses: Array<String>? = null,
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
        reading: String,
        candidates: Array<String>,
    ): FloatArray?
}
