#include "kkc_loop_kernels.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#if defined(__AVX512F__) || defined(__AVX2__) || defined(__SSE2__)
#include <immintrin.h>
#endif

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define KKC_USE_NEON 1
#endif

namespace kkcloop {

namespace {

alignas(64) float g_f16_lut[65536];
std::once_flag g_init_flag;

#if defined(__AVX2__) && !defined(__AVX512F__)
// 256-entry 8-float mask lookup table (8 KB, fits in L1D) for branchless AVX2 bit-plane dot products
alignas(64) uint32_t g_avx2_mask8[256][8];
#endif

#if defined(KKC_USE_NEON)
// 16-entry 4-float mask lookup table (256 bytes, hot in L1D) for branchless ARM64 NEON bit-plane dot products
alignas(64) uint32_t g_neon_mask4[16][4];
#endif

float fp16_to_fp32_slow(uint16_t h) {
    uint32_t sign = static_cast<uint32_t>(h >> 15) << 31;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x3FFu;
    uint32_t bits = 0;
    if (exp == 0) {
        if (mant == 0) {
            bits = sign;
        } else {
            exp = 127 - 14;
            while ((mant & 0x400u) == 0) {
                mant <<= 1;
                --exp;
            }
            mant &= 0x3FFu;
            bits = sign | (exp << 23) | (mant << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7F800000u | (mant << 13);
    } else {
        bits = sign | ((exp + (127 - 15)) << 23) | (mant << 13);
    }
    float f = 0.0f;
    std::memcpy(&f, &bits, sizeof(f));
    return f;
}

inline void cpu_relax() {
#if defined(__x86_64__) || defined(_M_X64)
    _mm_pause();
#elif defined(__aarch64__) || defined(__arm__)
    asm volatile("yield" ::: "memory");
#endif
}

inline size_t align_up(size_t n, size_t a = kKkclAlign) {
    return (n + a - 1) & ~(a - 1);
}

inline uint16_t load_u16(const uint8_t *p) {
    uint16_t v;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

inline uint64_t load_u64(const uint8_t *p) {
    uint64_t v;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

#if defined(__AVX2__) && !defined(__AVX512F__)
inline float hsum256_ps(__m256 v) {
    __m128 lo = _mm256_castps256_ps128(v);
    __m128 hi = _mm256_extractf128_ps(v, 1);
    __m128 s = _mm_add_ps(lo, hi);
    __m128 shuf = _mm_movehdup_ps(s);
    s = _mm_add_ps(s, shuf);
    shuf = _mm_movehl_ps(shuf, s);
    s = _mm_add_ss(s, shuf);
    return _mm_cvtss_f32(s);
}
#endif

#if defined(KKC_USE_NEON)
inline float32x4_t neon_load_f16x4_as_f32(const uint16_t *p) {
#if defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC) || defined(__ARM_FP16_FORMAT_IEEE)
    float16x4_t h = vld1_f16(reinterpret_cast<const __fp16 *>(p));
    return vcvt_f32_f16(h);
#else
    float tmp[4] = {fp16_to_fp32(p[0]), fp16_to_fp32(p[1]), fp16_to_fp32(p[2]), fp16_to_fp32(p[3])};
    return vld1q_f32(tmp);
#endif
}

inline void neon_store_f32x4_as_f16(uint16_t *p, float32x4_t v) {
#if defined(__ARM_FEATURE_FP16_VECTOR_ARITHMETIC) || defined(__ARM_FP16_FORMAT_IEEE)
    float16x4_t h = vcvt_f16_f32(v);
    vst1_f16(reinterpret_cast<__fp16 *>(p), h);
#else
    float tmp[4];
    vst1q_f32(tmp, v);
    for (int i = 0; i < 4; ++i) p[i] = fp32_to_fp16(tmp[i]);
#endif
}

// Helper: dot of 16 uint8 values [0..63] against 16 float32 values using NEON widen + FMA
inline float32x4_t neon_u8x16_dot_f32(uint8x16_t q, const float *x, float32x4_t acc) {
    uint16x8_t q_lo = vmovl_u8(vget_low_u8(q));
    uint16x8_t q_hi = vmovl_u8(vget_high_u8(q));
    acc = vfmaq_f32(acc, vcvtq_f32_u32(vmovl_u16(vget_low_u16(q_lo))), vld1q_f32(x + 0));
    acc = vfmaq_f32(acc, vcvtq_f32_u32(vmovl_u16(vget_high_u16(q_lo))), vld1q_f32(x + 4));
    acc = vfmaq_f32(acc, vcvtq_f32_u32(vmovl_u16(vget_low_u16(q_hi))), vld1q_f32(x + 8));
    acc = vfmaq_f32(acc, vcvtq_f32_u32(vmovl_u16(vget_high_u16(q_hi))), vld1q_f32(x + 12));
    return acc;
}
#endif

}  // namespace

void init_kernels() {
    std::call_once(g_init_flag, [] {
        for (uint32_t i = 0; i < 65536; ++i) {
            g_f16_lut[i] = fp16_to_fp32_slow(static_cast<uint16_t>(i));
        }
#if defined(__AVX2__) && !defined(__AVX512F__)
        for (uint32_t m = 0; m < 256; ++m) {
            for (int b = 0; b < 8; ++b) {
                g_avx2_mask8[m][b] = ((m >> b) & 1u) ? 0xFFFFFFFFu : 0u;
            }
        }
#endif
#if defined(KKC_USE_NEON)
        for (uint32_t m = 0; m < 16; ++m) {
            for (int b = 0; b < 4; ++b) {
                g_neon_mask4[m][b] = ((m >> b) & 1u) ? 0xFFFFFFFFu : 0u;
            }
        }
#endif
    });
}

float fp16_to_fp32(uint16_t h) {
    return g_f16_lut[h];
}

uint16_t fp32_to_fp16(float f) {
    uint32_t x = 0;
    std::memcpy(&x, &f, sizeof(x));
    const uint32_t sign = (x >> 16) & 0x8000u;
    const uint32_t exp = (x >> 23) & 0xFFu;
    const uint32_t mant = x & 0x7FFFFFu;
    if (exp == 0xFFu) {
        return static_cast<uint16_t>(sign | 0x7C00u | (mant ? 0x0200u : 0u));
    }
    int32_t new_exp = static_cast<int32_t>(exp) - 127 + 15;
    if (new_exp >= 31) {
        return static_cast<uint16_t>(sign | 0x7C00u);
    }
    if (new_exp <= 0) {
        if (new_exp < -10) return static_cast<uint16_t>(sign);
        uint32_t m = (mant | 0x800000u) >> (1 - new_exp);
        return static_cast<uint16_t>(sign | ((m + 0x1000u) >> 13));
    }
    // Round to nearest even
    uint32_t rb = (mant + 0x0FFFu + ((mant >> 13) & 1u)) >> 13;
    if (rb == 0x400u) {
        rb = 0;
        ++new_exp;
        if (new_exp >= 31) return static_cast<uint16_t>(sign | 0x7C00u);
    }
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(new_exp) << 10) | rb);
}

void fp32_to_fp16_vec(const float *src, uint16_t *dst, int n) {
    int i = 0;
#if defined(__AVX512F__) && defined(__F16C__)
    for (; i + 16 <= n; i += 16) {
        __m256i vh = _mm512_cvtps_ph(_mm512_loadu_ps(src + i), _MM_FROUND_TO_NEAREST_INT);
        _mm256_storeu_si256(reinterpret_cast<__m256i *>(dst + i), vh);
    }
#elif defined(__AVX2__) && defined(__F16C__)
    for (; i + 8 <= n; i += 8) {
        __m128i vh = _mm256_cvtps_ph(_mm256_loadu_ps(src + i), _MM_FROUND_TO_NEAREST_INT);
        _mm_storeu_si128(reinterpret_cast<__m128i *>(dst + i), vh);
    }
#elif defined(KKC_USE_NEON)
    for (; i + 4 <= n; i += 4) {
        neon_store_f32x4_as_f16(dst + i, vld1q_f32(src + i));
    }
#endif
    for (; i < n; ++i) dst[i] = fp32_to_fp16(src[i]);
}

// ------------------------------------------------------------------ ThreadPool

ThreadPool::ThreadPool(int n_threads)
    : n_threads_(std::max(1, n_threads)) {
    init_kernels();
    workers_.reserve(static_cast<size_t>(n_threads_ - 1));
    for (int t = 1; t < n_threads_; ++t) {
        workers_.emplace_back(&ThreadPool::worker_loop, this, t);
    }
}

ThreadPool::~ThreadPool() {
    stop_.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(mtx_);
        epoch_.fetch_add(1, std::memory_order_release);
    }
    cv_start_.notify_all();
    for (auto &w : workers_) {
        if (w.joinable()) w.join();
    }
}

void ThreadPool::dispatch(int active, const std::function<void(int)> &task) {
#if defined(__ANDROID__)
    constexpr int kMainSpinLimit = 300;
#else
    constexpr int kMainSpinLimit = 2000;
#endif
    current_task_ = &task;
    active_workers_.store(active, std::memory_order_relaxed);
    remaining_.store(active - 1, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(mtx_);
        epoch_.fetch_add(1, std::memory_order_release);
    }
    cv_start_.notify_all();

    // Main thread executes chunk 0
    task(0);

    // Spin briefly until workers finish
    int spins = 0;
    while (remaining_.load(std::memory_order_acquire) > 0) {
        if (++spins < kMainSpinLimit) {
            cpu_relax();
        } else {
            std::this_thread::yield();
        }
    }
    current_task_ = nullptr;
}

void ThreadPool::worker_loop(int tid) {
#if defined(__ANDROID__)
    // Shorter spin on mobile to save battery between IME requests while keeping layer transitions fast
    constexpr int kWorkerSpinLimit = 400;
#else
    constexpr int kWorkerSpinLimit = 4000;
#endif
    uint64_t seen = 0;
    for (;;) {
        int spins = 0;
        while (epoch_.load(std::memory_order_acquire) == seen && !stop_.load(std::memory_order_relaxed)) {
            if (++spins < kWorkerSpinLimit) {
                cpu_relax();
            } else {
                std::unique_lock<std::mutex> lk(mtx_);
                cv_start_.wait(lk, [&] {
                    return epoch_.load(std::memory_order_acquire) != seen || stop_.load(std::memory_order_relaxed);
                });
                break;
            }
        }
        if (stop_.load(std::memory_order_acquire)) return;
        seen = epoch_.load(std::memory_order_acquire);
        const int active = active_workers_.load(std::memory_order_relaxed);
        if (tid < active && current_task_ != nullptr) {
            (*current_task_)(tid);
            remaining_.fetch_sub(1, std::memory_order_release);
        }
    }
}

// ------------------------------------------------------------------ Vector ops

float dot_f32(const float *a, const float *b, int n) {
#if defined(__AVX512F__)
    __m512 acc0 = _mm512_setzero_ps();
    __m512 acc1 = _mm512_setzero_ps();
    int i = 0;
    for (; i + 32 <= n; i += 32) {
        acc0 = _mm512_fmadd_ps(_mm512_loadu_ps(a + i), _mm512_loadu_ps(b + i), acc0);
        acc1 = _mm512_fmadd_ps(_mm512_loadu_ps(a + i + 16), _mm512_loadu_ps(b + i + 16), acc1);
    }
    acc0 = _mm512_add_ps(acc0, acc1);
    for (; i + 16 <= n; i += 16) {
        acc0 = _mm512_fmadd_ps(_mm512_loadu_ps(a + i), _mm512_loadu_ps(b + i), acc0);
    }
    float sum = _mm512_reduce_add_ps(acc0);
    for (; i < n; ++i) sum += a[i] * b[i];
    return sum;
#elif defined(__AVX2__)
    __m256 acc0 = _mm256_setzero_ps();
    __m256 acc1 = _mm256_setzero_ps();
    int i = 0;
    for (; i + 16 <= n; i += 16) {
        acc0 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), _mm256_loadu_ps(b + i), acc0);
        acc1 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i + 8), _mm256_loadu_ps(b + i + 8), acc1);
    }
    acc0 = _mm256_add_ps(acc0, acc1);
    for (; i + 8 <= n; i += 8) {
        acc0 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), _mm256_loadu_ps(b + i), acc0);
    }
    float sum = hsum256_ps(acc0);
    for (; i < n; ++i) sum += a[i] * b[i];
    return sum;
