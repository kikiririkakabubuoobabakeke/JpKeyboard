#include "symbols.h"

#include <algorithm>
#include <map>

#include "text.h"

namespace jpkbd {

namespace {

// 変換候補の何番目から記号を入れるか（上位の変換候補は動かさない）
constexpr size_t kInsertAt = 3;

std::vector<std::wstring> split(const std::wstring &s) {
    std::vector<std::wstring> out;
    size_t start = 0;
    while (start <= s.size()) {
        const size_t end = s.find(L' ', start);
        const std::wstring part = s.substr(start, end == std::wstring::npos ? std::wstring::npos : end - start);
        if (!part.empty()) out.push_back(part);
        if (end == std::wstring::npos) break;
        start = end + 1;
    }
    return out;
}

// Android 版の SymbolReadings.kt と同じ表。片方を変えたら、もう片方も合わせる
const std::map<std::wstring, std::vector<std::wstring>> &table() {
    static const std::map<std::wstring, std::vector<std::wstring>> t = [] {
        std::map<std::wstring, std::vector<std::wstring>> m;
        auto add = [&](const std::wstring &readings, const std::wstring &symbols) {
            for (const auto &r : split(readings)) {
                auto &list = m[r];
                for (const auto &s : split(symbols)) if (!contains(list, s)) list.push_back(s);
            }
        };
        add(L"みぎ やじるし", L"→ ⇒ ➡ ⇨ ▶ ▷ ☞");
        add(L"ひだり やじるし", L"← ⇐ ⬅ ⇦ ◀ ◁ ☜");
        add(L"うえ やじるし", L"↑ ⇑ ⬆ ⇧ ▲ △");
        add(L"した やじるし", L"↓ ⇓ ⬇ ⇩ ▼ ▽");
        add(L"やじるし", L"↔ ↕ ↗ ↘ ↙ ↖ ⇔ ⇄ ⇆ ↩ ↪ ⤴ ⤵");
        add(L"みぎうえ", L"↗ ⇗");
        add(L"みぎした", L"↘ ⇘");
        add(L"ひだりうえ", L"↖ ⇖");
        add(L"ひだりした", L"↙ ⇙");
        add(L"さゆう", L"↔ ⇔ ⇄");
        add(L"じょうげ", L"↕ ⇕ ⇅");
        add(L"ならば", L"⇒ →");
        add(L"どうち", L"⇔ ≡");
        add(L"にあり にありーいこーる ほぼ ほぼひとしい", L"≒ ≈ ≃ ≅");
        add(L"いこーる ひとしい", L"＝ = ≡ ≒");
        add(L"のっといこーる ひとしくない", L"≠");
        add(L"ごうどう", L"≡ ≅");
        add(L"だいなり", L"＞ > ≧ ≫");
        add(L"しょうなり", L"＜ < ≦ ≪");
        add(L"いじょう", L"≧ ≥");
        add(L"いか", L"≦ ≤");
        add(L"ぷらす たす", L"＋ + ±");
        add(L"まいなす ひく", L"－ − ∓");
        add(L"ぷらすまいなす", L"± ∓");
        add(L"かける", L"× ・ ⋅");
        add(L"わる", L"÷ ／");
        add(L"むげん むげんだい", L"∞");
        add(L"るーと", L"√ ∛");
        add(L"しぐま", L"Σ σ ∑");
        add(L"ぱい", L"π Π ∏");
        add(L"でるた", L"Δ δ");
        add(L"あるふぁ", L"α Α");
        add(L"べーた", L"β Β");
        add(L"がんま", L"γ Γ");
        add(L"しーた", L"θ Θ");
        add(L"らむだ", L"λ Λ");
        add(L"みゅー", L"μ");
        add(L"ふぁい", L"φ Φ");
        add(L"おめが", L"ω Ω");
        add(L"せきぶん", L"∫ ∬ ∮");
        add(L"びぶん", L"∂ ∇");
        add(L"ゆえに", L"∴");
        add(L"なぜなら", L"∵");
        add(L"すべての", L"∀");
        add(L"そんざい", L"∃ ∄");
        add(L"ぶぶんしゅうごう", L"⊂ ⊃ ⊆ ⊇");
        add(L"ぞくする", L"∈ ∋ ∉");
        add(L"かつ", L"∧ ∩");
        add(L"または", L"∨ ∪");
        add(L"ひてい", L"¬");
        add(L"くうしゅうごう", L"∅");
        add(L"すいちょく", L"⊥");
        add(L"へいこう", L"∥");
        add(L"かく かくど", L"∠ °");
        add(L"ど", L"°");
        add(L"せっし", L"℃");
        add(L"かし", L"℉");
        add(L"ぱーせんと", L"％ % ‰");
        add(L"ぱーみる", L"‰");
        add(L"にじょう", L"²");
        add(L"さんじょう", L"³");
        add(L"ぶんすう", L"½ ⅓ ¼ ¾");
        add(L"はんぶん", L"½");
        add(L"ほし", L"★ ☆ ＊ ✩ ✪");
        add(L"まる", L"○ ● ◎ ◯ ⚪ ⚫");
        add(L"しかく", L"□ ■ ◇ ◆ ▢");
        add(L"さんかく", L"△ ▲ ▽ ▼");
        add(L"ばつ", L"× ✕ ✖ ☓");
        add(L"ちぇっく", L"✓ ✔ ☑");
        add(L"こめ", L"※");
        add(L"はーと", L"♡ ♥ ❤");
        add(L"おんぷ", L"♪ ♫ ♬ ♩");
        add(L"ゆうびん", L"〒");
        add(L"でんわ", L"☎ ℡");
        add(L"から", L"〜 ～");
        add(L"てん", L"・ … ‥");
        add(L"さんてん てんてん", L"… ‥");
        add(L"かっこ", L"「」 『』 （） 【】 ［］ 〈〉 《》 〔〕 ｛｝");
        add(L"えん", L"¥ ￥");
        add(L"どる", L"$ ＄ ¢");
        add(L"ゆーろ", L"€");
        add(L"ぽんど", L"£");
        add(L"だんらく", L"§ ¶");
        add(L"だがー", L"† ‡");
        add(L"ちょさくけん", L"©");
        add(L"とうろくしょうひょう", L"®");
        add(L"しょうひょう", L"™");
        add(L"おす", L"♂");
        add(L"めす", L"♀");
        add(L"はれ たいよう", L"☀ ☼");
        add(L"くもり", L"☁");
        add(L"あめ", L"☂ ☔");
        add(L"ゆき", L"☃ ❄");
        add(L"かみなり", L"⚡");
        add(L"しょうぎ", L"☖ ☗");
        add(L"とらんぷ", L"♠ ♥ ♦ ♣ ♤ ♡ ♢ ♧");
        add(L"ゆび", L"☞ ☜ ☝ ☟");
        add(L"けいさん", L"＋ － × ÷ ＝");
        add(L"たんい", L"㎜ ㎝ ㎞ ㎎ ㎏ ㏄ ㎡ ℓ");
        const wchar_t *digits[] = {L"いち", L"に", L"さん", L"よん", L"ご", L"ろく", L"なな", L"はち", L"きゅう", L"じゅう"};
        const std::wstring circled = L"①②③④⑤⑥⑦⑧⑨⑩";
        const std::wstring roman = L"ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ";
        std::wstring all_circled, all_roman;
        for (size_t i = 0; i < 10; ++i) {
            add(std::wstring(L"まる") + digits[i], std::wstring(1, circled[i]));
            add(std::wstring(L"ろーま") + digits[i], std::wstring(1, roman[i]));
            all_circled += std::wstring(i ? L" " : L"") + circled[i];
            all_roman += std::wstring(i ? L" " : L"") + roman[i];
        }
        add(L"まるすうじ", all_circled);
        add(L"ろーますうじ", all_roman);
        return m;
    }();
    return t;
}

}  // namespace

std::vector<std::wstring> symbols_for(const std::wstring &reading) {
    const auto it = table().find(reading);
    return it == table().end() ? std::vector<std::wstring>{} : it->second;
}

std::vector<std::wstring> mix_in_symbols(const std::vector<std::wstring> &candidates, const std::wstring &reading) {
    std::vector<std::wstring> symbols;
    for (const auto &s : symbols_for(reading)) if (!contains(candidates, s)) symbols.push_back(s);
    if (symbols.empty()) return candidates;
    const size_t at = std::min(kInsertAt, candidates.size());
    std::vector<std::wstring> out(candidates.begin(), candidates.begin() + static_cast<std::ptrdiff_t>(at));
    out.insert(out.end(), symbols.begin(), symbols.end());
    out.insert(out.end(), candidates.begin() + static_cast<std::ptrdiff_t>(at), candidates.end());
    return out;
}

}  // namespace jpkbd
