// テスト集を PC で回す。変更のたびに、区切りと候補の順位が良くなったかを確かめる。
//
//   jpconv_testset --gen xsmall.gguf [--score small.gguf] [--set testset/conversion.tsv] [--branches 4] [--threads 8]
//                  [--refine 1] [--alts 4] [--rounds 8] [--max-tokens 64] [--quiet 1]
//                  [--dict azookey-dict.jpdict] [--dict-n 3] [--dict-first 1] [--dict-only 1]
//                  [--fusion 0.1] [--user-bonus 3] [--typo 1] [--typo-margin 2] [--typing 1] [--reuse 0]
//
// --refine 1 のときは、アプリと同じく「下書きを small で確かめて直す」（jpconv_refine）。0 なら small で並べ直すだけ。
// --dict を付けると、辞書だけで変換した候補（--dict-n 個）も small に確かめさせる（xsmall の1位のすぐ後ろに入れる）。
// --dict-first 1 なら辞書の候補を最初の下書きにする。
// --dict-only 1 は辞書だけの変換を測る（モデルは使わない）。
// --fusion は、候補を並べるときに足す辞書の点数の重み。--user-bonus は、登録した語（テスト集の6列目「よみ:語;…」）を含む候補に足す点。
// --typo 1 は打ち間違い（濁点・半濁点・小書きの付け忘れ）の訂正。直した読みが辞書の点数で --typo-margin 以上よければ1位に、
// それ未満なら2番目に出す。
// --whole-context 1 は、文脈を文の区切りで切らずに上限まで使う（比較用）。
// --typing 1 は1文字ずつ打った場合をまねて、全打鍵の合計時間を測る。--reuse 0 は打鍵間の計算の使い回しを止める（速さの比較用）。
// --max-tokens は1候補の長さの上限（アプリと同じく、読みの長さ×2+8 をこの値で頭打ちにする）。
//
// 速さはここでは参考値。合格条件の数字は実機で測る。

#include <chrono>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>
#include <algorithm>

#include "jpconv.h"

#ifdef _WIN32
#include <windows.h>
#endif

namespace {

struct Case {
    std::string reading;
    std::vector<std::string> expected;
    std::string left_context;
    std::string note;
    std::string right_context;
    // zenz v3 の条件タグ（7〜9列目。空なら使わない）
    std::string topic, style, preference;
    // 登録した語（「よみ:語;よみ:語」）
    std::vector<std::string> user_readings, user_words;
};

std::vector<std::string> split(const std::string &s, char sep) {
    std::vector<std::string> out;
    std::string cur;
    std::istringstream in(s);
    while (std::getline(in, cur, sep)) out.push_back(cur);
    if (!s.empty() && s.back() == sep) out.emplace_back();
    return out;
}

std::vector<Case> load(const char *path) {
    std::vector<Case> cases;
    std::ifstream in(path, std::ios::binary);
    std::string line;
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.size() >= 3 && line.compare(0, 3, "\xEF\xBB\xBF") == 0) line.erase(0, 3);
        if (line.empty() || line[0] == '#') continue;
        auto cols = split(line, '\t');
        if (cols.size() < 2) continue;
        Case c;
        c.reading = cols[0];
        c.expected = split(cols[1], '/');
        if (cols.size() > 2) c.left_context = cols[2];
        if (cols.size() > 3) c.note = cols[3];
        if (cols.size() > 4) c.right_context = cols[4];
        if (cols.size() > 5) {
            for (const std::string &pair : split(cols[5], ';')) {
                const size_t colon = pair.find(':');
                if (colon == std::string::npos) continue;
                c.user_readings.push_back(pair.substr(0, colon));
                c.user_words.push_back(pair.substr(colon + 1));
            }
        }
        if (cols.size() > 6) c.topic = cols[6];
        if (cols.size() > 7) c.style = cols[7];
        if (cols.size() > 8) c.preference = cols[8];
        cases.push_back(c);
    }
    return cases;
}

size_t count_chars(const std::string &s) {
    size_t n = 0;
    for (unsigned char c : s) if ((c & 0xC0) != 0x80) ++n;
    return n;
}

std::string prefix_chars(const std::string &s, int chars) {
    size_t pos = 0;
    int seen = 0;
    while (pos < s.size() && seen < chars) {
        const unsigned char c = static_cast<unsigned char>(s[pos]);
        pos += c < 0x80 ? 1 : (c & 0xE0) == 0xC0 ? 2 : (c & 0xF0) == 0xE0 ? 3 : 4;
        ++seen;
    }
    return s.substr(0, pos);
}

