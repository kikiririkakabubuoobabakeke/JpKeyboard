package dev.jpkeyboard.ime

import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/**
 * 入力欄の中身を、上書きされる前に覚えておいて戻す（全選択して打ってしまった・貼り付けてしまったときのため）。
 * 選択が始まったときと、キーボードが貼り付けや切り取りをする前に、欄の文字と選択の位置を覚える。
 * 戻すと、戻す前の中身を覚え直すので、もう一度押せばやり直せる（交互に入れ替わる）。
 * メモリーに持つだけでファイルには書かない。パスワードの欄では覚えない。
 */
class FieldUndo {

    data class Snapshot(val text: String, val selStart: Int, val selEnd: Int)

    /** 戻す先 */
    private var undo: Snapshot? = null
    /** 戻したときの、戻す前の中身（もう一度押すとこちらに戻る） */
    private var redo: Snapshot? = null
    private val extractRequest = ExtractedTextRequest().apply { hintMaxChars = MAX_CHARS }

    val hasState: Boolean get() = undo != null || redo != null

    fun clear() {
        undo = null
        redo = null
    }

    /** いまの中身を、戻す先として覚える（前のやり直しは捨てる） */
    fun remember(ic: InputConnection) {
        val s = read(ic) ?: return
        rememberSnapshot(s)
    }

    /** すでに取得済みのテキストと選択範囲をそのまま覚える（不要な IPC を省く用） */
    fun remember(text: String, selStart: Int, selEnd: Int) {
        if (text.length >= MAX_CHARS) return
        rememberSnapshot(Snapshot(text, selStart.coerceAtLeast(0), selEnd.coerceAtLeast(0)))
    }

    private fun rememberSnapshot(s: Snapshot) {
        // 直前スナップショットと同一内容・範囲で redo も無ければ無駄な上書きをしない
        if (redo == null && undo == s) return
        undo = s
        redo = null
    }

    /**
     * 覚えた中身に戻す。戻したら、戻す前の中身をやり直し用に覚える。覚えたものがなければ、アプリの「元に戻す」（Ctrl+Z）を送る
     * @return 欄を書き換えたか
     */
    fun toggle(ic: InputConnection): Boolean {
        val target = undo ?: redo
        if (target == null) {
            sendCtrlZ(ic)
            return false
        }
        val current = read(ic) ?: return false
        if (current.text == target.text) {
            // 中身が同じなら、選択の位置が変わるときだけ戻す
            if (current.selStart != target.selStart || current.selEnd != target.selEnd) {
                ic.setSelection(target.selStart, target.selEnd)
            }
            return false
        }
        ic.beginBatchEdit()
        ic.finishComposingText()
        ic.setSelection(0, current.text.length)
        ic.commitText(target.text, 1)
        ic.setSelection(target.selStart.coerceIn(0, target.text.length), target.selEnd.coerceIn(0, target.text.length))
        ic.endBatchEdit()
        if (undo != null) {
            undo = null
            redo = current
        } else {
            redo = null
            undo = current
        }
        return true
    }

    private fun sendCtrlZ(ic: InputConnection) {
        val now = android.os.SystemClock.uptimeMillis()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            ic.sendKeyEvent(KeyEvent(now, now, action, KeyEvent.KEYCODE_Z, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        }
    }

    /** 欄の文字をすべて読む。長すぎて全部読めないときは覚えない（一部だけで書き戻すと消えてしまうため） */
    private fun read(ic: InputConnection): Snapshot? {
        val et = ic.getExtractedText(extractRequest, 0) ?: return null
        val text = et.text?.toString() ?: return null
        if (et.startOffset != 0 || text.length >= MAX_CHARS) return null
        return Snapshot(text, et.selectionStart.coerceAtLeast(0), et.selectionEnd.coerceAtLeast(0))
    }

    companion object {
        private const val MAX_CHARS = 20_000
    }
}
