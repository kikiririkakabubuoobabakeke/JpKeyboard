#include "live.h"

#include <algorithm>

#include "key_typo.h"
#include "symbols.h"
#include "text.h"

namespace jpkbd {

namespace {

// 変換に渡す左の文脈の文字数。変換の中核も40文字に切る
constexpr size_t kMaxContext = 40;
// 変換に渡す右の文脈（入力欄のカーソルの後ろ）の文字数。Android 版と同じ
constexpr size_t kMaxRightContext = 50;

// 打ちかけの「n」を「ん」として変換した結果を、表示に反映するまで待つ時間（最後の打鍵から）。
// 「の」「に」などの n と母音の間はこれより短いので、打っている途中には反映されない
constexpr int kFinalNShowMs = 300;

int index_of(const std::vector<std::wstring> &list, const std::wstring &s) {
    const auto it = std::find(list.begin(), list.end(), s);
    return it == list.end() ? -1 : static_cast<int>(it - list.begin());
}

}  // namespace

std::wstring LiveSession::request_reading() const {
    // ローマ字を打ちかけているときは、打ちかけを除いたかなまでを変換する（打ち間違いの子音が残っても変換が止まらない）。
    // 打ちかけが「n」だけなら「ん」として含める
    return composer_.has_pending() ? live_kana() : composer_.reading();
}

bool LiveSession::latin_only() const {
    if (!latin_.active()) return false;
    const std::wstring reading = composer_.reading();
    return std::none_of(reading.begin(), reading.end(), [](wchar_t c) { return c >= L'ぁ' && c <= L'ゖ'; });
}

// Shift で打ち始めた英字のうち、いま打っている語（最後の空白より後ろ、入れる位置まで）。
// 英字とアポストロフィだけでなければ空（英単語の予測を出さない）
std::wstring LiveSession::latin_word() const {
    if (!latin_.active()) return {};
    const std::wstring display = composer_.display();
    const size_t end = std::min(composer_.insert_point(), display.size());
    const size_t start = std::min(latin_.start(), end);
    std::wstring word = display.substr(start, end - start);
    const size_t space = word.find_last_of(L' ');
    if (space != std::wstring::npos) word.erase(0, space + 1);
    const bool letters = std::all_of(word.begin(), word.end(), [](wchar_t c) {
        return (c >= L'a' && c <= L'z') || (c >= L'A' && c <= L'Z') || c == L'\'';
    });
    return letters ? word : std::wstring();
}

// 打っている間に出す候補。Shift で打ち始めた英字の途中なら英単語の予測（先頭は打ったままの語）、
// そうでなければ登録した語（入力中の読み全体で前方一致するもの。ローマ字の打ちかけは除いて比べる）
std::vector<std::wstring> LiveSession::suggestions() const {
    if (!composing() || manual_ || form_ != Form::None) return {};
    if (latin_.active() && options_.english_prediction) {
        const std::wstring word = latin_word();
        if (!word.empty() && completions_for_ == word && !completions_.empty()) {
            std::vector<std::wstring> out{word};
            for (const auto &c : completions_) if (!contains(out, c)) out.push_back(c);
            return out;
        }
    }
    if (user_words_.empty()) return {};
    return pinned_words(user_words_, composer_.has_pending() ? composer_.kana_with_final_n() : composer_.reading());
}

void LiveSession::set_surrounding(const std::wstring &left, const std::wstring &right) {
    context_ = left.size() > kMaxContext ? left.substr(left.size() - kMaxContext) : left;
    right_ = right.substr(0, std::min(right.size(), kMaxRightContext));
}

void LiveSession::key_pressed(bool typed) {
    last_key_at_ = Clock::now();
    last_key_typed_ = typed;
}

void LiveSession::type_char(wchar_t c) {
    key_pressed(true);
    form_ = Form::None;
    deleted_ = false;
    manual_ = false;
    suggestion_index_ = -1;
    // 続きを打ったら、消したあとで止めていたライブ変換の表示に戻す（挿入中は、かなのまま見せる）
    suspended_ = composer_.inserting();
    drop_held();
    if (c >= L'0' && c <= L'9') {
        // 数字はかな変換を通さずに入れる（設定で全角にする）
        composer_.type_literal(std::wstring(1, options_.full_width_digits ? static_cast<wchar_t>(c - L'0' + L'０') : c));
    } else {
        // Shift で大文字を打ったら、確定するまで英字のまま入れる（「Mac」が「Mあc」にならないように）
        if (c >= L'A' && c <= L'Z') latin_.begin(composer_.insert_point());
        if (latin_.active()) composer_.type_literal(std::wstring(1, c)); else composer_.type(c);
    }
    refresh();
}

bool LiveSession::space() {
    if (!composing()) {
        // 入力中でないときは、設定で全角にしていれば全角の空白を入れる（そうでなければアプリに任せる）
        if (!options_.full_width_space) return false;
        key_pressed(false);
        commit_text(L"　");
        return true;
    }
    key_pressed(false);
    // 挿入中の空白は、挿入をやめるだけ（変換も確定もしない）
    if (composer_.inserting()) {
        end_insert();
        return true;
    }
    // 「n」で終わる読みの変換を待たせていたら、先に反映する（その変換を選ぶ）
    use_held();
    form_ = Form::None;
    deleted_ = false;
    suggestion_index_ = -1;
    if (latin_.active()) {
        // 英字を打っている間は、空白も英字の続きとして入れる（確定は Enter）
        composer_.type_literal(L" ");
        refresh();
        return true;
    }
    if (suspended_ && !manual_) {
        // 文字を消したあと（かなのまま止めている）のスペースは、まずライブ変換の表示に戻すだけ。
        // もう一度押すと、いつもどおり最初の文節から候補を選び始める
        resume_live_display();
        return true;
    }
    if (!manual_) begin_selection(); else move_selection(1);
    return true;
}

// 打っている間に出している候補（登録した語・英単語の予測）を、順に選ぶ
bool LiveSession::tab(bool backward) {
    if (!composing()) return false;
    key_pressed(false);
    const std::vector<std::wstring> list = suggestions();
    if (list.empty()) return true;
    const int n = static_cast<int>(list.size());
    if (suggestion_index_ < 0 || suggestion_index_ >= n) {
        suggestion_index_ = backward ? n - 1 : 0;
    } else {
        suggestion_index_ = ((suggestion_index_ + (backward ? -1 : 1)) % n + n) % n;
    }
    return true;
}

bool LiveSession::up() {
    if (!composing()) return false;
    // 英字の途中は、英単語の予測を選ぶ
    if (latin_.active()) return tab(true);
    if (composer_.inserting()) {
        key_pressed(false);
        end_insert();
        return true;
    }
    use_held();
    key_pressed(false);
    form_ = Form::None;
    if (suspended_ && !manual_) {
        resume_live_display();
        return true;
    }
    if (!manual_) begin_selection(); else move_selection(-1);
    return true;
}

bool LiveSession::down() {
    if (!composing()) return false;
    if (latin_.active()) return tab(false);
    if (composer_.inserting()) {
        key_pressed(false);
        end_insert();
        return true;
    }
    use_held();
    key_pressed(false);
    form_ = Form::None;
    if (suspended_ && !manual_) {
        resume_live_display();
        return true;
    }
    if (!manual_) begin_selection(); else move_selection(1);
    return true;
}

bool LiveSession::enter() {
    if (!composing()) return false;
    key_pressed(false);
    // 挿入中の Enter は、挿入をやめるだけ（変換も確定もしない）
    if (composer_.inserting()) {
        end_insert();
        return true;
    }
    // Tab で選んだ候補（登録した語・英単語の予測）があれば、それにする
    if (suggestion_index_ >= 0 && pick_suggestion(suggestion_index_)) return true;
    // 「n」で終わる読みの変換を待たせていたら、先に反映する（その変換で確定する）
    use_held();
    deleted_ = false;
    if (form_ != Form::None) {
        const std::wstring text = form_text();
        commit_text(text);
        clear_all();
        return true;
    }
    const std::wstring kana = live_kana();
    if (manual_ && live_surface_ && !live_reading_.empty() && live_reading_.size() < kana.size() &&
        starts_with(kana, live_reading_)) {
        // 候補を選んでいれば、その文節だけを確定し、残りは入力中のまま続ける。
        // 選んでいる候補は、その候補を出したときの読み（live_reading_）に対するものなので、その読みの部分を確定する
        commit_prefix(*live_surface_, live_reading_.size());
        return true;
    }
    // 候補を選んでいなければ（または読み全体の候補を選んでいれば）、見えているとおりにまとめて確定する。
    // 打ちかけの「n」がまだ変換に入っていなくても、「n」ではなく「ん」にする
    commit_text(live_display(true));
    clear_all();
    return true;
}

bool LiveSession::backspace() {
    if (!composing()) return false;
    key_pressed(false);
    form_ = Form::None;
    drop_held();
    suggestion_index_ = -1;
    // 消したあとは、かなのまま見せる。続けて文字を打つかスペースを押すまで、ライブ変換の表示には戻さない
    // （すぐ変換し直すと、どこまで消したのかが分かりにくい）。挿入中は、入れる位置の前を消す
    clear_live();
    composer_.backspace();
    // 間違えて Shift で打った大文字まで消したら、かな入力に戻す
    latin_.on_deleted(composer_.insert_point(), composer_.display().size());
    deleted_ = true;
    suspended_ = !composer_.empty();
    refresh();
    return true;
}

bool LiveSession::escape() {
    if (!composing()) return false;
    key_pressed(false);
    // 挿入中は、挿入をやめるだけ。Tab で候補を選んでいれば、選ぶのをやめるだけ（入力中の文字は捨てない）
    if (composer_.inserting()) {
        end_insert();
        return true;
    }
    if (suggestion_index_ >= 0) {
        suggestion_index_ = -1;
        return true;
    }
    if (form_ != Form::None) {
        form_ = Form::None;
        return true;
    }
    if (manual_) {
        // 候補選びをやめて、ライブ変換の表示に戻す
        clear_live();
        refresh();
        return true;
    }
    clear_all();
    return true;
}

bool LiveSession::select_number(int number) {
    if (!candidates_visible() || number < 1) return false;
    key_pressed(false);
    // 番号は、いま見えているページ（9個ずつ）の中での番号
    const size_t page = manual_ && live_index_ > 0 ? static_cast<size_t>(live_index_) / 9 * 9 : 0;
    const size_t index = page + static_cast<size_t>(number - 1);
    if (index >= current_candidates_.size()) return true;
    const std::wstring text = current_candidates_[index];
    // 候補は、出したときの読み（candidate_reading_）の部分に対するもの。その部分だけを確定し、後ろは残す
    const std::wstring reading = candidate_reading_;
    if (reading.empty() || !starts_with(live_kana(), reading)) return true;
    if (reading.size() < composer_.display().size()) {
        commit_prefix(text, reading.size());
    } else {
        commit_text(text);
        clear_all();
    }
    return true;
}

bool LiveSession::function_key(int f) {
    if (!composing()) return false;
    key_pressed(false);
    if (f >= 6 && f <= 10 && f != 8 && composer_.inserting()) end_insert();
    switch (f) {
        case 6: form_ = Form::Hiragana; return true;
        case 7: form_ = Form::Katakana; return true;
        case 9: form_ = Form::FullWidth; return true;
        case 10: form_ = Form::HalfWidth; return true;
        default: return false;
    }
}

// 入力中に ← を押したら、その位置に文字を入れる（挿入）。候補を選んでいる最中などは何もしない
// （入力中の文字の外にカーソルを出さない）
bool LiveSession::left() {
    if (!composing()) return false;
    if (manual_ || form_ != Form::None) return true;
    key_pressed(false);
    const size_t at = composer_.insert_point();
    if (at > 0) begin_insert_at(at - 1);
    return true;
}

// 挿入中に → を押したら、入れる位置を右に動かす。末尾まで来たら挿入をやめる
bool LiveSession::right() {
    if (!composing()) return false;
    if (!composer_.inserting()) return true;
    key_pressed(false);
    const size_t at = composer_.insert_point() + 1;
    if (at >= composer_.display().size()) {
        end_insert();
    } else {
        begin_insert_at(at);
    }
    return true;
}

// 入れる位置を決める。挿入中は、かなのまま見せる
void LiveSession::begin_insert_at(size_t at) {
    drop_held();
    suggestion_index_ = -1;
    // 英字の続きは終える（途中に入れた大文字から、また始まる）
    latin_.end();
    composer_.begin_insert(at);
    clear_live();
    suspended_ = true;
}

// 挿入をやめて末尾に足す状態に戻し、入力中の文字全体をライブ変換の表示に戻す
void LiveSession::end_insert() {
    composer_.end_insert();
    clear_live();
    suspended_ = false;
    // 続けて打っているわけではないので、待たずにすぐ確かめ直す
    deleted_ = true;
    refresh(true);
}

bool LiveSession::pick_suggestion(int index) {
    const std::vector<std::wstring> list = suggestions();
    suggestion_index_ = -1;
    if (index < 0 || static_cast<size_t>(index) >= list.size()) return false;
    key_pressed(false);
    if (latin_.active() && !latin_word().empty() && list.front() == latin_word()) {
        pick_latin_word(list[static_cast<size_t>(index)]);
        return true;
    }
    // 登録した語は、入力中の文字全体をその語にして確定する
    commit_text(list[static_cast<size_t>(index)]);
    clear_all();
    return true;
}

// 英単語の予測を選んだ：打っている語をその語に置き換えて、英字の続きを終える（次に打つ字はかなに戻る）。
// 入力中の文字が英字だけなら、そのまま確定する
void LiveSession::pick_latin_word(const std::wstring &word) {
    const std::wstring typed = latin_word();
    for (size_t i = 0; i < typed.size(); ++i) composer_.backspace();
    composer_.type_literal(word);
    latin_.end();
    completions_.clear();
    completions_for_.clear();
    const std::wstring reading = composer_.reading();
    if (std::none_of(reading.begin(), reading.end(), [](wchar_t c) { return c >= L'ぁ' && c <= L'ゖ'; })) {
        commit_text(reading);
        clear_all();
        return;
    }
    suspended_ = false;
    deleted_ = true;
    refresh(true);
}

void LiveSession::commit_all() {
    if (!composing()) return;
    use_held();
    commit_text(form_ != Form::None ? form_text() : live_display(true));
    clear_all();
}

void LiveSession::reset() { clear_all(); }

void LiveSession::refresh(bool reset_candidates) {
    if (composer_.empty()) {
        clear_all();
        return;
    }
    if (latin_only()) {
        // 英字だけのとき（「Mac」）は変換せず、そのまま確定できるようにする。英単語の予測だけを頼む
        clear_live();
        drop_held();
        current_candidates_ = {composer_.reading()};
        candidate_reading_ = composer_.reading();
        request();
        return;
    }
    // 一部を確定した直後は、前の候補を残さない
    if (reset_candidates) {
        current_candidates_.clear();
        candidate_reading_.clear();
    }
    if (composer_.has_pending() && composer_.kana().empty()) return;
    request();
}

void LiveSession::request() {
    ConvertRequest r;
    // 英字だけのときは変換せず、英単語の予測だけを頼む
    r.reading = latin_only() ? std::wstring() : request_reading();
    if (options_.english_prediction) r.complete = latin_word();
    if (r.reading.empty() && r.complete.empty()) return;
    // 新しく変換を頼むので、待たせていた結果はもう使わない
    drop_held();
    r.id = next_id_++;
    r.left = context_;
    r.right = right_;
    r.config_version = config_version_;
    if (!r.reading.empty()) {
        r.clause_of = live_kana();
        // ローマ字にならずに英字が残っていれば、隣のキーで直した読みも渡す（打ち間違いの補正）
        const Composer::TypedLetters typed = composer_.typed_letters(r.reading.size());
        if (!typed.editable.empty()) r.typo_fixes = whole_fixes(typed.letters, typed.editable);
    }
    r.immediate = deleted_;
    deleted_ = false;
    awaiting_ = r.id;
    if (rank_id_ != 0) {
        // サーバーは新しい要求が来ると前の要求を打ち切る。頼んでいた並べ直しの結果は届かないので、頼み直せるようにする
        rank_id_ = 0;
        ranked_for_.reset();
        ranked_.clear();
    }
    request_(r);
}

void LiveSession::apply_config(const ConvertResult &result) {
    if (!result.has_config) return;
    config_version_ = result.config_version;
    options_ = result.options;
    user_words_ = result.user_words;
}

void LiveSession::on_result(const ConvertResult &result) {
    apply_config(result);
    if (!result.complete.empty() && result.complete == latin_word()) {
        completions_for_ = result.complete;
        completions_ = result.completions;
    }
    if (result.ranked) {
        apply_ranked(result);
        return;
    }
    if (result.id == awaiting_) awaiting_ = 0;
    apply_result(result, false);
}

int LiveSession::held_wait_ms() const {
    if (!held_) return -1;
    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - last_key_at_).count();
    return elapsed >= kFinalNShowMs ? 0 : static_cast<int>(kFinalNShowMs - elapsed);
}

