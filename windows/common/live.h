// ライブ変換の状態。Android 版の JpInputMethodService のライブ変換と同じ動き（キーは PC 向けに読み替える）。
//
// - 打つたびに変換を頼み、文全体の1位を「仮表示」として入力中の文字に出す
// - 最初の文節の候補を持っておき、スペースで選び始める（候補ウィンドウはこのとき出す）。選んでいる間も、
//   文節より後ろは仮表示の変換のまま見せる。選び始めたら、候補を前後の文脈つきで並べ直してもらう
// - Enter で確定。候補を選んでいれば最初の文節だけを確定し、残りは入力中のまま続ける
// - 読みが長くなったら、先頭の文節を表示している変換のまま自動で確定する（変換する範囲を短く保つ）
// - Backspace で消したあとは、かなのまま見せる。続けて打つか、スペースを押すと、ライブ変換の表示に戻る
// - 打ちかけの「n」は「ん」として変換する。その結果は、指が止まるかスペース・Enter を押すまで表示に使わない
// - Shift を押して大文字を打ったら、確定するまで英字のまま入れる。その大文字まで消したら、かな入力に戻る
// - F6〜F10 で、入力中の文字をひらがな・カタカナ・全角英数・半角英数にして見せる（Enter で確定）
// - 候補には、読みをそのままカタカナにしたものを、なければ必ず最後に足す
// - 登録した語は、読みの前方一致で、打っている間から候補ウィンドウに出す。Tab で選び、Enter で入力中の文字全体を
//   その語にして確定する（Android 版の候補バーの先頭に出す語）
// - Shift で打ち始めた英字の途中は、英単語の予測を出す。選ぶと打っている語を置き換えて、かな入力に戻る
// - 入力中に ← → を押すと、その位置に文字を入れる（挿入。Android 版で空白キーをなぞったあとに打つのと同じ）。
//   挿入中はかなのまま見せる。スペース・Enter・Esc で挿入をやめ、ライブ変換の表示に戻す
// - 打ち間違い：ローマ字にならずに英字が残ったら、隣のキーで直した読みをサーバーに渡す（key_typo.h）
// - 左の文脈は、入力を始めるときに入力欄から読む（読めなければ、このキーボードで確定した文字）
//
// 画面の操作はしない。テキストサービスは、キーを渡して take_view() の結果を入力欄と候補ウィンドウに反映する。
#pragma once

#include <chrono>
#include <functional>
#include <optional>
#include <string>
#include <vector>

#include "composer.h"
#include "live_text.h"
#include "pinned_words.h"
#include "protocol.h"

namespace jpkbd {

struct LiveView {
    static constexpr size_t kNoCaret = static_cast<size_t>(-1);

    std::wstring commit;       // いま確定する文字列（空なら確定しない）
    std::wstring composition;  // 確定のあとに残る入力中の文字列（空なら入力中の状態を終える）
    size_t focus_length = 0;   // 候補を選んでいるとき、確定の対象（最初の文節）の長さ
    size_t caret = kNoCaret;   // 挿入中のカーソルの位置（入力中の文字の先頭から）。挿入中でなければ末尾
    bool candidates_visible = false;
    std::vector<std::wstring> candidates;
    int selected = -1;
    // 打っている間に出す候補（登録した語か、英単語の予測）。candidates_visible のときは出さない
    std::vector<std::wstring> suggestions;
    int suggestion_selected = -1;
};

class LiveSession {
public:
    using RequestFn = std::function<void(const ConvertRequest &)>;
    explicit LiveSession(RequestFn request) : request_(std::move(request)) {}

    bool composing() const { return !composer_.empty(); }
    bool candidates_visible() const { return manual_ && !current_candidates_.empty(); }
    // 入力中でないときの空白を、このキーボードが入れるか（全角の空白にする設定）
    bool takes_idle_space() const { return options_.full_width_space; }

    // 入力を始める前に、入力欄のカーソルの前後の文字を渡す（変換の文脈にする）。読めなければ呼ばない
    void set_surrounding(const std::wstring &left, const std::wstring &right);

    // キー。戻り値は、そのキーを使ったか（使わなければアプリに渡す）
    void type_char(wchar_t c);
    bool space();
    bool tab(bool backward);
    bool left();
    bool right();
    // 打っている間に出している候補（登録した語・英単語の予測）を選ぶ。index は先頭から
    bool pick_suggestion(int index);
    bool enter();
    bool backspace();
    bool escape();
    bool up();
    bool down();
    bool select_number(int number);  // 候補ウィンドウの 1〜9
    bool function_key(int f);        // F6〜F10

    // 入力中の文字をすべて確定する（入力欄を離れるとき、英数に切り替えるときなど）
    void commit_all();
    // 入力中の文字を捨てる（アプリが入力中の状態を終わらせたときなど）
    void reset();
    // 入力欄が変わった。文脈を捨てる
    void reset_context() {
        context_.clear();
        right_.clear();
    }