#elif defined(KKC_USE_NEON)
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
        acc1 = vfmaq_f32(acc1, vld1q_f32(a + i + 4), vld1q_f32(b + i + 4));
    }
    acc0 = vaddq_f32(acc0, acc1);
    for (; i + 4 <= n; i += 4) {
        acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), vld1q_f32(b + i));
    }
    float sum = vaddvq_f32(acc0);
    for (; i < n; ++i) sum += a[i] * b[i];
    return sum;
#else
    float sum = 0.0f;
    for (int i = 0; i < n; ++i) sum += a[i] * b[i];
    return sum;
#endif
}

float dot_f32_f16(const float *a, const uint16_t *b, int n) {
    int i = 0;
#if defined(__AVX512F__) && defined(__F16C__)
    __m512 acc0 = _mm512_setzero_ps();
    __m512 acc1 = _mm512_setzero_ps();
    for (; i + 32 <= n; i += 32) {
        __m512 b0 = _mm512_cvtph_ps(_mm256_loadu_si256(reinterpret_cast<const __m256i *>(b + i)));
        __m512 b1 = _mm512_cvtph_ps(_mm256_loadu_si256(reinterpret_cast<const __m256i *>(b + i + 16)));
        acc0 = _mm512_fmadd_ps(_mm512_loadu_ps(a + i), b0, acc0);
        acc1 = _mm512_fmadd_ps(_mm512_loadu_ps(a + i + 16), b1, acc1);
    }
    acc0 = _mm512_add_ps(acc0, acc1);
    for (; i + 16 <= n; i += 16) {
        __m512 b0 = _mm512_cvtph_ps(_mm256_loadu_si256(reinterpret_cast<const __m256i *>(b + i)));
        acc0 = _mm512_fmadd_ps(_mm512_loadu_ps(a + i), b0, acc0);
    }
    float sum = _mm512_reduce_add_ps(acc0);
#elif defined(__AVX2__) && defined(__F16C__)
    __m256 acc0 = _mm256_setzero_ps();
    __m256 acc1 = _mm256_setzero_ps();
    for (; i + 16 <= n; i += 16) {
        __m256 b0 = _mm256_cvtph_ps(_mm_loadu_si128(reinterpret_cast<const __m128i *>(b + i)));
        __m256 b1 = _mm256_cvtph_ps(_mm_loadu_si128(reinterpret_cast<const __m128i *>(b + i + 8)));
        acc0 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), b0, acc0);
        acc1 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i + 8), b1, acc1);
    }
    acc0 = _mm256_add_ps(acc0, acc1);
    for (; i + 8 <= n; i += 8) {
        __m256 b0 = _mm256_cvtph_ps(_mm_loadu_si128(reinterpret_cast<const __m128i *>(b + i)));
        acc0 = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), b0, acc0);
    }
    float sum = hsum256_ps(acc0);
#elif defined(KKC_USE_NEON)
    float32x4_t acc0 = vdupq_n_f32(0.0f);
    float32x4_t acc1 = vdupq_n_f32(0.0f);
    for (; i + 8 <= n; i += 8) {
        acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), neon_load_f16x4_as_f32(b + i));
        acc1 = vfmaq_f32(acc1, vld1q_f32(a + i + 4), neon_load_f16x4_as_f32(b + i + 4));
    }
    acc0 = vaddq_f32(acc0, acc1);
    for (; i + 4 <= n; i += 4) {
        acc0 = vfmaq_f32(acc0, vld1q_f32(a + i), neon_load_f16x4_as_f32(b + i));
    }
    float sum = vaddvq_f32(acc0);
#else
    float sum = 0.0f;
#endif
    for (; i < n; ++i) sum += a[i] * fp16_to_fp32(b[i]);
    return sum;
}

void axpy_f32(float *dst, const float *src, float scale, int n) {
#if defined(__AVX512F__)
    __m512 vs = _mm512_set1_ps(scale);
    int i = 0;
    for (; i + 16 <= n; i += 16) {
        __m512 d = _mm512_loadu_ps(dst + i);
        __m512 s = _mm512_loadu_ps(src + i);
        _mm512_storeu_ps(dst + i, _mm512_fmadd_ps(vs, s, d));
    }
    for (; i < n; ++i) dst[i] += scale * src[i];
#elif defined(__AVX2__)
    __m256 vs = _mm256_set1_ps(scale);
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        __m256 d = _mm256_loadu_ps(dst + i);
        __m256 s = _mm256_loadu_ps(src + i);
        _mm256_storeu_ps(dst + i, _mm256_fmadd_ps(vs, s, d));
    }
    for (; i < n; ++i) dst[i] += scale * src[i];
#elif defined(KKC_USE_NEON)
    int i = 0;
    for (; i + 8 <= n; i += 8) {
        vst1q_f32(dst + i, vfmaq_n_f32(vld1q_f32(dst + i), vld1q_f32(src + i), scale));
        vst1q_f32(dst + i + 4, vfmaq_n_f32(vld1q_f32(dst + i + 4), vld1q_f32(src + i + 4), scale));
    }
    for (; i + 4 <= n; i += 4) {
        vst1q_f32(dst + i, vfmaq_n_f32(vld1q_f32(dst + i), vld1q_f32(src + i), scale));
    }
    for (; i < n; ++i) dst[i] += scale * src[i];
#else
    for (int i = 0; i < n; ++i) dst[i] += scale * src[i];
#endif
}

void axpy_f32_f16(float *dst, const uint16_t *src, float scale, int n) {
    int i = 0;
#if defined(__AVX512F__) && defined(__F16C__)
    __m512 vs = _mm512_set1_ps(scale);
    for (; i + 16 <= n; i += 16) {
        __m512 d = _mm512_loadu_ps(dst + i);
        __m512 s = _mm512_cvtph_ps(_mm256_loadu_si256(reinterpret_cast<const __m256i *>(src + i)));
        _mm512_storeu_ps(dst + i, _mm512_fmadd_ps(vs, s, d));
    }
#elif defined(__AVX2__) && defined(__F16C__)
    __m256 vs = _mm256_set1_ps(scale);
    for (; i + 8 <= n; i += 8) {
        __m256 d = _mm256_loadu_ps(dst + i);
        __m256 s = _mm256_cvtph_ps(_mm_loadu_si128(reinterpret_cast<const __m128i *>(src + i)));
        _mm256_storeu_ps(dst + i, _mm256_fmadd_ps(vs, s, d));
    }
#elif defined(KKC_USE_NEON)
    for (; i + 8 <= n; i += 8) {
        vst1q_f32(dst + i, vfmaq_n_f32(vld1q_f32(dst + i), neon_load_f16x4_as_f32(src + i), scale));
        vst1q_f32(dst + i + 4, vfmaq_n_f32(vld1q_f32(dst + i + 4), neon_load_f16x4_as_f32(src + i + 4), scale));
    }
    for (; i + 4 <= n; i += 4) {
        vst1q_f32(dst + i, vfmaq_n_f32(vld1q_f32(dst + i), neon_load_f16x4_as_f32(src + i), scale));
    }
#endif
    for (; i < n; ++i) dst[i] += scale * fp16_to_fp32(src[i]);
}