bool LiveSession::apply_held() {
    if (!held_) return false;
    const ConvertResult result = *held_;
    held_.reset();
    apply_result(result, true);
    return true;
}

void LiveSession::use_held() { apply_held(); }

// 変換結果を表示と候補に反映する。held は、待たせておいた結果をあとから反映するとき
void LiveSession::apply_result(const ConvertResult &result, bool held) {
    if (composer_.empty() || latin_only() || result.reading != request_reading()) return;
    // 打ちかけの「n」を「ん」として変換した結果は、続けて母音を打つと使えなくなる（「の」「に」「な」）。
    // すぐ表示に使うと、「…ん」の変換が一瞬出たあと全体が変わり、な行を打つたびにちらつく。
    // 指が止まったと分かるまで反映を待つ（それまでは、いままでの変換のあとに n を見せる）。
    // 待っている間にスペースか Enter が来たら、その場で反映する。
    // 待つのは打っている間だけ（最後に押したキーが文字のとき）。スペースなどを押したあとに届いた結果はすぐ使う
    if (!held && composer_.pending_is_final_n() && last_key_typed_) {
        const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - last_key_at_).count();
        if (elapsed < kFinalNShowMs) {
            held_ = result;
            return;
        }
    }
    const std::wstring kana = live_kana();
    // 文節の候補の先頭は、文全体の変換（仮表示）のうちこの文節に当たる部分（サーバーが並べている）。
    // 読みで出す記号（「みぎ」→「→」）と、文節の読みのカタカナ（候補になければ）も足す
    const std::wstring prefix_reading = result.clause_reading;
    const std::vector<std::wstring> prefix_candidates =
        prefix_reading.empty() ? std::vector<std::wstring>{}
                               : with_katakana(mix_in_symbols(result.clause_candidates, prefix_reading), prefix_reading);
    // すでに出している文節のほうが長いなら、短い文節には戻さない（打鍵のたびにちらつかないように）。
    // 同じ長さ（同じ文節）のときは新しい結果に入れ替える：候補の先頭と、文節より後ろの部分（live_tail_）は
    // 文全体の変換から決まるので、打ち進めるたびに変わる
    const bool keep_previous = should_keep_previous(live_reading_, kana, prefix_reading, !live_candidates_.empty());
    if (!prefix_candidates.empty() && !keep_previous) {
        apply_live_prefix(prefix_reading, prefix_candidates);
        // 文全体の変換のうち、この文節より後ろの部分。文節を選んだあとも見せ続ける
        if (live_reading_ == prefix_reading && !result.clause_tail.empty()) {
            live_tail_ = result.clause_tail;
            live_tail_reading_ = result.clause_tail_reading;
        } else {
            live_tail_.reset();
            live_tail_reading_.clear();
        }
    } else if (keep_previous) {
        // 残した文節は前の結果のもの。後ろの部分は、いまの文全体の変換とは合わないので使わない
        live_tail_.reset();
        live_tail_reading_.clear();
    } else if (!manual_) {
        // 文節の切れ目がない（読み全体で1つの文節）。前に出した文節は、いまの変換では語の途中で切れるので捨てる
        // （「にほ」のときの「に」を残すと、「にほん」＝「日本」の途中で切れる）。選んでいる最中は変えない
        live_surface_.reset();
        live_reading_.clear();
        live_candidates_.clear();
        live_index_ = 0;
        live_tail_.reset();
        live_tail_reading_.clear();
    }
    // 文全体の1位は、確定せず仮表示に使う。モデルが勝手に足した末尾の句読点は、入力していなければ外す
    if (!manual_ && !result.candidates.empty()) {
        provisional_ = provisional_of(result.candidates, result.reading);
        provisional_reading_ = result.reading;
    }
    std::vector<std::wstring> live_prefix;
    if (keep_previous) {
        live_prefix = live_candidates_;
    } else if (!prefix_candidates.empty()) {
        // 選んでいる最中は、選んでいる並び（apply_live_prefix が保ったもの）のまま出す
        live_prefix = live_reading_ == prefix_reading && !live_candidates_.empty() ? live_candidates_ : prefix_candidates;
    }
    // 読み全体の候補。読みそのもの（ひらがな）と、そのカタカナが候補になければ最後に足す
    std::vector<std::wstring> full;
    for (const auto &c : result.candidates) full.push_back(strip_unrequested_punctuation(c, result.reading));
    full = mix_in_symbols(distinct(full), result.reading);
    if (!contains(full, result.reading)) full.push_back(result.reading);
    full = with_katakana(full, result.reading);

    std::vector<std::wstring> candidates;
    if (!live_prefix.empty()) {
        candidates = live_prefix;
    } else if (manual_ && live_reading_ == result.reading && !live_candidates_.empty()) {
        // 読み全体の候補を選んでいる最中は、選んでいる並び（文脈つきで並べ直して、辞書の候補を足したもの）を保つ
        for (const auto &c : full) if (!contains(live_candidates_, c)) live_candidates_.push_back(c);
        candidates = live_candidates_;
    } else {
        // 文節の切れ目がまだ分からないときは、文全体の候補を出す。分かったら最初の文節の候補に切り替える
        candidates = full;
    }
    // スペースを押したときに候補がまだなければ、届いたときに1位を選ぶ。
    // 文節の候補があるときは上の apply_live_prefix が先に選ぶので、ここには来ない
    if (select_first_pending_ && !candidates.empty()) {
        select_first_pending_ = false;
        live_candidates_ = candidates;
        live_reading_ = result.reading;
        live_tail_.reset();
        live_tail_reading_.clear();
        live_index_ = 0;
        live_surface_ = candidates[0];
        provisional_.reset();
        provisional_reading_.clear();
        manual_ = true;
    }
    // 候補が、いまの読みのどの部分に対応しているかを覚えておく
    candidate_reading_ = live_prefix.empty() ? result.reading : (keep_previous ? live_reading_ : prefix_reading);
    // 同じ読みの候補を、前に文脈つきで並べ直してあれば、その順を保つ（届くたびに辞書の順へ戻さない）
    const std::vector<std::wstring> ranked =
        ranked_for_ && *ranked_for_ == candidate_reading_ ? ranked_ : std::vector<std::wstring>{};
    const std::vector<std::wstring> shown = merge_ranked(candidates, ranked);
    if (!ranked.empty() && live_reading_ == candidate_reading_ && !live_candidates_.empty()) {
        const std::optional<std::wstring> selected =
            manual_ && live_index_ >= 0 && static_cast<size_t>(live_index_) < live_candidates_.size()
                ? std::optional<std::wstring>(live_candidates_[live_index_]) : std::nullopt;
        live_candidates_ = shown;
        live_index_ = selected ? std::max(index_of(shown, *selected), 0) : 0;
        live_surface_ = shown[live_index_];
    }
    current_candidates_ = shown;
    // スペースを押してから候補が届いた場合も、選び始めた候補を並べ直してもらう
    if (manual_) rank_shown();
    // 入力中の読みが長くなっていたら、先頭の文節を確定して、変換する範囲を短く保つ
    auto_commit_head();
}

