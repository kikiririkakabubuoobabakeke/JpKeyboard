package dev.jpkeyboard.keyboard

/** キーを押したときの動作。 */
sealed interface KeyAction {
    data class Text(val c: Char) : KeyAction
    /** フリックで入れる記号 */
    data class Symbol(val text: String) : KeyAction
    data object Backspace : KeyAction
    data object Shift : KeyAction
    data object Space : KeyAction
    data object Enter : KeyAction
    /** 日本語（ローマ字かな）と英字の切り替え。 */
    data object ToggleMode : KeyAction
    /** 空白キーを左右になぞったとき。delta 文字ぶんカーソルを動かす */
    data class CursorMove(val delta: Int) : KeyAction
    /** 空白キーの長押し：キーボードの切り替え画面を出す */
    data object ImePicker : KeyAction
    /** 矢印キー。◀ ▶ のキーを上下にフリックすると ↑ ↓ */
    data class Arrow(val dir: FlickDirection) : KeyAction
}

data class Key(val action: KeyAction, val weight: Float = 1f)

/**
 * SimejiのQWERTY（ローマ字入力）を土台にした配列。最上段に数字の列を常設する。
 * 記号のフリック割り当てはフェーズ1の5で足す。
 */
object KeyboardLayout {

    private fun chars(s: String) = s.map { Key(KeyAction.Text(it)) }

    val rows: List<List<Key>> = listOf(
        chars("1234567890"),
        chars("qwertyuiop"),
        chars("asdfghjkl-"),
        listOf(Key(KeyAction.Shift, 1.5f)) + chars("zxcvbnm") + Key(KeyAction.Backspace, 1.5f),
        // 「、」「。」で空白キーを挟み、矢印キーは右手で押しやすいよう改行キーの左にまとめる
        listOf(
            Key(KeyAction.ToggleMode, 1.4f),
            Key(KeyAction.Text(','), 1f),
            Key(KeyAction.Space, 3.2f),
            Key(KeyAction.Text('.'), 1f),
            Key(KeyAction.Arrow(FlickDirection.LEFT), 1f),
            Key(KeyAction.Arrow(FlickDirection.RIGHT), 1f),
            Key(KeyAction.Enter, 1.4f),
        ),
    )
}
