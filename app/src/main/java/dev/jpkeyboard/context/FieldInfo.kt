package dev.jpkeyboard.context

/** 入力欄の種類。EditorInfo.inputType から判定する（[FieldInfo.from]）。 */
enum class FieldKind { TEXT, PASSWORD, EMAIL, URL, NUMBER, PHONE }

/**
 * 入力欄について、キーボードがわかることだけをまとめたもの。
 * Android のクラスに依存させず、PC 上のユニットテストで回せるようにしている。
 */
data class FieldInfo(
    val packageName: String,
    /** EditorInfo.fieldId。アプリが入力欄を作り直すと変わることが多い。 */
    val fieldId: Int,
    val kind: FieldKind,
    /** アプリが IME_FLAG_NO_PERSONALIZED_LEARNING を指定している（シークレットモードなど）。 */
    val noLearning: Boolean,
    /** アプリが候補を出さないよう求めている（TYPE_TEXT_FLAG_NO_SUGGESTIONS）。英単語の予測を出さない */
    val noSuggestions: Boolean = false,
) {
    /** 文脈・履歴・予測を一切使わない欄。 */
    val isSecret: Boolean get() = kind == FieldKind.PASSWORD || noLearning

    /**
     * 英数から始める欄。URL 欄（ブラウザのアドレスバー）は日本語で検索することも多いので、日本語で始める。
     */
    val startsInAlphanumeric: Boolean
        get() = kind == FieldKind.PASSWORD || kind == FieldKind.EMAIL ||
            kind == FieldKind.NUMBER || kind == FieldKind.PHONE
}
