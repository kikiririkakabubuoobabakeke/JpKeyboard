package dev.jpkeyboard.input

/**
 * 全角（かな）入力の途中で、Shift を使って打ち始めた英字の続き。
 * 大文字を打ったら、確定するまで英字のまま入れる（「Mac」と打ちたいのが「Mあc」にならないように）。
 * 打ち始めの大文字まで消したら、かな入力に戻す（間違えて Shift を押したときに、消せば元どおり打てるように）
 */
class LatinRun {
    /** 英字のまま入れている最中か */
    var active = false
        private set(value) {
            if (field == value) return
            field = value
            onChange?.invoke(value)
        }

    /** 英字の続きが始まった・終わったときに呼ぶ（キーボードの記号を半角にするため） */
    var onChange: ((Boolean) -> Unit)? = null

    /** 打ち始めの大文字の位置（入力中の文字の先頭から数えた文字数） */
    private var start = 0

    /** 変換（Composer）に入れず直接確定で英字を続けているか */
    var isDirect = false
        private set

    /** 直接確定で打った文字数（0 まで消したらかな入力へ戻す） */
    private var directLength = 0

    /** 英字の続きが始まる位置（入力中の文字の先頭から数えた文字数）。英字の続きでなければ意味はない */
    val startIndex: Int get() = start

    /**
     * 大文字を打つ直前に呼ぶ。すでに英字の続きなら何もしない
     *
     * @param displayLength 大文字を足す前の、入力中の文字の長さ
     */
    fun begin(displayLength: Int) {
        if (active) return
        isDirect = false
        directLength = 0
        start = displayLength
        active = true
    }

    /**
     * 全角入力中に Shift で打ち始めた英字を、変換に入れず直接確定で続けるときに呼ぶ。
     * すでに英字の続きなら何もしない
     */
    fun beginDirect() {
        if (active) return
        isDirect = true
        directLength = 0
        start = 0
        active = true
    }

    /** 直接確定モードで文字を打ったあとに呼ぶ */
    fun onDirectTyped(count: Int = 1) {
        if (!active || !isDirect || count <= 0) return
        directLength += count
    }

    /** 直接確定モードで文字を消したあとに呼ぶ。打ち始めの大文字まで消したらかな入力へ戻す */
    fun onDirectDeleted(count: Int = 1) {
        if (!active || !isDirect || count <= 0) return
        directLength = (directLength - count).coerceAtLeast(0)
        if (directLength == 0) end()
    }

    /**
     * 入力中の文字を1文字消したあとに呼ぶ。打ち始めの大文字より後ろが残っていなければ、英字の続きを終える
     *
     * @param index 消した文字の位置
     * @param displayLength 消したあとの、入力中の文字の長さ
     */
    fun onDeleted(index: Int, displayLength: Int) {
        if (!active || isDirect) return
        if (index < start) start--
        if (displayLength <= start) active = false
    }

    fun end() {
        isDirect = false
        directLength = 0
        active = false
    }
}
