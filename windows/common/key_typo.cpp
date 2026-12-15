#include "key_typo.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <map>

#include "composer.h"

namespace jpkbd {

namespace {

constexpr size_t kMaxFixes = 6;  // Android 版の KeyTypos.MAX_FIXES
constexpr size_t kMaxSingles = 48;

struct KeyPos {
    int row;
    float x;
};

const std::map<wchar_t, KeyPos> &key_positions() {
    static const std::map<wchar_t, KeyPos> positions = [] {
        std::map<wchar_t, KeyPos> m;
        // 物理キーボードの段のずれ（Q の段に対して A の段は 1/4、Z の段は 3/4 キー右）
        const wchar_t *rows[] = {L"qwertyuiop", L"asdfghjkl", L"zxcvbnm"};
        const float offsets[] = {0.0f, 0.25f, 0.75f};
        for (int r = 0; r < 3; ++r) {
            for (size_t i = 0; rows[r][i]; ++i) m[rows[r][i]] = KeyPos{r, offsets[r] + static_cast<float>(i)};
        }
        return m;
    }();
    return positions;
}

}  // namespace

std::wstring physical_neighbors(wchar_t c) {
    const auto &positions = key_positions();
    const auto it = positions.find(c);
    if (it == positions.end()) return {};
    std::wstring out;
    for (const auto &[other, pos] : positions) {
        if (other == c) continue;
        const float dx = std::fabs(pos.x - it->second.x);
        const int dr = std::abs(pos.row - it->second.row);
        // 同じ段の左右と、上下の段で重なっているキー
        if ((dr == 0 && dx <= 1.0f) || (dr == 1 && dx < 1.0f)) out += other;
    }
    return out;
}

std::vector<std::pair<std::wstring, float>> whole_fixes(const std::wstring &letters, const std::vector<size_t> &editable) {
    std::vector<std::pair<std::wstring, float>> out;
    if (editable.empty()) return out;
    struct Single {
        size_t at;
        wchar_t c;
    };
    std::vector<Single> singles;
    std::vector<size_t> sorted = editable;
    std::sort(sorted.begin(), sorted.end());
    for (const size_t i : sorted) {
        if (i >= letters.size()) continue;
        for (const wchar_t n : physical_neighbors(letters[i])) singles.push_back({i, n});
    }
    struct Edit {
        std::vector<Single> changes;
        float cost;
    };
    std::vector<Edit> edits;
    for (const auto &s : singles) edits.push_back({{s}, kPhysicalKeyCost});
    if (singles.size() <= kMaxSingles) {
        for (size_t a = 0; a < singles.size(); ++a) {
            for (size_t b = a + 1; b < singles.size(); ++b) {
                if (singles[a].at == singles[b].at) continue;
                edits.push_back({{singles[a], singles[b]}, 2 * kPhysicalKeyCost});
            }
        }
    }
    std::stable_sort(edits.begin(), edits.end(), [](const Edit &a, const Edit &b) { return a.cost < b.cost; });
    for (const auto &edit : edits) {
        std::wstring typed = letters;
        for (const auto &change : edit.changes) typed[change.at] = change.c;
        Composer c;
        for (const wchar_t ch : typed) c.type(ch);
        const std::wstring reading = c.reading();
        if (std::any_of(reading.begin(), reading.end(), [](wchar_t ch) { return ch >= L'a' && ch <= L'z'; })) continue;
        if (std::none_of(out.begin(), out.end(), [&](const auto &p) { return p.first == reading; })) {
            out.emplace_back(reading, edit.cost);
        }
        if (out.size() >= kMaxFixes) break;
    }
    return out;
}

}  // namespace jpkbd
