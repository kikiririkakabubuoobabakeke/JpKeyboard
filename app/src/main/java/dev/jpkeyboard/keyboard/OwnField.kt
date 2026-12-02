package dev.jpkeyboard.keyboard

import android.view.inputmethod.InputConnection

/**
 * キーボード自身の画面の中にある入力欄（エージェントの欄、絵文字の検索欄）。キーボードの入力先をこの欄にしているあいだは、
 * 打った文字を [connection] で書き込む
 */
interface OwnField {
    /** この欄に書き込むための入力の口 */
    val connection: InputConnection

    /** この欄に書いた文字（入力中の文字も含む） */
    val ownText: String

    /** キーボードの入力先をこの欄にしているか（見た目を変える） */
    fun setEditing(on: Boolean)
}
