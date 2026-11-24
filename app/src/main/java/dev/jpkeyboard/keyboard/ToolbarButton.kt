package dev.jpkeyboard.keyboard

import dev.jpkeyboard.R

/** 入力中でないときに候補バーに出すボタン。どれを出すかは設定で選ぶ */
enum class ToolbarButton(val label: String, val icon: Int) {
    /** 絵文字・記号の一覧を開く */
    SYMBOLS("絵文字・記号", R.drawable.ic_emoji),
    /** オンデバイス LFM3 のエージェントを開く */
    AGENT("エージェント", R.drawable.ic_agent),
    CURSOR_LEFT("カーソルを左へ", R.drawable.ic_chevron_left),
    CURSOR_RIGHT("カーソルを右へ", R.drawable.ic_chevron_right),
    SELECT_ALL("すべて選択", R.drawable.ic_select_all),
    CUT("切り取り", R.drawable.ic_cut),
    COPY("コピー", R.drawable.ic_copy),
    /** 貼り付け。クリップボードの中身を文字として打ち込む（貼り付け禁止の欄でも入る） */
    TYPE_CLIPBOARD("貼り付け", R.drawable.ic_paste),
    /** これまでにコピーしたものの一覧を開き、選んだものを打ち込む */
    CLIPBOARD_HISTORY("クリップボードの履歴", R.drawable.ic_clipboard_history),
    SETTINGS("設定", R.drawable.ic_settings),
    /** Gmail の新着から認証コードを探す。設定で Gmail（IMAP）を有効にしたときだけ出す（選ぶ一覧には出さない） */
    MAIL_CODE("メールの認証コードを探す", R.drawable.ic_mail),
    ;

    companion object {
        val DEFAULT = listOf(SELECT_ALL, CUT, COPY, TYPE_CLIPBOARD, CLIPBOARD_HISTORY)
    }
}
