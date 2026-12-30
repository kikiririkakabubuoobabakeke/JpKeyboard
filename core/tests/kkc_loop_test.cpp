// Unit and integration tests for kkc_loop C++17 CPU inference engine.
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <random>
#include <string>
#include <chrono>
#include <thread>
#include <vector>

#if !defined(_WIN32)
#include <fcntl.h>
#include <unistd.h>
#endif

#include "jpconv_loop_adapter.h"
#include "kkc_loop.h"
#include "kkc_loop_format.h"
#include "kkc_loop_kernels.h"

namespace {

int g_fail = 0;

#define EXPECT_TRUE(cond) do { \
    if (!(cond)) { \
        std::fprintf(stderr, "[FAIL] %s:%d: %s\n", __FILE__, __LINE__, #cond); \
        ++g_fail; \
    } \
} while (0)

#define EXPECT_NEAR(a, b, tol) do { \
    float _a = (a), _b = (b); \
    if (std::fabs(_a - _b) > (tol)) { \
        std::fprintf(stderr, "[FAIL] %s:%d: |%g - %g| = %g > %g\n", __FILE__, __LINE__, _a, _b, std::fabs(_a - _b), (tol)); \
        ++g_fail; \
    } \
} while (0)

uint16_t f32_to_f16(float f) {
    uint32_t x;
    std::memcpy(&x, &f, sizeof(x));
    uint32_t sign = (x >> 16) & 0x8000u;
    int32_t exp = static_cast<int32_t>((x >> 23) & 0xFFu) - 127 + 15;
    uint32_t mant = x & 0x7FFFFFu;
    if (exp <= 0) return static_cast<uint16_t>(sign);
    if (exp >= 31) return static_cast<uint16_t>(sign | 0x7C00u);
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | ((mant + 0x1000u) >> 13));
}

void test_json_parser() {
    const char *src = R"({"a":123,"b":true,"c":"日本語\u3042","arr":[1,2,3],"obj":{"k":"v"}})";
    kkcloop::JsonValue root;
    kkcloop::JsonParser p(src, std::strlen(src));
    EXPECT_TRUE(p.parse(root));
    EXPECT_TRUE(root["a"].as_int() == 123);
    EXPECT_TRUE(root["b"].as_bool() == true);
    EXPECT_TRUE(root["c"].as_str() == "日本語あ");
    EXPECT_TRUE(root["arr"].as_arr().size() == 3);
    EXPECT_TRUE(root["obj"]["k"].as_str() == "v");
    std::printf("[PASS] test_json_parser\n");
}

