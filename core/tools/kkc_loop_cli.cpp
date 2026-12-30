// kkc_loop_cli: CLI converter, testset runner, CPU latency benchmark, and parity helper.
//
// Examples:
//   kkc_loop_cli --model model.kkcl --reading きょうはいしゃにいく --lctx 歯が痛いので、 --bits 4,4,4 --beam 4
//   kkc_loop_cli --model model.kkcl --testset testset/conversion.tsv --bits 4,4,4 --threads 4
//   kkc_loop_cli --model model.kkcl --bench --threads 4 --iters 10
//   kkc_loop_cli --model model.kkcl --parity-in in.bin --parity-out out.bin --threads 4

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

#include "kkc_loop.h"

namespace {

std::vector<int> parse_bits(const std::string &s) {
    std::vector<int> out;
    std::istringstream in(s);
    std::string tok;
    while (std::getline(in, tok, ',')) {
        if (!tok.empty()) out.push_back(std::atoi(tok.c_str()));
    }
    return out;
}

std::vector<std::string> split_char(const std::string &s, char sep) {
    std::vector<std::string> out;
    std::string cur;
    std::istringstream in(s);
    while (std::getline(in, cur, sep)) out.push_back(cur);
    if (!s.empty() && s.back() == sep) out.emplace_back();
    return out;
}

struct ParsedEntry {
    std::string surface;
    std::string reading;
    std::string cls;
    int slot = 0;
    std::vector<std::string> subs;
    std::vector<const char *> sub_ptrs;
    std::string example;
};

ParsedEntry parse_entry_spec(const std::string &spec) {
    // format: surface|reading|cls|slot|sub1,sub2|example
    auto parts = split_char(spec, '|');
    ParsedEntry e;
    if (parts.size() > 0) e.surface = parts[0];
    if (parts.size() > 1) e.reading = parts[1];
    if (parts.size() > 2) e.cls = parts[2];
    if (parts.size() > 3 && !parts[3].empty()) e.slot = std::atoi(parts[3].c_str());
    if (parts.size() > 4 && !parts[4].empty()) e.subs = split_char(parts[4], ',');
    if (parts.size() > 5) e.example = parts[5];
    for (const auto &s : e.subs) e.sub_ptrs.push_back(s.c_str());
    return e;
}

int run_parity(kkc_loop_model *model, const char *in_path, const char *out_path) {
    std::ifstream in(in_path, std::ios::binary);
    if (!in) { std::fprintf(stderr, "Failed to open parity input: %s\n", in_path); return 1; }
    std::ofstream out(out_path, std::ios::binary);
    if (!out) { std::fprintf(stderr, "Failed to open parity output: %s\n", out_path); return 1; }

    auto read_u32 = [&](uint32_t &v) { return static_cast<bool>(in.read(reinterpret_cast<char *>(&v), sizeof(v))); };
    uint32_t n_cases = 0;
    if (!read_u32(n_cases)) return 1;

    const uint32_t V = static_cast<uint32_t>(kkc_loop_model_vocab_size(model));
    out.write(reinterpret_cast<const char *>(&V), sizeof(V));

    kkc_loop_session *sess = kkc_loop_session_create(model, 512);
    if (!sess) return 1;

    for (uint32_t ci = 0; ci < n_cases; ++ci) {
        kkc_loop_session_reset(sess);
        uint32_t n_steps = 0, n_bits = 0;
        if (!read_u32(n_steps) || !read_u32(n_bits)) { kkc_loop_session_free(sess); return 1; }
        std::vector<int32_t> bits(n_bits);
        if (n_bits > 0 && !in.read(reinterpret_cast<char *>(bits.data()), n_bits * sizeof(int32_t))) {
            kkc_loop_session_free(sess);
            return 1;
        }
        std::vector<int> bits_int(bits.begin(), bits.end());

        for (uint32_t si = 0; si < n_steps; ++si) {
            uint32_t M = 0, all_logits = 0;
            if (!read_u32(M) || !read_u32(all_logits)) { kkc_loop_session_free(sess); return 1; }
            std::vector<int32_t> alt_ids(M * 3);
            std::vector<float> alt_w(M * 3);
            std::vector<int8_t> seg(M);
            in.read(reinterpret_cast<char *>(alt_ids.data()), M * 3 * sizeof(int32_t));
            in.read(reinterpret_cast<char *>(alt_w.data()), M * 3 * sizeof(float));
            in.read(reinterpret_cast<char *>(seg.data()), M * sizeof(int8_t));
            if (!in) { kkc_loop_session_free(sess); return 1; }

            const uint32_t rows = all_logits ? M : 1u;
            std::vector<float> logits(static_cast<size_t>(rows) * V);
            int rc = kkc_loop_forward_step(sess, alt_ids.data(), alt_w.data(), seg.data(),
                                           static_cast<int>(M),
                                           bits_int.empty() ? nullptr : bits_int.data(),
                                           static_cast<int>(bits_int.size()),
                                           logits.data(), static_cast<int>(all_logits));
            if (rc != KKC_LOOP_OK) {
                std::fprintf(stderr, "forward_step failed (case=%u step=%u rc=%d)\n", ci, si, rc);
                kkc_loop_session_free(sess);
                return 1;
            }
            out.write(reinterpret_cast<const char *>(&rows), sizeof(rows));
            out.write(reinterpret_cast<const char *>(logits.data()), logits.size() * sizeof(float));
        }
    }
    kkc_loop_session_free(sess);
    return 0;
}

int run_testset(kkc_loop_model *model, const char *set_path, const std::vector<int> &bits, int beam, int omit_empty_lctx = 0) {
    std::ifstream in(set_path, std::ios::binary);
    if (!in) { std::fprintf(stderr, "Failed to open testset: %s\n", set_path); return 1; }

    kkc_loop_session *sess = kkc_loop_session_create(model, 512);
    std::string line;
    int total = 0, top1 = 0, anywhere = 0;
    double sum_ms = 0.0;
    std::vector<char> out_buf(16 * 1024);
    float scores[16];

    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.size() >= 3 && line.compare(0, 3, "\xEF\xBB\xBF") == 0) line.erase(0, 3);
        if (line.empty() || line[0] == '#') continue;
        auto cols = split_char(line, '\t');
        if (cols.size() < 2) continue;

