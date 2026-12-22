package dev.jpkeyboard.engine

import android.content.Context
import java.io.File

/**
 * assets のモデルと辞書の読み方。
 *
 * ふつうは APK の中のものを直接読む（[withAsset]）。圧縮せずに入れてあるので、APK を開いた位置から読める。
 * 直接読めないとき（圧縮されている、開けない）だけ、アプリ専用の領域へ書き出したものを使う（[ensure]）。
 * 以前は必ず書き出していたので、モデル約95MBと辞書約24MBを、APK の中と書き出し先の2か所に持っていた。
 */
internal object ModelFiles {

    /** azooKey の辞書を1つにまとめたファイル（tools/pack_dictionary.py で作る）。入れていなければ辞書なしで動く */
    const val DICTIONARY_ASSET = "azookey-dict.jpdict"

    /** 同梱 Looped Transformer MatQuant 既定モデル（25M v4 右文脈対応・無圧縮 APK mmap 対応） */
    val LOOP_MODEL_ASSET: String = LoopModel.M25_V4.assetName

    /**
     * APK の中の assetName を開いて、block に（fd、APK の中での始まりの位置、長さ）を渡す。fd は block の間だけ使える。
     * 直接開けなければ null（圧縮されている assets は開けない）
     */
    fun <T> withAsset(context: Context, assetName: String, block: (fd: Int, offset: Long, length: Long) -> T): T? =
        try {
            context.assets.openFd(assetName).use { afd -> block(afd.parcelFileDescriptor.fd, afd.startOffset, afd.length) }
        } catch (e: java.io.IOException) {
            null
        }

    /**
     * 以前の版が書き出したモデルと辞書を消す（APK から直接読めたあとに呼ぶ）。
     * 同じ場所に置いてある、ダウンロードした LFM3 は消さない
     */
    fun removeExtracted(context: Context): Int {
        val dir = File(context.noBackupFilesDir, "models")
        val names = ZenzModel.entries.map { it.assetName } + LoopModel.entries.map { it.assetName } + DICTIONARY_ASSET
        val stale = dir.listFiles()?.filter { f ->
            names.any { f.name == it || f.name == "$it.tmp" } || f.name.endsWith(".kkcl") || f.name.endsWith(".kkcl.tmp")
        }.orEmpty()
        return stale.count { it.delete() }
    }

    fun ensure(context: Context, model: ZenzModel): File = ensure(context, model.assetName)

    fun ensureLoopModel(context: Context, model: LoopModel = LoopModel.M25_V4): File = ensure(context, model.assetName)

    /** 辞書が同梱されていなければ null */
    fun ensureDictionary(context: Context): File? =
        try {
            ensure(context, DICTIONARY_ASSET)
        } catch (e: java.io.IOException) {
            null
        }

    private fun ensure(context: Context, assetName: String): File {
        val dir = File(context.noBackupFilesDir, "models").apply { mkdirs() }
        val dest = File(dir, assetName)
        val expected = context.assets.openFd(assetName).use { it.length }
        if (dest.length() == expected) return dest
        val tmp = File(dir, "$assetName.tmp")
        context.assets.open(assetName).use { input ->
            tmp.outputStream().use { input.copyTo(it, bufferSize = 1 shl 20) }
        }
        check(tmp.renameTo(dest) || (dest.delete() && tmp.renameTo(dest))) { "failed to place $assetName" }
        // 古い版のモデル・辞書が残っていれば消す。同じ場所にはダウンロードした LFM3 も置くので、それは消さない
        val keep = ZenzModel.entries.map { it.assetName } + LoopModel.entries.map { it.assetName } + DICTIONARY_ASSET
        dir.listFiles()
            ?.filter { it.name !in keep && (it.name.startsWith("zenz-") || it.name.contains(".jpdict") || it.name.endsWith(".kkcl")) }
            ?.forEach { it.delete() }
        return dest
    }
}
