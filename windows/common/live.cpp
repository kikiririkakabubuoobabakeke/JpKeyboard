#include "live.h"

#include <algorithm>

#include "symbols.h"
#include "text.h"

namespace jpkbd {

namespace {

// 変換に渡す左の文脈の文字数。変換の中核も40文字に切る
constexpr size_t kMaxContext = 40;

const std::wstring kMarks = L"。、！？!?.,";

bool is_mark(wchar_t c) { return kMarks.find(c) != std::wstring::npos; }

size_t trailing_marks(const std::wstring &s) {
    size_t n = 0;
    while (n < s.size() && is_mark(s[s.size() - 1 - n])) ++n;
    return n;
}

// 仮表示に使う候補。入力していない句読点が付いていない候補を優先し、全部付いていれば句読点を外す
std::optional<std::wstring> provisional_of(const std::vector<std::wstring> &candidates, const std::wstring &reading) {
    for (const auto &c : candidates) {
        if (strip_unrequested_punctuation(c, reading) == c) return c;
    }
    if (candidates.empty()) return std::nullopt;
    return strip_unrequested_punctuation(candidates.front(), reading);
}

}  // namespace

std::wstring strip_unrequested_punctuation(const std::wstring &candidate, const std::wstring &reading) {
    const size_t candidate_marks = trailing_marks(candidate);
    if (candidate_marks == 0) return candidate;
    const size_t keep = std::min(trailing_marks(reading), candidate_marks);
    return candidate.substr(0, candidate.size() - (candidate_marks - keep));
}

std::wstring LiveSession::request_reading() const {
    // ローマ字を打ちかけているときは、打ちかけを除いたかなまでを変換する（打ち間違いの子音が残っても変換が止まらない）
    return composer_.has_pending() ? composer_.kana() : composer_.reading();
}

bool LiveSession::latin_only() const {
    if (!latin_run_) return false;
    const std::wstring reading = composer_.reading();
    return std::none_of(reading.begin(), reading.end(), [](wchar_t c) { return c >= L'ぁ' && c <= L'ゖ'; });
}

void LiveSession::type_char(wchar_t c) {
    form_ = Form::None;
    deleted_ = false;
    manual_ = false;
    // Shift で大文字を打ったら、確定するまで英字のまま入れる（「Mac」が「Mあc」にならないように）
    if (c >= L'A' && c <= L'Z') latin_run_ = true;
    if (latin_run_ || (c >= L'0' && c <= L'9')) {
        composer_.type_literal(std::wstring(1, c));
    } else {
        composer_.type(c);
    }
    refresh();
}

bool LiveSession::space() {
    if (!composing()) return false;
    form_ = Form::None;
    deleted_ = false;
    if (latin_run_) {
        // 英字を打っている間は、空白も英字の続きとして入れる（確定は Enter）
        composer_.type_literal(L" ");
        refresh();
        return true;
    }
    if (!manual_) {
        begin_selection();
    } else {
        move_selection(1);
    }
    return true;
}

bool LiveSession::up() {
    if (!composing() || latin_run_) return composing();
    form_ = Form::None;
    if (!manual_) begin_selection(); else move_selection(-1);
    return true;
}

bool LiveSession::down() {
    if (!composing() || latin_run_) return composing();
    form_ = Form::None;
    if (!manual_) begin_selection(); else move_selection(1);
    return true;
}

bool LiveSession::enter() {
    if (!composing()) return false;
    deleted_ = false;
    if (form_ != Form::None) {
        const std::wstring text = form_text();
        commit_text(text);
        clear_all();
        return true;
    }
    const std::wstring kana = composer_.kana();
    if (manual_ && live_surface_ && !live_reading_.empty() && live_reading_.size() < kana.size() &&
        starts_with(kana, live_reading_)) {
        // 候補を選んでいれば、その文節だけを確定し、残りは入力中のまま続ける
        commit_prefix(*live_surface_, live_reading_.size());
        return true;
    }
    // 候補を選んでいなければ、仮表示をすべて正解としてまとめて確定する
    commit_text(live_display());
    clear_all();
    return true;
}

bool LiveSession::backspace() {
    if (!composing()) return false;
    form_ = Form::None;
    // 削除の直後はひらがなを見せる。次の変換結果でまたライブ表示に戻る
    clear_live();
    composer_.backspace();
    deleted_ = true;
    refresh();
    return true;
}

bool LiveSession::escape() {
    if (!composing()) return false;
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
    // 番号は、いま見えているページ（9個ずつ）の中での番号
    const size_t page = manual_ && live_index_ > 0 ? static_cast<size_t>(live_index_) / 9 * 9 : 0;
    const size_t index = page + static_cast<size_t>(number - 1);
    if (index >= current_candidates_.size()) return true;
    const std::wstring text = current_candidates_[index];
    // 候補は、出したときの読み（candidate_reading_）の部分に対するもの。その部分だけを確定し、後ろは残す
    const std::wstring reading = candidate_reading_;
    if (reading.empty() || !starts_with(composer_.kana(), reading)) return true;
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
    switch (f) {
        case 6: form_ = Form::Hiragana; return true;
        case 7: form_ = Form::Katakana; return true;
        case 9: form_ = Form::FullWidth; return true;
        case 10: form_ = Form::HalfWidth; return true;
        default: return false;
    }
}

void LiveSession::commit_all() {
    if (!composing()) return;
    commit_text(form_ != Form::None ? form_text() : live_display());
    clear_all();
}

void LiveSession::reset() { clear_all(); }

void LiveSession::refresh(bool reset_candidates) {
    if (composer_.empty()) {
        clear_all();
        return;
    }
    if (latin_only()) {
        // 英字だけのとき（「Mac」）は変換せず、そのまま確定できるようにする
        clear_live();
        current_candidates_ = {composer_.reading()};
        candidate_reading_ = composer_.reading();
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
    r.reading = request_reading();
    if (r.reading.empty()) return;
    r.id = next_id_++;
    r.left = context_;
    r.clause_of = composer_.kana();
    r.immediate = deleted_;
    deleted_ = false;
    request_(r);
}

void LiveSession::on_result(const ConvertResult &result) {
    if (composer_.empty() || latin_only() || result.reading != request_reading()) return;
    const std::wstring kana = composer_.kana();
    // 文節の切れ目がまだ分からないときは、文全体の候補を出す。分かったら最初の文節の候補に切り替える
    const std::wstring prefix_reading = result.clause_reading;
    const std::vector<std::wstring> prefix_candidates =
        prefix_reading.empty() ? std::vector<std::wstring>{} : mix_in_symbols(result.clause_candidates, prefix_reading);
    // すでに出している文節のほうが長いなら、短い候補に戻さない（打鍵のたびにちらつかないように）
    const bool keep_previous = !live_reading_.empty() && live_reading_.size() < kana.size() &&
                               starts_with(kana, live_reading_) && prefix_reading.size() <= live_reading_.size() &&
                               !live_candidates_.empty();
    if (!prefix_candidates.empty() && !keep_previous) apply_live_prefix(prefix_reading, prefix_candidates);
    // 文全体の1位は、確定せず仮表示に使う
    if (!manual_ && !result.candidates.empty()) {
        provisional_ = provisional_of(result.candidates, result.reading);
        provisional_reading_ = result.reading;
    }
    const std::vector<std::wstring> live_prefix = keep_previous ? live_candidates_ : prefix_candidates;
    std::vector<std::wstring> full;
    for (const auto &c : result.candidates) full.push_back(strip_unrequested_punctuation(c, result.reading));
    full = mix_in_symbols(distinct(full), result.reading);
    std::vector<std::wstring> candidates = live_prefix;
    if (candidates.empty()) {
        candidates = full;
        if (!contains(candidates, result.reading)) candidates.push_back(result.reading);
    }
    // スペースを押したときに候補がまだなければ、届いたときに1位を選ぶ
    if (select_first_pending_ && !candidates.empty()) {
        select_first_pending_ = false;
        live_candidates_ = candidates;
        live_reading_ = live_prefix.empty() ? result.reading : (keep_previous ? live_reading_ : prefix_reading);
        live_index_ = 0;
        live_surface_ = candidates[0];
        provisional_.reset();
        manual_ = true;
    }
    current_candidates_ = candidates;
    candidate_reading_ = live_prefix.empty() ? result.reading : (keep_previous ? live_reading_ : prefix_reading);
}

void LiveSession::apply_live_prefix(const std::wstring &reading, const std::vector<std::wstring> &candidates) {
    const bool same_reading = live_reading_ == reading;
    std::optional<std::wstring> previous;
    if (same_reading && manual_ && live_index_ >= 0 && static_cast<size_t>(live_index_) < live_candidates_.size()) {
        previous = live_candidates_[live_index_];
    }
    live_reading_ = reading;
    live_candidates_ = candidates;
    int kept = -1;
    if (previous) {
        const auto it = std::find(candidates.begin(), candidates.end(), *previous);
        if (it != candidates.end()) kept = static_cast<int>(it - candidates.begin());
    }
    live_index_ = kept >= 0 ? kept : 0;
    live_surface_ = candidates[live_index_];
    manual_ = kept >= 0;
    if (select_first_pending_) {
        select_first_pending_ = false;
        live_index_ = 0;
        live_surface_ = candidates[0];
        provisional_.reset();
        manual_ = true;
    }
}

void LiveSession::begin_selection() {
    if (!live_candidates_.empty() && starts_with(composer_.kana(), live_reading_)) {
        live_index_ = 0;
        select_live_index();
        return;
    }
    select_first_pending_ = true;
    request();
}

void LiveSession::move_selection(int delta) {
    const std::wstring kana = composer_.kana();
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
        const auto it = live_surface_ ? std::find(live_candidates_.begin(), live_candidates_.end(), *live_surface_)
                                      : live_candidates_.end();
        live_index_ = it == live_candidates_.end() ? 0 : static_cast<int>(it - live_candidates_.begin());
    }
    const int n = static_cast<int>(live_candidates_.size());
    live_index_ = ((live_index_ + delta) % n + n) % n;
    select_live_index();
}

void LiveSession::select_live_index() {
    live_surface_ = live_candidates_[live_index_];
    // 候補を選んだら、文全体の仮表示ではなく、選んだ文節＋残りのかなを見せる
    provisional_.reset();
    provisional_reading_.clear();
    manual_ = true;
    current_candidates_ = live_candidates_;
    candidate_reading_ = live_reading_;
}

std::wstring LiveSession::live_display() const {
    const std::wstring kana = composer_.kana();
    if (provisional_ && starts_with(kana, provisional_reading_)) {
        return *provisional_ + kana.substr(provisional_reading_.size()) + composer_.pending();
    }
    if (!live_surface_ || !starts_with(kana, live_reading_)) return composer_.display();
    return *live_surface_ + kana.substr(live_reading_.size()) + composer_.pending();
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

void LiveSession::commit_prefix(std::wstring text, size_t reading_length) {
    // text は live_surface_ を指していることがあるので、消す前に写しを持つ（引数は値で受ける）
    composer_.drop_prefix(reading_length);
    clear_live();
    latin_run_ = false;
    form_ = Form::None;
    commit_text(text);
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
}

void LiveSession::clear_all() {
    composer_.clear();
    clear_live();
    latin_run_ = false;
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
    return v;
}

}  // namespace jpkbd
