package dev.jpkeyboard.engine

import android.content.Context
import java.io.File

/**
 * llama.cpp はファイルのパスで読み込むので、assets のモデルを一度だけアプリ専用の領域へ書き出す。
 * バックアップ対象外の領域に置く（モデル約95MB、辞書約24MB）。
 */
internal object ModelFiles {

    /** azooKey の辞書を1つにまとめたファイル（tools/pack_dictionary.py で作る）。入れていなければ辞書なしで動く */
    const val DICTIONARY_ASSET = "azookey-dict.jpdict"

    fun ensure(context: Context, model: ZenzModel): File = ensure(context, model.assetName)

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
        val keep = ZenzModel.entries.map { it.assetName } + DICTIONARY_ASSET
        dir.listFiles()
            ?.filter { it.name !in keep && (it.name.startsWith("zenz-") || it.name.contains(".jpdict")) }
            ?.forEach { it.delete() }
        return dest
    }
}