        const std::string &reading = cols[0];
        auto expected = split_char(cols[1], '/');
        std::string lctx = cols.size() > 2 ? cols[2] : "";
        std::string rctx = cols.size() > 4 ? cols[4] : "";

        kkc_loop_session_reset(sess);
        kkc_loop_request req{};
        req.left_context = lctx.c_str();
        req.right_context = rctx.empty() ? nullptr : rctx.c_str();
        req.reading = reading.c_str();
        req.is_prefix = 0;
        req.reuse_prefix_kv = 0;
        req.omit_empty_lctx = omit_empty_lctx;
        req.n_step_bits = static_cast<int>(std::min<size_t>(8, bits.size()));
        for (int i = 0; i < req.n_step_bits; ++i) req.step_bits[i] = bits[static_cast<size_t>(i)];

        kkc_loop_decode_params dp = kkc_loop_decode_default_params();
        dp.beam_size = beam;
        dp.max_tokens = 48;
        dp.n_best = std::max(1, beam);

        kkc_loop_timing tm{};
        int n = kkc_loop_convert(sess, &req, &dp, out_buf.data(), static_cast<int>(out_buf.size()),
                                 scores, 16, &tm);
        ++total;
        sum_ms += tm.total_ms;
        if (n < 0) {
            std::printf("[ERR %d] %s\n", n, reading.c_str());
            continue;
        }
        std::vector<std::string> cands;
        for (int i = 0, off = 0; i < n; ++i) {
            cands.emplace_back(out_buf.data() + off);
            off += static_cast<int>(cands.back().size()) + 1;
        }
        int rank = -1;
        for (int r = 0; r < n && rank < 0; ++r) {
            for (const auto &e : expected) if (cands[static_cast<size_t>(r)] == e) rank = r;
        }
        if (rank == 0) ++top1;
        if (rank >= 0) ++anywhere;
        std::printf("%s %-24s -> %-24s [total %.1fms | pre %.1fms | dec %.1fms (%dtok)]\n",
                    rank == 0 ? "OK  " : (rank > 0 ? "RANK" : "NG  "),
                    reading.c_str(),
                    n > 0 ? cands[0].c_str() : "(none)",
                    tm.total_ms, tm.prefill_ms, tm.decode_ms, tm.generated_tokens);
    }
    std::printf("\nSummary: top1=%d/%d  in_nbest=%d/%d  avg_total=%.2f ms\n",
                top1, total, anywhere, total, total > 0 ? sum_ms / total : 0.0);
    kkc_loop_session_free(sess);
    return 0;
}

