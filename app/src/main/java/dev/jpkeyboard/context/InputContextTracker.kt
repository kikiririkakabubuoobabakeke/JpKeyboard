package dev.jpkeyboard.context

/**
 * 変換の文脈（いまの入力欄でこのキーボードが打った文字）を持つ。このクラスは画面の読み取りをしない。
 * 入力欄のカーソルの前の文字は IME 本体が読み、そこから文脈を作るのに [leftFromField] を使う。
 * ここで持っている文字は、入力欄から読めないとき・カーソルの前に何もないときに使う。
 *
 * リセットの規則は [shouldReset] の1か所にまとめてある。
 * LINE などでトークを切り替えたときに入力欄が作り直されるかは実機で確認する予定で、
 * いまは「新しい入力欄が来たら必ずリセット」を前提にしている。確認結果に応じてここだけ直す。
 */
class InputContextTracker(
    private val maxChars: Int = DEFAULT_MAX_CHARS,
    /** 文脈を使わないアプリ（初期状態ではブラウザ）。 */
    private val excludedPackages: () -> Set<String> = { emptySet() },
) {
    private val buffer = StringBuilder()
    private var current: FieldInfo? = null

    /** zenz に渡す文脈。使わない欄では常に空。 */
    val context: String
        get() = if (isContextEnabled) buffer.toString() else ""

    val isContextEnabled: Boolean
        get() {
            val f = current ?: return false
            return !f.isSecret && f.packageName !in excludedPackages()
        }

    /**
     * InputMethodService.onStartInput から呼ぶ。
     * @param restarting 同じ入力欄の作り直し（アプリが中身を書き換えたなど）なら true
     * @return リセットしたら true（ログ確認用）
     */
    fun onStartInput(field: FieldInfo, restarting: Boolean): Boolean {
        val reset = shouldReset(current, field, restarting)
        if (reset) buffer.clear()
        current = field
        return reset
    }

    fun onFinishInput() {
        // 欄を離れたら文脈は持ち越さない。シークレット欄の痕跡もここで消える。
        buffer.clear()
        current = null
    }

    /** 確定した文字を文脈に足す。シークレット欄・対象外アプリでは何も残さない。 */
    fun onCommit(text: String) {
        if (!isContextEnabled || text.isEmpty()) return
        buffer.append(text)
        if (buffer.length > maxChars) buffer.delete(0, buffer.length - maxChars)
    }

    /** 確定済みの文字をキーボードで消したとき。 */
    fun onDeleteBeforeCursor(count: Int) {
        val n = count.coerceAtMost(buffer.length)
        buffer.setLength(buffer.length - n)
    }

    companion object {
        /**
         * 文脈に使う文字数の上限。zenz は文脈が長いと崩れるので、変換の中核（core/src/jpconv.cpp）が
         * azooKey と同じ40文字に切る。それより多く持っていても使われない。
         */
        const val DEFAULT_MAX_CHARS = 40

        /**
         * 入力欄から読んだ「カーソルの前の文字」から、変換の左の文脈を作る。
         *
         * このキーボードが打った文字だけを文脈にすると、もとからある文章の続きを書くとき・貼り付けたあと・
         * カーソルを動かしたあとに、文脈がない（または隣り合っていない文字が文脈になる）ので、入力欄を正とする。
         *
         * @param before 入力欄から読んだカーソルの前の文字。読めなければ null
         * @param composing 入力欄に出している入力中の文字。before の末尾に入っているので除く
         * @param typed 入力中の文字のうちカーソルより前の部分（変換する範囲を決めているとき。決めていなければ composing と同じ）
         * @param fallback このキーボードがいまの入力欄で打った文字（[context]）。入力欄から読めないとき
         *   （対応していないアプリ）と、カーソルの前に何もないとき（送信して空になった直後の LINE など。
         *   同じトークの中では前の発言を文脈として続ける）に使う
         * @param after 入力欄から読んだカーソルの後ろの文字（入力中の文字は除く）。前に何もなくても後ろに文字があれば、
         *   文頭に書き足しているので fallback は使わない（打った文字はカーソルの後ろにあり、前の文ではない）
         */
        fun leftFromField(
            before: CharSequence?,
            composing: String,
            typed: String,
            fallback: String,
            after: String = "",
            maxChars: Int = DEFAULT_MAX_CHARS,
        ): String {
            if (before == null) return fallback
            val text = before.toString()
            val left = when {
                composing.isNotEmpty() && text.endsWith(composing) -> text.dropLast(composing.length)
                typed.isNotEmpty() && text.endsWith(typed) -> text.dropLast(typed.length)
                // 入力中の文字がまだ入力欄に入っていない
                else -> text
            }
            return when {
                left.isNotEmpty() -> left.takeLast(maxChars)
                after.isNotEmpty() -> ""
                else -> fallback
            }
        }

        internal fun shouldReset(prev: FieldInfo?, next: FieldInfo, restarting: Boolean): Boolean {
            if (prev == null) return true
            if (prev.packageName != next.packageName) return true
            if (prev.fieldId != next.fieldId) return true
            if (next.isSecret) return true
            // 同じアプリ・同じ fieldId でも、restarting=false は新しい入力の開始として扱う
            return !restarting
        }
    }
}