// 塊の取りこぼし・二重実行がなく、寝ているスレッドがいても終わる
void test_thread_pool() {
    for (int threads : {1, 2, 3, 6}) {
        kkcloop::ThreadPool pool(threads);
        bool ok = true;
        for (int round = 0; round < 20000; ++round) {
            const size_t total = 1 + static_cast<size_t>(round * 37 % 257);
            std::vector<int> hits(total, 0);
            pool.parallel_for(total, 3, [&](int, size_t a, size_t b) {
                for (size_t i = a; i < b; ++i) ++hits[i];
            });
            for (int h : hits) ok = ok && h == 1;
            if (round % 2000 == 0) std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
        EXPECT_TRUE(ok);
    }
    std::printf("[PASS] test_thread_pool\n");
}

void test_quant_kernels() {
    kkcloop::init_kernels();
    kkcloop::ThreadPool pool1(1);
    kkcloop::ThreadPool pool4(4);

    std::mt19937 rng(42);
    std::uniform_real_distribution<float> dist(-0.25f, 0.25f);

    const size_t R = 96;
    const size_t D = 192;  // 3 groups of 64
    const size_t NG = D / 64;
    const int M = 5;

    std::vector<float> x(static_cast<size_t>(M) * D);
    for (float &v : x) v = dist(rng);

    // Build synthetic MATQUANT_BP4 tensor and verify linear_forward matches dequant_row * x for active_bits=2,3,4
    const size_t N = R * NG;
    const size_t off_p3 = (N * 4 + 63) & ~size_t(63);
    const size_t p_stride = (N * 8 + 63) & ~size_t(63);
    std::vector<uint8_t> buf(off_p3 + 4 * p_stride, 0);
    uint16_t *meta = reinterpret_cast<uint16_t *>(buf.data());
    uint64_t *p3 = reinterpret_cast<uint64_t *>(buf.data() + off_p3);
    uint64_t *p2 = reinterpret_cast<uint64_t *>(buf.data() + off_p3 + p_stride);
    uint64_t *p1 = reinterpret_cast<uint64_t *>(buf.data() + off_p3 + 2 * p_stride);
    uint64_t *p0 = reinterpret_cast<uint64_t *>(buf.data() + off_p3 + 3 * p_stride);

    for (size_t idx = 0; idx < N; ++idx) {
        meta[2 * idx] = f32_to_f16(0.015f + 0.005f * static_cast<float>(idx % 5));
        meta[2 * idx + 1] = f32_to_f16(-0.12f);
        uint64_t b3 = 0, b2 = 0, b1 = 0, b0 = 0;
        for (int j = 0; j < 64; ++j) {
            uint32_t q = rng() & 15u;
            if ((q >> 3) & 1u) b3 |= (1ull << j);
            if ((q >> 2) & 1u) b2 |= (1ull << j);
            if ((q >> 1) & 1u) b1 |= (1ull << j);
            if ((q >> 0) & 1u) b0 |= (1ull << j);
        }
        p3[idx] = b3; p2[idx] = b2; p1[idx] = b1; p0[idx] = b0;
    }

    kkcloop::TensorView tv;
    tv.data = buf.data();
    tv.data_bytes = buf.size();
    tv.dtype = kkcloop::KKCL_DTYPE_MATQUANT_BP4;
    tv.ndim = 2;
    tv.shape[0] = R;
    tv.shape[1] = D;
    tv.group_size = 64;

    for (int bits : {2, 3, 4}) {
        std::vector<float> y1(static_cast<size_t>(M) * R);
        std::vector<float> y4(static_cast<size_t>(M) * R);
        kkcloop::linear_forward(pool1, tv, x.data(), M, y1.data(), bits);
        kkcloop::linear_forward(pool4, tv, x.data(), M, y4.data(), bits);

        std::vector<float> row(D);
        for (size_t r = 0; r < R; ++r) {
            kkcloop::dequant_row(tv, r, row.data(), bits);
            for (int m = 0; m < M; ++m) {
                float ref = kkcloop::dot_f32(row.data(), x.data() + static_cast<size_t>(m) * D, static_cast<int>(D));
                // Q8_64 activation quantization has ~0.2% relative error vs exact FP32 dot
                EXPECT_NEAR(y1[static_cast<size_t>(m) * R + r], ref, 1e-2f);
                EXPECT_NEAR(y4[static_cast<size_t>(m) * R + r], y1[static_cast<size_t>(m) * R + r], 1e-5f);
            }
        }
    }

    // 1トークンずつ計算しても、まとめて計算しても同じ値になる（命令の使い分けで丸めが変わらない）
    for (int bits : {2, 3, 4}) {
        std::vector<float> batch(static_cast<size_t>(M) * R), single(R);
        kkcloop::linear_forward(pool1, tv, x.data(), M, batch.data(), bits);
        for (int m = 0; m < M; ++m) {
            kkcloop::linear_forward(pool1, tv, x.data() + static_cast<size_t>(m) * D, 1, single.data(), bits);
            for (size_t r = 0; r < R; ++r) EXPECT_NEAR(single[r], batch[static_cast<size_t>(m) * R + r], 1e-6f);
        }
    }

    // 展開した重みでも、ビット面から読んだときと同じ結果になる
    std::vector<uint8_t> flat(kkcloop::matquant_unpacked_size(tv));
    EXPECT_TRUE(flat.size() == R * D);
    kkcloop::unpack_matquant_bp4(tv, flat.data());
    kkcloop::TensorView uv = tv;
    uv.unpacked = flat.data();
    for (int bits : {2, 3, 4}) {
        for (int m_count : {1, 2, M}) {
            std::vector<float> a(static_cast<size_t>(m_count) * R), b(static_cast<size_t>(m_count) * R);
            kkcloop::linear_forward(pool1, tv, x.data(), m_count, a.data(), bits);
            kkcloop::linear_forward(pool4, uv, x.data(), m_count, b.data(), bits);
            for (size_t i = 0; i < a.size(); ++i) EXPECT_TRUE(a[i] == b[i]);
        }
    }

    // Verify QASYM_4, QASYM_5, QASYM_6 consistency with dequant_row
    for (auto dt : {kkcloop::KKCL_DTYPE_QASYM_4, kkcloop::KKCL_DTYPE_QASYM_5, kkcloop::KKCL_DTYPE_QASYM_6}) {
        size_t gbytes = (dt == kkcloop::KKCL_DTYPE_QASYM_4) ? 36 : (dt == kkcloop::KKCL_DTYPE_QASYM_5 ? 44 : 52);
        std::vector<uint8_t> qb(R * NG * gbytes, 0);
        for (size_t idx = 0; idx < N; ++idx) {
            uint8_t *gp = qb.data() + idx * gbytes;
            uint16_t sc = f32_to_f16(0.01f);
            uint16_t xm = f32_to_f16(-0.15f);
            std::memcpy(gp, &sc, 2);
            std::memcpy(gp + 2, &xm, 2);
            for (size_t k = 4; k < gbytes; ++k) gp[k] = static_cast<uint8_t>(rng() & 0xFFu);
        }
        kkcloop::TensorView qv;
        qv.data = qb.data();
        qv.data_bytes = qb.size();
        qv.dtype = dt;
        qv.ndim = 2;
        qv.shape[0] = R;
        qv.shape[1] = D;
        qv.group_size = 64;

        std::vector<float> y(static_cast<size_t>(M) * R);
        kkcloop::linear_forward(pool4, qv, x.data(), M, y.data());
        std::vector<float> row(D);
        for (size_t r = 0; r < R; ++r) {
            kkcloop::dequant_row(qv, r, row.data());
            for (int m = 0; m < M; ++m) {
                float ref = kkcloop::dot_f32(row.data(), x.data() + static_cast<size_t>(m) * D, static_cast<int>(D));
                EXPECT_NEAR(y[static_cast<size_t>(m) * R + r], ref, 1e-2f);
            }
        }
    }

    // Verify QASYM_6 with group_size=32 (v3 6-bit ng_table row layout: 28B = 4B f16[scale,xmin] + 16B lo_hi + 8B hi2)
    {
        const size_t R32 = 16;
        const size_t D32 = 32;  // 1 group of 32 (exact ng_table dim)
        std::vector<uint8_t> qb(R32 * 28, 0);
        std::vector<float> expected(R32 * D32, 0.0f);
        for (size_t r = 0; r < R32; ++r) {
            uint8_t *gp = qb.data() + r * 28;
            const float sc_f = 0.0125f + 0.002f * static_cast<float>(r % 4);
            const float xm_f = -0.35f + 0.03f * static_cast<float>(r % 5);
            uint16_t sc = f32_to_f16(sc_f);
            uint16_t xm = f32_to_f16(xm_f);
            std::memcpy(gp, &sc, 2);
            std::memcpy(gp + 2, &xm, 2);
            const float sc_q = kkcloop::fp16_to_fp32(sc);
            const float xm_q = kkcloop::fp16_to_fp32(xm);
            uint8_t qvals[32];
            for (int j = 0; j < 32; ++j) {
                qvals[j] = static_cast<uint8_t>(rng() & 63u);
                expected[r * D32 + static_cast<size_t>(j)] = xm_q + static_cast<float>(qvals[j]) * sc_q;
            }
            // Pack low 4 bits into gp[4..19]
            for (int j = 0; j < 16; ++j) {
                gp[4 + j] = static_cast<uint8_t>((qvals[j] & 0xFu) | ((qvals[j + 16] & 0xFu) << 4));
            }
            // Pack high 2 bits into gp[20..27] (4 values per byte: j, j+8, j+16, j+24)
            for (int j = 0; j < 8; ++j) {
                uint8_t b = static_cast<uint8_t>(
                    ((qvals[j] >> 4) & 3u) |
                    (((qvals[j + 8] >> 4) & 3u) << 2) |
                    (((qvals[j + 16] >> 4) & 3u) << 4) |
                    (((qvals[j + 24] >> 4) & 3u) << 6));
                gp[20 + j] = b;
            }
        }
        kkcloop::TensorView tv32;
        tv32.data = qb.data();
        tv32.data_bytes = qb.size();
        tv32.dtype = kkcloop::KKCL_DTYPE_QASYM_6;
        tv32.ndim = 2;
        tv32.shape[0] = R32;
        tv32.shape[1] = D32;
        tv32.group_size = 32;
        std::vector<float> got(D32);
        for (size_t r = 0; r < R32; ++r) {
            kkcloop::dequant_row(tv32, r, got.data());
            for (size_t j = 0; j < D32; ++j) {
                EXPECT_NEAR(got[j], expected[r * D32 + j], 1e-6f);
            }
        }
    }
    std::printf("[PASS] test_quant_kernels (MATQUANT_BP4 2/3/4b, Q4, Q5, Q6 g64/g32, 1 vs 4 threads)\n");
}

void test_model_integration(const char *model_path) {
    kkc_loop_model_params mp = kkc_loop_model_default_params();
    mp.n_threads = 4;
    kkc_loop_model *m = kkc_loop_model_load(model_path, &mp);
    EXPECT_TRUE(m != nullptr);
    if (!m) return;

    kkc_loop_session *s_reuse = kkc_loop_session_create(m, 512);
    kkc_loop_session *s_fresh = kkc_loop_session_create(m, 512);
    EXPECT_TRUE(s_reuse && s_fresh);

    // 1. Verify prefix KV reuse gives EXACT same output & score as fresh computation!
    const char *seq[] = {"きょうはいしゃ", "きょうはいしゃに", "きょうはいしゃにいく"};
    char buf1[4096], buf2[4096];
    float sc1[16], sc2[16];
    for (int k = 0; k < 3; ++k) {
        kkc_loop_request req{};
        req.left_context = "歯が痛いので、";
        req.reading = seq[k];
        req.is_prefix = (k < 2) ? 1 : 0;
        req.step_bits[0] = 4; req.step_bits[1] = 4; req.step_bits[2] = 4;
        req.n_step_bits = 3;
        req.reuse_prefix_kv = 1;

        kkc_loop_decode_params dp{1, 32, 1};
        kkc_loop_timing t1{}, t2{};
        int n1 = kkc_loop_convert(s_reuse, &req, &dp, buf1, sizeof(buf1), sc1, 1, &t1);

        kkc_loop_session_reset(s_fresh);
        req.reuse_prefix_kv = 0;
        int n2 = kkc_loop_convert(s_fresh, &req, &dp, buf2, sizeof(buf2), sc2, 1, &t2);

        EXPECT_TRUE(n1 == 1 && n2 == 1);
        EXPECT_TRUE(std::string(buf1) == std::string(buf2));
        EXPECT_NEAR(sc1[0], sc2[0], 1e-4f);
        if (k > 0) EXPECT_TRUE(t1.reused_tokens > 0);
    }

    // 2. Verify jpconv_loop_adapter end-to-end (including user dictionary slot & scoring)
    jpconv_loop_params ap = jpconv_loop_default_params();
    ap.n_threads = 4;
    jpconv_loop_engine *eng = jpconv_loop_load(model_path, &ap);
    EXPECT_TRUE(eng != nullptr);
    if (eng) {
        jpconv_conditions cond{};
        cond.left_context = "新しいスマホの";
        const char *subs[] = {"端末", "製品"};
        kkc_loop_entry ent{};
        ent.surface = "Zorblax9";
        ent.reading = "ぞーぶらっくすないん";
        ent.cls = "製品";
        ent.slot = 2;
        ent.subs = subs;
        ent.n_subs = 2;
        ent.example = "Zorblax9を買った";

        kkc_loop_timing tm{};
        int n = jpconv_loop_generate(eng, &cond, "ぞーぶらっくすないんをかった", nullptr, &ent, 1, nullptr, 0,
                                     0, 2, 32, buf1, sizeof(buf1), sc1, 4, &tm);
        EXPECT_TRUE(n >= 1);
        std::printf("  adapter entry test: %s (score=%.2f, %.1fms)\n", buf1, sc1[0], tm.total_ms);

        const char *cands[] = {"今日歯医者に行く", "今日は医者に行く"};
        jpconv_conditions c2{};
        c2.left_context = "歯が痛いので、";
        float scores[2] = {}, scores_repeat[2] = {};
        int src = jpconv_loop_score(eng, &c2, "きょうはいしゃにいく", nullptr, nullptr, 0, cands, 2, scores);
        int src2 = jpconv_loop_score(eng, &c2, "きょうはいしゃにいく", nullptr, nullptr, 0, cands, 2, scores_repeat);
        EXPECT_TRUE(src == KKC_LOOP_OK && src2 == KKC_LOOP_OK);
        EXPECT_TRUE(std::isfinite(scores[0]) && scores[0] < 0.0f);
        EXPECT_TRUE(std::isfinite(scores[1]) && scores[1] < 0.0f);
        EXPECT_NEAR(scores[0], scores_repeat[0], 1e-4f);
        EXPECT_NEAR(scores[1], scores_repeat[1], 1e-4f);
        std::printf("  adapter score test: 歯医者=%.2f vs 医者=%.2f\n", scores[0], scores[1]);

        // Verify v3 adapter refine with <hyp> + diverse dictionary N-best drafts
        const char *dict_nbest[] = {"背景", "拝啓", "配景", "はいけい", "ハイケイ"};
        jpconv_conditions c_empty{};
        kkc_loop_refine_timing rtm{};
        int nref = jpconv_loop_refine(eng, &c_empty, "はいけい", "背景", nullptr, 0, nullptr, 0,
                                      dict_nbest, 5, 0, 4, 32, buf1, sizeof(buf1), sc1, 8, &rtm);
        EXPECT_TRUE(nref >= 2);
        std::printf("  adapter hyp+refine test: top1=%s (%.2f, cands=%d, %.1fms)\n",
                    buf1, sc1[0], nref, rtm.total_ms);

        jpconv_loop_free(eng);
    }

    kkc_loop_session_free(s_reuse);
    kkc_loop_session_free(s_fresh);

    // 3. Verify FP16 KV cache produces identical decoded output & close score vs FP32 KV (greedy + beam=2)
    {
        kkc_loop_session *s_f32 = kkc_loop_session_create_ex(m, 512, 0);
        kkc_loop_session *s_f16 = kkc_loop_session_create_ex(m, 512, 1);
        EXPECT_TRUE(s_f32 && s_f16);
        kkc_loop_request req{};
        req.left_context = "歯が痛いので、";
        req.reading = "きょうはいしゃにいく";
        req.step_bits[0] = 4; req.step_bits[1] = 4; req.step_bits[2] = 4;
        req.n_step_bits = 3;
        kkc_loop_decode_params dp{2, 32, 2};
        int n32 = kkc_loop_convert(s_f32, &req, &dp, buf1, sizeof(buf1), sc1, 2, nullptr);
        int n16 = kkc_loop_convert(s_f16, &req, &dp, buf2, sizeof(buf2), sc2, 2, nullptr);
        EXPECT_TRUE(n32 >= 1 && n16 >= 1);
        EXPECT_TRUE(std::string(buf1) == std::string(buf2));
        // 活性を8ビットに丸めるので、KV のわずかな差でも点数は 0.1 近く揺れることがある（文字列の一致は上で見ている）
        EXPECT_NEAR(sc1[0], sc2[0], 0.1f);
        std::printf("  FP16 KV test: %s (f32=%.3f vs f16=%.3f)\n", buf2, sc1[0], sc2[0]);
        kkc_loop_session_free(s_f32);
        kkc_loop_session_free(s_f16);
    }

    // 4. Verify kkc_loop_refine speculative draft-and-verify matches exact [4,4,4] verifier & scores!
    {
        kkc_loop_session *sv = kkc_loop_session_create_ex(m, 512, 1);
        kkc_loop_session *sd = kkc_loop_session_create_ex(m, 512, 1);
        kkc_loop_session *sg = kkc_loop_session_create_ex(m, 512, 1);
        EXPECT_TRUE(sv && sd && sg);

        kkc_loop_request req{};
        req.left_context = "歯が痛いので、";
        req.reading = "きょうはいしゃにいく";
        req.step_bits[0] = 4; req.step_bits[1] = 4; req.step_bits[2] = 4;
        req.n_step_bits = 3;
        req.reuse_prefix_kv = 1;

        kkc_loop_decode_params dp{1, 32, 1};
        int ng = kkc_loop_convert(sg, &req, &dp, buf1, sizeof(buf1), sc1, 1, nullptr);
        EXPECT_TRUE(ng == 1);

        // Speculative self-draft [2,2,2] -> verify [4,4,4] (alts=0: MUST be bit-exact top-1 match with greedy!)
        kkc_loop_refine_params rp = kkc_loop_refine_default_params();
        rp.n_alternatives = 0;
        kkc_loop_refine_timing rt{};
        int nr0 = kkc_loop_refine(sv, sd, &req, nullptr, 0, &rp, buf2, sizeof(buf2), sc2, 4, &rt);
        EXPECT_TRUE(nr0 == 1);
        EXPECT_TRUE(std::string(buf1) == std::string(buf2));
        EXPECT_NEAR(sc1[0], sc2[0], 1e-3f);

        // Speculative refine with an intentionally wrong external draft + alts=4 -> verifier corrects it!
        const char *bad_drafts[] = {"強廃車に行く", "今日歯医者に行く"};
        rp.n_alternatives = 4;
        int nr1 = kkc_loop_refine(sv, sd, &req, bad_drafts, 2, &rp, buf2, sizeof(buf2), sc2, 8, &rt);
        EXPECT_TRUE(nr1 >= 2);
        std::vector<const char *> ptrs;
        for (int i = 0, off = 0; i < nr1; ++i) {
            ptrs.push_back(buf2 + off);
            off += static_cast<int>(std::strlen(buf2 + off)) + 1;
        }
        std::vector<float> ref_sc(static_cast<size_t>(nr1));
        int src = kkc_loop_score(sg, &req, ptrs.data(), nr1, ref_sc.data());
        EXPECT_TRUE(src == KKC_LOOP_OK);
        for (int i = 0; i < nr1; ++i) {
            EXPECT_NEAR(sc2[i], ref_sc[static_cast<size_t>(i)], 1e-3f);
        }
        std::printf("  refine test: top1=%s (%.3f, ref=%.3f, cands=%d, accepted=%d/%d, total=%.1fms)\n",
                    ptrs[0], sc2[0], ref_sc[0], nr1, rt.draft_tokens_accepted, rt.total_output_tokens, rt.total_ms);

        // 4b. 候補をまとめて木で計算しても1つずつの採点と一致し、文脈の空きが足りず分けて計算しても結果が変わらない
        {
            char wbuf[4096], tbuf[4096];
            float wsc[16], tsc[16];
            const char *many[] = {"今日歯医者に行く", "今日は医者に行く", "京は医者に行く", "今日歯医者に逝く",
                                  "きょうはいしゃにいく", "キョウハイシャニイク"};
            kkc_loop_refine_timing wide{};
            const int nw = kkc_loop_refine(sg, nullptr, &req, many, 6, &rp, wbuf, sizeof(wbuf), wsc, 16, &wide);
            EXPECT_TRUE(nw >= 6);
            std::vector<std::string> texts;
            for (int i = 0, off = 0; i < nw; ++i) {
                texts.emplace_back(wbuf + off);
                off += static_cast<int>(texts.back().size()) + 1;
            }
            std::vector<const char *> tp;
            for (const auto &t : texts) tp.push_back(t.c_str());
            std::vector<float> one(texts.size());
            EXPECT_TRUE(kkc_loop_score(sv, &req, tp.data(), nw, one.data()) == KKC_LOOP_OK);
            for (int i = 0; i < nw; ++i) EXPECT_NEAR(wsc[i], one[static_cast<size_t>(i)], 1e-3f);

            kkc_loop_session *tight = kkc_loop_session_create_ex(m, wide.prompt_tokens + 14, 1);
            kkc_loop_refine_params trp = rp;
            trp.max_tokens = 14;
            kkc_loop_refine_timing narrow{};
            const int nt = kkc_loop_refine(tight, nullptr, &req, many, 6, &trp, tbuf, sizeof(tbuf), tsc, 16, &narrow);
            EXPECT_TRUE(nt == nw);
            EXPECT_TRUE(narrow.verify_tokens_fed > wide.verify_tokens_fed);
            for (int i = 0, off = 0; i < std::min(nt, nw); ++i) {
                EXPECT_TRUE(texts[static_cast<size_t>(i)] == tbuf + off);
                EXPECT_NEAR(wsc[i], tsc[i], 1e-3f);
                off += static_cast<int>(std::strlen(tbuf + off)) + 1;
            }
            std::printf("  tree refine test: cands=%d, fed=%d (tight ctx: %d)\n", nw, wide.verify_tokens_fed, narrow.verify_tokens_fed);
            kkc_loop_session_free(tight);
        }

        // 5. Verify v3 features: unprompted punctuation suppression, <hyp> prompt & KV reuse,
        //    shared-KV dict N-best reranking, and reading-filtered <ent>
        {
            auto has_forbidden_punct = [](const std::string &s) {
                return s.find("。") != std::string::npos || s.find("、") != std::string::npos ||
                       s.find("！") != std::string::npos || s.find("？") != std::string::npos ||
                       s.find('!') != std::string::npos || s.find('?') != std::string::npos;
            };
            // 5a. Punctuation suppression: reading without punct must forbid punct in convert + refine (incl. punct drafts!)
            kkc_loop_request preq{};
            preq.reading = "はいけい";
            preq.hyp = "背景";
            preq.step_bits[0] = 4; preq.step_bits[1] = 4; preq.step_bits[2] = 4;
            preq.n_step_bits = 3;
            preq.reuse_prefix_kv = 1;
            preq.allow_unprompted_punct = 0;

            kkc_loop_decode_params bdp{4, 32, 4};
            char pbuf1[4096], pbuf2[4096];
            float psc1[8], psc2[12];
            int npb = kkc_loop_convert(sg, &preq, &bdp, pbuf1, sizeof(pbuf1), psc1, 4, nullptr);
            EXPECT_TRUE(npb >= 1);
            for (int i = 0, off = 0; i < npb; ++i) {
                std::string cand(pbuf1 + off);
                EXPECT_TRUE(!has_forbidden_punct(cand));
                off += static_cast<int>(cand.size()) + 1;
            }

            // Refine with drafts containing spurious punctuation ("背景。", "はいけい、") + clean dict N-best
            const char *mixed_drafts[] = {"背景。", "背景", "拝啓", "はいけい、", "はいけい", "ハイケイ"};
            kkc_loop_refine_params rpv3 = kkc_loop_refine_default_params();
            rpv3.n_alternatives = 4;
            int npr = kkc_loop_refine(sv, sd, &preq, mixed_drafts, 6, &rpv3, pbuf2, sizeof(pbuf2), psc2, 12, &rt);
            EXPECT_TRUE(npr >= 3);
            bool saw_haikei1 = false, saw_haikei2 = false;
            std::vector<const char *> v3_ptrs;
            for (int i = 0, off = 0; i < npr; ++i) {
                std::string cand(pbuf2 + off);
                EXPECT_TRUE(!has_forbidden_punct(cand));
                if (cand == "背景") saw_haikei1 = true;
                if (cand == "拝啓") saw_haikei2 = true;
                v3_ptrs.push_back(pbuf2 + off);
                off += static_cast<int>(cand.size()) + 1;
            }
            EXPECT_TRUE(saw_haikei1 && saw_haikei2);
            const std::string v3_top1(v3_ptrs[0]);
            // Scores from refine must match kkc_loop_score (both batched AND 1-by-1 single-candidate)!
            std::vector<float> v3_ref(static_cast<size_t>(npr));
            EXPECT_TRUE(kkc_loop_score(sg, &preq, v3_ptrs.data(), npr, v3_ref.data()) == KKC_LOOP_OK);
            for (int i = 0; i < npr; ++i) {
                EXPECT_NEAR(psc2[i], v3_ref[static_cast<size_t>(i)], 1e-3f);
                float single_sc = 0.0f;
                EXPECT_TRUE(kkc_loop_score(sg, &preq, &v3_ptrs[static_cast<size_t>(i)], 1, &single_sc) == KKC_LOOP_OK);
                EXPECT_NEAR(v3_ref[static_cast<size_t>(i)], single_sc, 1e-3f);
            }

            // 5b. Punctuation explicitly present in reading IS allowed!
            kkc_loop_request preq_dot = preq;
            preq_dot.reading = "はいけい。";
            preq_dot.hyp = "背景。";
            const char *dot_drafts[] = {"背景。", "拝啓。"};
            int npd = kkc_loop_refine(sv, sd, &preq_dot, dot_drafts, 2, &rpv3, pbuf2, sizeof(pbuf2), psc2, 8, &rt);
            EXPECT_TRUE(npd >= 1);
            bool saw_dot = false;
            for (int i = 0, off = 0; i < npd; ++i) {
                std::string cand(pbuf2 + off);
                if (cand.find("。") != std::string::npos) saw_dot = true;
                off += static_cast<int>(cand.size()) + 1;
            }
            EXPECT_TRUE(saw_dot);
            std::printf("  v3 punct-mask + hyp + shared-KV rerank test: clean_cands=%d (top1=%s), dot_allowed=%d\n",
                        npr, v3_top1.c_str(), saw_dot ? 1 : 0);

            // 5c. Reading-filtered <ent>: 6 entries, only 1 matches substring, 1 matches composing prefix
            kkc_loop_entry ents[6]{};
            ents[0] = {"Zorblax9", "ぞーぶらっくすないん", "製品", 0, nullptr, 0, nullptr};
            ents[1] = {"佐々木太郎", "ささきたろう", "人名", 1, nullptr, 0, nullptr};
            ents[2] = {"京都大学", "きょうとだいがく", "組織", 2, nullptr, 0, nullptr};
            ents[3] = {"山田花子", "やまだはなこ", "人名", 3, nullptr, 0, nullptr};
            ents[4] = {"大阪駅", "おおさかえき", "地名", 4, nullptr, 0, nullptr};
            ents[5] = {"新幹線", "しんかんせん", "名詞", 5, nullptr, 0, nullptr};

            kkc_loop_request ereq{};
            ereq.reading = "ぞーぶらっくすないんをきょうと";
            ereq.entries = ents;
            ereq.n_entries = 6;
            ereq.step_bits[0] = 4; ereq.step_bits[1] = 4; ereq.step_bits[2] = 4;
            ereq.n_step_bits = 3;
            ereq.reuse_prefix_kv = 0;

            kkc_loop_decode_params gdp{1, 32, 1};
            kkc_loop_timing t_unfilt{}, t_filt_final{}, t_filt_prefix{};

            ereq.filter_entries_by_reading = 0;
            ereq.is_prefix = 0;
            EXPECT_TRUE(kkc_loop_convert(sg, &ereq, &gdp, pbuf1, sizeof(pbuf1), psc1, 1, &t_unfilt) == 1);

            ereq.filter_entries_by_reading = 1;
            ereq.is_prefix = 0;  // Only ents[0] ("ぞーぶらっくすないん") matches substring!
            EXPECT_TRUE(kkc_loop_convert(sg, &ereq, &gdp, pbuf2, sizeof(pbuf2), psc2, 1, &t_filt_final) == 1);

            ereq.filter_entries_by_reading = 1;
            ereq.is_prefix = 1;  // Both ents[0] (substring) AND ents[2] ("きょうと" prefix of "きょうとだいがく") match!
            EXPECT_TRUE(kkc_loop_convert(sg, &ereq, &gdp, pbuf1, sizeof(pbuf1), psc1, 1, &t_filt_prefix) == 1);

            EXPECT_TRUE(t_filt_final.prompt_tokens < t_filt_prefix.prompt_tokens);
            EXPECT_TRUE(t_filt_prefix.prompt_tokens < t_unfilt.prompt_tokens);
            std::printf("  v3 reading-filter <ent> test: prompt_tokens unfilt=%d > prefix=%d > final=%d (out=%s)\n",
                        t_unfilt.prompt_tokens, t_filt_prefix.prompt_tokens, t_filt_final.prompt_tokens, pbuf2);
        }

        kkc_loop_session_free(sv);
        kkc_loop_session_free(sd);
        kkc_loop_session_free(sg);
    }

    // 3b. Verify <rctx> (right_context) protocol: empty string matches NULL (0 extra tokens),
    //     non-empty right_context appends <reserved_4> + right_context tokens in KKC_SEG_LCTX
    {
        kkc_loop_session *sr = kkc_loop_session_create(m, 512);
        kkc_loop_request r_null{};
        r_null.left_context = "";
        r_null.right_context = nullptr;
        r_null.reading = "いがい";
        r_null.step_bits[0] = 4; r_null.step_bits[1] = 4; r_null.step_bits[2] = 4;
        r_null.n_step_bits = 3;
        kkc_loop_decode_params dp{1, 24, 1};
        char ob_null[256], ob_empty[256], ob_rc1[256], ob_rc2[256];
        float s_null[1], s_empty[1], s_rc1[1], s_rc2[1];
        kkc_loop_timing t_null{}, t_empty{}, t_rc1{}, t_rc2{};
        int n0 = kkc_loop_convert(sr, &r_null, &dp, ob_null, sizeof(ob_null), s_null, 1, &t_null);
        EXPECT_TRUE(n0 >= 1);

        kkc_loop_session_reset(sr);
        kkc_loop_request r_empty = r_null;
        r_empty.right_context = "";
        int n1 = kkc_loop_convert(sr, &r_empty, &dp, ob_empty, sizeof(ob_empty), s_empty, 1, &t_empty);
        EXPECT_TRUE(n1 >= 1);
        EXPECT_TRUE(t_null.prompt_tokens == t_empty.prompt_tokens);
        EXPECT_TRUE(std::string(ob_null) == std::string(ob_empty));
        EXPECT_NEAR(s_null[0], s_empty[0], 1e-4f);

        kkc_loop_session_reset(sr);
        kkc_loop_request r_c1 = r_null;
        r_c1.right_context = "の選択肢";
        int n2 = kkc_loop_convert(sr, &r_c1, &dp, ob_rc1, sizeof(ob_rc1), s_rc1, 1, &t_rc1);
        EXPECT_TRUE(n2 >= 1);
        EXPECT_TRUE(t_rc1.prompt_tokens > t_null.prompt_tokens);

        kkc_loop_session_reset(sr);
        kkc_loop_request r_c2 = r_null;
        r_c2.right_context = "な結果";
        int n3 = kkc_loop_convert(sr, &r_c2, &dp, ob_rc2, sizeof(ob_rc2), s_rc2, 1, &t_rc2);
        EXPECT_TRUE(n3 >= 1);
        EXPECT_TRUE(t_rc2.prompt_tokens > t_null.prompt_tokens);
        std::printf("  rctx test: none=%s(ptok=%d) | +の選択肢=%s(ptok=%d) | +な結果=%s(ptok=%d)\n",
                    ob_null, t_null.prompt_tokens, ob_rc1, t_rc1.prompt_tokens, ob_rc2, t_rc2.prompt_tokens);

        // 3c. Verify omit_empty_lctx: reduces prompt_tokens by 1 when left_context is empty,
        //     unchanged when left_context is non-empty
        kkc_loop_session_reset(sr);
        kkc_loop_request r_omit = r_null;
        r_omit.omit_empty_lctx = 1;
        char ob_omit[256];
        float s_omit[1];
        kkc_loop_timing t_omit{};
        int n4 = kkc_loop_convert(sr, &r_omit, &dp, ob_omit, sizeof(ob_omit), s_omit, 1, &t_omit);
        EXPECT_TRUE(n4 >= 1);
        EXPECT_TRUE(t_omit.prompt_tokens == t_null.prompt_tokens - 1);

        kkc_loop_session_reset(sr);
        kkc_loop_request r_lctx0 = r_null;
        r_lctx0.left_context = "それ";
        r_lctx0.omit_empty_lctx = 0;
        kkc_loop_timing t_l0{}, t_l1{};
        int n5 = kkc_loop_convert(sr, &r_lctx0, &dp, ob_omit, sizeof(ob_omit), s_omit, 1, &t_l0);
        EXPECT_TRUE(n5 >= 1);
        kkc_loop_session_reset(sr);
        kkc_loop_request r_lctx1 = r_lctx0;
        r_lctx1.omit_empty_lctx = 1;
        int n6 = kkc_loop_convert(sr, &r_lctx1, &dp, ob_omit, sizeof(ob_omit), s_omit, 1, &t_l1);
        EXPECT_TRUE(n6 >= 1);
        EXPECT_TRUE(t_l0.prompt_tokens == t_l1.prompt_tokens);
        std::printf("  omit_empty_lctx test: empty(0->%d, 1->%d) non-empty(0->%d, 1->%d)\n",
                    t_null.prompt_tokens, t_omit.prompt_tokens, t_l0.prompt_tokens, t_l1.prompt_tokens);
        kkc_loop_session_free(sr);
    }

    // 3b. Symbols outside the vocabulary ("・", "「", "『") are byte tokens. They must not use up the length limit, which cut
    //     the sentence short ("しごとでしられる…" -> "仕事で知"), and refine must never return broken UTF-8
    {
        kkc_loop_session *sb = kkc_loop_session_create_ex(m, 512, 1);
        const char *readings[] = {
            "しごとでしられるりっく・るーびんをぷろでゅーさーにむかえたあるばむ「",
            "のどうろ・きどうへいようきょうにかけなおされた",
            "をちかってじょうまえをかけるばしょがよういされており、おおいがわてつどうではこのじょうまえ・かぎをはんばいして",
        };
        for (const char *reading : readings) {
            kkc_loop_request req{};
            req.reading = reading;
            req.omit_empty_lctx = 1;
            req.step_bits[0] = 4; req.step_bits[1] = 4; req.step_bits[2] = 4;
            req.n_step_bits = 3;
            kkc_loop_refine_params rp = kkc_loop_refine_default_params();
            rp.max_tokens = 200;
            rp.n_alternatives = 4;
            char ob[8192];
            float s_ob[16];
            const int nb = kkc_loop_refine(sb, nullptr, &req, nullptr, 0, &rp, ob, sizeof(ob), s_ob, 16, nullptr);
            EXPECT_TRUE(nb >= 1);
            const auto chars = [](const std::string &s) {
                size_t c = 0;
                for (unsigned char ch : s) c += (ch & 0xC0) != 0x80;
                return c;
            };
            if (nb >= 1) {
                std::printf("  byte-token refine: %s\n", ob);
                EXPECT_TRUE(chars(ob) * 2 > chars(reading));
            }
            const char *p = ob;
            for (int i = 0; i < nb; ++i) {
                const std::string text = p;
                p += text.size() + 1;
                for (size_t k = 0; k < text.size();) {
                    const unsigned char c = static_cast<unsigned char>(text[k]);
                    const size_t len = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
                    EXPECT_TRUE((c & 0xC0) != 0x80 && k + len <= text.size());
                    for (size_t j = 1; j < len && k + j < text.size(); ++j) {
                        EXPECT_TRUE((static_cast<unsigned char>(text[k + j]) & 0xC0) == 0x80);
                    }
                    k += len;
                }
            }
        }
        kkc_loop_session_free(sb);
    }

#if !defined(_WIN32)
    // 4. Verify kkc_loop_model_load_fd with non-page-aligned offset (simulating Android APK AssetFileDescriptor)
    {
        std::ifstream fin(model_path, std::ios::binary | std::ios::ate);
        EXPECT_TRUE(static_cast<bool>(fin));
        const int64_t orig_len = static_cast<int64_t>(fin.tellg());
        fin.seekg(0, std::ios::beg);
        std::vector<char> raw(static_cast<size_t>(orig_len));
        fin.read(raw.data(), orig_len);

        const int64_t pad_off = 12345;  // intentionally misaligned vs both 4 KB and 16 KB pages
        const char *tmp_path = "/tmp/kkc_loop_load_fd_test.bin";
        {
            std::ofstream fout(tmp_path, std::ios::binary);
            std::vector<char> zeros(static_cast<size_t>(pad_off), 0x5A);
            fout.write(zeros.data(), pad_off);
            fout.write(raw.data(), orig_len);
            fout.write(zeros.data(), 1024);
        }
        int fd = open(tmp_path, O_RDONLY);
        EXPECT_TRUE(fd >= 0);
        kkc_loop_model *m_fd = kkc_loop_model_load_fd(fd, pad_off, orig_len, &mp);
        close(fd);  // Caller closes fd immediately; mmap must remain valid!
        std::remove(tmp_path);

        EXPECT_TRUE(m_fd != nullptr);
        if (m_fd) {
            kkc_loop_session *s_fd = kkc_loop_session_create_ex(m_fd, 512, 1);
            kkc_loop_request req{};
            req.left_context = "歯が痛いので、";
            req.reading = "きょうはいしゃにいく";
            req.step_bits[0] = 4; req.step_bits[1] = 4; req.step_bits[2] = 4;
            req.n_step_bits = 3;
            kkc_loop_decode_params dp{2, 32, 2};
            int nfd = kkc_loop_convert(s_fd, &req, &dp, buf2, sizeof(buf2), sc2, 2, nullptr);
            EXPECT_TRUE(nfd >= 1);
            EXPECT_TRUE(std::string(buf1) == std::string(buf2));
            EXPECT_NEAR(sc1[0], sc2[0], 0.02f);
            std::printf("  load_fd (offset=%lld) test: %s (score=%.3f)\n",
                        static_cast<long long>(pad_off), buf2, sc2[0]);
            kkc_loop_session_free(s_fd);
            kkc_loop_model_free(m_fd);
        }
    }
#endif

    kkc_loop_model_free(m);
    std::printf("[PASS] test_model_integration (%s)\n", model_path);
}

}  // namespace

int main(int argc, char **argv) {
    test_json_parser();
    test_thread_pool();
    test_quant_kernels();
    if (argc >= 2) {
        test_model_integration(argv[1]);
    }
    if (g_fail > 0) {
        std::fprintf(stderr, "FAILED: %d assertions failed\n", g_fail);
        return 1;
    }
    std::printf("ALL TESTS PASSED!\n");
    return 0;
}
