package dev.jpkeyboard.settings

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.keyboard.KeyboardFonts

/**
 * 設定画面の字。キーボードで選んでいる字（設定の「キーボードの英字の字」「キーボードの日本語の字」）と同じにする。
 *
 * 画面の部品はコードで作るもの・レイアウトから作るもの・Material の部品が混ざるので、
 * 窓の中の文字の部品をたどって字を付け替える（[watch]。並びが変わるたびにたどり直す）
 */
internal object AppFonts {
    fun regular(context: Context): Typeface = KeyboardFonts.regular(context)

    fun bold(context: Context): Typeface = KeyboardFonts.bold(context)

    /** root の中の文字の部品すべてに、この字を付ける。太字（600 以上）だったものは太字に */
    fun apply(root: View) {
        if (root is TextView) {
            val tf = root.typeface
            val isBold = tf != null && (tf.isBold || tf.weight >= 600)
            val target = if (isBold) bold(root.context) else regular(root.context)
            if (tf !== target) root.typeface = target
        }
        if (root is ViewGroup) for (i in 0 until root.childCount) apply(root.getChildAt(i))
    }

    /** 窓の中を今たどり、あとで部品が増えたり変わったりしたときもたどり直す */
    fun watch(window: Window?) {
        val decor = window?.decorView ?: return
        apply(decor)
        decor.viewTreeObserver.addOnGlobalLayoutListener { apply(decor) }
    }
}

/** 設定画面のダイアログ。作るときに字を付ける（MaterialAlertDialogBuilder の代わりに使う） */
internal class AppDialogBuilder(context: Context) : MaterialAlertDialogBuilder(context) {
    override fun create(): AlertDialog = super.create().also { AppFonts.watch(it.window) }
}
