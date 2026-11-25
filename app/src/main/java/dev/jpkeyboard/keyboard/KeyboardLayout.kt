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
    data class CursorMove(
        val delta: Int,
        /** 1回のなぞりの最初の動き。入力中なら、右へ動かし始めたときは範囲を左端から始める */
        val first: Boolean = false,
    ) : KeyAction
    /** 絵文字・記号の一覧を開く */
    data object Emoji : KeyAction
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
        // 最上段は数字だけを幅いっぱいに
        chars("1234567890"),
        chars("qwertyuiop"),
        // 中段は l の隣に US 配列の「- _ = +」のキーを置く（フリックの割り当ては FlickMap.DEFAULT_TEXT）
        chars("asdfghjkl-"),
        // 「,」「.」はキーにせず、b・n のフリック（FlickMap.DEFAULT_TEXT）
        listOf(Key(KeyAction.Shift, 1.5f)) + chars("zxcvbnm") + Key(KeyAction.Backspace, 1.5f),
        // 「あ→A」の隣に絵文字キー。空白キーを中央に置く。矢印と改行は右手用に右へ
        listOf(
            Key(KeyAction.ToggleMode, 1.4f),
            Key(KeyAction.Emoji, 1f),
            Key(KeyAction.Space, 4.2f),
            Key(KeyAction.Arrow(FlickDirection.LEFT), 1f),
            Key(KeyAction.Arrow(FlickDirection.RIGHT), 1f),
            Key(KeyAction.Enter, 1.4f),
        ),
    )

    /**
     * キーの入れ替え（keyMap：もとの位置の文字 → そこに置く文字）を当てた段。
     * 入れ替えた文字のフリックの割り当ては、文字といっしょに動く（割り当ては文字ごと）
     */
    fun rows(keyMap: Map<Char, Char>): List<List<Key>> =
        if (keyMap.isEmpty()) rows
        else rows.map { row ->
            row.map { k ->
                val c = (k.action as? KeyAction.Text)?.c
                val to = c?.let { keyMap[it] }
                if (to != null) Key(KeyAction.Text(to), k.weight) else k
            }
        }

    /** 段の左右に空ける余白（幅に対する割合）。今はどの段も幅いっぱいに使う */
    @Suppress("UNUSED_PARAMETER")
    fun horizontalInsetRatio(row: Int): Float = 0f
}
