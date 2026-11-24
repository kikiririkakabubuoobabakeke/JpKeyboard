#include "composer.h"

#include <algorithm>
#include <map>
#include <set>

namespace jpkbd {

namespace {

// ローマ字→ひらがなの対応表。Android 版の RomajiTable.kt と同じ
struct RomajiTable {
    std::map<std::wstring, std::wstring> map;
    std::set<std::wstring> proper_prefixes;  // どれかのキーの真の接頭辞

    RomajiTable() {
        auto put = [&](const std::wstring &k, const std::wstring &v) { map[k] = v; };
        auto row = [&](const std::wstring &consonant, const std::wstring &kana) {
            const std::wstring vowels = L"aiueo";
            for (size_t i = 0; i < 5; ++i) put(consonant + vowels[i], std::wstring(1, kana[i]));
        };
        auto y_row = [&](const std::wstring &prefix, const std::wstring &base) {
            put(prefix + L"a", base + L"ゃ");
            put(prefix + L"i", base + L"ぃ");
            put(prefix + L"u", base + L"ゅ");
            put(prefix + L"e", base + L"ぇ");
            put(prefix + L"o", base + L"ょ");
        };
        row(L"", L"あいうえお");
        row(L"k", L"かきくけこ");
        row(L"s", L"さしすせそ");
        row(L"t", L"たちつてと");
        row(L"n", L"なにぬねの");
        row(L"h", L"はひふへほ");
        row(L"m", L"まみむめも");
        put(L"ya", L"や"); put(L"yu", L"ゆ"); put(L"yo", L"よ"); put(L"yi", L"い"); put(L"ye", L"いぇ");
        row(L"r", L"らりるれろ");
        put(L"wa", L"わ"); put(L"wi", L"うぃ"); put(L"wu", L"う"); put(L"we", L"うぇ"); put(L"wo", L"を");
        put(L"nn", L"ん"); put(L"n'", L"ん"); put(L"xn", L"ん");
        row(L"g", L"がぎぐげご");
        row(L"z", L"ざじずぜぞ");
        row(L"d", L"だぢづでど");
        row(L"b", L"ばびぶべぼ");
        row(L"p", L"ぱぴぷぺぽ");
        put(L"va", L"ゔぁ"); put(L"vi", L"ゔぃ"); put(L"vu", L"ゔ"); put(L"ve", L"ゔぇ"); put(L"vo", L"ゔぉ");
        put(L"shi", L"し"); put(L"si", L"し");
        put(L"chi", L"ち"); put(L"ti", L"ち");
        put(L"tsu", L"つ"); put(L"tu", L"つ");
        put(L"fu", L"ふ"); put(L"hu", L"ふ");
        put(L"ji", L"じ"); put(L"zi", L"じ");
        put(L"ca", L"か"); put(L"cu", L"く"); put(L"co", L"こ"); put(L"ci", L"し"); put(L"ce", L"せ");
        put(L"qa", L"くぁ"); put(L"qi", L"くぃ"); put(L"qu", L"く"); put(L"qe", L"くぇ"); put(L"qo", L"くぉ");
        y_row(L"ky", L"き"); y_row(L"sy", L"し"); y_row(L"ty", L"ち"); y_row(L"ny", L"に");
        y_row(L"hy", L"ひ"); y_row(L"my", L"み"); y_row(L"ry", L"り"); y_row(L"gy", L"ぎ");
        y_row(L"zy", L"じ"); y_row(L"jy", L"じ"); y_row(L"dy", L"ぢ"); y_row(L"by", L"び");
        y_row(L"py", L"ぴ"); y_row(L"cy", L"ち");
        put(L"sha", L"しゃ"); put(L"shu", L"しゅ"); put(L"she", L"しぇ"); put(L"sho", L"しょ");
        put(L"cha", L"ちゃ"); put(L"chu", L"ちゅ"); put(L"che", L"ちぇ"); put(L"cho", L"ちょ");
        put(L"ja", L"じゃ"); put(L"ju", L"じゅ"); put(L"je", L"じぇ"); put(L"jo", L"じょ");
        put(L"fa", L"ふぁ"); put(L"fi", L"ふぃ"); put(L"fe", L"ふぇ"); put(L"fo", L"ふぉ"); put(L"fyu", L"ふゅ");
        put(L"tha", L"てゃ"); put(L"thi", L"てぃ"); put(L"thu", L"てゅ"); put(L"the", L"てぇ"); put(L"tho", L"てょ");
        put(L"dha", L"でゃ"); put(L"dhi", L"でぃ"); put(L"dhu", L"でゅ"); put(L"dhe", L"でぇ"); put(L"dho", L"でょ");
        put(L"twu", L"とぅ"); put(L"dwu", L"どぅ");
        put(L"tsa", L"つぁ"); put(L"tsi", L"つぃ"); put(L"tse", L"つぇ"); put(L"tso", L"つぉ");
        put(L"wha", L"うぁ"); put(L"whi", L"うぃ"); put(L"whe", L"うぇ"); put(L"who", L"うぉ");
        for (const std::wstring p : {L"x", L"l"}) {
            put(p + L"a", L"ぁ"); put(p + L"i", L"ぃ"); put(p + L"u", L"ぅ"); put(p + L"e", L"ぇ"); put(p + L"o", L"ぉ");
            put(p + L"ya", L"ゃ"); put(p + L"yu", L"ゅ"); put(p + L"yo", L"ょ");
            put(p + L"tu", L"っ"); put(p + L"tsu", L"っ"); put(p + L"wa", L"ゎ");
            put(p + L"ka", L"ゕ"); put(p + L"ke", L"ゖ");
        }
        put(L"-", L"ー"); put(L",", L"、"); put(L".", L"。");
        put(L"?", L"？"); put(L"!", L"！"); put(L"~", L"〜");
        put(L"[", L"「"); put(L"]", L"」");
        put(L"z/", L"・"); put(L"z.", L"…"); put(L"z,", L"‥"); put(L"zh", L"←"); put(L"zj", L"↓"); put(L"zk", L"↑"); put(L"zl", L"→");
        put(L"z-", L"〜"); put(L"z[", L"『"); put(L"z]", L"』");
        for (const auto &kv : map) {
            for (size_t i = 1; i < kv.first.size(); ++i) proper_prefixes.insert(kv.first.substr(0, i));
        }
    }

