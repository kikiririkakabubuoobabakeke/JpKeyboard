#include "protocol.h"

#include <cstring>

#include "text.h"

namespace jpkbd {

namespace {

constexpr uint32_t kRequestMagic = 0x3351504A;  // "JPQ3"
constexpr uint32_t kResultMagic = 0x3352504A;   // "JPR3"

void put_u32(std::string &out, uint32_t v) {
    for (int i = 0; i < 4; ++i) out += static_cast<char>((v >> (8 * i)) & 0xFF);
}

void put_str(std::string &out, const std::wstring &s) {
    const std::string u = to_utf8(s);
    put_u32(out, static_cast<uint32_t>(u.size()));
    out += u;
}

void put_list(std::string &out, const std::vector<std::wstring> &list) {
    put_u32(out, static_cast<uint32_t>(list.size()));
    for (const auto &s : list) put_str(out, s);
}

void put_pairs(std::string &out, const std::vector<std::pair<std::wstring, std::wstring>> &pairs) {
    put_u32(out, static_cast<uint32_t>(pairs.size()));
    for (const auto &[a, b] : pairs) {
        put_str(out, a);
        put_str(out, b);
    }
}

uint32_t float_bits(float f) {
    uint32_t v;
    std::memcpy(&v, &f, sizeof v);
    return v;
}

float bits_float(uint32_t v) {
    float f;
    std::memcpy(&f, &v, sizeof f);
    return f;
}

struct Reader {
    const std::string &data;
    size_t pos = 0;
    bool ok = true;

    uint32_t u32() {
        if (pos + 4 > data.size()) { ok = false; return 0; }
        uint32_t v = 0;
        for (int i = 0; i < 4; ++i) v |= static_cast<uint32_t>(static_cast<unsigned char>(data[pos + i])) << (8 * i);
        pos += 4;
        return v;
    }
    std::wstring str() {
        const uint32_t n = u32();
        if (!ok || pos + n > data.size()) { ok = false; return {}; }
        std::wstring s = from_utf8(data.substr(pos, n));
        pos += n;
        return s;
    }
    std::vector<std::wstring> list() {
        const uint32_t n = u32();
        std::vector<std::wstring> out;
        // 壊れたデータで大きな数が来ても、確保しすぎない
        for (uint32_t i = 0; i < n && ok && pos < data.size(); ++i) out.push_back(str());
        return out;
    }
    std::vector<std::pair<std::wstring, std::wstring>> pairs() {
        const uint32_t n = u32();
        std::vector<std::pair<std::wstring, std::wstring>> out;
        for (uint32_t i = 0; i < n && ok && pos < data.size(); ++i) {
            std::wstring a = str();
            std::wstring b = str();
            out.emplace_back(std::move(a), std::move(b));
        }
        return out;
    }
};

}  // namespace

std::string encode(const ConvertRequest &r) {
    std::string out;
    put_u32(out, kRequestMagic);
    put_u32(out, r.id);
    put_str(out, r.reading);
    put_str(out, r.left);
    put_str(out, r.right);
    put_str(out, r.clause_of);
    put_u32(out, r.immediate ? 1 : 0);
    put_list(out, r.rank);
    put_u32(out, r.rank_add_dictionary ? 1 : 0);
    put_u32(out, static_cast<uint32_t>(r.typo_fixes.size()));
    for (const auto &[fix, cost] : r.typo_fixes) {
        put_str(out, fix);
        put_u32(out, float_bits(cost));
    }
    put_str(out, r.complete);
    put_u32(out, r.config_version);
    return out;
}

bool decode(const std::string &data, ConvertRequest &out) {
    Reader in{data};
    if (in.u32() != kRequestMagic) return false;
    out.id = in.u32();
    out.reading = in.str();
    out.left = in.str();
    out.right = in.str();
    out.clause_of = in.str();
    out.immediate = in.u32() != 0;
    out.rank = in.list();
    out.rank_add_dictionary = in.u32() != 0;
    const uint32_t fixes = in.u32();
    out.typo_fixes.clear();
    for (uint32_t i = 0; i < fixes && in.ok && in.pos < data.size(); ++i) {
        std::wstring fix = in.str();
        const float cost = bits_float(in.u32());
        out.typo_fixes.emplace_back(std::move(fix), cost);
    }
    out.complete = in.str();
    out.config_version = in.u32();
    return in.ok;
}

std::string encode(const ConvertResult &r) {
    std::string out;
    put_u32(out, kResultMagic);
    put_u32(out, r.id);
    put_str(out, r.reading);
    put_list(out, r.candidates);
    put_str(out, r.clause_reading);
    put_list(out, r.clause_candidates);
    put_str(out, r.clause_tail);
    put_str(out, r.clause_tail_reading);
    put_u32(out, r.ranked ? 1 : 0);
    put_str(out, r.complete);
    put_list(out, r.completions);
    put_u32(out, r.has_config ? 1 : 0);
    put_u32(out, r.config_version);
    put_u32(out, r.options.auto_commit_chars);
    put_u32(out, r.options.english_prediction ? 1 : 0);
    put_u32(out, r.options.full_width_space ? 1 : 0);
    put_u32(out, r.options.full_width_digits ? 1 : 0);
    put_pairs(out, r.user_words);
    return out;
}

bool decode(const std::string &data, ConvertResult &out) {
    Reader in{data};
    if (in.u32() != kResultMagic) return false;
    out.id = in.u32();
    out.reading = in.str();
    out.candidates = in.list();
    out.clause_reading = in.str();
    out.clause_candidates = in.list();
    out.clause_tail = in.str();
    out.clause_tail_reading = in.str();
    out.ranked = in.u32() != 0;
    out.complete = in.str();
    out.completions = in.list();
    out.has_config = in.u32() != 0;
    out.config_version = in.u32();
    out.options.auto_commit_chars = in.u32();
    out.options.english_prediction = in.u32() != 0;
    out.options.full_width_space = in.u32() != 0;
    out.options.full_width_digits = in.u32() != 0;
    out.user_words = in.pairs();
    return in.ok;
}

std::wstring pipe_name(unsigned long session_id) {
    return L"\\\\.\\pipe\\JpKeyboard.Converter." + std::to_wstring(session_id);
}

}  // namespace jpkbd