void rms_norm_vec(const float *x, const float *weight, const float *delta, float eps, int d, float *out) {
    float ss = dot_f32(x, x, d);
    float inv = 1.0f / std::sqrt(ss / static_cast<float>(d) + eps);
#if defined(__AVX512F__)
    __m512 vinv = _mm512_set1_ps(inv);
    int i = 0;
    if (delta) {
        for (; i + 16 <= d; i += 16) {
            __m512 vx = _mm512_loadu_ps(x + i);
            __m512 vw = _mm512_add_ps(_mm512_loadu_ps(weight + i), _mm512_loadu_ps(delta + i));
            _mm512_storeu_ps(out + i, _mm512_mul_ps(_mm512_mul_ps(vx, vinv), vw));
        }
    } else {
        for (; i + 16 <= d; i += 16) {
            __m512 vx = _mm512_loadu_ps(x + i);
            __m512 vw = _mm512_loadu_ps(weight + i);
            _mm512_storeu_ps(out + i, _mm512_mul_ps(_mm512_mul_ps(vx, vinv), vw));
        }
    }
    for (; i < d; ++i) {
        float w = delta ? (weight[i] + delta[i]) : weight[i];
        out[i] = x[i] * inv * w;
    }
#elif defined(__AVX2__)
    __m256 vinv = _mm256_set1_ps(inv);
    int i = 0;
    if (delta) {
        for (; i + 8 <= d; i += 8) {
            __m256 vx = _mm256_loadu_ps(x + i);
            __m256 vw = _mm256_add_ps(_mm256_loadu_ps(weight + i), _mm256_loadu_ps(delta + i));
            _mm256_storeu_ps(out + i, _mm256_mul_ps(_mm256_mul_ps(vx, vinv), vw));
        }
    } else {
        for (; i + 8 <= d; i += 8) {
            __m256 vx = _mm256_loadu_ps(x + i);
            __m256 vw = _mm256_loadu_ps(weight + i);
            _mm256_storeu_ps(out + i, _mm256_mul_ps(_mm256_mul_ps(vx, vinv), vw));
        }
    }
    for (; i < d; ++i) {
        float w = delta ? (weight[i] + delta[i]) : weight[i];
        out[i] = x[i] * inv * w;
    }
#elif defined(KKC_USE_NEON)
    int i = 0;
    if (delta) {
        for (; i + 4 <= d; i += 4) {
            float32x4_t vx = vmulq_n_f32(vld1q_f32(x + i), inv);
            float32x4_t vw = vaddq_f32(vld1q_f32(weight + i), vld1q_f32(delta + i));
            vst1q_f32(out + i, vmulq_f32(vx, vw));
        }
    } else {
        for (; i + 4 <= d; i += 4) {
            float32x4_t vx = vmulq_n_f32(vld1q_f32(x + i), inv);
            vst1q_f32(out + i, vmulq_f32(vx, vld1q_f32(weight + i)));
        }
    }
    for (; i < d; ++i) {
        float w = delta ? (weight[i] + delta[i]) : weight[i];
        out[i] = x[i] * inv * w;
    }
#else
    for (int i = 0; i < d; ++i) {
        float w = delta ? (weight[i] + delta[i]) : weight[i];
        out[i] = x[i] * inv * w;
    }
#endif
}

void swiglu_vec(const float *a, const float *b, int n, float *out) {
    for (int i = 0; i < n; ++i) {
        float v = a[i];
        float s = v / (1.0f + std::exp(-v));
        out[i] = s * b[i];
    }
}

// ------------------------------------------------------------------ Dequant row (embed / ng_table)

void dequant_row(const TensorView &w, size_t row, float *out, int active_bits) {
    const size_t D = w.cols();
    switch (w.dtype) {
        case KKCL_DTYPE_F32: {
            const float *src = reinterpret_cast<const float *>(w.data) + row * D;
            std::memcpy(out, src, D * sizeof(float));
            return;
        }
        case KKCL_DTYPE_F16: {
            const uint16_t *src = reinterpret_cast<const uint16_t *>(w.data) + row * D;
            size_t i = 0;
#if defined(__AVX512F__) && defined(__F16C__)
            for (; i + 16 <= D; i += 16) {
                __m256i vh = _mm256_loadu_si256(reinterpret_cast<const __m256i *>(src + i));
                _mm512_storeu_ps(out + i, _mm512_cvtph_ps(vh));
            }
#elif defined(__AVX2__) && defined(__F16C__)
            for (; i + 8 <= D; i += 8) {
                __m128i vh = _mm_loadu_si128(reinterpret_cast<const __m128i *>(src + i));
                _mm256_storeu_ps(out + i, _mm256_cvtph_ps(vh));
            }
#elif defined(KKC_USE_NEON)
            for (; i + 4 <= D; i += 4) {
                vst1q_f32(out + i, neon_load_f16x4_as_f32(src + i));
            }
#endif
            for (; i < D; ++i) out[i] = fp16_to_fp32(src[i]);
            return;
        }
        case KKCL_DTYPE_QASYM_8: {
            const size_t G = w.group_size;
            const size_t NG = (D + G - 1) / G;
            const size_t gbytes = 4 + G;
            const uint8_t *rp = w.data + row * NG * gbytes;
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *qs = gp + 4;
                const size_t base = g * G;
                const size_t lim = std::min(G, D - base);
#if defined(__AVX512F__)
                if (lim == 32) {
                    __m512 vsc = _mm512_set1_ps(sc);
                    __m512 vxm = _mm512_set1_ps(xm);
                    __m128i b0 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(qs));
                    __m128i b1 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(qs + 16));
                    __m512 f0 = _mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(b0));
                    __m512 f1 = _mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(b1));
                    _mm512_storeu_ps(out + base, _mm512_fmadd_ps(f0, vsc, vxm));
                    _mm512_storeu_ps(out + base + 16, _mm512_fmadd_ps(f1, vsc, vxm));
                    continue;
                }
#elif defined(KKC_USE_NEON)
                if (lim == 32) {
                    float32x4_t vxm = vdupq_n_f32(xm);
                    for (int blk = 0; blk < 2; ++blk) {
                        uint8x16_t b = vld1q_u8(qs + blk * 16);
                        uint16x8_t lo = vmovl_u8(vget_low_u8(b));
                        uint16x8_t hi = vmovl_u8(vget_high_u8(b));
                        vst1q_f32(out + base + blk * 16 + 0, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_low_u16(lo))), sc));
                        vst1q_f32(out + base + blk * 16 + 4, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_high_u16(lo))), sc));
                        vst1q_f32(out + base + blk * 16 + 8, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_low_u16(hi))), sc));
                        vst1q_f32(out + base + blk * 16 + 12, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_high_u16(hi))), sc));
                    }
                    continue;
                }
#endif
                for (size_t j = 0; j < lim; ++j) {
                    out[base + j] = static_cast<float>(qs[j]) * sc + xm;
                }
            }
            return;
        }
        case KKCL_DTYPE_QASYM_5: {
            const size_t G = 64;
            const size_t NG = (D + G - 1) / G;
            const size_t gbytes = 44;  // 4 + 32 + 8
            const uint8_t *rp = w.data + row * NG * gbytes;
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint64_t hi1 = load_u64(gp + 36);
                const size_t base = g * 64;
                const size_t lim = std::min<size_t>(64, D - base);
                for (size_t j = 0; j < lim; ++j) {
                    uint32_t lo = (j < 32) ? (lh[j] & 0x0Fu) : (lh[j - 32] >> 4);
                    uint32_t q = lo | (static_cast<uint32_t>((hi1 >> j) & 1ull) << 4);
                    out[base + j] = static_cast<float>(q) * sc + xm;
                }
            }
            return;
        }
        case KKCL_DTYPE_QASYM_4: {
            const size_t G = 64;
            const size_t NG = (D + G - 1) / G;
            const size_t gbytes = 36;
            const uint8_t *rp = w.data + row * NG * gbytes;
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const size_t base = g * 64;
                const size_t lim = std::min<size_t>(64, D - base);
                for (size_t j = 0; j < lim; ++j) {
                    uint32_t q = (j < 32) ? (lh[j] & 0x0Fu) : (lh[j - 32] >> 4);
                    out[base + j] = static_cast<float>(q) * sc + xm;
                }
            }
            return;
        }
        case KKCL_DTYPE_QASYM_6: {
            const size_t G = 64;
            const size_t NG = (D + G - 1) / G;
            const size_t gbytes = 52;
            const uint8_t *rp = w.data + row * NG * gbytes;
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint8_t *h2 = gp + 36;
                const size_t base = g * 64;
                const size_t lim = std::min<size_t>(64, D - base);
                for (size_t j = 0; j < lim; ++j) {
                    uint32_t lo = (j < 32) ? (lh[j] & 0x0Fu) : (lh[j - 32] >> 4);
                    uint32_t hi = (h2[j & 15] >> ((j >> 4) * 2)) & 0x03u;
                    uint32_t q = lo | (hi << 4);
                    out[base + j] = static_cast<float>(q) * sc + xm;
                }
            }
            return;
        }
        case KKCL_DTYPE_MATQUANT_BP4: {
            const size_t R = w.rows();
            const size_t NG = (D + 63) / 64;
            const size_t N = R * NG;
            const size_t off_p3 = align_up(N * 4);
            const size_t p_stride = align_up(N * 8);
            const uint16_t *meta = reinterpret_cast<const uint16_t *>(w.data);
            const uint64_t *p3 = reinterpret_cast<const uint64_t *>(w.data + off_p3);
            const uint64_t *p2 = reinterpret_cast<const uint64_t *>(w.data + off_p3 + p_stride);
            const uint64_t *p1 = reinterpret_cast<const uint64_t *>(w.data + off_p3 + 2 * p_stride);
            const uint64_t *p0 = reinterpret_cast<const uint64_t *>(w.data + off_p3 + 3 * p_stride);
            const float mid = (active_bits == 2) ? 1.5f : (active_bits == 3 ? 0.5f : 0.0f);
            for (size_t g = 0; g < NG; ++g) {
                const size_t idx = row * NG + g;
                const float sc = fp16_to_fp32(meta[2 * idx]);
                const float xm = fp16_to_fp32(meta[2 * idx + 1]);
                const uint64_t b3 = p3[idx];
                const uint64_t b2 = p2[idx];
                const uint64_t b1 = (active_bits >= 3) ? p1[idx] : 0ull;
                const uint64_t b0 = (active_bits >= 4) ? p0[idx] : 0ull;
                const size_t base = g * 64;
                const size_t lim = std::min<size_t>(64, D - base);
                for (size_t j = 0; j < lim; ++j) {
                    float q = static_cast<float>(
                        (((b3 >> j) & 1ull) << 3) |
                        (((b2 >> j) & 1ull) << 2) |
                        (((b1 >> j) & 1ull) << 1) |
                        ((b0 >> j) & 1ull)
                    ) + mid;
                    out[base + j] = q * sc + xm;
                }
            }
            return;
        }
        default:
            std::memset(out, 0, D * sizeof(float));
            return;
    }
}