    bool has_longer(const std::wstring &s) const { return proper_prefixes.count(s) != 0; }
};

const RomajiTable &table() {
    static const RomajiTable t;
    return t;
}

bool is_ascii_consonant(wchar_t c) { return c >= L'a' && c <= L'z' && std::wstring(L"aiueo").find(c) == std::wstring::npos; }

}  // namespace

std::wstring Composer::kana() const { return join_kana(0, chunks_.size()); }

std::wstring Composer::join_kana(size_t from, size_t to) const {
    std::wstring out;
    for (size_t i = from; i < to && i < chunks_.size(); ++i) out += chunks_[i].kana;
    return out;
}

std::wstring Composer::romaji() const {
    std::wstring head, tail;
    for (size_t i = 0; i < chunks_.size(); ++i) (i < insert_index() ? head : tail) += chunks_[i].romaji;
    return head + pending_ + tail;
}

void Composer::begin_insert(size_t at) {
    end_insert();
    flush_pending();
    cursor_ = split_at(std::min(at, kana_length()));
}

void Composer::end_insert() {
    if (cursor_ == kNoCursor) return;
    flush_pending();
    cursor_ = kNoCursor;
}

// 単位を入れる位置に足す（挿入中なら位置を1つ進める）
void Composer::add_chunk(const Chunk &chunk) {
    chunks_.insert(chunks_.begin() + static_cast<std::ptrdiff_t>(insert_index()), chunk);
    if (cursor_ != kNoCursor) ++cursor_;
}

Composer::TypedLetters Composer::typed_letters(size_t length) const {
    TypedLetters out;
    // 途中にローマ字の打ちかけがあると、読みの位置が単位の位置とずれる
    if (cursor_ != kNoCursor && !pending_.empty()) return out;
    size_t pos = 0;
    for (const auto &chunk : chunks_) {
        if (pos + chunk.kana.size() > length) break;
        // ローマ字にならずに残った英字（「kp」の k・p）は、読み全体を打ち直して直す
        const bool leftover = chunk.tentative && chunk.kana == chunk.romaji &&
                              std::all_of(chunk.romaji.begin(), chunk.romaji.end(), [](wchar_t c) { return c >= L'a' && c <= L'z'; });
        for (const wchar_t ch : chunk.romaji) {
            if (leftover) out.editable.push_back(out.letters.size());
            out.letters += ch;
        }
        pos += chunk.kana.size();
    }
    return out;
}

void Composer::drop_prefix(size_t n) {
    end_insert();
    const size_t at = split_at(n);
    chunks_.erase(chunks_.begin(), chunks_.begin() + static_cast<std::ptrdiff_t>(at));
}

// 先頭から n 文字のところが単位の境目になるようにして、その境目の位置（単位の数）を返す
size_t Composer::split_at(size_t n) {
    size_t seen = 0;
    for (size_t i = 0; i < chunks_.size(); ++i) {
        if (seen >= n) return i;
        const std::wstring kana = chunks_[i].kana;
        if (seen + kana.size() > n) {
            const std::wstring head = kana.substr(0, n - seen);
            const std::wstring tail = kana.substr(n - seen);
            chunks_[i] = Chunk{head, head};
            chunks_.insert(chunks_.begin() + static_cast<std::ptrdiff_t>(i) + 1, Chunk{tail, tail});
            if (cursor_ != kNoCursor && cursor_ > i) ++cursor_;
            return i + 1;
        }
        seen += kana.size();
    }
    return chunks_.size();
}

void Composer::type(wchar_t c) {
    if (empty()) cursor_ = kNoCursor;
    if (c >= L'A' && c <= L'Z') {
        type_literal(std::wstring(1, c));
        return;
    }
    pending_ += c;
    drain();
}

void Composer::type_literal(const std::wstring &text) {
    if (empty()) cursor_ = kNoCursor;
    flush_pending();
    add_chunk(Chunk{text, text});
}

void Composer::backspace() {
    if (!pending_.empty()) {
        pending_.pop_back();
        // 打ち間違いを消したときは、その文字のせいで決まった単位をローマ字の途中に戻す
        if (pending_.empty()) restore_tentative();
        return;
    }
    // 挿入中は、入れる位置の直前を消す
    const size_t at = insert_index();
    if (at == 0) return;
    const Chunk last = chunks_[at - 1];
    chunks_.erase(chunks_.begin() + static_cast<std::ptrdiff_t>(at) - 1);
    if (cursor_ != kNoCursor) --cursor_;
    if (last.kana.size() > 1) {
        const std::wstring rest = last.kana.substr(0, last.kana.size() - 1);
        add_chunk(Chunk{rest, rest});
        return;
    }
    // かなを消したあとに、打ち間違いで残った英字が出てきたら、それもローマ字の途中に戻す（「ん」「っ」は戻さない）
    restore_tentative(true);
}

void Composer::restore_tentative(bool letters_only) {
    std::wstring back;
    while (insert_index() > 0) {
        const size_t at = insert_index() - 1;
        const Chunk last = chunks_[at];
        if (!last.tentative || (letters_only && last.kana != last.romaji)) break;
        back.insert(0, last.romaji);
        chunks_.erase(chunks_.begin() + static_cast<std::ptrdiff_t>(at));
        if (cursor_ != kNoCursor) --cursor_;
    }
    if (back.empty()) return;
    pending_ += back;
    drain();
}

void Composer::drain() {
    const RomajiTable &t = table();
    while (!pending_.empty()) {
        const std::wstring p = pending_;
        const auto exact = t.map.find(p);
        if (exact != t.map.end() && !t.has_longer(p)) {
            emit(exact->second, p);
            continue;
        }
        if (exact != t.map.end() || t.has_longer(p) || p == L"n") return;  // 続きを待つ
        const wchar_t c0 = p[0];
        if (p.size() >= 2 && c0 == p[1] && is_ascii_consonant(c0) && c0 != L'n') {
            emit(L"っ", std::wstring(1, c0), true);
        } else if (c0 == L'n') {
            emit(L"ん", L"n", true);
        } else {
            emit(std::wstring(1, c0), std::wstring(1, c0), c0 >= L'a' && c0 <= L'z');
        }
    }
}

void Composer::emit(const std::wstring &kana, const std::wstring &romaji_used, bool tentative) {
    add_chunk(Chunk{kana, romaji_used, tentative});
    pending_.erase(0, romaji_used.size());
}

void Composer::flush_pending() {
    if (pending_.empty()) return;
    // 打ちかけの英字は、あとに入れた文字を消したらローマ字の途中に戻せるようにしておく
    // （「k」のあとに間違えて Shift で「A」→ A を消す → k が途中に戻り、a で「か」になる）
    const bool letters = pending_ != L"n" &&
                         std::all_of(pending_.begin(), pending_.end(), [](wchar_t c) { return c >= L'a' && c <= L'z'; });
    add_chunk(Chunk{finalize_pending(pending_), pending_, letters});
    pending_.clear();
}

}  // namespace jpkbd
