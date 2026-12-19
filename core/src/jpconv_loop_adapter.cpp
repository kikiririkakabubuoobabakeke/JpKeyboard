#include "jpconv_loop_adapter.h"

#include <algorithm>
#include <cstring>
#include <mutex>

struct jpconv_loop_engine {
    kkc_loop_model *model = nullptr;
    kkc_loop_session *session = nullptr;
    jpconv_loop_params params{};
    std::mutex mu;
};

extern "C" {

jpconv_loop_params jpconv_loop_default_params(void) {
    jpconv_loop_params p{};
    p.n_threads = 4;
    p.max_ctx = 512;
    p.use_mmap = 1;
    p.fp16_kv = 1;
    // Ultra-fast 2-bit loop for incremental prefix typing; full 4-bit for final conversion
    p.prefix_bits[0] = 2; p.prefix_bits[1] = 2; p.prefix_bits[2] = 2;
    p.n_prefix_bits = 3;
    p.final_bits[0] = 4; p.final_bits[1] = 4; p.final_bits[2] = 4;
    p.n_final_bits = 3;
    return p;
}

static jpconv_loop_engine *wrap_loaded_model(kkc_loop_model *m, const jpconv_loop_params &cfg) {
    if (!m) return nullptr;
    kkc_loop_session *s = kkc_loop_session_create_ex(m, cfg.max_ctx > 0 ? cfg.max_ctx : 512, cfg.fp16_kv);
    if (!s) {
        kkc_loop_model_free(m);
        return nullptr;
    }
    auto *eng = new jpconv_loop_engine();
    eng->model = m;
    eng->session = s;
    eng->params = cfg;
    return eng;
}

jpconv_loop_engine *jpconv_loop_load(const char *kkcl_path, const jpconv_loop_params *params) {
    jpconv_loop_params cfg = params ? *params : jpconv_loop_default_params();
    kkc_loop_model_params mp = kkc_loop_model_default_params();
    mp.n_threads = cfg.n_threads > 0 ? cfg.n_threads : 4;
    mp.use_mmap = cfg.use_mmap;
    return wrap_loaded_model(kkc_loop_model_load(kkcl_path, &mp), cfg);
}

jpconv_loop_engine *jpconv_loop_load_fd(int fd, int64_t offset, int64_t length, const jpconv_loop_params *params) {
    jpconv_loop_params cfg = params ? *params : jpconv_loop_default_params();
    kkc_loop_model_params mp = kkc_loop_model_default_params();
    mp.n_threads = cfg.n_threads > 0 ? cfg.n_threads : 4;
    mp.use_mmap = cfg.use_mmap;
    return wrap_loaded_model(kkc_loop_model_load_fd(fd, offset, length, &mp), cfg);
}

void jpconv_loop_free(jpconv_loop_engine *engine) {
    if (!engine) return;
    kkc_loop_cancel(engine->model);
    {
        std::lock_guard<std::mutex> lk(engine->mu);
        kkc_loop_session_free(engine->session);
        kkc_loop_model_free(engine->model);
    }
    delete engine;
}

void jpconv_loop_cancel(jpconv_loop_engine *engine) {
    if (engine && engine->model) kkc_loop_cancel(engine->model);
}

void jpconv_loop_reset_context(jpconv_loop_engine *engine) {
    if (!engine) return;
    std::lock_guard<std::mutex> lk(engine->mu);
    kkc_loop_session_reset(engine->session);
}

int jpconv_loop_generate(jpconv_loop_engine *engine,
                         const jpconv_conditions *cond,
                         const char *reading,
                         const kkc_loop_entry *entries, int n_entries,
                         const kkc_loop_soft_char *soft_chars, int n_soft_chars,
                         int is_prefix,
                         int beam_size,
                         int max_tokens,
                         char *out, int out_size,
                         float *scores, int max_candidates,
                         kkc_loop_timing *timing_out) {
    if (!engine || !reading) return KKC_LOOP_ERR_INVALID;
    std::lock_guard<std::mutex> lk(engine->mu);

    kkc_loop_request req{};
    req.left_context = (cond && cond->left_context) ? cond->left_context : "";
    req.reading = reading;
    req.entries = entries;
    req.n_entries = n_entries;
    req.soft_chars = soft_chars;
    req.n_soft_chars = n_soft_chars;
    req.is_prefix = is_prefix ? 1 : 0;
    req.reuse_prefix_kv = 1;
    req.reuse_kv_across_bits = 0;

    if (is_prefix && engine->params.n_prefix_bits > 0) {
        req.n_step_bits = std::min(8, engine->params.n_prefix_bits);
        std::memcpy(req.step_bits, engine->params.prefix_bits, static_cast<size_t>(req.n_step_bits) * sizeof(int));
    } else if (!is_prefix && engine->params.n_final_bits > 0) {
        req.n_step_bits = std::min(8, engine->params.n_final_bits);
        std::memcpy(req.step_bits, engine->params.final_bits, static_cast<size_t>(req.n_step_bits) * sizeof(int));
    }

    kkc_loop_decode_params dp = kkc_loop_decode_default_params();
    dp.beam_size = beam_size > 0 ? beam_size : 1;
    dp.max_tokens = max_tokens > 0 ? max_tokens : 64;
    dp.n_best = max_candidates > 0 ? max_candidates : 1;

    return kkc_loop_convert(engine->session, &req, &dp, out, out_size, scores, max_candidates, timing_out);
}

int jpconv_loop_score(jpconv_loop_engine *engine,
                      const jpconv_conditions *cond,
                      const char *reading,
                      const kkc_loop_entry *entries, int n_entries,
                      const char *const *candidates, int n_candidates,
                      float *scores) {
    if (!engine || !reading) return KKC_LOOP_ERR_INVALID;
    std::lock_guard<std::mutex> lk(engine->mu);

    kkc_loop_request req{};
    req.left_context = (cond && cond->left_context) ? cond->left_context : "";
    req.reading = reading;
    req.entries = entries;
    req.n_entries = n_entries;
    req.is_prefix = 0;
    req.reuse_prefix_kv = 1;
    if (engine->params.n_final_bits > 0) {
        req.n_step_bits = std::min(8, engine->params.n_final_bits);
        std::memcpy(req.step_bits, engine->params.final_bits, static_cast<size_t>(req.n_step_bits) * sizeof(int));
    }
    return kkc_loop_score(engine->session, &req, candidates, n_candidates, scores);
}

}  // extern "C"