// ------------------------------------------------------------------ Inner-loop GEMV / GEMM kernels

namespace {

void prepare_padded_x_and_sums(const float *x, int M, size_t D, size_t G,
                               std::vector<float> &x_pad_buf,
                               const float *&x_use,
                               size_t &x_stride,
                               std::vector<float> &sx) {
    const size_t NG = (D + G - 1) / G;
    const size_t Dp = NG * G;
    if (Dp == D) {
        x_use = x;
        x_stride = D;
    } else {
        x_pad_buf.assign(static_cast<size_t>(M) * Dp, 0.0f);
        for (int m = 0; m < M; ++m) {
            std::memcpy(x_pad_buf.data() + static_cast<size_t>(m) * Dp, x + static_cast<size_t>(m) * D, D * sizeof(float));
        }
        x_use = x_pad_buf.data();
        x_stride = Dp;
    }
    sx.resize(static_cast<size_t>(M) * NG);
    for (int m = 0; m < M; ++m) {
        const float *xm = x_use + static_cast<size_t>(m) * x_stride;
        float *sm = sx.data() + static_cast<size_t>(m) * NG;
        for (size_t g = 0; g < NG; ++g) {
            const float *xg = xm + g * G;
#if defined(__AVX512F__)
            __m512 s = _mm512_setzero_ps();
            for (size_t j = 0; j < G; j += 16) s = _mm512_add_ps(s, _mm512_loadu_ps(xg + j));
            sm[g] = _mm512_reduce_add_ps(s);
#elif defined(__AVX2__)
            __m256 s = _mm256_setzero_ps();
            for (size_t j = 0; j < G; j += 8) s = _mm256_add_ps(s, _mm256_loadu_ps(xg + j));
            sm[g] = hsum256_ps(s);
#elif defined(KKC_USE_NEON)
            float32x4_t s0 = vdupq_n_f32(0.0f);
            float32x4_t s1 = vdupq_n_f32(0.0f);
            for (size_t j = 0; j < G; j += 8) {
                s0 = vaddq_f32(s0, vld1q_f32(xg + j));
                s1 = vaddq_f32(s1, vld1q_f32(xg + j + 4));
            }
            sm[g] = vaddvq_f32(vaddq_f32(s0, s1));
#else
            float s = 0.0f;
            for (size_t j = 0; j < G; ++j) s += xg[j];
            sm[g] = s;
#endif
        }
    }
}

// ---- F32 ----
void gemm_f32_rows(const float *w, size_t D, size_t r0, size_t r1, const float *x, int M, float *y, size_t R) {
    for (int m = 0; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * D;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            ym[r] = dot_f32(w + r * D, xm, static_cast<int>(D));
        }
    }
}

// ---- F16 ----
void gemm_f16_rows(const uint16_t *w, size_t D, size_t r0, size_t r1, const float *x, int M, float *y, size_t R) {
    for (int m = 0; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * D;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            ym[r] = dot_f32_f16(xm, w + r * D, static_cast<int>(D));
        }
    }
}

// ---- QASYM_4 (G=64) ----
void gemm_q4_rows(const uint8_t *data, size_t NG, size_t r0, size_t r1,
                  const float *x, size_t x_stride, const float *sx, int M, float *y, size_t R) {
    constexpr size_t gbytes = 36;
#if defined(__AVX512F__) || defined(__AVX2__)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
#elif defined(KKC_USE_NEON)
    const uint8x16_t mask0f = vdupq_n_u8(0x0F);
#endif
    for (int m = 0; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * x_stride;
        const float *sm = sx + static_cast<size_t>(m) * NG;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            const uint8_t *rp = data + r * NG * gbytes;
#if defined(__AVX512F__)
            float bias = 0.0f;
            __m512 acc = _mm512_setzero_ps();
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const float *xg = xm + g * 64;
                __m128i b0 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh));
                __m128i b1 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh + 16));
                __m128i lo0 = _mm_and_si128(b0, mask0f);
                __m128i lo1 = _mm_and_si128(b1, mask0f);
                __m128i hi0 = _mm_and_si128(_mm_srli_epi16(b0, 4), mask0f);
                __m128i hi1 = _mm_and_si128(_mm_srli_epi16(b1, 4), mask0f);
                __m512 d = _mm512_mul_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(lo0)), _mm512_loadu_ps(xg));
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(lo1)), _mm512_loadu_ps(xg + 16), d);
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(hi0)), _mm512_loadu_ps(xg + 32), d);
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(hi1)), _mm512_loadu_ps(xg + 48), d);
                acc = _mm512_fmadd_ps(_mm512_set1_ps(sc), d, acc);
                bias += xm_v * sm[g];
            }
            ym[r] = _mm512_reduce_add_ps(acc) + bias;
#elif defined(__AVX2__)
            float bias = 0.0f;
            __m256 acc = _mm256_setzero_ps();
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const float *xg = xm + g * 64;
                __m256 d = _mm256_setzero_ps();
                for (int k = 0; k < 4; ++k) {
                    __m128i b = _mm_loadl_epi64(reinterpret_cast<const __m128i *>(lh + k * 8));
                    __m128i lo = _mm_and_si128(b, mask0f);
                    __m128i hi = _mm_and_si128(_mm_srli_epi16(b, 4), mask0f);
                    d = _mm256_fmadd_ps(_mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(lo)), _mm256_loadu_ps(xg + k * 8), d);
                    d = _mm256_fmadd_ps(_mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(hi)), _mm256_loadu_ps(xg + 32 + k * 8), d);
                }
                acc = _mm256_fmadd_ps(_mm256_set1_ps(sc), d, acc);
                bias += xm_v * sm[g];
            }
            ym[r] = hsum256_ps(acc) + bias;
#elif defined(KKC_USE_NEON)
            float bias = 0.0f;
            float32x4_t acc = vdupq_n_f32(0.0f);
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const float *xg = xm + g * 64;
                uint8x16_t b0 = vld1q_u8(lh);
                uint8x16_t b1 = vld1q_u8(lh + 16);
                float32x4_t d = vdupq_n_f32(0.0f);
                d = neon_u8x16_dot_f32(vandq_u8(b0, mask0f), xg + 0, d);
                d = neon_u8x16_dot_f32(vandq_u8(b1, mask0f), xg + 16, d);
                d = neon_u8x16_dot_f32(vshrq_n_u8(b0, 4), xg + 32, d);
                d = neon_u8x16_dot_f32(vshrq_n_u8(b1, 4), xg + 48, d);
                acc = vfmaq_n_f32(acc, d, sc);
                bias += xm_v * sm[g];
            }
            ym[r] = vaddvq_f32(acc) + bias;
#else
            float sum = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const float *xg = xm + g * 64;
                float gd = 0.0f;
                for (int j = 0; j < 32; ++j) {
                    gd += static_cast<float>(lh[j] & 0x0Fu) * xg[j]
                        + static_cast<float>(lh[j] >> 4) * xg[j + 32];
                }
                sum += sc * gd + xm_v * sm[g];
            }
            ym[r] = sum;
#endif
        }
    }
}