// 並べ直しの結果。先頭（表示していた表記）は動かさず、2番目以降を届いた順にする
void LiveSession::apply_ranked(const ConvertResult &result) {
    if (result.id != rank_id_) return;
    rank_id_ = 0;
    const std::wstring &reading = result.reading;
    if (!ranked_for_ || *ranked_for_ != reading || candidate_reading_ != reading || rank_list_.empty() ||
        current_candidates_ != rank_list_ || result.candidates.empty()) {
        return;
    }
    std::vector<std::wstring> next{rank_list_.front()};
    next.insert(next.end(), result.candidates.begin(), result.candidates.end());
    next = distinct(next);
    ranked_ = next;
    // 選んでいる候補は、並べ直したあとも同じものを選んだままにする
    if (manual_ && live_reading_ == reading && live_candidates_ == rank_list_) {
        const std::wstring selected = live_candidates_[static_cast<size_t>(live_index_)];
        live_candidates_ = next;
        live_index_ = std::max(index_of(next, selected), 0);
    }
    current_candidates_ = next;
}

// 最初の文節の候補をセットする。文全体の仮表示とは別に持つ
void LiveSession::apply_live_prefix(const std::wstring &reading, const std::vector<std::wstring> &candidates) {
    if (live_reading_ == reading && manual_ && !live_candidates_.empty()) {
        // 候補を選んでいる最中は、並びを変えない（文脈つきで並べ直した順も保つ）。増えた候補だけ後ろに足す
        for (const auto &c : candidates) if (!contains(live_candidates_, c)) live_candidates_.push_back(c);
        live_index_ = std::min(std::max(live_index_, 0), static_cast<int>(live_candidates_.size()) - 1);
        live_surface_ = live_candidates_[static_cast<size_t>(live_index_)];
        return;
    }
    live_reading_ = reading;
    live_candidates_ = candidates;
    live_index_ = 0;
    live_surface_ = candidates[0];
    manual_ = false;
    if (select_first_pending_) {
        // スペースの初回。候補が届いたら1位を明示的に選ぶ
        select_first_pending_ = false;
        provisional_.reset();
        provisional_reading_.clear();
        manual_ = true;
    }
}

