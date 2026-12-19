#pragma once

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

// Persistent low-latency thread pool (spin-wait + condvar fallback) for parallel matmuls.
class ThreadPool {
public:
    explicit ThreadPool(int n_threads);
    ~ThreadPool();

    ThreadPool(const ThreadPool &) = delete;
    ThreadPool &operator=(const ThreadPool &) = delete;

    int num_threads() const { return n_threads_; }

    // Runs fn(tid, start, end) partitioning [0, total) across n_threads_ in chunks of grain.
    template <typename Fn>
    void parallel_for(size_t total, size_t grain, Fn &&fn) {
        if (n_threads_ <= 1 || total <= grain) {
            fn(0, 0, total);
            return;
        }
        const size_t n_chunks = (total + grain - 1) / grain;
        const int active = static_cast<int>(std::min<size_t>(n_chunks, static_cast<size_t>(n_threads_)));
        if (active <= 1) {
            fn(0, 0, total);
            return;
        }
        auto thunk = [&](int tid) {
            const size_t start = (total * static_cast<size_t>(tid)) / static_cast<size_t>(active);
            const size_t end = (total * static_cast<size_t>(tid + 1)) / static_cast<size_t>(active);
            if (start < end) fn(tid, start, end);
        };
        dispatch(active, thunk);
    }

private:
    void dispatch(int active, const std::function<void(int)> &task);
    void worker_loop(int tid);

    int n_threads_;
    std::vector<std::thread> workers_;
    std::mutex mtx_;
    std::condition_variable cv_start_;
    std::atomic<bool> stop_{false};
    std::atomic<uint64_t> epoch_{0};
    std::atomic<int> active_workers_{0};
    std::atomic<int> remaining_{0};
    std::atomic<int> sleeping_{0};
    const std::function<void(int)> *current_task_ = nullptr;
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
