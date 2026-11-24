// 文節の候補の並べ直し（アプリの ConversionEngine.rankCandidates と同じ採点）を測る。
//
//   jpconv_clause_rank <small.gguf> <azookey-dict.jpdict> <set.tsv> <right> [threads]
//
// set.tsv は jpconv_testset と同じ形（読み<TAB>正解（/ 区切り）<TAB>左文脈<TAB>メモ<TAB>入力欄の後ろの文字）。
// 各問題の正解（最初のもの）を辞書の語の並びとして読み、最初の文節の読みと、その文節に当たる正解の表記を求める
// （語の並びとして読めない問題、文節が読み全体になる問題は飛ばす）。候補は、その文節の読みを辞書で変換した上位24個
// （アプリの CLAUSE_CANDIDATES と同じ。正解がなければ足す）。small で、左文脈と右文脈をつけて採点し、正解の順位を数える。
//
// right は文節より後ろの右文脈の作り方：
//   none  入力欄の後ろの文字だけ（文節より後ろの読みは抜ける。アプリで後ろの変換が分からないとき）
//   true  正解のうち文節より後ろの部分＋入力欄の後ろ（アプリで後ろの変換が正しいとき）
//   kana  文節より後ろの読み（ひらがな）＋入力欄の後ろ（比較用。アプリはこれを渡さない）
#include <algorithm>
#include <cstdlib>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>
#include "jpconv.h"

static std::vector<std::string> split(const std::string &s, char sep) {
    std::vector<std::string> out; std::string cur; std::istringstream in(s);
    while (std::getline(in, cur, sep)) out.push_back(cur);
    return out;
}
static size_t chars(const std::string &s) { size_t n = 0; for (unsigned char c : s) if ((c & 0xC0) != 0x80) ++n; return n; }
static std::string drop_chars(const std::string &s, size_t n) {
    size_t pos = 0, seen = 0;
    while (pos < s.size() && seen < n) { unsigned char c = s[pos]; pos += c < 0x80 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : 4; ++seen; }
    return s.substr(pos);
}
static std::string take_chars(const std::string &s, size_t n) { return s.substr(0, s.size() - drop_chars(s, n).size()); }

int main(int argc, char **argv) {
    if (argc < 5) {
        std::fprintf(stderr, "usage: %s <small.gguf> <dict> <set.tsv> <none|true|kana> [threads]\n", argv[0]);
        return 1;
    }
    const int threads = argc > 5 ? std::atoi(argv[5]) : 4;
    jpconv_model_params mp{threads, 16, 512, 0, 0};
    jpconv_model *m = jpconv_model_load(argv[1], &mp);
    jpconv_dict *dict = jpconv_dict_load(argv[2]);
    if (!m || !dict) { std::fprintf(stderr, "load failed\n"); return 1; }
    const std::string mode = argv[4];
    std::ifstream in(argv[3]);
    std::string line;
    int n = 0, top1 = 0, top3 = 0, added = 0, skipped = 0;
    double rr = 0;
    while (std::getline(in, line)) {
        if (line.empty() || line[0] == '#') continue;
        auto cols = split(line, '\t');
        if (cols.size() < 2) continue;
        const std::string reading = cols[0];
        const std::string expected = split(cols[1], '/')[0];
        const std::string left = cols.size() > 2 ? cols[2] : "";
        const std::string field_right = cols.size() > 4 ? cols[4] : "";
        int aligned = 0;
        const int end = jpconv_dict_first_clause_end_of(dict, reading.c_str(), expected.c_str(), &aligned);
        if (!aligned || end <= 0 || static_cast<size_t>(end) >= chars(reading)) { ++skipped; continue; }
        const char *texts[1] = {expected.c_str()};
        int off = -1;
        jpconv_dict_align_prefix(dict, reading.c_str(), end, texts, 1, &off);
        if (off <= 0) { ++skipped; continue; }
        const std::string clause_reading = take_chars(reading, static_cast<size_t>(end));
        const std::string correct = expected.substr(0, static_cast<size_t>(off));
        std::vector<char> buf(64 * 1024);
        const int k = jpconv_dict_convert(dict, clause_reading.c_str(), buf.data(), static_cast<int>(buf.size()), nullptr, 24);
        std::vector<std::string> cands;
        size_t p = 0;
        for (int i = 0; i < k; ++i) { cands.emplace_back(buf.data() + p); p += cands.back().size() + 1; }
        if (std::find(cands.begin(), cands.end(), correct) == cands.end()) { cands.push_back(correct); ++added; }
        if (cands.size() < 2) { ++skipped; continue; }
        // 右文脈：none（入力欄の後ろだけ）、true（正解の残り＋入力欄の後ろ）、kana（残りの読み＋入力欄の後ろ）
        std::string right = field_right;
        if (mode == "true") right = expected.substr(correct.size()) + field_right;
        else if (mode == "kana") right = drop_chars(reading, static_cast<size_t>(end)) + field_right;
        jpconv_conditions cond{"", left.c_str(), right.c_str(), "", "", ""};
        std::vector<float> scores(cands.size());
        bool ok = true;
        for (size_t s = 0; s < cands.size(); s += 16) {
            const size_t c = std::min<size_t>(16, cands.size() - s);
            std::vector<const char *> ptrs;
            for (size_t i = 0; i < c; ++i) ptrs.push_back(cands[s + i].c_str());
            if (jpconv_score(m, &cond, clause_reading.c_str(), ptrs.data(), static_cast<int>(c), scores.data() + s) != 0) ok = false;
        }
        if (!ok) { ++skipped; continue; }
        const size_t ci = std::find(cands.begin(), cands.end(), correct) - cands.begin();
        int rank = 1;
        for (size_t i = 0; i < cands.size(); ++i) if (i != ci && scores[i] > scores[ci]) ++rank;
        ++n;
        if (rank == 1) ++top1;
        if (rank <= 3) ++top3;
        rr += 1.0 / rank;
    }
    std::printf("right=%s n=%d top1=%d (%.1f%%) top3=%d (%.1f%%) MRR=%.3f added_correct=%d skipped=%d\n", mode.c_str(), n, top1,
                100.0 * top1 / n, top3, 100.0 * top3 / n, rr / n, added, skipped);
    return 0;
}
