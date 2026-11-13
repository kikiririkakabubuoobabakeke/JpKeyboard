#include "protocol.h"

#include "text.h"

namespace jpkbd {

namespace {

constexpr uint32_t kRequestMagic = 0x3251504A;  // "JPQ2"
constexpr uint32_t kResultMagic = 0x3252504A;   // "JPR2"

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
    return in.ok;
}

std::wstring pipe_name(unsigned long session_id) {
    return L"\\\\.\\pipe\\JpKeyboard.Converter." + std::to_wstring(session_id);
}

}  // namespace jpkbd
