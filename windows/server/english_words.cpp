#include "english_words.h"

#include <algorithm>
#include <cstdlib>
#include <fstream>

#include "../common/text.h"

namespace jpkbd {

namespace {

std::string lower_ascii(std::string s) {
    for (char &c : s) {
        if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
    }
    return s;
}

bool is_upper(wchar_t c) { return c >= L'A' && c <= L'Z'; }
bool is_letter(wchar_t c) { return (c >= L'a' && c <= L'z') || is_upper(c); }
wchar_t to_upper(wchar_t c) { return c >= L'a' && c <= L'z' ? static_cast<wchar_t>(c - L'a' + L'A') : c; }

}  // namespace

bool EnglishWords::load(const std::filesystem::path &file) {
    entries_.clear();
    std::ifstream in(file, std::ios::binary);
    if (!in) return false;
    std::string line;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        const size_t tab = line.find('\t');
        if (tab == std::string::npos || tab == 0) continue;
        const std::string word = line.substr(0, tab);
        const int freq = std::clamp(std::atoi(line.c_str() + tab + 1), 0, 255);
        entries_.push_back({lower_ascii(word), word, static_cast<uint8_t>(freq)});
    }
    // 一覧は小文字にした語の順に並んでいるはずだが、ここでの比べ方（UTF-8 のバイト順）にそろえ直す
    std::stable_sort(entries_.begin(), entries_.end(), [](const Entry &a, const Entry &b) { return a.key < b.key; });
    return !entries_.empty();
}

std::vector<std::wstring> EnglishWords::complete(const std::wstring &prefix, size_t max) const {
    std::vector<std::wstring> out;
    if (prefix.empty() || max == 0 || entries_.empty()) return out;
    const std::string key = lower_ascii(to_utf8(prefix));
    auto it = std::lower_bound(entries_.begin(), entries_.end(), key, [](const Entry &e, const std::string &k) { return e.key < k; });
    // 打った語そのものや重複を除いたあとで max 個残るよう、少し多めに取る
    const size_t room = max + 4;
    std::vector<const Entry *> top;
    for (; it != entries_.end() && it->key.compare(0, key.size(), key) == 0; ++it) {
        if (top.size() == room && it->freq <= top.back()->freq) continue;
        auto pos = std::upper_bound(top.begin(), top.end(), it->freq, [](uint8_t f, const Entry *e) { return f > e->freq; });
        top.insert(pos, &*it);
        if (top.size() > room) top.pop_back();
    }
    for (const Entry *e : top) {
        const std::wstring w = fit_case(from_utf8(e->word), prefix);
        if (w != prefix && std::find(out.begin(), out.end(), w) == out.end()) out.push_back(w);
        if (out.size() == max) break;
    }
    return out;
}

std::wstring EnglishWords::fit_case(const std::wstring &word, const std::wstring &typed) {
    if (typed.empty() || word.empty()) return word;
    if (typed.size() >= 2 && std::all_of(typed.begin(), typed.end(), [](wchar_t c) { return !is_letter(c) || is_upper(c); })) {
        std::wstring up = word;
        for (wchar_t &c : up) c = to_upper(c);
        return up;
    }
    if (is_upper(typed[0])) {
        std::wstring w = word;
        w[0] = to_upper(w[0]);
        return w;
    }
    return word;
}

}  // namespace jpkbd
