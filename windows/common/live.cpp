#include "live.h"

#include <algorithm>

#include "symbols.h"
#include "text.h"

namespace jpkbd {

namespace {

// 変換に渡す左の文脈の文字数。変換の中核も40文字に切る
constexpr size_t kMaxContext = 40;

// 打ちかけの「n」を「ん」として変換した結果を、表示に反映するまで待つ時間（最後の打鍵から）。
// 「の」「に」などの n と母音の間はこれより短いので、打っている途中には反映されない
constexpr int kFinalNShowMs = 300;

// 入力中の読みがこの文字数を超えたら、先頭の文節を、表示している変換のまま自動で確定する。
// 打つたびに読み全体を変換し直すので、確定せずに長く打つと、確かめ直しが次の打鍵までに終わらなくなる
// （Android の実機で、読みが20文字までなら打鍵の95%で終わるが、21〜40文字で36%）。
// 確定した部分は左の文脈として残るので、後ろの変換の手がかりは減らない
constexpr size_t kAutoCommitChars = 20;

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

void LiveSession::key_pressed(bool typed) {
    last_key_at_ = Clock::now();
    last_key_typed_ = typed;
}

void LiveSession::type_char(wchar_t c) {
    key_pressed(true);
    form_ = Form::None;
    deleted_ = false;
    manual_ = false;
    // 続きを打ったら、消したあとで止めていたライブ変換の表示に戻す
    suspended_ = false;
    drop_held();
    // Shift で大文字を打ったら、確定するまで英字のまま入れる（「Mac」が「Mあc」にならないように）
    if (c >= L'A' && c <= L'Z') latin_.begin(composer_.display().size());
    if (latin_.active() || (c >= L'0' && c <= L'9')) {
        composer_.type_literal(std::wstring(1, c));
    } else {
        composer_.type(c);
    }
    refresh();
}

bool LiveSession::space() {
    if (!composing()) return false;
    // 「n」で終わる読みの変換を待たせていたら、先に反映する（その変換を選ぶ）
    use_held();
    key_pressed(false);
    form_ = Form::None;
    deleted_ = false;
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

bool LiveSession::up() {
    if (!composing() || latin_.active()) return composing();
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
    if (!composing() || latin_.active()) return composing();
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
    // 「n」で終わる読みの変換を待たせていたら、先に反映する（その変換で確定する）
    use_held();
    key_pressed(false);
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
    // 消したあとは、かなのまま見せる。続けて文字を打つかスペースを押すまで、ライブ変換の表示には戻さない
    // （すぐ変換し直すと、どこまで消したのかが分かりにくい）
    clear_live();
    composer_.backspace();
    // 間違えて Shift で打った大文字まで消したら、かな入力に戻す
    latin_.on_deleted(composer_.display().size(), composer_.display().size());
    deleted_ = true;
    suspended_ = !composer_.empty();
    refresh();
    return true;
}

bool LiveSession::escape() {
    if (!composing()) return false;
    key_pressed(false);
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
        // 英字だけのとき（「Mac」）は変換せず、そのまま確定できるようにする
        clear_live();
        drop_held();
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
    // 新しく変換を頼むので、待たせていた結果はもう使わない
    drop_held();
    r.id = next_id_++;
    r.left = context_;
    r.clause_of = live_kana();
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

void LiveSession::on_result(const ConvertResult &result) {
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
    // 読みの後ろの文字：文全体の変換のうち、この文節より後ろの部分（分かっていれば）
    if (!whole && live_tail_) r.right = *live_tail_;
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
    if (kana.size() <= kAutoCommitChars || !live_surface_) return false;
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
    return v;
}

}  // namespace jpkbd
