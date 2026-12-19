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

int run_testset(kkc_loop_model *model, const char *set_path, const std::vector<int> &bits, int beam) {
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

        kkc_loop_session_reset(sess);
        kkc_loop_request req{};
        req.left_context = lctx.c_str();
        req.reading = reading.c_str();
        req.is_prefix = 0;
        req.reuse_prefix_kv = 0;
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

int run_benchmark(kkc_loop_model *model, const std::vector<std::vector<int>> &schedules, int iters, int beam) {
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

}  // namespace

int main(int argc, char **argv) {
    const char *model_path = nullptr;
    const char *reading = nullptr;
    const char *lctx = "";
    const char *hyp = "";
    const char *testset_path = nullptr;
    const char *parity_in = nullptr;
    const char *parity_out = nullptr;
    int threads = 4;
    int beam = 1;
    int nbest = 1;
    int max_tokens = 64;
    int is_prefix = 0;
    bool do_bench = false;
    int bench_iters = 5;
    std::vector<std::vector<int>> bit_schedules;
    std::vector<ParsedEntry> entries;

    for (int i = 1; i < argc; ++i) {
        if (!std::strcmp(argv[i], "--model") && i + 1 < argc) model_path = argv[++i];
        else if (!std::strcmp(argv[i], "--reading") && i + 1 < argc) reading = argv[++i];
        else if (!std::strcmp(argv[i], "--lctx") && i + 1 < argc) lctx = argv[++i];
        else if (!std::strcmp(argv[i], "--hyp") && i + 1 < argc) hyp = argv[++i];
        else if (!std::strcmp(argv[i], "--testset") && i + 1 < argc) testset_path = argv[++i];
        else if (!std::strcmp(argv[i], "--parity-in") && i + 1 < argc) parity_in = argv[++i];
        else if (!std::strcmp(argv[i], "--parity-out") && i + 1 < argc) parity_out = argv[++i];
        else if (!std::strcmp(argv[i], "--threads") && i + 1 < argc) threads = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--beam") && i + 1 < argc) beam = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--nbest") && i + 1 < argc) nbest = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--max-tokens") && i + 1 < argc) max_tokens = std::atoi(argv[++i]);
        else if (!std::strcmp(argv[i], "--prefix")) is_prefix = 1;
        else if (!std::strcmp(argv[i], "--bench")) do_bench = true;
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
    } else if (do_bench) {
        if (bit_schedules.empty()) {
            bit_schedules = {{4, 4, 4}, {3, 2, 4}, {2, 2, 2}};
        }
        rc = run_benchmark(model, bit_schedules, bench_iters, beam);
    } else if (testset_path) {
        std::vector<int> bits = bit_schedules.empty() ? std::vector<int>{4, 4, 4} : bit_schedules[0];
        rc = run_testset(model, testset_path, bits, beam);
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
        req.reading = reading;
        req.hyp = hyp;
        req.entries = c_entries.empty() ? nullptr : c_entries.data();
        req.n_entries = static_cast<int>(c_entries.size());
        req.is_prefix = is_prefix;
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
