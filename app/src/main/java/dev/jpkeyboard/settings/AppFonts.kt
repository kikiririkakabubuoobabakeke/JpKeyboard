package dev.jpkeyboard.settings

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.jpkeyboard.R
import dev.jpkeyboard.keyboard.KeyboardFonts

/**
 * 設定画面の字。キーボードで選んでいる字（設定の「キーボードの英字の字」「キーボードの日本語の字」）と同じにする。
 *
 * 画面の部品はコードで作るもの・レイアウトから作るもの・Material の部品が混ざるので、
 * 窓の中の文字の部品をたどって字を付け替える（[watch]）。一度適用した [TextView] には
 * フォント世代をタグで記録して再適用を省き、ウィンドウ終了時にはリスナーを確実に外す。
 */
internal object AppFonts {
    private val TAG_FONT_GEN = R.font.mplus1code_latin
    private val TAG_WATCHING = R.font.mplus3_latin

    private var cachedGen = -1
    private var cachedGenTag: Any = 0

    private fun generationTag(): Any {
        val gen = KeyboardFonts.generation
        if (gen != cachedGen) {
            cachedGen = gen
            cachedGenTag = Integer.valueOf(gen)
        }
        return cachedGenTag
    }

    fun regular(context: Context): Typeface = KeyboardFonts.regular(context)

    fun bold(context: Context): Typeface = KeyboardFonts.bold(context)

    /** root の中の文字の部品すべてに、この字を付ける。太字（600 以上）だったものは太字に。1 つ以上差し替えたら true */
    fun apply(root: View): Boolean {
        val ctx = root.context
        val reg = regular(ctx)
        val bld = bold(ctx)
        val genTag = generationTag()
        return applyInternal(root, reg, bld, genTag)
    }

    private fun applyInternal(view: View, reg: Typeface, bld: Typeface, genTag: Any): Boolean {
        if (view is TextView) {
            if (view.getTag(TAG_FONT_GEN) === genTag) return false
            val tf = view.typeface
            val isBold = tf != null && (tf.isBold || tf.weight >= 600)
            val target = if (isBold) bld else reg
            val changed = tf !== target
            if (changed) view.typeface = target
            view.setTag(TAG_FONT_GEN, genTag)
            return changed
        }
        var changed = false
        if (view is ViewGroup) {
            val count = view.childCount
            for (i in 0 until count) {
                if (applyInternal(view.getChildAt(i), reg, bld, genTag)) changed = true
            }
        }
        return changed
    }

    /**
     * 窓の中を今たどり、あとで部品が増えたときも描画前に付け替える。
     * 既に適用済みの [TextView] はタグ比較だけでスキップするため遅延させずに同期適用でき、
     * もしレイアウト後にフォントを差し替えた部品があれば 1 回だけ描画をやり直してシステムフォントの
     * 一瞬のちらつき（文字サイズの変化）を防ぐ。ウィンドウから離れたらリスナーを解除する。
     */
    fun watch(window: Window?) {
        val decor = window?.decorView ?: return
        if (decor.getTag(TAG_WATCHING) == true) {
            apply(decor)
            return
        }
        decor.setTag(TAG_WATCHING, true)
        apply(decor)

        var listenerRegistered = false
        var preDrawPending = false
        lateinit var cancelOnce: ViewTreeObserver.OnPreDrawListener
        cancelOnce = ViewTreeObserver.OnPreDrawListener {
            preDrawPending = false
            val vto = decor.viewTreeObserver
            if (vto.isAlive) vto.removeOnPreDrawListener(cancelOnce)
            false
        }
        val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
            if (apply(decor) && !preDrawPending) {
                val vto = decor.viewTreeObserver
                if (vto.isAlive) {
                    preDrawPending = true
                    vto.addOnPreDrawListener(cancelOnce)
                }
            }
        }

        fun registerListener(v: View) {
            if (listenerRegistered) return
            val vto = v.viewTreeObserver
            if (vto.isAlive) {
                vto.addOnGlobalLayoutListener(layoutListener)
                listenerRegistered = true
            }
        }

        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                apply(v)
                registerListener(v)
            }

            override fun onViewDetachedFromWindow(v: View) {
                val vto = v.viewTreeObserver
                if (listenerRegistered) {
                    if (vto.isAlive) vto.removeOnGlobalLayoutListener(layoutListener)
                    listenerRegistered = false
                }
                if (preDrawPending) {
                    if (vto.isAlive) vto.removeOnPreDrawListener(cancelOnce)
                    preDrawPending = false
                }
                v.removeOnAttachStateChangeListener(this)
                v.setTag(TAG_WATCHING, null)
            }
        }

        decor.addOnAttachStateChangeListener(attachListener)
        if (decor.isAttachedToWindow) {
            registerListener(decor)
        }
    }
}

/** 設定画面のダイアログ。作るときに字を付ける（MaterialAlertDialogBuilder の代わりに使う） */
class AppDialogBuilder(context: Context) : MaterialAlertDialogBuilder(context) {
    override fun create(): AlertDialog = super.create().also { AppFonts.watch(it.window) }
}