// ---- QASYM_5 (G=64) ----
void gemm_q5_rows(const uint8_t *data, size_t NG, size_t r0, size_t r1,
                  const float *x, size_t x_stride, const float *sx, int M, float *y, size_t R) {
    constexpr size_t gbytes = 44;
#if defined(__AVX512F__)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
    const __m512 v16 = _mm512_set1_ps(16.0f);
#elif defined(__AVX2__)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
    const __m256 v16 = _mm256_set1_ps(16.0f);
#elif defined(KKC_USE_NEON)
    const uint8x16_t mask0f = vdupq_n_u8(0x0F);
#endif
    for (int m = 0; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * x_stride;
        const float *sm = sx + static_cast<size_t>(m) * NG;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            const uint8_t *rp = data + r * NG * gbytes;
#if defined(__AVX512F__)
            float bias = 0.0f;
            __m512 acc = _mm512_setzero_ps();
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint64_t hi1 = load_u64(gp + 36);
                const float *xg = xm + g * 64;
                __m512 x0 = _mm512_loadu_ps(xg);
                __m512 x1 = _mm512_loadu_ps(xg + 16);
                __m512 x2 = _mm512_loadu_ps(xg + 32);
                __m512 x3 = _mm512_loadu_ps(xg + 48);

                __m128i b0 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh));
                __m128i b1 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh + 16));
                __m128i lo0 = _mm_and_si128(b0, mask0f);
                __m128i lo1 = _mm_and_si128(b1, mask0f);
                __m128i hi0 = _mm_and_si128(_mm_srli_epi16(b0, 4), mask0f);
                __m128i hi1v = _mm_and_si128(_mm_srli_epi16(b1, 4), mask0f);

                __m512 d = _mm512_mul_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(lo0)), x0);
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(lo1)), x1, d);
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(hi0)), x2, d);
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(hi1v)), x3, d);

                __m512 s4 = _mm512_maskz_mov_ps(static_cast<__mmask16>(hi1), x0);
                s4 = _mm512_mask_add_ps(s4, static_cast<__mmask16>(hi1 >> 16), s4, x1);
                s4 = _mm512_mask_add_ps(s4, static_cast<__mmask16>(hi1 >> 32), s4, x2);
                s4 = _mm512_mask_add_ps(s4, static_cast<__mmask16>(hi1 >> 48), s4, x3);

                d = _mm512_fmadd_ps(v16, s4, d);
                acc = _mm512_fmadd_ps(_mm512_set1_ps(sc), d, acc);
                bias += xm_v * sm[g];
            }
            ym[r] = _mm512_reduce_add_ps(acc) + bias;
#elif defined(__AVX2__)
            float bias = 0.0f;
            __m256 acc = _mm256_setzero_ps();
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint8_t *hb = gp + 36;
                const float *xg = xm + g * 64;
                __m256 d = _mm256_setzero_ps();
                __m256 s4 = _mm256_setzero_ps();
                for (int k = 0; k < 4; ++k) {
                    __m256 xlo = _mm256_loadu_ps(xg + k * 8);
                    __m256 xhi = _mm256_loadu_ps(xg + 32 + k * 8);
                    __m128i b = _mm_loadl_epi64(reinterpret_cast<const __m128i *>(lh + k * 8));
                    __m128i lo = _mm_and_si128(b, mask0f);
                    __m128i hi = _mm_and_si128(_mm_srli_epi16(b, 4), mask0f);
                    d = _mm256_fmadd_ps(_mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(lo)), xlo, d);
                    d = _mm256_fmadd_ps(_mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(hi)), xhi, d);
                    __m256 mlo = _mm256_load_ps(reinterpret_cast<const float *>(g_avx2_mask8[hb[k]]));
                    __m256 mhi = _mm256_load_ps(reinterpret_cast<const float *>(g_avx2_mask8[hb[k + 4]]));
                    s4 = _mm256_add_ps(s4, _mm256_and_ps(xlo, mlo));
                    s4 = _mm256_add_ps(s4, _mm256_and_ps(xhi, mhi));
                }
                d = _mm256_fmadd_ps(v16, s4, d);
                acc = _mm256_fmadd_ps(_mm256_set1_ps(sc), d, acc);
                bias += xm_v * sm[g];
            }
            ym[r] = hsum256_ps(acc) + bias;
#elif defined(KKC_USE_NEON)
            float bias = 0.0f;
            float32x4_t acc = vdupq_n_f32(0.0f);
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint64_t hi1 = load_u64(gp + 36);
                const float *xg = xm + g * 64;
                uint8x16_t b0 = vld1q_u8(lh);
                uint8x16_t b1 = vld1q_u8(lh + 16);
                float32x4_t d = vdupq_n_f32(0.0f);
                d = neon_u8x16_dot_f32(vandq_u8(b0, mask0f), xg + 0, d);
                d = neon_u8x16_dot_f32(vandq_u8(b1, mask0f), xg + 16, d);
                d = neon_u8x16_dot_f32(vshrq_n_u8(b0, 4), xg + 32, d);
                d = neon_u8x16_dot_f32(vshrq_n_u8(b1, 4), xg + 48, d);
                float32x4_t s4 = vdupq_n_f32(0.0f);
                for (int k = 0; k < 16; ++k) {
                    uint32x4_t xi = vreinterpretq_u32_f32(vld1q_f32(xg + k * 4));
                    uint32x4_t m4 = vld1q_u32(g_neon_mask4[(hi1 >> (k * 4)) & 0xFu]);
                    s4 = vaddq_f32(s4, vreinterpretq_f32_u32(vandq_u32(xi, m4)));
                }
                d = vfmaq_n_f32(d, s4, 16.0f);
                acc = vfmaq_n_f32(acc, d, sc);
                bias += xm_v * sm[g];
            }
            ym[r] = vaddvq_f32(acc) + bias;
#else
            float sum = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint64_t hi1 = load_u64(gp + 36);
                const float *xg = xm + g * 64;
                float gd = 0.0f;
                for (int j = 0; j < 32; ++j) {
                    uint32_t q0 = (lh[j] & 0x0Fu) | (static_cast<uint32_t>((hi1 >> j) & 1ull) << 4);
                    uint32_t q1 = (lh[j] >> 4) | (static_cast<uint32_t>((hi1 >> (j + 32)) & 1ull) << 4);
                    gd += static_cast<float>(q0) * xg[j] + static_cast<float>(q1) * xg[j + 32];
                }
                sum += sc * gd + xm_v * sm[g];
            }
            ym[r] = sum;
#endif
        }
    }
}

// ---- QASYM_6 (G=64) ----
void gemm_q6_rows(const uint8_t *data, size_t NG, size_t r0, size_t r1,
                  const float *x, size_t x_stride, const float *sx, int M, float *y, size_t R) {
    constexpr size_t gbytes = 52;
#if defined(__AVX512F__) || defined(__AVX2__)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
    const __m128i mask30 = _mm_set1_epi8(0x30);
#elif defined(KKC_USE_NEON)
    const uint8x16_t mask0f = vdupq_n_u8(0x0F);
    const uint8x16_t mask30 = vdupq_n_u8(0x30);
#endif
    for (int m = 0; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * x_stride;
        const float *sm = sx + static_cast<size_t>(m) * NG;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            const uint8_t *rp = data + r * NG * gbytes;
#if defined(__AVX512F__)
            float bias = 0.0f;
            __m512 acc = _mm512_setzero_ps();
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint8_t *h2 = gp + 36;
                const float *xg = xm + g * 64;

                __m128i b0 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh));
                __m128i b1 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh + 16));
                __m128i hv = _mm_loadu_si128(reinterpret_cast<const __m128i *>(h2));

                __m128i q0 = _mm_or_si128(_mm_and_si128(b0, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 4), mask30));
                __m128i q1 = _mm_or_si128(_mm_and_si128(b1, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 2), mask30));
                __m128i q2 = _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b0, 4), mask0f), _mm_and_si128(hv, mask30));
                __m128i q3 = _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b1, 4), mask0f), _mm_and_si128(_mm_srli_epi16(hv, 2), mask30));

                __m512 d = _mm512_mul_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(q0)), _mm512_loadu_ps(xg));
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(q1)), _mm512_loadu_ps(xg + 16), d);
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(q2)), _mm512_loadu_ps(xg + 32), d);
                d = _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(q3)), _mm512_loadu_ps(xg + 48), d);
                acc = _mm512_fmadd_ps(_mm512_set1_ps(sc), d, acc);
                bias += xm_v * sm[g];
            }
            ym[r] = _mm512_reduce_add_ps(acc) + bias;
#elif defined(__AVX2__)
            float bias = 0.0f;
            __m256 acc = _mm256_setzero_ps();
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint8_t *h2 = gp + 36;
                const float *xg = xm + g * 64;
                __m128i b0 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh));
                __m128i b1 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh + 16));
                __m128i hv = _mm_loadu_si128(reinterpret_cast<const __m128i *>(h2));
                __m128i q[4] = {
                    _mm_or_si128(_mm_and_si128(b0, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 4), mask30)),
                    _mm_or_si128(_mm_and_si128(b1, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 2), mask30)),
                    _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b0, 4), mask0f), _mm_and_si128(hv, mask30)),
                    _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b1, 4), mask0f), _mm_and_si128(_mm_srli_epi16(hv, 2), mask30)),
                };
                __m256 d = _mm256_setzero_ps();
                for (int k = 0; k < 4; ++k) {
                    d = _mm256_fmadd_ps(_mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(q[k])), _mm256_loadu_ps(xg + k * 16), d);
                    __m128i hi8 = _mm_srli_si128(q[k], 8);
                    d = _mm256_fmadd_ps(_mm256_cvtepi32_ps(_mm256_cvtepu8_epi32(hi8)), _mm256_loadu_ps(xg + k * 16 + 8), d);
                }
                acc = _mm256_fmadd_ps(_mm256_set1_ps(sc), d, acc);
                bias += xm_v * sm[g];
            }
            ym[r] = hsum256_ps(acc) + bias;
#elif defined(KKC_USE_NEON)
            float bias = 0.0f;
            float32x4_t acc = vdupq_n_f32(0.0f);
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint8_t *h2 = gp + 36;
                const float *xg = xm + g * 64;

                uint8x16_t b0 = vld1q_u8(lh);
                uint8x16_t b1 = vld1q_u8(lh + 16);
                uint8x16_t hv = vld1q_u8(h2);

                uint8x16_t q0 = vorrq_u8(vandq_u8(b0, mask0f), vandq_u8(vshlq_n_u8(hv, 4), mask30));
                uint8x16_t q1 = vorrq_u8(vandq_u8(b1, mask0f), vandq_u8(vshlq_n_u8(hv, 2), mask30));
                uint8x16_t q2 = vorrq_u8(vshrq_n_u8(b0, 4), vandq_u8(hv, mask30));
                uint8x16_t q3 = vorrq_u8(vshrq_n_u8(b1, 4), vandq_u8(vshrq_n_u8(hv, 2), mask30));

                float32x4_t d = vdupq_n_f32(0.0f);
                d = neon_u8x16_dot_f32(q0, xg + 0, d);
                d = neon_u8x16_dot_f32(q1, xg + 16, d);
                d = neon_u8x16_dot_f32(q2, xg + 32, d);
                d = neon_u8x16_dot_f32(q3, xg + 48, d);
                acc = vfmaq_n_f32(acc, d, sc);
                bias += xm_v * sm[g];
            }
            ym[r] = vaddvq_f32(acc) + bias;