// 文字を消したあとで止めていたライブ変換の表示に戻す。入力中の文字全体が、打っているときと同じ仮の変換になる
// （確定も選択もしていない状態）。変換結果がまだなければ、届いたときに表示が変わる
void LiveSession::resume_live_display() {
    suspended_ = false;
    if (!provisional_ && !live_surface_) request();
}

// スペースの初回。候補があれば1位を明示的に選び、なければ届いたときに選ぶ
void LiveSession::begin_selection() {
    if (!live_candidates_.empty() && starts_with(live_kana(), live_reading_)) {
        live_index_ = 0;
        select_live_index();
        rank_shown();
        return;
    }
    select_first_pending_ = true;
    request();
}

void LiveSession::move_selection(int delta) {
    const std::wstring kana = live_kana();
    if (!live_candidates_.empty() && !starts_with(kana, live_reading_)) {
        // 表示中の候補が古い読みのもの。今の文節で取り直す
        request();
        return;
    }
    if (live_candidates_.size() <= 1) {
        // 文節の候補がないときは、文全体の候補を送る
        if (current_candidates_.size() <= 1) return;
        live_candidates_ = current_candidates_;
        live_reading_ = candidate_reading_.empty() ? kana : candidate_reading_;
        live_tail_.reset();
        live_tail_reading_.clear();
        live_index_ = live_surface_ ? std::max(index_of(live_candidates_, *live_surface_), 0) : 0;
    }
    const int n = static_cast<int>(live_candidates_.size());
    live_index_ = ((live_index_ + delta) % n + n) % n;
    select_live_index();
    rank_shown();
}

