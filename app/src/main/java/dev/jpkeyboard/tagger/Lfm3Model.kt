package dev.jpkeyboard.tagger

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * LFM3 の GGUF。APK には同梱せず、設定画面から公式配布元をダウンロードする。
 * デバッグでは adb push した外部領域のファイルも使う。
 */
object Lfm3Model {

    const val FILE_NAME = "lfm3-1.7b-q4_k_m.gguf"
    const val DOWNLOAD_URL =
        "https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf"
    const val EXPECTED_BYTES = 1_099_627_808L
    const val SHA256 = "3793e1e6e2266919d6e015287221b41100175a98eddaba92e111aed3b05c93c4"

    fun internalFile(context: Context): File =
        File(File(context.noBackupFilesDir, "models").apply { mkdirs() }, FILE_NAME)

    /** adb push 用。製品版では通常存在しない */
    fun externalFile(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, FILE_NAME) }

    /** 使えるモデル。内部領域を優先し、デバッグ用の外部領域も見る */
    fun find(context: Context): File? =
        listOfNotNull(internalFile(context), externalFile(context))
            .firstOrNull { it.isFile && it.length() == EXPECTED_BYTES }

    fun isDownloaded(context: Context): Boolean = find(context) != null

    fun delete(context: Context) {
        internalFile(context).delete()
        File(internalFile(context).parentFile, "$FILE_NAME.part").delete()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** ダウンロード（再開可能）。進捗は (受信済み, 全体) バイトで返す */
    class Downloader(private val context: Context) {

        @Volatile private var cancelled = false

        fun cancel() {
            cancelled = true
        }

        fun download(onProgress: (Long, Long) -> Unit): File {
            val dest = internalFile(context)
            if (dest.isFile && dest.length() == EXPECTED_BYTES) return dest
            val part = File(dest.parentFile, "$FILE_NAME.part")
            // ダウンロード完了後に rename する前で止まった場合
            if (part.isFile && part.length() == EXPECTED_BYTES) return verifyAndRename(part, dest)
            var existing = if (part.isFile) part.length() else 0
            if (existing > EXPECTED_BYTES) {
                part.delete()
                existing = 0
            }

            val connection = (java.net.URL(DOWNLOAD_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "JpKeyboard/0.1 (Android)")
                if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("HTTP $code")
                val append = code == 206 && existing > 0
                if (!append) {
                    existing = 0
                    part.delete()
                }
                val total = EXPECTED_BYTES
                java.io.RandomAccessFile(part, "rw").use { out ->
                    if (!append) out.setLength(0)
                    out.seek(existing)
                    connection.inputStream.use { input ->
                        val buf = ByteArray(1 shl 20)
                        var received = existing
                        while (true) {
                            if (cancelled) throw CancellationException("download cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            received += n
                            onProgress(received, maxOf(total, received))
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }

            if (part.length() != EXPECTED_BYTES) {
                throw IOException("size ${part.length()} != $EXPECTED_BYTES")
            }
            return verifyAndRename(part, dest)
        }

        private fun verifyAndRename(part: File, dest: File): File {
            if (sha256(part) != SHA256) {
                part.delete()
                throw IOException("sha256 mismatch")
            }
            if (!part.renameTo(dest)) {
                dest.delete()
                if (!part.renameTo(dest)) throw IOException("rename failed")
            }
            return dest
        }
    }
}