#else
            float sum = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                const uint8_t *gp = rp + g * gbytes;
                const float sc = fp16_to_fp32(load_u16(gp));
                const float xm_v = fp16_to_fp32(load_u16(gp + 2));
                const uint8_t *lh = gp + 4;
                const uint8_t *h2 = gp + 36;
                const float *xg = xm + g * 64;
                float gd = 0.0f;
                for (int j = 0; j < 64; ++j) {
                    uint32_t lo = (j < 32) ? (lh[j] & 0x0Fu) : (lh[j - 32] >> 4);
                    uint32_t hi = (h2[j & 15] >> ((j >> 4) * 2)) & 0x03u;
                    gd += static_cast<float>(lo | (hi << 4)) * xg[j];
                }
                sum += sc * gd + xm_v * sm[g];
            }
            ym[r] = sum;
#endif
        }
    }
}

// ---- MATQUANT_BP4 (G=64, runtime active_bits in {2, 3, 4}, true zero-touch bit-plane slicing!) ----
template <int ACTIVE_BITS>
void gemm_matquant_bp4_rows(const uint8_t *data, size_t R, size_t NG, size_t r0, size_t r1,
                            const float *x, size_t x_stride, const float *sx, int M, float *y) {
    static_assert(ACTIVE_BITS >= 2 && ACTIVE_BITS <= 4, "ACTIVE_BITS must be 2, 3, or 4");
    const size_t N = R * NG;
    const size_t off_p3 = align_up(N * 4);
    const size_t p_stride = align_up(N * 8);
    const uint16_t *meta = reinterpret_cast<const uint16_t *>(data);
    const uint64_t *plane3 = reinterpret_cast<const uint64_t *>(data + off_p3);
    const uint64_t *plane2 = reinterpret_cast<const uint64_t *>(data + off_p3 + p_stride);
    const uint64_t *plane1 = (ACTIVE_BITS >= 3) ? reinterpret_cast<const uint64_t *>(data + off_p3 + 2 * p_stride) : nullptr;
    const uint64_t *plane0 = (ACTIVE_BITS >= 4) ? reinterpret_cast<const uint64_t *>(data + off_p3 + 3 * p_stride) : nullptr;
    constexpr float kMid = (ACTIVE_BITS == 2) ? 1.5f : (ACTIVE_BITS == 3 ? 0.5f : 0.0f);

#if defined(__AVX512F__)
    const __m512 v8 = _mm512_set1_ps(8.0f);
    const __m512 v4 = _mm512_set1_ps(4.0f);
    const __m512 v2 = _mm512_set1_ps(2.0f);

    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const float *xm0 = x + static_cast<size_t>(m + 0) * x_stride;
        const float *xm1 = x + static_cast<size_t>(m + 1) * x_stride;
        const float *xm2 = x + static_cast<size_t>(m + 2) * x_stride;
        const float *xm3 = x + static_cast<size_t>(m + 3) * x_stride;
        const float *sm0 = sx + static_cast<size_t>(m + 0) * NG;
        const float *sm1 = sx + static_cast<size_t>(m + 1) * NG;
        const float *sm2 = sx + static_cast<size_t>(m + 2) * NG;
        const float *sm3 = sx + static_cast<size_t>(m + 3) * NG;
        float *ym0 = y + static_cast<size_t>(m + 0) * R;
        float *ym1 = y + static_cast<size_t>(m + 1) * R;
        float *ym2 = y + static_cast<size_t>(m + 2) * R;
        float *ym3 = y + static_cast<size_t>(m + 3) * R;

        for (size_t r = r0; r < r1; ++r) {
            const size_t rbase = r * NG;
            __m512 acc0 = _mm512_setzero_ps();
            __m512 acc1 = _mm512_setzero_ps();
            __m512 acc2 = _mm512_setzero_ps();
            __m512 acc3 = _mm512_setzero_ps();
            float b0 = 0.0f, b1 = 0.0f, b2 = 0.0f, b3 = 0.0f;

            for (size_t g = 0; g < NG; ++g) {
                const size_t idx = rbase + g;
                const float sc = fp16_to_fp32(meta[2 * idx]);
                const float xm_v = fp16_to_fp32(meta[2 * idx + 1]);
                const float eff_xm = xm_v + kMid * sc;
                const __m512 vsc = _mm512_set1_ps(sc);

                const uint64_t p3 = plane3[idx];
                const uint64_t p2 = plane2[idx];
                const uint64_t p1 = (ACTIVE_BITS >= 3) ? plane1[idx] : 0ull;
                const uint64_t p0 = (ACTIVE_BITS >= 4) ? plane0[idx] : 0ull;

                auto accum_tok = [&](const float *xg, __m512 &acc) {
                    __m512 x0 = _mm512_loadu_ps(xg);
                    __m512 x1 = _mm512_loadu_ps(xg + 16);
                    __m512 x2 = _mm512_loadu_ps(xg + 32);
                    __m512 x3 = _mm512_loadu_ps(xg + 48);

                    __m512 s3 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p3), x0);
                    s3 = _mm512_mask_add_ps(s3, static_cast<__mmask16>(p3 >> 16), s3, x1);
                    s3 = _mm512_mask_add_ps(s3, static_cast<__mmask16>(p3 >> 32), s3, x2);
                    s3 = _mm512_mask_add_ps(s3, static_cast<__mmask16>(p3 >> 48), s3, x3);

                    __m512 s2 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p2), x0);
                    s2 = _mm512_mask_add_ps(s2, static_cast<__mmask16>(p2 >> 16), s2, x1);
                    s2 = _mm512_mask_add_ps(s2, static_cast<__mmask16>(p2 >> 32), s2, x2);
                    s2 = _mm512_mask_add_ps(s2, static_cast<__mmask16>(p2 >> 48), s2, x3);

                    __m512 gs = _mm512_fmadd_ps(v8, s3, _mm512_mul_ps(v4, s2));
                    if constexpr (ACTIVE_BITS >= 3) {
                        __m512 s1 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p1), x0);
                        s1 = _mm512_mask_add_ps(s1, static_cast<__mmask16>(p1 >> 16), s1, x1);
                        s1 = _mm512_mask_add_ps(s1, static_cast<__mmask16>(p1 >> 32), s1, x2);
                        s1 = _mm512_mask_add_ps(s1, static_cast<__mmask16>(p1 >> 48), s1, x3);
                        gs = _mm512_fmadd_ps(v2, s1, gs);
                    }
                    if constexpr (ACTIVE_BITS >= 4) {
                        __m512 s0 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p0), x0);
                        s0 = _mm512_mask_add_ps(s0, static_cast<__mmask16>(p0 >> 16), s0, x1);
                        s0 = _mm512_mask_add_ps(s0, static_cast<__mmask16>(p0 >> 32), s0, x2);
                        s0 = _mm512_mask_add_ps(s0, static_cast<__mmask16>(p0 >> 48), s0, x3);
                        gs = _mm512_add_ps(gs, s0);
                    }
                    acc = _mm512_fmadd_ps(vsc, gs, acc);
                };

                const size_t goff = g * 64;
                accum_tok(xm0 + goff, acc0); b0 += eff_xm * sm0[g];
                accum_tok(xm1 + goff, acc1); b1 += eff_xm * sm1[g];
                accum_tok(xm2 + goff, acc2); b2 += eff_xm * sm2[g];
                accum_tok(xm3 + goff, acc3); b3 += eff_xm * sm3[g];
            }
            ym0[r] = _mm512_reduce_add_ps(acc0) + b0;
            ym1[r] = _mm512_reduce_add_ps(acc1) + b1;
            ym2[r] = _mm512_reduce_add_ps(acc2) + b2;
            ym3[r] = _mm512_reduce_add_ps(acc3) + b3;
        }
    }

    for (; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * x_stride;
        const float *sm = sx + static_cast<size_t>(m) * NG;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            const size_t rbase = r * NG;
            __m512 acc = _mm512_setzero_ps();
            float bias = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                const size_t idx = rbase + g;
                const float sc = fp16_to_fp32(meta[2 * idx]);
                const float xm_v = fp16_to_fp32(meta[2 * idx + 1]);
                const float *xg = xm + g * 64;
                __m512 x0 = _mm512_loadu_ps(xg);
                __m512 x1 = _mm512_loadu_ps(xg + 16);
                __m512 x2 = _mm512_loadu_ps(xg + 32);
                __m512 x3 = _mm512_loadu_ps(xg + 48);

                const uint64_t p3 = plane3[idx];
                __m512 s3 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p3), x0);
                s3 = _mm512_mask_add_ps(s3, static_cast<__mmask16>(p3 >> 16), s3, x1);
                s3 = _mm512_mask_add_ps(s3, static_cast<__mmask16>(p3 >> 32), s3, x2);
                s3 = _mm512_mask_add_ps(s3, static_cast<__mmask16>(p3 >> 48), s3, x3);

                const uint64_t p2 = plane2[idx];
                __m512 s2 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p2), x0);
                s2 = _mm512_mask_add_ps(s2, static_cast<__mmask16>(p2 >> 16), s2, x1);
                s2 = _mm512_mask_add_ps(s2, static_cast<__mmask16>(p2 >> 32), s2, x2);
                s2 = _mm512_mask_add_ps(s2, static_cast<__mmask16>(p2 >> 48), s2, x3);

                __m512 gs = _mm512_fmadd_ps(v8, s3, _mm512_mul_ps(v4, s2));
                if constexpr (ACTIVE_BITS >= 3) {
                    const uint64_t p1 = plane1[idx];
                    __m512 s1 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p1), x0);
                    s1 = _mm512_mask_add_ps(s1, static_cast<__mmask16>(p1 >> 16), s1, x1);
                    s1 = _mm512_mask_add_ps(s1, static_cast<__mmask16>(p1 >> 32), s1, x2);
                    s1 = _mm512_mask_add_ps(s1, static_cast<__mmask16>(p1 >> 48), s1, x3);
                    gs = _mm512_fmadd_ps(v2, s1, gs);
                }
                if constexpr (ACTIVE_BITS >= 4) {
                    const uint64_t p0 = plane0[idx];
                    __m512 s0 = _mm512_maskz_mov_ps(static_cast<__mmask16>(p0), x0);
                    s0 = _mm512_mask_add_ps(s0, static_cast<__mmask16>(p0 >> 16), s0, x1);
                    s0 = _mm512_mask_add_ps(s0, static_cast<__mmask16>(p0 >> 32), s0, x2);
                    s0 = _mm512_mask_add_ps(s0, static_cast<__mmask16>(p0 >> 48), s0, x3);
                    gs = _mm512_add_ps(gs, s0);
                }
                acc = _mm512_fmadd_ps(_mm512_set1_ps(sc), gs, acc);
                bias += (xm_v + kMid * sc) * sm[g];
            }
            ym[r] = _mm512_reduce_add_ps(acc) + bias;
        }
    }