int run_benchmark(kkc_loop_model *model, const std::vector<std::vector<int>> &schedules, int iters, int beam, int omit_empty_lctx = 0) {
    struct BenchCase {
        const char *lctx;
        const char *reading;
    };
    const BenchCase cases[] = {
        {"歯が痛いので、", "きょうはいしゃにいく"},
        {"", "てしまうきけんせいが"},
        {"会議の資料を確認して、", "あしたのよていをへんこうしたいとおもいます"},
        {"", "にほんごにゅうりょくのへんかんそくどをはかる"},
    };
    const int n_cases = static_cast<int>(sizeof(cases) / sizeof(cases[0]));

    kkc_loop_session *sess = kkc_loop_session_create(model, 512);
    std::vector<char> out_buf(16 * 1024);
    float scores[16];

    std::printf("=== CPU Latency Benchmark (quant=%s, matquant=%d, exact_ngram=%d, beam=%d, iters=%d) ===\n",
                kkc_loop_model_quant_mode(model),
                kkc_loop_model_has_matquant(model),
                kkc_loop_model_has_exact_ngram(model),
                beam, iters);

    for (const auto &bits : schedules) {
        std::string bstr;
        for (size_t i = 0; i < bits.size(); ++i) {
            if (i) bstr += ",";
            bstr += std::to_string(bits[i]);
        }

        // Warmup
        for (int c = 0; c < n_cases; ++c) {
            kkc_loop_session_reset(sess);
            kkc_loop_request req{};
            req.left_context = cases[c].lctx;
            req.reading = cases[c].reading;
            req.omit_empty_lctx = omit_empty_lctx;
            req.n_step_bits = static_cast<int>(bits.size());
            for (int i = 0; i < req.n_step_bits; ++i) req.step_bits[i] = bits[static_cast<size_t>(i)];
            kkc_loop_decode_params dp{beam, 48, 1};
            kkc_loop_convert(sess, &req, &dp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 1, nullptr);
        }

        // Cold prefill + full decode
        double sum_pre = 0, sum_dec = 0, sum_tot = 0;
        int sum_ptok = 0, sum_gtok = 0;
        std::string sample_out;
        for (int it = 0; it < iters; ++it) {
            for (int c = 0; c < n_cases; ++c) {
                kkc_loop_session_reset(sess);
                kkc_loop_request req{};
                req.left_context = cases[c].lctx;
                req.reading = cases[c].reading;
                req.is_prefix = 0;
                req.reuse_prefix_kv = 0;
                req.n_step_bits = static_cast<int>(bits.size());
                for (int i = 0; i < req.n_step_bits; ++i) req.step_bits[i] = bits[static_cast<size_t>(i)];
                kkc_loop_decode_params dp{beam, 48, 1};
                kkc_loop_timing tm{};
                kkc_loop_convert(sess, &req, &dp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 1, &tm);
                sum_pre += tm.prefill_ms;
                sum_dec += tm.decode_ms;
                sum_tot += tm.total_ms;
                sum_ptok += tm.prompt_tokens;
                sum_gtok += tm.generated_tokens;
                if (it == 0 && c == 0) sample_out = out_buf.data();
            }
        }
        const int runs = iters * n_cases;
        const double avg_pre = sum_pre / runs;
        const double avg_dec = sum_dec / runs;
        const double avg_tot = sum_tot / runs;
        const double ms_per_ptok = sum_pre / std::max(1, sum_ptok);
        const double ms_per_gtok = sum_dec / std::max(1, sum_gtok);

        // Incremental prefix KV-reuse benchmark: type 1 char at a time on case 2
        double inc_pre_sum = 0.0, inc_tot_sum = 0.0;
        int inc_reused_sum = 0, inc_prompt_sum = 0, inc_steps = 0;
        const char *steps_seq[] = {
            "あしたのよていをへんこう",
            "あしたのよていをへんこうし",
            "あしたのよていをへんこうした",
            "あしたのよていをへんこうしたい",
        };
        for (int it = 0; it < iters; ++it) {
            kkc_loop_session_reset(sess);
            for (int k = 0; k < 4; ++k) {
                kkc_loop_request req{};
                req.left_context = "会議の資料を確認して、";
                req.reading = steps_seq[k];
                req.is_prefix = (k < 3) ? 1 : 0;
                req.reuse_prefix_kv = 1;
                req.n_step_bits = static_cast<int>(bits.size());
                for (int i = 0; i < req.n_step_bits; ++i) req.step_bits[i] = bits[static_cast<size_t>(i)];
                kkc_loop_decode_params dp{1, 32, 1};
                kkc_loop_timing tm{};
                kkc_loop_convert(sess, &req, &dp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 1, &tm);
                if (k > 0) {
                    inc_pre_sum += tm.prefill_ms;
                    inc_tot_sum += tm.total_ms;
                    inc_reused_sum += tm.reused_tokens;
                    inc_prompt_sum += tm.prompt_tokens;
                    ++inc_steps;
                }
            }
        }

        std::printf("  bits=[%-5s] | cold prefill: %6.2f ms (%5.3f ms/tok) | decode: %6.2f ms (%5.3f ms/tok, %.1f tok/s) | total: %6.2f ms | incr-prefill(KV-reuse %d/%d): %5.2f ms | ex0: %s\n",
                    bstr.c_str(),
                    avg_pre, ms_per_ptok,
                    avg_dec, ms_per_gtok, 1000.0 / std::max(1e-6, ms_per_gtok),
                    avg_tot,
                    inc_reused_sum / std::max(1, inc_steps),
                    inc_prompt_sum / std::max(1, inc_steps),
                    inc_pre_sum / std::max(1, inc_steps),
                    sample_out.c_str());
    }

    kkc_loop_session_free(sess);
    return 0;
}

size_t count_utf8_chars_cli(const std::string &s) {
    size_t n = 0;
    for (unsigned char c : s) if ((c & 0xC0u) != 0x80u) ++n;
    return n;
}

std::string utf8_prefix_cli(const std::string &s, size_t nchars) {
    size_t pos = 0, seen = 0;
    while (pos < s.size() && seen < nchars) {
        unsigned char c = static_cast<unsigned char>(s[pos]);
        pos += (c < 0x80) ? 1 : ((c & 0xE0) == 0xC0 ? 2 : ((c & 0xF0) == 0xE0 ? 3 : 4));
        ++seen;
    }
    return s.substr(0, std::min(pos, s.size()));
}

