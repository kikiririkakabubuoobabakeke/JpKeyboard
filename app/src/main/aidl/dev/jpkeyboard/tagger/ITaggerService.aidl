package dev.jpkeyboard.tagger;

import dev.jpkeyboard.tagger.ITaggerCallback;

/**
 * 常駐する LFM3 タガー。IME プロセスから bind して使う。
 * analyze はすぐ戻り、結果は ITaggerCallback に返る。
 */
interface ITaggerService {
    /** モデルを先に読み込む。すでに読み込み中・読み込み済みなら何もしない */
    void preload();

    /** モデルが使える状態か */
    boolean isReady();

    /**
     * 左文脈と読みからタグを作る。requestId は呼び出し側が決める。
     * 同じ ID の結果が複数返ることはない。古い要求は捨てられる。
     */
    void analyze(int requestId, String leftContext, String reading, ITaggerCallback callback);

    /**
     * 自然文のコマンドを外部アプリ操作の JSON に変換する。
     * 結果は callback に検証済みの {"action":...,...} として返る。
     */
    void intent(int requestId, String command, ITaggerCallback callback);

    /**
     * メッセージから認証コードを取り出す。結果は {"code":"..."}（見つからなければ onError）。
     * モデルを読み込んでいないときは読み込まずに onError を返す
     */
    void oneTimeCode(int requestId, String text, ITaggerCallback callback);

    /**
     * 絵文字・顔文字・記号を探す言葉を、自然文から考える。結果は {"words":["...",...]}
     */
    void symbolWords(int requestId, String query, ITaggerCallback callback);

    /** 走っている生成を止める。requestId が最新のものと一致するときだけ効く */
    void cancel(int requestId);
}