#elif defined(__AVX2__)
    const __m256 v8 = _mm256_set1_ps(8.0f);
    const __m256 v4 = _mm256_set1_ps(4.0f);
    const __m256 v2 = _mm256_set1_ps(2.0f);
    for (int m = 0; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * x_stride;
        const float *sm = sx + static_cast<size_t>(m) * NG;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            const size_t rbase = r * NG;
            __m256 acc = _mm256_setzero_ps();
            float bias = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                const size_t idx = rbase + g;
                const float sc = fp16_to_fp32(meta[2 * idx]);
                const float xm_v = fp16_to_fp32(meta[2 * idx + 1]);
                const float *xg = xm + g * 64;
                const uint8_t *b3 = reinterpret_cast<const uint8_t *>(plane3 + idx);
                const uint8_t *b2 = reinterpret_cast<const uint8_t *>(plane2 + idx);
                const uint8_t *b1 = (ACTIVE_BITS >= 3) ? reinterpret_cast<const uint8_t *>(plane1 + idx) : nullptr;
                const uint8_t *b0 = (ACTIVE_BITS >= 4) ? reinterpret_cast<const uint8_t *>(plane0 + idx) : nullptr;
                __m256 s3 = _mm256_setzero_ps();
                __m256 s2 = _mm256_setzero_ps();
                __m256 s1 = _mm256_setzero_ps();
                __m256 s0 = _mm256_setzero_ps();
                for (int k = 0; k < 8; ++k) {
                    __m256 xk = _mm256_loadu_ps(xg + k * 8);
                    s3 = _mm256_add_ps(s3, _mm256_and_ps(xk, _mm256_load_ps(reinterpret_cast<const float *>(g_avx2_mask8[b3[k]]))));
                    s2 = _mm256_add_ps(s2, _mm256_and_ps(xk, _mm256_load_ps(reinterpret_cast<const float *>(g_avx2_mask8[b2[k]]))));
                    if constexpr (ACTIVE_BITS >= 3) {
                        s1 = _mm256_add_ps(s1, _mm256_and_ps(xk, _mm256_load_ps(reinterpret_cast<const float *>(g_avx2_mask8[b1[k]]))));
                    }
                    if constexpr (ACTIVE_BITS >= 4) {
                        s0 = _mm256_add_ps(s0, _mm256_and_ps(xk, _mm256_load_ps(reinterpret_cast<const float *>(g_avx2_mask8[b0[k]]))));
                    }
                }
                __m256 gs = _mm256_fmadd_ps(v8, s3, _mm256_mul_ps(v4, s2));
                if constexpr (ACTIVE_BITS >= 3) gs = _mm256_fmadd_ps(v2, s1, gs);
                if constexpr (ACTIVE_BITS >= 4) gs = _mm256_add_ps(gs, s0);
                acc = _mm256_fmadd_ps(_mm256_set1_ps(sc), gs, acc);
                bias += (xm_v + kMid * sc) * sm[g];
            }
            ym[r] = hsum256_ps(acc) + bias;
        }
    }