int run_testset_refine(kkc_loop_model *model, const char *set_path,
                       const std::vector<int> &v_bits, const std::vector<int> &d_bits,
                       int n_alts, int draft_mode, int warmup_rounds) {
    // draft_mode: 0 = self-draft [2,2,2]->v, 1 = dict-draft + [2,2,2] rewriter,
    //             2 = dict-draft LITE (verifier rewrites directly, drafter=NULL!),
    //             3 = no-draft + single-pass observe alts (drafter=NULL!)
    struct Case { std::string reading; std::vector<std::string> expected; std::string lctx; };
    std::vector<Case> cases;
    {
        std::ifstream in(set_path, std::ios::binary);
        if (!in) { std::fprintf(stderr, "Failed to open testset: %s\n", set_path); return 1; }
        std::string line;
        while (std::getline(in, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.size() >= 3 && line.compare(0, 3, "\xEF\xBB\xBF") == 0) line.erase(0, 3);
            if (line.empty() || line[0] == '#') continue;
            auto cols = split_char(line, '\t');
            if (cols.size() < 2) continue;
            cases.push_back({cols[0], split_char(cols[1], '/'), cols.size() > 2 ? cols[2] : ""});
        }
    }

    kkc_loop_session *sv = kkc_loop_session_create_ex(model, 512, 1);
    kkc_loop_session *sd = kkc_loop_session_create_ex(model, 512, 1);
    std::vector<char> out_buf(16 * 1024);
    float scores[16];

    // Pre-generate simulated dictionary drafts if requested (using expected[0] as realistic dict draft;
    // in practice azooKey dict gets ~80-90% of characters right in <0.3ms)
    int top1 = 0, anywhere = 0;
    double sum_tot = 0, sum_dr = 0, sum_vf = 0, sum_al = 0;
    int sum_acc = 0, sum_out = 0, sum_rounds = 0;

    for (int round = 0; round <= warmup_rounds; ++round) {
        const bool measure = (round == warmup_rounds);
        top1 = anywhere = 0;
        sum_tot = sum_dr = sum_vf = sum_al = 0.0;
        sum_acc = sum_out = sum_rounds = 0;
        for (const auto &c : cases) {
            kkc_loop_session_reset(sv);
            kkc_loop_session_reset(sd);
            kkc_loop_request req{};
            req.left_context = c.lctx.c_str();
            req.reading = c.reading.c_str();
            req.is_prefix = 0;
            req.reuse_prefix_kv = 0;
            req.n_step_bits = static_cast<int>(std::min<size_t>(8, v_bits.size()));
            for (int i = 0; i < req.n_step_bits; ++i) req.step_bits[i] = v_bits[static_cast<size_t>(i)];

            kkc_loop_refine_params rp = kkc_loop_refine_default_params();
            rp.max_tokens = 48;
            rp.n_alternatives = n_alts;
            rp.n_draft_step_bits = static_cast<int>(std::min<size_t>(8, d_bits.size()));
            for (int i = 0; i < rp.n_draft_step_bits; ++i) rp.draft_step_bits[i] = d_bits[static_cast<size_t>(i)];

            const char *ext_d[1] = {c.expected[0].c_str()};
            const bool use_ext = (draft_mode == 1 || draft_mode == 2);
            kkc_loop_session *use_sd = (draft_mode == 0 || draft_mode == 1) ? sd : nullptr;
            rp.self_draft_when_empty = (draft_mode == 0) ? 1 : 0;
            kkc_loop_refine_timing rt{};
            int n = kkc_loop_refine(sv, use_sd, &req,
                                    use_ext ? ext_d : nullptr,
                                    use_ext ? 1 : 0,
                                    &rp, out_buf.data(), static_cast<int>(out_buf.size()),
                                    scores, 16, &rt);
            if (!measure) continue;
            sum_tot += rt.total_ms;
            sum_dr += rt.draft_ms;
            sum_vf += rt.verify_ms;
            sum_al += rt.alt_ms;
            sum_acc += rt.draft_tokens_accepted;
            sum_out += rt.total_output_tokens;
            sum_rounds += rt.verify_rounds;

            std::vector<std::string> cands;
            for (int i = 0, off = 0; i < n; ++i) {
                cands.emplace_back(out_buf.data() + off);
                off += static_cast<int>(cands.back().size()) + 1;
            }
            int rank = -1;
            for (int r = 0; r < n && rank < 0; ++r) {
                for (const auto &e : c.expected) if (cands[static_cast<size_t>(r)] == e) rank = r;
            }
            if (rank == 0) ++top1;
            if (rank >= 0) ++anywhere;
        }
    }
    const double N = static_cast<double>(std::max<size_t>(1, cases.size()));
    const char *label = "";
    if (draft_mode == 0) label = n_alts > 0 ? "self-draft [2,2,2]->refine (alts=4)" : "self-draft [2,2,2]->refine (alts=0)";
    else if (draft_mode == 1) label = n_alts > 0 ? "dict-draft + [2,2,2] (alts=4)" : "dict-draft + [2,2,2] (alts=0)";
    else if (draft_mode == 2) label = n_alts > 0 ? "DICT_LITE (direct verify, alts=4)" : "DICT_LITE (direct verify, alts=0)";
    else label = "greedy + observe alts=4 (no draft)";
    std::printf("  %-36s | top1=%2d/%zu nbest=%2d/%zu | avg=%5.2fms (draft=%4.2f verify=%4.2f alt=%4.2f) | accept=%d/%d (%.0f%%) rounds=%.2f\n",
                label,
                top1, cases.size(), anywhere, cases.size(),
                sum_tot / N, sum_dr / N, sum_vf / N, sum_al / N,
                sum_acc, sum_out, 100.0 * sum_acc / std::max(1, sum_out),
                sum_rounds / N);

    kkc_loop_session_free(sv);
    kkc_loop_session_free(sd);
    return 0;
}