void LiveSession::select_live_index() {
    live_surface_ = live_candidates_[static_cast<size_t>(live_index_)];
    // 候補を選んだら、文全体の仮表示ではなく、選んだ文節＋残り（文全体の変換の続き）を見せる
    provisional_.reset();
    provisional_reading_.clear();
    manual_ = true;
    current_candidates_ = live_candidates_;
    candidate_reading_ = live_reading_;
}

// いま出している候補の2番目以降を、前後の文脈つきで確かめ役に並べ直してもらう。先頭（表示していた表記）は動かさない。
// 候補を選び始めたときに頼む（打っている間は頼まない）。
//
// 文節の候補は辞書だけで作るので、辞書の順のままだと、文脈に合う語（「隣の客はよく｜かき」の「柿」）が
// 下のほうに埋もれて、スペースを何度も押さないと届かない。
// 読み全体の候補を出しているとき（文節に分かれていない短い読み）は、辞書の候補も足して並べてもらう
// （「隣の客はよく」と確定したあとに「かき」とだけ打ったとき、「柿」は足さないと候補に入らない）
void LiveSession::rank_shown() {
    const std::wstring reading = candidate_reading_;
    const std::vector<std::wstring> &list = current_candidates_;
    if (reading.empty() || list.empty()) return;
    if ((ranked_for_ && *ranked_for_ == reading) || !starts_with(composer_.reading(), reading)) return;
    // 変換の結果を待っている間は頼まない（サーバーは新しい要求が来ると前の要求を打ち切る）。届いたときに頼む
    if (awaiting_ != 0) return;
    const bool whole = reading.size() >= live_kana().size();
    if (!whole && list.size() < 3) return;
    if (list.size() < 2) return;
    ranked_for_ = reading;
    // 結果が届くまでは、前の読みで並べ直した順を使わない
    ranked_.clear();
    rank_list_ = list;
    ConvertRequest r;
    r.id = next_id_++;
    r.reading = reading;
    r.left = context_;
    r.config_version = config_version_;
    // 読みの後ろの文字：文全体の変換のうち、この文節より後ろの部分（分かっていれば）と、入力欄のカーソルの後ろ
    r.right = (!whole && live_tail_ ? *live_tail_ : std::wstring()) + right_;
    r.rank.assign(list.begin() + 1, list.end());
    r.rank_add_dictionary = whole;
    rank_id_ = r.id;
    request_(r);
}

