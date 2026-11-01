// ライブ変換の状態。Android 版の JpInputMethodService のライブ変換と同じ動き（キーは PC 向けに読み替える）。
//
// - 打つたびに変換を頼み、文全体の1位を「仮表示」として入力中の文字に出す
// - 最初の文節（辞書で見た切れ目まで）の候補を持っておき、スペースで選び始める（候補ウィンドウはこのとき出す）
// - Enter で確定。候補を選んでいれば最初の文節だけを確定し、残りは入力中のまま続ける
// - Shift を押して大文字を打ったら、確定するまで英字のまま入れる
// - F6〜F10 で、入力中の文字をひらがな・カタカナ・全角英数・半角英数にして見せる（Enter で確定）
//
// 画面の操作はしない。テキストサービスは、キーを渡して view() の結果を入力欄と候補ウィンドウに反映する。
#pragma once

#include <functional>
#include <optional>
#include <string>
#include <vector>

#include "composer.h"
#include "protocol.h"

namespace jpkbd {

struct LiveView {
    std::wstring commit;       // いま確定する文字列（空なら確定しない）
    std::wstring composition;  // 確定のあとに残る入力中の文字列（空なら入力中の状態を終える）
    size_t focus_length = 0;   // 候補を選んでいるとき、確定の対象（最初の文節）の長さ
    bool candidates_visible = false;
    std::vector<std::wstring> candidates;
    int selected = -1;
};

class LiveSession {
public:
    using RequestFn = std::function<void(const ConvertRequest &)>;
    explicit LiveSession(RequestFn request) : request_(std::move(request)) {}

    bool composing() const { return !composer_.empty(); }
    bool candidates_visible() const { return manual_ && !current_candidates_.empty(); }

    // キー。戻り値は、そのキーを使ったか（使わなければアプリに渡す）
    void type_char(wchar_t c);
    bool space();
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
    void reset_context() { context_.clear(); }

    void on_result(const ConvertResult &result);

    // いまの表示。確定する文字列は1回だけ返す
    LiveView take_view();

private:
    enum class Form { None, Hiragana, Katakana, FullWidth, HalfWidth };

    std::wstring request_reading() const;
    bool latin_only() const;
    void refresh(bool reset_candidates = false);
    void request();
    void clear_live();
    void clear_all();
    std::wstring live_display() const;
    std::wstring form_text() const;
    void apply_live_prefix(const std::wstring &reading, const std::vector<std::wstring> &candidates);
    void begin_selection();
    void move_selection(int delta);
    void select_live_index();
    void commit_text(const std::wstring &text);
    void commit_prefix(std::wstring text, size_t reading_length);
    void add_context(const std::wstring &text);

    RequestFn request_;
    Composer composer_;
    uint32_t next_id_ = 1;
    std::wstring context_;   // 左の文脈（このキーボードが確定した文字）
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
    // 候補ウィンドウに出す候補と、それが対応している読み
    std::vector<std::wstring> current_candidates_;
    std::wstring candidate_reading_;

    bool latin_run_ = false;
    bool deleted_ = false;
    Form form_ = Form::None;
};

// 入力していない末尾の句読点を候補から外す（「こんにちは」→「こんにちは。」の「。」）
std::wstring strip_unrequested_punctuation(const std::wstring &candidate, const std::wstring &reading);

}  // namespace jpkbd