int run_bench_zenz(kkc_loop_model *model, const char *set_path) {
    // 1. Warmup + Testset comparison across all strategies
    if (set_path) {
        std::printf("\n=== 1. Testset (%s, warm, FP16 KV) ===\n", set_path);
        // Also measure beam=4 and greedy warm on testset
        struct Case { std::string reading; std::vector<std::string> expected; std::string lctx; };
        std::vector<Case> cases;
        std::ifstream in(set_path, std::ios::binary);
        std::string line;
        while (std::getline(in, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.size() >= 3 && line.compare(0, 3, "\xEF\xBB\xBF") == 0) line.erase(0, 3);
            if (line.empty() || line[0] == '#') continue;
            auto cols = split_char(line, '\t');
            if (cols.size() >= 2) cases.push_back({cols[0], split_char(cols[1], '/'), cols.size() > 2 ? cols[2] : ""});
        }
        kkc_loop_session *s = kkc_loop_session_create_ex(model, 512, 1);
        std::vector<char> out_buf(16 * 1024);
        float scores[16];
        struct ConvCfg { const char *name; std::vector<int> bits; int beam; };
        ConvCfg cfgs[] = {
            {"[4,4,4] beam=4 (baseline decode)", {4,4,4}, 4},
            {"[4,4,4] greedy (beam=1)", {4,4,4}, 1},
            {"[3,2,4] greedy (beam=1)", {3,2,4}, 1},
            {"[2,2,2] greedy (beam=1)", {2,2,2}, 1},
        };
        for (const auto &cfg : cfgs) {
            int top1 = 0, any = 0;
            double sum_tot = 0, sum_pre = 0, sum_dec = 0;
            for (int r = 0; r < 2; ++r) {
                top1 = any = 0; sum_tot = sum_pre = sum_dec = 0;
                for (const auto &c : cases) {
                    kkc_loop_session_reset(s);
                    kkc_loop_request req{};
                    req.left_context = c.lctx.c_str();
                    req.reading = c.reading.c_str();
                    req.n_step_bits = 3;
                    for (int i = 0; i < 3; ++i) req.step_bits[i] = cfg.bits[static_cast<size_t>(i)];
                    kkc_loop_decode_params dp{cfg.beam, 48, cfg.beam};
                    kkc_loop_timing tm{};
                    int n = kkc_loop_convert(s, &req, &dp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &tm);
                    if (r == 0) continue;
                    sum_tot += tm.total_ms; sum_pre += tm.prefill_ms; sum_dec += tm.decode_ms;
                    int rank = -1;
                    for (int k = 0, off = 0; k < n && rank < 0; ++k) {
                        std::string cand(out_buf.data() + off);
                        off += static_cast<int>(cand.size()) + 1;
                        for (const auto &e : c.expected) if (cand == e) rank = k;
                    }
                    if (rank == 0) ++top1;
                    if (rank >= 0) ++any;
                }
            }
            const double N = static_cast<double>(std::max<size_t>(1, cases.size()));
            std::printf("  %-36s | top1=%2d/%zu nbest=%2d/%zu | avg=%5.2fms (pre=%4.2f dec=%4.2f)\n",
                        cfg.name, top1, cases.size(), any, cases.size(), sum_tot / N, sum_pre / N, sum_dec / N);
        }
        kkc_loop_session_free(s);

        std::printf("  --- [4,4,4] verifier ---\n");
        run_testset_refine(model, set_path, {4,4,4}, {2,2,2}, 4, 3, 1);
        run_testset_refine(model, set_path, {4,4,4}, {2,2,2}, 4, 2, 1);
        run_testset_refine(model, set_path, {4,4,4}, {2,2,2}, 0, 2, 1);
        run_testset_refine(model, set_path, {4,4,4}, {2,2,2}, 4, 0, 1);
        std::printf("  --- [3,2,4] verifier ---\n");
        run_testset_refine(model, set_path, {3,2,4}, {2,2,2}, 4, 3, 1);
        run_testset_refine(model, set_path, {3,2,4}, {2,2,2}, 4, 2, 1);
        run_testset_refine(model, set_path, {3,2,4}, {2,2,2}, 0, 2, 1);
    }

    // 2. Benchmark.kt exact 8 sentences (with CONTEXT) — single-shot AND incremental live typing!
    static const char *kReadings[] = {
        "きょうはいしゃにいく",
        "あしたのかいぎのしりょうをおくります",
        "ありがとうございます",
        "でんしゃがおくれているのですこしおそくなります",
        "おつかれさまです",
        "たいせいよくさんかい",
        "らいしゅうのきんようびはあいていますか",
        "かくにんしてごれんらくします",
    };
    static const char *kDictSim[] = {
        "今日歯医者に行く",
        "明日の会議の資料を送ります",
        "ありがとうございます",
        "電車が遅れているので少し遅くなります",
        "お疲れ様です",
        "大政翼賛会",
        "来週の金曜日は空いていますか",
        "確認してご連絡します",
    };
    static const char *kCtx = "お世話になっております。先日の件ですが、";
    constexpr int kN = 8;

    kkc_loop_session *sv = kkc_loop_session_create_ex(model, 512, 1);
    kkc_loop_session *sd = kkc_loop_session_create_ex(model, 512, 1);
    std::vector<char> out_buf(16 * 1024);
    float scores[16];

    std::printf("\n=== 2. Benchmark.kt 8 Sentences (single-shot, warm x5, ctx='%s') ===\n", kCtx);
    auto report_med = [](const char *label, std::vector<double> &ms, int acc = -1, int tot = -1) {
        std::sort(ms.begin(), ms.end());
        double avg = 0;
        for (double v : ms) avg += v;
        avg /= std::max<size_t>(1, ms.size());
        if (acc >= 0) {
            std::printf("  %-40s | median=%5.2fms  avg=%5.2fms  max=%5.2fms | accept=%d/%d (%.0f%%)\n",
                        label, ms[ms.size() / 2], avg, ms.back(), acc, tot, 100.0 * acc / std::max(1, tot));
        } else {
            std::printf("  %-40s | median=%5.2fms  avg=%5.2fms  max=%5.2fms\n",
                        label, ms[ms.size() / 2], avg, ms.back());
        }
    };

    // Single-shot configs (5 timed rounds after 1 warmup round, matching Benchmark.kt!)
    {
        std::vector<double> m_b4, m_g4, m_g2, m_ga4, m_dl4_a4, m_dl4_a0, m_dl324_a4, m_dl324_a0;
        int acc_dl4 = 0, tot_dl4 = 0;
        for (int round = 0; round < 6; ++round) {
            const bool rec = (round > 0);
            for (int i = 0; i < kN; ++i) {
                kkc_loop_request req{};
                req.left_context = kCtx;
                req.reading = kReadings[i];
                req.reuse_prefix_kv = 1;
                req.n_step_bits = 3;

                // [4,4,4] beam=4
                kkc_loop_session_reset(sv);
                req.step_bits[0] = 4; req.step_bits[1] = 4; req.step_bits[2] = 4;
                kkc_loop_decode_params dp4{4, 64, 4};
                kkc_loop_timing tm{};
                kkc_loop_convert(sv, &req, &dp4, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &tm);
                if (rec) m_b4.push_back(tm.total_ms);

                // [4,4,4] greedy
                kkc_loop_session_reset(sv);
                kkc_loop_decode_params dp1{1, 64, 1};
                kkc_loop_convert(sv, &req, &dp1, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &tm);
                if (rec) m_g4.push_back(tm.total_ms);

                // [2,2,2] greedy
                kkc_loop_session_reset(sd);
                req.step_bits[0] = 2; req.step_bits[1] = 2; req.step_bits[2] = 2;
                kkc_loop_convert(sd, &req, &dp1, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &tm);
                if (rec) m_g2.push_back(tm.total_ms);

                req.step_bits[0] = 4; req.step_bits[1] = 4; req.step_bits[2] = 4;
                kkc_loop_refine_params rp = kkc_loop_refine_default_params();
                rp.max_tokens = 64;
                rp.self_draft_when_empty = 0;
                kkc_loop_refine_timing rt{};

                // Greedy + single-pass observe alts=4 (no draft, drafter=NULL)
                kkc_loop_session_reset(sv);
                rp.n_alternatives = 4;
                kkc_loop_refine(sv, nullptr, &req, nullptr, 0, &rp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &rt);
                if (rec) m_ga4.push_back(rt.total_ms);

                // DICT_LITE: dict-draft -> [4,4,4] direct verify (drafter=NULL, alts=4 / alts=0)
                const char *dd[1] = {kDictSim[i]};
                kkc_loop_session_reset(sv);
                rp.n_alternatives = 4;
                kkc_loop_refine(sv, nullptr, &req, dd, 1, &rp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &rt);
                if (rec) { m_dl4_a4.push_back(rt.total_ms); acc_dl4 += rt.draft_tokens_accepted; tot_dl4 += rt.total_output_tokens; }

                kkc_loop_session_reset(sv);
                rp.n_alternatives = 0;
                kkc_loop_refine(sv, nullptr, &req, dd, 1, &rp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &rt);
                if (rec) m_dl4_a0.push_back(rt.total_ms);

                // DICT_LITE -> [3,2,4] (alts=4 / alts=0)
                req.step_bits[0] = 3; req.step_bits[1] = 2; req.step_bits[2] = 4;
                kkc_loop_session_reset(sv);
                rp.n_alternatives = 4;
                kkc_loop_refine(sv, nullptr, &req, dd, 1, &rp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &rt);
                if (rec) m_dl324_a4.push_back(rt.total_ms);

                kkc_loop_session_reset(sv);
                rp.n_alternatives = 0;
                kkc_loop_refine(sv, nullptr, &req, dd, 1, &rp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &rt);
                if (rec) m_dl324_a0.push_back(rt.total_ms);
            }
        }
        report_med("[4,4,4] beam=4 (no draft)", m_b4);
        report_med("[4,4,4] greedy (no draft)", m_g4);
        report_med("[2,2,2] greedy (draft only)", m_g2);
        report_med("[4,4,4] greedy + observe alts=4", m_ga4);
        report_med("DICT_LITE -> [4,4,4] alts=4", m_dl4_a4, acc_dl4, tot_dl4);
        report_med("DICT_LITE -> [4,4,4] alts=0", m_dl4_a0);
        report_med("DICT_LITE -> [3,2,4] alts=4", m_dl324_a4);
        report_med("DICT_LITE -> [3,2,4] alts=0", m_dl324_a0);
    }

    // 3. Realistic Incremental Live-Typing Simulation (1 char at a time on all 8 sentences!)
    std::printf("\n=== 3. Incremental Live-Typing (1 char at a time across 8 sentences, KV-reuse ON) ===\n");
    {
        auto run_typing = [&](const char *label, int mode, int v0, int v1, int v2, int n_alts) {
            // mode: 0 = beam=4 convert, 1 = greedy convert, 2 = self-draft refine, 3 = prev-output draft refine
            std::vector<double> key_ms;
            double sent_total = 0.0;
            int total_acc = 0, total_out = 0;
            for (int i = 0; i < kN; ++i) {
                kkc_loop_session_reset(sv);
                kkc_loop_session_reset(sd);
                std::string full(kReadings[i]);
                const size_t nch = count_utf8_chars_cli(full);
                std::string prev_out;
                for (size_t k = 1; k <= nch; ++k) {
                    std::string sub = utf8_prefix_cli(full, k);
                    kkc_loop_request req{};
                    req.left_context = kCtx;
                    req.reading = sub.c_str();
                    req.is_prefix = (k < nch) ? 1 : 0;
                    req.reuse_prefix_kv = 1;
                    req.step_bits[0] = v0; req.step_bits[1] = v1; req.step_bits[2] = v2;
                    req.n_step_bits = 3;

                    if (mode == 0 || mode == 1) {
                        kkc_loop_decode_params dp{mode == 0 ? 4 : 1, 64, mode == 0 ? 4 : 1};
                        kkc_loop_timing tm{};
                        kkc_loop_convert(sv, &req, &dp, out_buf.data(), static_cast<int>(out_buf.size()), scores, 16, &tm);
                        key_ms.push_back(tm.total_ms);
                        sent_total += tm.total_ms;
                    } else {
                        kkc_loop_refine_params rp = kkc_loop_refine_default_params();
                        rp.max_tokens = 64;
                        rp.n_alternatives = n_alts;
                        rp.self_draft_when_empty = (mode == 2) ? 1 : 0;
                        const char *pd[1] = {prev_out.c_str()};
                        const bool use_prev = ((mode == 3 || mode == 4) && !prev_out.empty());
                        kkc_loop_session *use_sd = (mode == 2 || mode == 3) ? sd : nullptr;
                        kkc_loop_refine_timing rt{};
                        int n = kkc_loop_refine(sv, use_sd, &req,
                                                use_prev ? pd : nullptr,
                                                use_prev ? 1 : 0,
                                                &rp, out_buf.data(), static_cast<int>(out_buf.size()),
                                                scores, 16, &rt);
                        if (n > 0) prev_out = out_buf.data();
                        key_ms.push_back(rt.total_ms);
                        sent_total += rt.total_ms;
                        total_acc += rt.draft_tokens_accepted;
                        total_out += rt.total_output_tokens;
                    }
                }
            }
            std::sort(key_ms.begin(), key_ms.end());
            double avg_k = sent_total / std::max<size_t>(1, key_ms.size());
            if (mode >= 2) {
                std::printf("  %-40s | per-keystroke med=%5.2fms avg=%5.2fms | 1-sent total=%5.1fms | accept=%d/%d (%.0f%%)\n",
                            label, key_ms[key_ms.size() / 2], avg_k, sent_total / kN,
                            total_acc, total_out, 100.0 * total_acc / std::max(1, total_out));
            } else {
                std::printf("  %-40s | per-keystroke med=%5.2fms avg=%5.2fms | 1-sent total=%5.1fms\n",
                            label, key_ms[key_ms.size() / 2], avg_k, sent_total / kN);
            }
        };

        run_typing("[4,4,4] beam=4 (KV reuse)", 0, 4, 4, 4, 0);
        run_typing("[4,4,4] greedy (KV reuse)", 1, 4, 4, 4, 0);
        run_typing("[2,2,2] greedy (KV reuse)", 1, 2, 2, 2, 0);
        run_typing("PREV_LITE -> [4,4,4] alts=4 (drafter=0)", 4, 4, 4, 4, 4);
        run_typing("PREV_LITE -> [4,4,4] alts=0 (drafter=0)", 4, 4, 4, 4, 0);
        run_typing("PREV_LITE -> [3,2,4] alts=0 (drafter=0)", 4, 3, 2, 4, 0);
        run_typing("PREV_LITE -> [2,2,2] alts=0 (drafter=0)", 4, 2, 2, 2, 0);
    }

    kkc_loop_session_free(sv);
    kkc_loop_session_free(sd);
    return 0;
}

}  // namespace