// 入力中の読みが長くなったら、先頭の文節を、いま表示している変換のまま自動で確定する。確定したら true。
// 候補を選んでいる最中・文字を消したあとは確定しない。打っている間だけ行う（最後に押したキーが文字のとき）
bool LiveSession::auto_commit_head() {
    if (manual_ || suspended_ || select_first_pending_ || !last_key_typed_ || form_ != Form::None) return false;
    const std::wstring kana = live_kana();
    // 打つたびに読み全体を変換し直すので、確定せずに長く打つと、確かめ直しが次の打鍵までに終わらなくなる
    // （Android の実機で、読みが20文字までなら打鍵の95%で終わるが、21〜40文字で36%）。
    // 確定した部分は左の文脈として残るので、後ろの変換の手がかりは減らない
    const size_t limit = options_.auto_commit_chars;
    if (limit == 0 || kana.size() <= limit || !live_surface_) return false;
    // 先頭の文節の表記が「表示している変換のその部分」だと分かっているときだけ（確定で表示が変わらないように）
    if (live_index_ != 0 || !live_tail_ || live_reading_.empty() || live_reading_.size() >= kana.size() ||
        !starts_with(kana, live_reading_)) {
        return false;
    }
    commit_prefix(*live_surface_, live_reading_.size());
    return true;
}