#elif defined(KKC_USE_NEON)
    // ARM64 NEON path with 4-token prefill micro-batching & zero-touch bit-plane slicing!
    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const float *xm0 = x + static_cast<size_t>(m + 0) * x_stride;
        const float *xm1 = x + static_cast<size_t>(m + 1) * x_stride;
        const float *xm2 = x + static_cast<size_t>(m + 2) * x_stride;
        const float *xm3 = x + static_cast<size_t>(m + 3) * x_stride;
        const float *sm0 = sx + static_cast<size_t>(m + 0) * NG;
        const float *sm1 = sx + static_cast<size_t>(m + 1) * NG;
        const float *sm2 = sx + static_cast<size_t>(m + 2) * NG;
        const float *sm3 = sx + static_cast<size_t>(m + 3) * NG;
        float *ym0 = y + static_cast<size_t>(m + 0) * R;
        float *ym1 = y + static_cast<size_t>(m + 1) * R;
        float *ym2 = y + static_cast<size_t>(m + 2) * R;
        float *ym3 = y + static_cast<size_t>(m + 3) * R;

        for (size_t r = r0; r < r1; ++r) {
            const size_t rbase = r * NG;
            float32x4_t acc0 = vdupq_n_f32(0.0f);
            float32x4_t acc1 = vdupq_n_f32(0.0f);
            float32x4_t acc2 = vdupq_n_f32(0.0f);
            float32x4_t acc3 = vdupq_n_f32(0.0f);
            float b0 = 0.0f, b1 = 0.0f, b2 = 0.0f, b3 = 0.0f;

            for (size_t g = 0; g < NG; ++g) {
                const size_t idx = rbase + g;
                const float sc = fp16_to_fp32(meta[2 * idx]);
                const float xm_v = fp16_to_fp32(meta[2 * idx + 1]);
                const float eff_xm = xm_v + kMid * sc;
                const uint64_t p3 = plane3[idx];
                const uint64_t p2 = plane2[idx];
                const uint64_t p1 = (ACTIVE_BITS >= 3) ? plane1[idx] : 0ull;
                const uint64_t p0 = (ACTIVE_BITS >= 4) ? plane0[idx] : 0ull;

                float32x4_t s3_0 = vdupq_n_f32(0.0f), s2_0 = vdupq_n_f32(0.0f), s1_0 = vdupq_n_f32(0.0f), s0_0 = vdupq_n_f32(0.0f);
                float32x4_t s3_1 = vdupq_n_f32(0.0f), s2_1 = vdupq_n_f32(0.0f), s1_1 = vdupq_n_f32(0.0f), s0_1 = vdupq_n_f32(0.0f);
                float32x4_t s3_2 = vdupq_n_f32(0.0f), s2_2 = vdupq_n_f32(0.0f), s1_2 = vdupq_n_f32(0.0f), s0_2 = vdupq_n_f32(0.0f);
                float32x4_t s3_3 = vdupq_n_f32(0.0f), s2_3 = vdupq_n_f32(0.0f), s1_3 = vdupq_n_f32(0.0f), s0_3 = vdupq_n_f32(0.0f);

                const size_t goff = g * 64;
                for (int k = 0; k < 16; ++k) {
                    const size_t o = goff + static_cast<size_t>(k) * 4;
                    uint32x4_t m3 = vld1q_u32(g_neon_mask4[(p3 >> (k * 4)) & 0xFu]);
                    uint32x4_t m2 = vld1q_u32(g_neon_mask4[(p2 >> (k * 4)) & 0xFu]);
                    uint32x4_t x0 = vreinterpretq_u32_f32(vld1q_f32(xm0 + o));
                    uint32x4_t x1 = vreinterpretq_u32_f32(vld1q_f32(xm1 + o));
                    uint32x4_t x2 = vreinterpretq_u32_f32(vld1q_f32(xm2 + o));
                    uint32x4_t x3 = vreinterpretq_u32_f32(vld1q_f32(xm3 + o));

                    s3_0 = vaddq_f32(s3_0, vreinterpretq_f32_u32(vandq_u32(x0, m3)));
                    s3_1 = vaddq_f32(s3_1, vreinterpretq_f32_u32(vandq_u32(x1, m3)));
                    s3_2 = vaddq_f32(s3_2, vreinterpretq_f32_u32(vandq_u32(x2, m3)));
                    s3_3 = vaddq_f32(s3_3, vreinterpretq_f32_u32(vandq_u32(x3, m3)));

                    s2_0 = vaddq_f32(s2_0, vreinterpretq_f32_u32(vandq_u32(x0, m2)));
                    s2_1 = vaddq_f32(s2_1, vreinterpretq_f32_u32(vandq_u32(x1, m2)));
                    s2_2 = vaddq_f32(s2_2, vreinterpretq_f32_u32(vandq_u32(x2, m2)));
                    s2_3 = vaddq_f32(s2_3, vreinterpretq_f32_u32(vandq_u32(x3, m2)));

                    if constexpr (ACTIVE_BITS >= 3) {
                        uint32x4_t m1 = vld1q_u32(g_neon_mask4[(p1 >> (k * 4)) & 0xFu]);
                        s1_0 = vaddq_f32(s1_0, vreinterpretq_f32_u32(vandq_u32(x0, m1)));
                        s1_1 = vaddq_f32(s1_1, vreinterpretq_f32_u32(vandq_u32(x1, m1)));
                        s1_2 = vaddq_f32(s1_2, vreinterpretq_f32_u32(vandq_u32(x2, m1)));
                        s1_3 = vaddq_f32(s1_3, vreinterpretq_f32_u32(vandq_u32(x3, m1)));
                    }
                    if constexpr (ACTIVE_BITS >= 4) {
                        uint32x4_t m0 = vld1q_u32(g_neon_mask4[(p0 >> (k * 4)) & 0xFu]);
                        s0_0 = vaddq_f32(s0_0, vreinterpretq_f32_u32(vandq_u32(x0, m0)));
                        s0_1 = vaddq_f32(s0_1, vreinterpretq_f32_u32(vandq_u32(x1, m0)));
                        s0_2 = vaddq_f32(s0_2, vreinterpretq_f32_u32(vandq_u32(x2, m0)));
                        s0_3 = vaddq_f32(s0_3, vreinterpretq_f32_u32(vandq_u32(x3, m0)));
                    }
                }
                auto finish_g = [&](float32x4_t &acc, float32x4_t s3, float32x4_t s2, float32x4_t s1, float32x4_t s0) {
                    float32x4_t gs = vfmaq_n_f32(vmulq_n_f32(s2, 4.0f), s3, 8.0f);
                    if constexpr (ACTIVE_BITS >= 3) gs = vfmaq_n_f32(gs, s1, 2.0f);
                    if constexpr (ACTIVE_BITS >= 4) gs = vaddq_f32(gs, s0);
                    acc = vfmaq_n_f32(acc, gs, sc);
                };
                finish_g(acc0, s3_0, s2_0, s1_0, s0_0); b0 += eff_xm * sm0[g];
                finish_g(acc1, s3_1, s2_1, s1_1, s0_1); b1 += eff_xm * sm1[g];
                finish_g(acc2, s3_2, s2_2, s1_2, s0_2); b2 += eff_xm * sm2[g];
                finish_g(acc3, s3_3, s2_3, s1_3, s0_3); b3 += eff_xm * sm3[g];
            }
            ym0[r] = vaddvq_f32(acc0) + b0;
            ym1[r] = vaddvq_f32(acc1) + b1;
            ym2[r] = vaddvq_f32(acc2) + b2;
            ym3[r] = vaddvq_f32(acc3) + b3;
        }
    }

    for (; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * x_stride;
        const float *sm = sx + static_cast<size_t>(m) * NG;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            const size_t rbase = r * NG;
            float32x4_t acc = vdupq_n_f32(0.0f);
            float bias = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                const size_t idx = rbase + g;
                const float sc = fp16_to_fp32(meta[2 * idx]);
                const float xm_v = fp16_to_fp32(meta[2 * idx + 1]);
                const float *xg = xm + g * 64;
                const uint64_t p3 = plane3[idx];
                const uint64_t p2 = plane2[idx];
                const uint64_t p1 = (ACTIVE_BITS >= 3) ? plane1[idx] : 0ull;
                const uint64_t p0 = (ACTIVE_BITS >= 4) ? plane0[idx] : 0ull;

                float32x4_t s3 = vdupq_n_f32(0.0f);
                float32x4_t s2 = vdupq_n_f32(0.0f);
                float32x4_t s1 = vdupq_n_f32(0.0f);
                float32x4_t s0 = vdupq_n_f32(0.0f);
                for (int k = 0; k < 16; ++k) {
                    uint32x4_t xi = vreinterpretq_u32_f32(vld1q_f32(xg + k * 4));
                    s3 = vaddq_f32(s3, vreinterpretq_f32_u32(vandq_u32(xi, vld1q_u32(g_neon_mask4[(p3 >> (k * 4)) & 0xFu]))));
                    s2 = vaddq_f32(s2, vreinterpretq_f32_u32(vandq_u32(xi, vld1q_u32(g_neon_mask4[(p2 >> (k * 4)) & 0xFu]))));
                    if constexpr (ACTIVE_BITS >= 3) {
                        s1 = vaddq_f32(s1, vreinterpretq_f32_u32(vandq_u32(xi, vld1q_u32(g_neon_mask4[(p1 >> (k * 4)) & 0xFu]))));
                    }
                    if constexpr (ACTIVE_BITS >= 4) {
                        s0 = vaddq_f32(s0, vreinterpretq_f32_u32(vandq_u32(xi, vld1q_u32(g_neon_mask4[(p0 >> (k * 4)) & 0xFu]))));
                    }
                }
                float32x4_t gs = vfmaq_n_f32(vmulq_n_f32(s2, 4.0f), s3, 8.0f);
                if constexpr (ACTIVE_BITS >= 3) gs = vfmaq_n_f32(gs, s1, 2.0f);
                if constexpr (ACTIVE_BITS >= 4) gs = vaddq_f32(gs, s0);
                acc = vfmaq_n_f32(acc, gs, sc);
                bias += (xm_v + kMid * sc) * sm[g];
            }
            ym[r] = vaddvq_f32(acc) + bias;
        }
    }
#else
    for (int m = 0; m < M; ++m) {
        const float *xm = x + static_cast<size_t>(m) * x_stride;
        const float *sm = sx + static_cast<size_t>(m) * NG;
        float *ym = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            const size_t rbase = r * NG;
            float sum = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                const size_t idx = rbase + g;
                const float sc = fp16_to_fp32(meta[2 * idx]);
                const float xm_v = fp16_to_fp32(meta[2 * idx + 1]);
                const float *xg = xm + g * 64;
                const uint64_t p3 = plane3[idx];
                const uint64_t p2 = plane2[idx];
                const uint64_t p1 = (ACTIVE_BITS >= 3) ? plane1[idx] : 0ull;
                const uint64_t p0 = (ACTIVE_BITS >= 4) ? plane0[idx] : 0ull;
                float s3 = 0.0f, s2 = 0.0f, s1 = 0.0f, s0 = 0.0f;
                for (int j = 0; j < 64; ++j) {
                    const float xv = xg[j];
                    if ((p3 >> j) & 1ull) s3 += xv;
                    if ((p2 >> j) & 1ull) s2 += xv;
                    if constexpr (ACTIVE_BITS >= 3) { if ((p1 >> j) & 1ull) s1 += xv; }
                    if constexpr (ACTIVE_BITS >= 4) { if ((p0 >> j) & 1ull) s0 += xv; }
                }
                float gs = 8.0f * s3 + 4.0f * s2 + 2.0f * s1 + s0;
                sum += sc * gs + (xm_v + kMid * sc) * sm[g];
            }
            ym[r] = sum;
        }
    }
#endif
}

}  // namespace

void linear_forward(ThreadPool &pool,
                    const TensorView &w,
                    const float *x,
                    int M,
                    float *y,
                    int active_bits) {
    const size_t R = w.rows();
    const size_t D = w.cols();
    constexpr size_t kGrain = 32;

    if (w.dtype == KKCL_DTYPE_F32) {
        const float *wf = reinterpret_cast<const float *>(w.data);
        pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
            gemm_f32_rows(wf, D, r0, r1, x, M, y, R);
        });
        return;
    }
    if (w.dtype == KKCL_DTYPE_F16) {
        const uint16_t *wh = reinterpret_cast<const uint16_t *>(w.data);
        pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
            gemm_f16_rows(wh, D, r0, r1, x, M, y, R);
        });
        return;
    }

    const size_t G = w.group_size ? static_cast<size_t>(w.group_size) : 64u;
    const size_t NG = (D + G - 1) / G;
    std::vector<float> x_pad_buf;
    std::vector<float> sx;
    const float *x_use = nullptr;
    size_t x_stride = 0;
    prepare_padded_x_and_sums(x, M, D, G, x_pad_buf, x_use, x_stride, sx);

    if (w.dtype == KKCL_DTYPE_MATQUANT_BP4) {
        const int b = std::max(2, std::min(4, active_bits));
        if (b == 2) {
            pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                gemm_matquant_bp4_rows<2>(w.data, R, NG, r0, r1, x_use, x_stride, sx.data(), M, y);
            });
        } else if (b == 3) {
            pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                gemm_matquant_bp4_rows<3>(w.data, R, NG, r0, r1, x_use, x_stride, sx.data(), M, y);
            });
        } else {
            pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                gemm_matquant_bp4_rows<4>(w.data, R, NG, r0, r1, x_use, x_stride, sx.data(), M, y);
            });
        }
        return;
    }
    if (w.dtype == KKCL_DTYPE_QASYM_4) {
        pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
            gemm_q4_rows(w.data, NG, r0, r1, x_use, x_stride, sx.data(), M, y, R);
        });
        return;
    }
    if (w.dtype == KKCL_DTYPE_QASYM_5) {
        pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
            gemm_q5_rows(w.data, NG, r0, r1, x_use, x_stride, sx.data(), M, y, R);
        });
        return;
    }
    if (w.dtype == KKCL_DTYPE_QASYM_6) {
        pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
            gemm_q6_rows(w.data, NG, r0, r1, x_use, x_stride, sx.data(), M, y, R);
        });
        return;
    }

    pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
        std::vector<float> row_f32(D);
        for (size_t r = r0; r < r1; ++r) {
            dequant_row(w, r, row_f32.data(), active_bits);
            for (int m = 0; m < M; ++m) {
                y[static_cast<size_t>(m) * R + r] = dot_f32(row_f32.data(), x + static_cast<size_t>(m) * D, static_cast<int>(D));
            }
        }
    });
}

}  // namespace kkcloop