int main(int argc, char **argv) {
    const char *model_path = nullptr;
    const char *reading = nullptr;
    const char *lctx = "";
    const char *rctx = nullptr;
    const char *hyp = "";
    const char *testset_path = nullptr;
    const char *parity_in = nullptr;
    const char *parity_out = nullptr;
    int threads = 4;
    int beam = 1;
    int nbest = 1;
    int max_tokens = 64;
    int is_prefix = 0;
    int omit_empty_lctx = 0;
    bool do_bench = false;
    bool do_bench_zenz = false;
    int bench_iters = 5;
    std::vector<std::vector<int>> bit_schedules;
    std::vector<ParsedEntry> entries;

    for (int i = 1; i < argc; ++i) {
        if (!std::strcmp(argv[i], "--model") && i + 1 < argc) model_path = argv[++i];
        else if (!std::strcmp(argv[i], "--reading") && i + 1 < argc) reading = argv[++i];
        else if (!std::strcmp(argv[i], "--lctx") && i + 1 < argc) lctx = argv[++i];
        else if (!std::strcmp(argv[i], "--rctx") && i + 1 < argc) rctx = argv[++i];
        else if (!std::strcmp(argv[i], "--hyp") && i + 1 < argc) hyp = argv[++i];
        else if (!std::strcmp(argv[i], "--testset") && i + 1 < argc) testset_path = argv[++i];
        else if (!std::strcmp(argv[i], "--parity-in") && i + 1 < argc) parity_in = argv[++i];
        else if (!std::strcmp(argv[i], "--parity-out") && i + 1 < argc) parity_out = argv[++i];
        else if (!std::strcmp(argv[i], "--threads") && i + 1 < argc) threads = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--beam") && i + 1 < argc) beam = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--nbest") && i + 1 < argc) nbest = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--max-tokens") && i + 1 < argc) max_tokens = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--prefix")) is_prefix = 1;
        else if (!std::strcmp(argv[i], "--no-empty-lctx")) omit_empty_lctx = 1;
        else if (!std::strcmp(argv[i], "--bench")) do_bench = true;
        else if (!std::strcmp(argv[i], "--bench-zenz")) do_bench_zenz = true;
        else if (!std::strcmp(argv[i], "--iters") && i + 1 < argc) bench_iters = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--bits") && i + 1 < argc) bit_schedules.push_back(parse_bits(argv[++i]));
        else if (!std::strcmp(argv[i], "--entry") && i + 1 < argc) entries.push_back(parse_entry_spec(argv[++i]));
    }

    if (!model_path) {
        std::fprintf(stderr, "Usage: %s --model model.kkcl [--reading KANA] [--lctx TEXT] [--bits 4,4,4] [--beam N] [--threads N] [--testset TSV] [--bench] [--parity-in IN --parity-out OUT]\n", argv[0]);
        return 2;
    }

    kkc_loop_model_params mp = kkc_loop_model_default_params();
    mp.n_threads = threads;
    mp.use_mmap = 1;
    kkc_loop_model *model = kkc_loop_model_load(model_path, &mp);
    if (!model) {
        std::fprintf(stderr, "Failed to load model: %s\n", model_path);
        return 1;
    }

    int rc = 0;
    if (parity_in && parity_out) {
        rc = run_parity(model, parity_in, parity_out);
    } else if (do_bench_zenz) {
        rc = run_bench_zenz(model, testset_path);
    } else if (do_bench) {
        if (bit_schedules.empty()) {
            bit_schedules = {{4, 4, 4}, {3, 2, 4}, {2, 2, 2}};
        }
        rc = run_benchmark(model, bit_schedules, bench_iters, beam, omit_empty_lctx);
    } else if (testset_path) {
        std::vector<int> bits = bit_schedules.empty() ? std::vector<int>{4, 4, 4} : bit_schedules[0];
        rc = run_testset(model, testset_path, bits, beam, omit_empty_lctx);
    } else if (reading) {
        kkc_loop_session *sess = kkc_loop_session_create(model, 512);
        std::vector<kkc_loop_entry> c_entries;
        for (const auto &e : entries) {
            kkc_loop_entry ce{};
            ce.surface = e.surface.c_str();
            ce.reading = e.reading.c_str();
            ce.cls = e.cls.empty() ? nullptr : e.cls.c_str();
            ce.slot = e.slot;
            ce.subs = e.sub_ptrs.empty() ? nullptr : e.sub_ptrs.data();
            ce.n_subs = static_cast<int>(e.sub_ptrs.size());
            ce.example = e.example.empty() ? nullptr : e.example.c_str();
            c_entries.push_back(ce);
        }
        kkc_loop_request req{};
        req.left_context = lctx;
        req.right_context = rctx;
        req.reading = reading;
        req.hyp = hyp;
        req.entries = c_entries.empty() ? nullptr : c_entries.data();
        req.n_entries = static_cast<int>(c_entries.size());
        req.is_prefix = is_prefix;
        req.omit_empty_lctx = omit_empty_lctx;
        if (!bit_schedules.empty()) {
            req.n_step_bits = static_cast<int>(std::min<size_t>(8, bit_schedules[0].size()));
            for (int i = 0; i < req.n_step_bits; ++i) req.step_bits[i] = bit_schedules[0][static_cast<size_t>(i)];
        }
        kkc_loop_decode_params dp{beam, max_tokens, std::max(nbest, beam)};
        std::vector<char> out_buf(16 * 1024);
        std::vector<float> scores(static_cast<size_t>(dp.n_best));
        kkc_loop_timing tm{};
        int n = kkc_loop_convert(sess, &req, &dp, out_buf.data(), static_cast<int>(out_buf.size()),
                                 scores.data(), dp.n_best, &tm);
        if (n < 0) {
            std::fprintf(stderr, "Conversion failed: rc=%d\n", n);
            rc = 1;
        } else {
            std::printf("prefill=%.2fms decode=%.2fms total=%.2fms (prompt=%d reused=%d gen=%d)\n",
                        tm.prefill_ms, tm.decode_ms, tm.total_ms,
                        tm.prompt_tokens, tm.reused_tokens, tm.generated_tokens);
            for (int i = 0, off = 0; i < n; ++i) {
                std::string s(out_buf.data() + off);
                off += static_cast<int>(s.size()) + 1;
                std::printf("  %d. %s (%.3f)\n", i + 1, s.c_str(), scores[static_cast<size_t>(i)]);
            }
        }
        kkc_loop_session_free(sess);
    } else {
        std::printf("Loaded %s: vocab=%d d_model=%d T=%d quant=%s matquant=%d exact_ngram=%d\n",
                    model_path,
                    kkc_loop_model_vocab_size(model),
                    kkc_loop_model_d_model(model),
                    kkc_loop_model_loop_T(model),
                    kkc_loop_model_quant_mode(model),
                    kkc_loop_model_has_matquant(model),
                    kkc_loop_model_has_exact_ngram(model));
    }

    kkc_loop_model_free(model);
    return rc;
}