    void on_result(const ConvertResult &result);

    // 打ちかけの「n」を「ん」として変換した結果を、表示に使わずに待たせていることがある（続けて母音を打つと
    // 使えなくなるので、すぐ出すと「の」「に」を打つたびにちらつく）。待たせていれば、反映してよくなるまでの
    // 残り時間（ミリ秒。0 ならもう反映してよい）。待たせていなければ -1
    int held_wait_ms() const;
    // 待たせている結果を表示に反映する（指が止まったとき）。反映したら true
    bool apply_held();

    // いまの表示。確定する文字列は1回だけ返す
    LiveView take_view();

private:
    enum class Form { None, Hiragana, Katakana, FullWidth, HalfWidth };
    using Clock = std::chrono::steady_clock;

    std::wstring live_kana() const { return composer_.kana_with_final_n(); }
    std::wstring request_reading() const;
    bool latin_only() const;
    std::wstring latin_word() const;
    std::vector<std::wstring> suggestions() const;
    void pick_latin_word(const std::wstring &word);
    void apply_config(const ConvertResult &result);
    void begin_insert_at(size_t at);
    void end_insert();
    void key_pressed(bool typed);
    void refresh(bool reset_candidates = false);
    void request();
    void clear_live();
    void clear_all();
    std::wstring live_display(bool finalize = false) const;
    std::wstring form_text() const;
    void apply_result(const ConvertResult &result, bool held);
    void apply_ranked(const ConvertResult &result);
    void apply_live_prefix(const std::wstring &reading, const std::vector<std::wstring> &candidates);
    void begin_selection();
    void move_selection(int delta);
    void select_live_index();
    void resume_live_display();
    void rank_shown();
    bool auto_commit_head();
    void drop_held() { held_.reset(); }
    void use_held();
    void commit_text(const std::wstring &text);
    void commit_prefix(std::wstring text, size_t reading_length);
    void add_context(const std::wstring &text);

    RequestFn request_;
    Composer composer_;
    uint32_t next_id_ = 1;
    std::wstring context_;   // 左の文脈（入力を始めたときに入力欄から読んだ文字と、そのあとこのキーボードが確定した文字）
    std::wstring right_;     // 右の文脈（入力を始めたときの、カーソルの後ろの文字）
    std::wstring pending_commit_;

    // ライブ変換
    std::optional<std::wstring> provisional_;  // 文全体の1位（仮表示）
    std::wstring provisional_reading_;
    std::optional<std::wstring> live_surface_;  // 選んでいる最初の文節の候補
    std::wstring live_reading_;
    std::vector<std::wstring> live_candidates_;
    int live_index_ = 0;
    bool manual_ = false;  // スペースなどで候補を選び始めたか
    bool select_first_pending_ = false;
    // 文全体の仮表示のうち、最初の文節より後ろの部分（表記）と、その読み。文節を選んでいる間も見せ続ける
    std::optional<std::wstring> live_tail_;
    std::wstring live_tail_reading_;
    // 文字を消したあと。続けて打つか、スペースを押すまで、かなのまま見せる
    bool suspended_ = false;
    // 候補ウィンドウに出す候補と、それが対応している読み
    std::vector<std::wstring> current_candidates_;
    std::wstring candidate_reading_;
    // 文脈つきで並べ直した読みと、その順。同じ読みの次の結果が届いても、この順を保つ
    std::optional<std::wstring> ranked_for_;
    std::vector<std::wstring> ranked_;
    std::vector<std::wstring> rank_list_;  // 並べ直しを頼んだときの候補
    uint32_t rank_id_ = 0;                 // 頼んでいる並べ直しの番号（頼んでいなければ 0）
    uint32_t awaiting_ = 0;                // 結果を待っている変換の番号（待っていなければ 0）
    // 打ちかけの「n」を「ん」として変換した結果。指が止まるか、スペース・Enter を押すまで待たせる
    std::optional<ConvertResult> held_;

    LatinRun latin_;
    // 英単語の予測（completions_for_ の語に対するもの）
    std::wstring completions_for_;
    std::vector<std::wstring> completions_;
    int suggestion_index_ = -1;  // 打っている間の候補のうち、Tab で選んでいるもの（選んでいなければ -1）

    // サーバーから受け取った設定と登録した語
    uint32_t config_version_ = 0;
    ClientOptions options_;
    UserWords user_words_;

    bool deleted_ = false;
    bool last_key_typed_ = false;  // 最後に押したキーが文字か（打っている間だけ、先頭の文節を自動で確定する）
    Clock::time_point last_key_at_{};
    Form form_ = Form::None;
};

}  // namespace jpkbd
