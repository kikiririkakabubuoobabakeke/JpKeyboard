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
     * 文章を直すエージェント。instruction と text から、ツール呼び出しの JSON を作る。
     * 結果は analyze と同じ callback に返る（検証済みの {"tool":...,"args":...}）。
     */
    void agent(int requestId, String instruction, String text, ITaggerCallback callback);

    /** 走っている生成を止める。requestId が最新のものと一致するときだけ効く */
    void cancel(int requestId);
}