// ライブ変換で、いま入力欄に出す文字列。文全体の仮表示があればそれを優先する。
// finalize は確定するときに使う：打ちかけの「n」がまだ変換に入っていなくても、「n」ではなく「ん」にする
std::wstring LiveSession::live_display(bool finalize) const {
    // 文字を消したあとは、続けて打つか候補を選ぶまで、かなのまま見せる
    if (suspended_ && !manual_) return finalize ? composer_.reading() : composer_.display();
    const std::wstring kana = composer_.kana();
    const std::wstring &pending = composer_.pending();
    if (provisional_) {
        if (const auto rest = unconverted_tail(provisional_reading_, kana, pending, finalize)) return *provisional_ + *rest;
    }
    if (live_surface_) {
        // 文節を選んでいる間：選んだ候補のあとに、文全体の変換の残りの部分を続ける（かなに戻さない）
        if (live_tail_) {
            if (const auto rest = unconverted_tail(live_reading_ + live_tail_reading_, kana, pending, finalize)) {
                return *live_surface_ + *live_tail_ + *rest;
            }
        }
        if (const auto rest = unconverted_tail(live_reading_, kana, pending, finalize)) return *live_surface_ + *rest;
    }
    return finalize ? composer_.reading() : composer_.display();
}

std::wstring LiveSession::form_text() const {
    switch (form_) {
        case Form::Hiragana: return composer_.reading();
        case Form::Katakana: return to_katakana(composer_.reading());
        case Form::FullWidth: return to_full_width(composer_.romaji());
        case Form::HalfWidth: return to_half_width(composer_.romaji());
        case Form::None: break;
    }
    return live_display();
}

