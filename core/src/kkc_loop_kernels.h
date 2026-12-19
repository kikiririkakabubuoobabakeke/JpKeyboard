#pragma once

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

#include "kkc_loop_format.h"

namespace kkcloop {

struct TensorView {
    const uint8_t *data = nullptr;
    size_t data_bytes = 0;
    KkclDtype dtype = KKCL_DTYPE_F32;
    uint32_t ndim = 0;
    uint64_t shape[4] = {0, 0, 0, 0};
    uint32_t group_size = 0;
    // MATQUANT_BP4 の4ビット値を1要素1バイトに展開したもの（[rows * groups * 64]）。なければビット面から読む
    const uint8_t *unpacked = nullptr;

    bool valid() const { return data != nullptr; }
    size_t rows() const { return ndim >= 1 ? static_cast<size_t>(shape[0]) : 0; }
    size_t cols() const { return ndim >= 2 ? static_cast<size_t>(shape[1]) : 0; }
};

// 行列積を分担するスレッド。仕事を小さな塊に分け、手の空いたスレッドから取っていく。
// 速さの違うコアが混ざっていても遅いコアを待たずに済み、まだ起きていないスレッドがあっても呼び出し側だけで進む。
// 同時に dispatch できるのは1スレッドだけ（モデルの infer_mutex で守る）。
class ThreadPool {
public:
    explicit ThreadPool(int n_threads);
    ~ThreadPool();

    ThreadPool(const ThreadPool &) = delete;
    ThreadPool &operator=(const ThreadPool &) = delete;

    int num_threads() const { return n_threads_; }

    // fn(chunk, start, end) を [0, total) の塊ごとに呼ぶ。塊の大きさは grain 以上。
    template <typename Fn>
    void parallel_for(size_t total, size_t grain, Fn &&fn) {
        if (total == 0) return;
        const size_t g = grain > 0 ? grain : 1;
        const size_t chunks = std::min(total / g, static_cast<size_t>(n_threads_) * kChunksPerThread);
        if (n_threads_ <= 1 || chunks <= 1) {
            fn(0, 0, total);
            return;
        }
        auto thunk = [&](int c) {
            const size_t i = static_cast<size_t>(c);
            fn(c, total * i / chunks, total * (i + 1) / chunks);
        };
        dispatch(static_cast<int>(chunks), thunk);
    }

private:
    static constexpr size_t kChunksPerThread = 4;

    void dispatch(int n_chunks, const std::function<void(int)> &task);
    void worker_loop();
    // いまの仕事の塊を、なくなるまで取って実行する。戻り値は最後に見た仕事の番号
    uint32_t run_chunks();

    int n_threads_;
    std::vector<std::thread> workers_;
    std::mutex mtx_;
    std::condition_variable cv_start_;
    std::atomic<bool> stop_{false};
    // 上位32ビット：仕事の番号、次の16ビット：次に取る塊、下位16ビット：塊の数。
    // 塊を取る CAS が成功した時点で、その仕事（task_）は塊が終わるまで生きている
    std::atomic<uint64_t> state_{0};
    std::atomic<int> done_{0};
    std::atomic<int> sleeping_{0};
    const std::function<void(int)> *task_ = nullptr;
};

// Initialize FP16 lookup table (idempotent, thread-safe)
void init_kernels();

// Fast FP16 <-> FP32 scalar & vector conversions
float fp16_to_fp32(uint16_t h);
uint16_t fp32_to_fp16(float f);
void fp32_to_fp16_vec(const float *src, uint16_t *dst, int n);
float dot_f32_f16(const float *a_f32, const uint16_t *b_f16, int n);
void axpy_f32_f16(float *dst_f32, const uint16_t *src_f16, float scale, int n);

// Dequantize a single row [cols] of a 2D TensorView (F32, F16, QASYM_4/5/6/8, MATQUANT_BP4) into out[cols]
void dequant_row(const TensorView &w, size_t row, float *out, int active_bits = 4);

// ビット面を毎回組み立てるより、展開した値を読むほうが速い CPU か（ARM64）
bool matquant_prefers_unpacked();
// 展開後のバイト数。MATQUANT_BP4（G=64）でなければ 0
size_t matquant_unpacked_size(const TensorView &w);
// 4枚のビット面を1要素1バイト（0..15）に展開する。2・3ビットで使うときは下位ビットを落として読む
void unpack_matquant_bp4(const TensorView &w, uint8_t *out);

// Dense linear layer: Y[M, R] = X[M, D] @ W[R, D]^T
// Supports F32, F16, QASYM_4/5/6/8, and MATQUANT_BP4 (with active_bits in {2, 3, 4}).
void linear_forward(ThreadPool &pool,
                    const TensorView &w,
                    const float *x,
                    int M,
                    float *y,
                    int active_bits = 4);

// RMSNorm: out[i] = x[i] * inv_rms * (weight[i] + (delta ? delta[i] : 0))
void rms_norm_vec(const float *x, const float *weight, const float *delta, float eps, int d, float *out);

// Dot product of two float32 vectors
float dot_f32(const float *a, const float *b, int n);

// SwiGLU activation: out[i] = silu(a[i]) * b[i]
void swiglu_vec(const float *a, const float *b, int n, float *out);

// In-place scaled vector accumulate: dst[i] += scale * src[i]
void axpy_f32(float *dst, const float *src, float scale, int n);

}  // namespace kkcloop