double ms_since(std::chrono::steady_clock::time_point t) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t).count();
}

}  // namespace

int main(int argc, char **argv) {
#ifdef _WIN32
    SetConsoleOutputCP(CP_UTF8);
#endif
    const char *gen_path = nullptr;
    const char *score_path = nullptr;
    const char *set_path = "testset/conversion.tsv";
    int branches = 4;
    int threads = 8;
    bool refine = false;
    int alts = 4;
    int rounds = 8;
    int max_tokens_cap = 64;
    bool quiet = false;
    const char *dict_path = nullptr;
    int dict_n = 3;
    bool dict_first = false;
    bool dict_only = false;
    bool dict_draft = false;
    float fusion = 0;
    float user_bonus = 0;
    bool typo = false;
    float typo_margin = 0;
    int typo_fired = 0;
    bool typing = false;
    bool reuse = true;
    bool print_first_clause = false;
    for (int i = 1; i + 1 < argc; i += 2) {
        if (!std::strcmp(argv[i], "--gen")) gen_path = argv[i + 1];
        else if (!std::strcmp(argv[i], "--score")) score_path = argv[i + 1];
        else if (!std::strcmp(argv[i], "--set")) set_path = argv[i + 1];
        else if (!std::strcmp(argv[i], "--branches")) branches = std::atoi(argv[i + 1]);
        else if (!std::strcmp(argv[i], "--threads")) threads = std::atoi(argv[i + 1]);
        else if (!std::strcmp(argv[i], "--refine")) refine = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--alts")) alts = std::atoi(argv[i + 1]);
        else if (!std::strcmp(argv[i], "--rounds")) rounds = std::atoi(argv[i + 1]);
        else if (!std::strcmp(argv[i], "--max-tokens")) max_tokens_cap = std::atoi(argv[i + 1]);
        else if (!std::strcmp(argv[i], "--quiet")) quiet = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--dict")) dict_path = argv[i + 1];
        else if (!std::strcmp(argv[i], "--dict-n")) dict_n = std::atoi(argv[i + 1]);
        else if (!std::strcmp(argv[i], "--dict-first")) dict_first = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--dict-only")) dict_only = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--dict-draft")) dict_draft = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--fusion")) fusion = static_cast<float>(std::atof(argv[i + 1]));
        else if (!std::strcmp(argv[i], "--user-bonus")) user_bonus = static_cast<float>(std::atof(argv[i + 1]));
        else if (!std::strcmp(argv[i], "--typo")) typo = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--typo-margin")) typo_margin = static_cast<float>(std::atof(argv[i + 1]));
        else if (!std::strcmp(argv[i], "--typing")) typing = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--reuse")) reuse = std::atoi(argv[i + 1]) != 0;
        else if (!std::strcmp(argv[i], "--whole-context")) jpconv_set_whole_context(std::atoi(argv[i + 1]));
        else if (!std::strcmp(argv[i], "--first-clause")) print_first_clause = std::atoi(argv[i + 1]) != 0;
    }
    jpconv_dict *dict = dict_path ? jpconv_dict_load(dict_path) : nullptr;
    if (dict_path && !dict) { std::fprintf(stderr, "failed to load %s\n", dict_path); return 1; }
    if (!gen_path && !(dict && (dict_only || dict_draft))) {
        std::fprintf(stderr, "usage: %s --gen model.gguf [--score model.gguf] [--set file.tsv] [--branches N] [--threads N]\n", argv[0]);
        return 2;
    }

    jpconv_model_params mp{threads, 16, 1024};
    jpconv_model *gen = gen_path && !dict_only ? jpconv_model_load(gen_path, &mp) : nullptr;
    if (!gen && gen_path && !dict_only) { std::fprintf(stderr, "failed to load %s\n", gen_path); return 1; }
    jpconv_model *scorer = score_path ? jpconv_model_load(score_path, &mp) : nullptr;
    if (score_path && !scorer) { std::fprintf(stderr, "failed to load %s\n", score_path); return 1; }

    if (gen) jpconv_model_set_reuse(gen, reuse);
    if (scorer) jpconv_model_set_reuse(scorer, reuse);

    const auto cases = load(set_path);
    int top1 = 0, anywhere = 0;
    double gen_total = 0, score_total = 0;
    std::vector<char> buf(16 * 1024);
    float gen_scores[32];

    for (const Case &c : cases) {
        if (print_first_clause && dict) {
            const int end = jpconv_dict_first_clause_end(dict, c.reading.c_str());
            std::printf("FIRST %d/%zu prefix=%s\n", end, count_chars(c.reading),
                        prefix_chars(c.reading, end).c_str());
        }
        // --typing 1 のときは、1文字ずつ打った場合をまねる：読みを先頭から1文字ずつ増やし、毎回同じ流れを通す。
        // 時間は全打鍵の合計、正解かどうかは打ち終わったときの結果で数える
        std::vector<std::string> steps;
        if (typing) {
            for (size_t i = 1; i < c.reading.size(); ++i) {
                if ((static_cast<unsigned char>(c.reading[i]) & 0xC0) != 0x80) steps.push_back(c.reading.substr(0, i));
            }
        }
        steps.push_back(c.reading);
        if (dict) {
            std::vector<const char *> rs, ws;
            for (auto &s : c.user_readings) rs.push_back(s.c_str());
            for (auto &s : c.user_words) ws.push_back(s.c_str());
            jpconv_dict_set_user_words(dict, rs.data(), ws.data(), (int)rs.size());
        }
        for (size_t si = 0; si < steps.size(); ++si) {
        const std::string &reading = steps[si];
        jpconv_conditions cond{nullptr, c.left_context.c_str(), c.right_context.c_str(),
                               c.topic.c_str(), c.style.c_str(), c.preference.c_str()};
        // アプリ（ConversionEngine）と同じ決め方
        const int max_tokens = std::min(static_cast<int>(count_chars(reading)) * 2 + 8, max_tokens_cap);
        jpconv_generate_params gp{branches, 1, max_tokens};

        auto t0 = std::chrono::steady_clock::now();
        // --dict-draft 1：下書きを --gen のモデルではなく辞書の上位 --dict-n 件にする（azooKey の Zenzai と同じ）。
        // --gen を渡せばそのモデルが食い違った位置からの書き直しを受け持ち、渡さなければ検証役が自分で書く
        int n = (dict_only || dict_draft)
            ? jpconv_dict_convert(dict, reading.c_str(), buf.data(), (int)buf.size(), gen_scores,
                                  dict_draft ? std::max(dict_n, 1) : 32)
            : jpconv_generate(gen, &cond, reading.c_str(), &gp, buf.data(), (int)buf.size(), gen_scores, 32);
        double gen_ms = ms_since(t0);
        if (n < 0) { std::printf("[ERR %d] %s\n", n, reading.c_str()); continue; }

        std::vector<std::string> cands;
        for (int i = 0, off = 0; i < n; ++i) {
            cands.emplace_back(buf.data() + off);
            off += (int)cands.back().size() + 1;
        }
        std::vector<float> scores(gen_scores, gen_scores + n);
        if (dict && !dict_only && !dict_draft && dict_n > 0) {
            // 辞書の候補も下書きに足す（点数はモデルのものと比べられないので、確かめ直しで付け直す）
            t0 = std::chrono::steady_clock::now();
            const int dn = jpconv_dict_convert(dict, reading.c_str(), buf.data(), (int)buf.size(), nullptr, dict_n);
            gen_ms += ms_since(t0);
            std::vector<std::string> from_dict;
            for (int i = 0, off = 0; i < dn; ++i) {
                from_dict.emplace_back(buf.data() + off);
                off += (int)from_dict.back().size() + 1;
            }
            // 確かめ直しに渡せる数には限りがあるので、辞書の候補は xsmall の1位のすぐ後ろに入れる
            cands.insert(dict_first || cands.empty() ? cands.begin() : cands.begin() + 1, from_dict.begin(), from_dict.end());
            n = (int)cands.size();
            scores.resize(n, 0);
        }

        double score_ms = 0;
        bool sort_by_score = scorer != nullptr;
        if (scorer && refine) {
            // 下書きを確かめて直す。結果は検証役の確率の高い順に並んでいる
            std::vector<const char *> ptrs;
            for (auto &s : cands) ptrs.push_back(s.c_str());
            jpconv_refine_params rp{max_tokens, rounds, alts, 0, dict, fusion, user_bonus};
            float refined_scores[32];
            t0 = std::chrono::steady_clock::now();
            const int rn = jpconv_refine(gen, scorer, &cond, reading.c_str(), ptrs.data(), n, &rp,
                                         buf.data(), (int)buf.size(), refined_scores, 32);
            score_ms = ms_since(t0);
            if (rn < 0) {
                std::printf("  (refine error %d)\n", rn);
            } else {
                cands.clear();
                for (int i = 0, off = 0; i < rn; ++i) {
                    cands.emplace_back(buf.data() + off);
                    off += (int)cands.back().size() + 1;
                }
                scores.assign(refined_scores, refined_scores + rn);
                n = rn;
                sort_by_score = false;
            }
            // 打ち間違いの訂正（アプリと同じ流れ）：辞書で見て直した読みのほうがよければ、直した読みでもう一度変換する。
            // 差が --typo-margin 以上ならその1位を先頭に、それ未満なら2番目に入れる
            char fixed[1024];
            float margin = 0;
            if (rn >= 0 && dict && typo &&
                jpconv_dict_correct_reading(dict, reading.c_str(), fixed, sizeof(fixed), &margin) == 1) {
                if (si + 1 == steps.size()) ++typo_fired;
                t0 = std::chrono::steady_clock::now();
                std::vector<std::string> drafts;
                const int dn = jpconv_dict_convert(dict, fixed, buf.data(), (int)buf.size(), nullptr, dict_n > 0 ? dict_n : 3);
                for (int i = 0, off = 0; i < dn; ++i) {
                    drafts.emplace_back(buf.data() + off);
                    off += (int)drafts.back().size() + 1;
                }
                std::vector<const char *> dptrs;
                for (auto &s : drafts) dptrs.push_back(s.c_str());
                const int bn = jpconv_refine(gen, scorer, &cond, fixed, dptrs.data(), (int)dptrs.size(), &rp,
                                             buf.data(), (int)buf.size(), refined_scores, 32);
                score_ms += ms_since(t0);
                std::vector<std::string> corrected;
                for (int i = 0, off = 0; i < bn; ++i) {
                    corrected.emplace_back(buf.data() + off);
                    off += (int)corrected.back().size() + 1;
                }
                std::vector<std::string> merged;
                std::vector<float> merged_scores;
                auto push = [&](const std::string &text, float score) {
                    if (std::find(merged.begin(), merged.end(), text) != merged.end()) return;
                    merged.push_back(text);
                    merged_scores.push_back(score);
                };
                const bool confident = margin >= typo_margin;
                if (!confident && n > 0) push(cands[0], scores[0]);
                if (bn > 0) push(corrected[0], refined_scores[0]);
                for (int i = 0; i < n; ++i) push(cands[i], scores[i]);
                for (int i = 1; i < bn; ++i) push(corrected[i], refined_scores[i]);
                cands = merged;
                scores = merged_scores;
                n = (int)cands.size();
            }
        } else if (scorer && n > 0) {
            std::vector<const char *> ptrs;
            for (auto &s : cands) ptrs.push_back(s.c_str());
            t0 = std::chrono::steady_clock::now();
            const int rc = jpconv_score(scorer, &cond, reading.c_str(), ptrs.data(), n, scores.data());
            score_ms = ms_since(t0);
            if (rc != JPCONV_OK) std::printf("  (score error %d)\n", rc);
        }
        gen_total += gen_ms;
        score_total += score_ms;
        if (si + 1 < steps.size()) continue;
        // 採点しただけの場合は全候補をスコア順に並べ直す
        std::vector<int> order(n);
        for (int i = 0; i < n; ++i) order[i] = i;
        if (sort_by_score) std::stable_sort(order.begin(), order.end(), [&](int a, int b) { return scores[a] > scores[b]; });

        int rank = -1;
        for (int r = 0; r < n && rank < 0; ++r) {
            for (auto &e : c.expected) if (cands[order[r]] == e) rank = r;
        }
        if (rank == 0) ++top1;
        if (rank >= 0) ++anywhere;

        std::printf("%s %s  [gen %.0fms%s]\n", rank == 0 ? "OK  " : rank > 0 ? "RANK" : "NG  ",
                    reading.c_str(), gen_ms,
                    scorer ? (" score " + std::to_string((int)score_ms) + "ms").c_str() : "");
        for (int r = 0; r < n && !(quiet && r > 0); ++r) {
            std::printf("    %d. %s (%.2f)\n", r + 1, cands[order[r]].c_str(), scores[order[r]]);
        }
    }
    }
    std::printf("\n1位: %d/%zu  候補内: %d/%zu\n", top1, cases.size(), anywhere, cases.size());
    if (typo) std::printf("打ち間違いを直した問題: %d\n", typo_fired);
    if (!cases.empty()) {
        std::printf("平均: 候補出し %.1fms  %s %.1fms\n", gen_total / cases.size(),
                    refine ? "確かめ直し" : "並べ直し", score_total / cases.size());
    }

    if (scorer) jpconv_model_free(scorer);
    if (gen) jpconv_model_free(gen);
    if (dict) jpconv_dict_free(dict);
    return top1 == (int)cases.size() ? 0 : 1;
}
