#include "live_text.h"

#include <algorithm>

#include "text.h"

namespace jpkbd {

namespace {

const std::wstring kMarks = L"。、！？!?.,";

size_t trailing_marks(const std::wstring &s) {
    size_t n = 0;
    while (n < s.size() && kMarks.find(s[s.size() - 1 - n]) != std::wstring::npos) ++n;
    return n;
}

}  // namespace

std::wstring strip_unrequested_punctuation(const std::wstring &candidate, const std::wstring &reading) {
    const size_t candidate_marks = trailing_marks(candidate);
    if (candidate_marks == 0) return candidate;
    const size_t keep = std::min(trailing_marks(reading), candidate_marks);
    return candidate.substr(0, candidate.size() - (candidate_marks - keep));
}

std::optional<std::wstring> shown_candidate(const std::vector<std::wstring> &candidates, const std::wstring &reading) {
    for (const auto &c : candidates) {
        if (strip_unrequested_punctuation(c, reading) == c) return c;
    }
    if (candidates.empty()) return std::nullopt;
    return candidates.front();
}

std::optional<std::wstring> provisional_of(const std::vector<std::wstring> &candidates, const std::wstring &reading) {
    const auto shown = shown_candidate(candidates, reading);
    if (!shown) return std::nullopt;
    return strip_unrequested_punctuation(*shown, reading);
}

std::optional<std::wstring> unconverted_tail(const std::wstring &converted, const std::wstring &kana,
                                             const std::wstring &pending, bool finalize) {
    const bool final_n = pending == L"n";
    if (converted.size() <= kana.size()) {
        if (!starts_with(kana, converted)) return std::nullopt;
        return kana.substr(converted.size()) + (final_n && finalize ? std::wstring(L"ん") : pending);
    }
    if (final_n && converted == kana + L"ん") return std::wstring();
    return std::nullopt;
}

std::vector<std::wstring> clause_candidates_of(const std::vector<std::wstring> &candidates, const std::wstring &reading,
                                               const std::map<std::wstring, std::wstring> &surfaces,
                                               const std::vector<std::wstring> &dict_candidates) {
    if (surfaces.empty()) return dict_candidates;
    std::vector<std::wstring> out;
    auto add = [&](const std::wstring &candidate) {
        const auto it = surfaces.find(candidate);
        if (it != surfaces.end() && !it->second.empty()) out.push_back(it->second);
    };
    // 仮表示に使う候補を先頭にする
    if (const auto shown = shown_candidate(candidates, reading)) add(*shown);
    for (const auto &c : candidates) add(c);
    out.insert(out.end(), dict_candidates.begin(), dict_candidates.end());
    return distinct(out);
}

std::optional<std::pair<std::wstring, std::wstring>> tail_after_clause(
    const std::vector<std::wstring> &candidates, const std::wstring &reading,
    const std::map<std::wstring, std::wstring> &surfaces, const std::wstring &clause_reading) {
    const auto shown = shown_candidate(candidates, reading);
    if (!shown) return std::nullopt;
    const auto it = surfaces.find(*shown);
    if (it == surfaces.end() || it->second.empty()) return std::nullopt;
    const std::wstring &head = it->second;
    const std::wstring text = strip_unrequested_punctuation(*shown, reading);
    if (!starts_with(text, head) || !starts_with(reading, clause_reading) || clause_reading.size() >= reading.size()) {
        return std::nullopt;
    }
    const std::wstring tail = text.substr(head.size());
    if (tail.empty()) return std::nullopt;
    return std::make_pair(tail, reading.substr(clause_reading.size()));
}

bool should_keep_previous(const std::wstring &live_reading, const std::wstring &kana,
                          const std::wstring &prefix_reading, bool has_live_candidates) {
    return !live_reading.empty() && live_reading.size() < kana.size() && starts_with(kana, live_reading) &&
           !prefix_reading.empty() && prefix_reading.size() < live_reading.size() && has_live_candidates;
}

std::vector<std::wstring> merge_ranked(const std::vector<std::wstring> &candidates,
                                       const std::vector<std::wstring> &ranked) {
    if (candidates.empty() || ranked.empty()) return candidates;
    std::vector<std::wstring> out{candidates.front()};
    out.insert(out.end(), ranked.begin(), ranked.end());
    out.insert(out.end(), candidates.begin(), candidates.end());
    return distinct(out);
}

std::vector<std::wstring> with_katakana(std::vector<std::wstring> candidates, const std::wstring &reading) {
    const std::wstring katakana = to_katakana(reading);
    if (katakana != reading && !contains(candidates, katakana)) candidates.push_back(katakana);
    return candidates;
}

}  // namespace jpkbd
