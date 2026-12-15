#include "pinned_words.h"

#include <algorithm>

namespace jpkbd {

std::wstring normalize_for_pinned(const std::wstring &s) {
    std::wstring out;
    out.reserve(s.size());
    for (wchar_t c : s) {
        if (c >= L'！' && c <= L'～') c = static_cast<wchar_t>(c - 0xFEE0);
        else if (c == L'　') c = L' ';
        else if (c >= L'ァ' && c <= L'ヶ') c = static_cast<wchar_t>(c - 0x60);
        if (c >= L'A' && c <= L'Z') c = static_cast<wchar_t>(c - L'A' + L'a');
        out += c;
    }
    return out;
}

std::vector<std::wstring> pinned_words(const UserWords &words, const std::wstring &input, size_t max) {
    const std::wstring key = normalize_for_pinned(input);
    if (key.empty()) return {};
    std::vector<std::wstring> exact, longer;
    for (const auto &[reading, word] : words) {
        const std::wstring r = normalize_for_pinned(reading);
        if (r == key) exact.push_back(word);
        else if (r.size() > key.size() && r.compare(0, key.size(), key) == 0) longer.push_back(word);
    }
    std::vector<std::wstring> out;
    for (const auto *list : {&exact, &longer}) {
        for (const auto &w : *list) {
            if (out.size() >= max) return out;
            if (std::find(out.begin(), out.end(), w) == out.end()) out.push_back(w);
        }
    }
    return out;
}

UserWords parse_user_words_text(const std::wstring &text) {
    UserWords out;
    size_t start = 0;
    auto is_space = [](wchar_t c) { return c == L' ' || c == L'\t' || c == L'\r' || c == L'　'; };
    while (start <= text.size()) {
        size_t end = text.find(L'\n', start);
        if (end == std::wstring::npos) end = text.size();
        std::wstring line = text.substr(start, end - start);
        start = end + 1;
        // 前後の空白を除いて、最初の空白の並びで2つに分ける
        size_t b = 0, e = line.size();
        while (b < e && is_space(line[b])) ++b;
        while (e > b && is_space(line[e - 1])) --e;
        line = line.substr(b, e - b);
        size_t gap = 0;
        while (gap < line.size() && !is_space(line[gap])) ++gap;
        size_t word = gap;
        while (word < line.size() && is_space(line[word])) ++word;
        if (gap == 0 || word >= line.size()) continue;
        out.emplace_back(line.substr(0, gap), line.substr(word));
    }
    return out;
}

}  // namespace jpkbd
