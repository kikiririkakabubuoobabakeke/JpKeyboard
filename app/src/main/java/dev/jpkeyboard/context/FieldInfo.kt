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
    /** アプリが候補を出さないよう求めている（TYPE_TEXT_FLAG_NO_SUGGESTIONS）。検索欄でもよく付くので、予測は止めない */
    val noSuggestions: Boolean = false,
) {
    /**
     * 覚えない欄（パスワード欄とシークレットモードなど）。打った語・文脈・履歴を残さない。
     * 変換と予測はできる（パスワード欄だけは [isPassword] で止める）
     */
    val isSecret: Boolean get() = kind == FieldKind.PASSWORD || noLearning

    /** パスワードの欄。変換も予測もせず、打ったとおりに入れる */
    val isPassword: Boolean get() = kind == FieldKind.PASSWORD

    /**
     * 英数から始める欄。URL 欄（ブラウザのアドレスバー）は日本語で検索することも多いので、日本語で始める。
     */
    val startsInAlphanumeric: Boolean
        get() = kind == FieldKind.PASSWORD || kind == FieldKind.EMAIL ||
            kind == FieldKind.NUMBER || kind == FieldKind.PHONE
}