void LiveSession::commit_text(const std::wstring &text) {
    pending_commit_ += text;
    add_context(text);
}

// 先頭の reading_length 文字ぶんの読みを text で確定し、残りは入力中のまま続ける
void LiveSession::commit_prefix(std::wstring text, size_t reading_length) {
    // text は live_surface_ を指していることがあるので、消す前に写しを持つ（引数は値で受ける）。
    // 最初の文節だけを確定するときは、残りの部分の変換（確定する前に見せていたもの）を覚えておく
    std::optional<std::wstring> tail;
    std::wstring tail_reading;
    if (live_tail_ && reading_length == live_reading_.size() && starts_with(live_kana(), live_reading_)) {
        tail = live_tail_;
        tail_reading = live_tail_reading_;
    }
    composer_.drop_prefix(reading_length);
    clear_live();
    drop_held();
    latin_.end();
    form_ = Form::None;
    suspended_ = false;
    if (tail) {
        // 残りは、新しい変換結果が出るまで、いままでの変換のまま見せる（一度かなに戻すと、確定のたびにちらつく）
        provisional_ = tail;
        provisional_reading_ = tail_reading;
    }
    commit_text(text);
    // 続けて打っているわけではないので、残りは待たずにすぐ確かめ直す
    deleted_ = true;
    refresh(true);
}

void LiveSession::add_context(const std::wstring &text) {
    context_ += text;
    if (context_.size() > kMaxContext) context_.erase(0, context_.size() - kMaxContext);
}

void LiveSession::clear_live() {
    provisional_.reset();
    provisional_reading_.clear();
    live_surface_.reset();
    live_reading_.clear();
    live_candidates_.clear();
    live_index_ = 0;
    manual_ = false;
    select_first_pending_ = false;
    live_tail_.reset();
    live_tail_reading_.clear();
    ranked_for_.reset();
    ranked_.clear();
    rank_list_.clear();
    rank_id_ = 0;
}

void LiveSession::clear_all() {
    composer_.clear();
    clear_live();
    drop_held();
    latin_.end();
    // 右の文脈は、次に入力を始めるときに読み直す
    right_.clear();
    completions_.clear();
    completions_for_.clear();
    suggestion_index_ = -1;
    suspended_ = false;
    form_ = Form::None;
    current_candidates_.clear();
    candidate_reading_.clear();
}

LiveView LiveSession::take_view() {
    LiveView v;
    v.commit = pending_commit_;
    pending_commit_.clear();
    if (!composing()) return v;
    v.composition = form_ != Form::None ? form_text() : live_display();
    if (manual_ && form_ == Form::None && live_surface_) {
        // 確定の対象（最初の文節）。仮表示はモデルの表記なので、文節の文字数で強調する
        v.focus_length = provisional_ ? std::min(live_surface_->size(), v.composition.size())
                                      : (starts_with(v.composition, *live_surface_) ? live_surface_->size() : 0);
    }
    v.candidates_visible = candidates_visible() && form_ == Form::None;
    v.candidates = current_candidates_;
    v.selected = manual_ ? live_index_ : -1;
    if (composer_.inserting() && form_ == Form::None) v.caret = composer_.insert_point();
    if (!v.candidates_visible) {
        v.suggestions = suggestions();
        if (suggestion_index_ >= 0 && static_cast<size_t>(suggestion_index_) < v.suggestions.size()) {
            v.suggestion_selected = suggestion_index_;
        }
    }
    return v;
}

}  // namespace jpkbd
