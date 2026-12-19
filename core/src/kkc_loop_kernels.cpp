#include "kkc_loop_kernels.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <type_traits>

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

#if defined(__AVX512F__) && defined(__AVX512BW__) && defined(__AVX512VNNI__)
#define KKC_USE_AVX512_VNNI 1
#endif

#if defined(KKC_USE_NEON) && defined(__ARM_FEATURE_DOTPROD)
#define KKC_USE_NEON_DOTPROD 1
#endif

#if defined(KKC_USE_NEON_DOTPROD) && defined(__ARM_FEATURE_MATMUL_INT8)
#define KKC_USE_NEON_I8MM 1
#endif

// 重みの倍率を読むための FP16 → FP32。ARM64 は変換命令があるので、256KB の表でキャッシュを追い出さずに済む
inline float half_to_float(uint16_t h) {
#if defined(__aarch64__)
    return vgetq_lane_f32(vcvt_f32_f16(vreinterpret_f16_u16(vdup_n_u16(h))), 0);
#else
    return g_f16_lut[h];
#endif
}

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

#if defined(__AVX2__)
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

inline void neon_bits64_to_4x16(uint64_t mask, uint8_t val,
                                uint8x16_t &o0, uint8x16_t &o1, uint8x16_t &o2, uint8x16_t &o3) {
    static const uint8_t kIdx0[16] = {0,0,0,0,0,0,0,0, 1,1,1,1,1,1,1,1};
    static const uint8_t kIdx1[16] = {2,2,2,2,2,2,2,2, 3,3,3,3,3,3,3,3};
    static const uint8_t kIdx2[16] = {4,4,4,4,4,4,4,4, 5,5,5,5,5,5,5,5};
    static const uint8_t kIdx3[16] = {6,6,6,6,6,6,6,6, 7,7,7,7,7,7,7,7};
    const uint8x16_t raw = vreinterpretq_u8_u64(vdupq_n_u64(mask));
    const uint8x16_t bitm = vreinterpretq_u8_u64(vdupq_n_u64(0x8040201008040201ULL));
    const uint8x16_t vval = vdupq_n_u8(val);
    o0 = vandq_u8(vtstq_u8(vqtbl1q_u8(raw, vld1q_u8(kIdx0)), bitm), vval);
    o1 = vandq_u8(vtstq_u8(vqtbl1q_u8(raw, vld1q_u8(kIdx1)), bitm), vval);
    o2 = vandq_u8(vtstq_u8(vqtbl1q_u8(raw, vld1q_u8(kIdx2)), bitm), vval);
    o3 = vandq_u8(vtstq_u8(vqtbl1q_u8(raw, vld1q_u8(kIdx3)), bitm), vval);
}

#if !defined(KKC_USE_NEON_DOTPROD)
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
#endif

#if defined(__AVX2__) && !defined(KKC_USE_AVX512_VNNI)
inline __m256i avx2_bits32_to_u8(uint32_t mask, int8_t val) {
    const __m256i v = _mm256_set1_epi32(static_cast<int32_t>(mask));
    const __m256i shuf = _mm256_setr_epi8(
        0,0,0,0,0,0,0,0, 1,1,1,1,1,1,1,1,
        2,2,2,2,2,2,2,2, 3,3,3,3,3,3,3,3);
    const __m256i bitm = _mm256_set1_epi64x(static_cast<int64_t>(0x8040201008040201ULL));
    const __m256i t = _mm256_cmpeq_epi8(_mm256_and_si256(_mm256_shuffle_epi8(v, shuf), bitm), bitm);
    return _mm256_and_si256(t, _mm256_set1_epi8(val));
}
#endif

// Reusable per-thread scratch for quantized activations (zero heap allocs in hot loop)
struct Q8Scratch {
    std::vector<int8_t> xq;    // [M * NG * 64]
    std::vector<float> xsc;    // [M * NG]
    std::vector<float> xsum;   // [M * NG]
#if defined(KKC_USE_NEON_I8MM)
    // smmla 用に2トークンずつ組にしたもの。奇数なら最後の相手は 0
    std::vector<int8_t> xq2;   // [pairs * NG * 128] 8バイトごとに交互
    std::vector<float> xsc2;   // [pairs * NG * 4] (s0, s1, s0, s1)
    std::vector<float> xsum2;  // [pairs * NG * 4]
#endif
};

thread_local Q8Scratch g_q8_scratch;

void quantize_x_q8_64(ThreadPool &pool, const float *x, int M, size_t D, Q8Scratch &sc) {
    const size_t NG = (D + 63) / 64;
    const size_t Dp = NG * 64;
    sc.xq.resize(static_cast<size_t>(M) * Dp);
    sc.xsc.resize(static_cast<size_t>(M) * NG);
    sc.xsum.resize(static_cast<size_t>(M) * NG);

    pool.parallel_for(static_cast<size_t>(M), 8, [&](int, size_t m0, size_t m1) {
    alignas(64) float tmp[64];
    for (size_t m = m0; m < m1; ++m) {
        const float *xm = x + static_cast<size_t>(m) * D;
        int8_t *qm = sc.xq.data() + static_cast<size_t>(m) * Dp;
        float *sm = sc.xsc.data() + static_cast<size_t>(m) * NG;
        float *sum_m = sc.xsum.data() + static_cast<size_t>(m) * NG;

        for (size_t g = 0; g < NG; ++g) {
            const size_t base = g * 64;
            const float *xg = xm + base;
            if (base + 64 > D) {
                const size_t rem = D - base;
                std::memcpy(tmp, xg, rem * sizeof(float));
                std::memset(tmp + rem, 0, (64 - rem) * sizeof(float));
                xg = tmp;
            }
            int8_t *qg = qm + base;
#if defined(__AVX512F__)
            __m512 v0 = _mm512_loadu_ps(xg + 0);
            __m512 v1 = _mm512_loadu_ps(xg + 16);
            __m512 v2 = _mm512_loadu_ps(xg + 32);
            __m512 v3 = _mm512_loadu_ps(xg + 48);
            __m512 vsum = _mm512_add_ps(_mm512_add_ps(v0, v1), _mm512_add_ps(v2, v3));
            sum_m[g] = _mm512_reduce_add_ps(vsum);

            const __m512i absm = _mm512_set1_epi32(0x7FFFFFFF);
            __m512 a0 = _mm512_castsi512_ps(_mm512_and_si512(_mm512_castps_si512(v0), absm));
            __m512 a1 = _mm512_castsi512_ps(_mm512_and_si512(_mm512_castps_si512(v1), absm));
            __m512 a2 = _mm512_castsi512_ps(_mm512_and_si512(_mm512_castps_si512(v2), absm));
            __m512 a3 = _mm512_castsi512_ps(_mm512_and_si512(_mm512_castps_si512(v3), absm));
            float amax = _mm512_reduce_max_ps(_mm512_max_ps(_mm512_max_ps(a0, a1), _mm512_max_ps(a2, a3)));
            float scale = amax * (1.0f / 127.0f);
            float inv = (amax > 0.0f) ? (127.0f / amax) : 0.0f;
            sm[g] = scale;

            __m512 vinv = _mm512_set1_ps(inv);
            _mm_storeu_si128(reinterpret_cast<__m128i *>(qg + 0), _mm512_cvtsepi32_epi8(_mm512_cvtps_epi32(_mm512_mul_ps(v0, vinv))));
            _mm_storeu_si128(reinterpret_cast<__m128i *>(qg + 16), _mm512_cvtsepi32_epi8(_mm512_cvtps_epi32(_mm512_mul_ps(v1, vinv))));
            _mm_storeu_si128(reinterpret_cast<__m128i *>(qg + 32), _mm512_cvtsepi32_epi8(_mm512_cvtps_epi32(_mm512_mul_ps(v2, vinv))));
            _mm_storeu_si128(reinterpret_cast<__m128i *>(qg + 48), _mm512_cvtsepi32_epi8(_mm512_cvtps_epi32(_mm512_mul_ps(v3, vinv))));
#elif defined(__AVX2__)
            __m256 s0 = _mm256_setzero_ps();
            __m256 mx = _mm256_setzero_ps();
            const __m256 absm = _mm256_castsi256_ps(_mm256_set1_epi32(0x7FFFFFFF));
            for (int k = 0; k < 8; ++k) {
                __m256 vk = _mm256_loadu_ps(xg + k * 8);
                s0 = _mm256_add_ps(s0, vk);
                mx = _mm256_max_ps(mx, _mm256_and_ps(vk, absm));
            }
            sum_m[g] = hsum256_ps(s0);
            __m128 mlo = _mm_max_ps(_mm256_castps256_ps128(mx), _mm256_extractf128_ps(mx, 1));
            mlo = _mm_max_ps(mlo, _mm_movehdup_ps(mlo));
            mlo = _mm_max_ss(mlo, _mm_movehl_ps(mlo, mlo));
            float amax = _mm_cvtss_f32(mlo);
            float scale = amax * (1.0f / 127.0f);
            float inv = (amax > 0.0f) ? (127.0f / amax) : 0.0f;
            sm[g] = scale;

            __m128 vinv = _mm_set1_ps(inv);
            for (int k = 0; k < 4; ++k) {
                __m128i i0 = _mm_cvtps_epi32(_mm_mul_ps(_mm_loadu_ps(xg + k * 16 + 0), vinv));
                __m128i i1 = _mm_cvtps_epi32(_mm_mul_ps(_mm_loadu_ps(xg + k * 16 + 4), vinv));
                __m128i i2 = _mm_cvtps_epi32(_mm_mul_ps(_mm_loadu_ps(xg + k * 16 + 8), vinv));
                __m128i i3 = _mm_cvtps_epi32(_mm_mul_ps(_mm_loadu_ps(xg + k * 16 + 12), vinv));
                __m128i p01 = _mm_packs_epi32(i0, i1);
                __m128i p23 = _mm_packs_epi32(i2, i3);
                _mm_storeu_si128(reinterpret_cast<__m128i *>(qg + k * 16), _mm_packs_epi16(p01, p23));
            }
#elif defined(KKC_USE_NEON)
            float32x4_t s0 = vdupq_n_f32(0.0f), s1 = vdupq_n_f32(0.0f);
            float32x4_t m0 = vdupq_n_f32(0.0f), m1 = vdupq_n_f32(0.0f);
            for (int k = 0; k < 16; k += 2) {
                float32x4_t a = vld1q_f32(xg + k * 4);
                float32x4_t b = vld1q_f32(xg + k * 4 + 4);
                s0 = vaddq_f32(s0, a);
                s1 = vaddq_f32(s1, b);
                m0 = vmaxq_f32(m0, vabsq_f32(a));
                m1 = vmaxq_f32(m1, vabsq_f32(b));
            }
            sum_m[g] = vaddvq_f32(vaddq_f32(s0, s1));
            float amax = vmaxvq_f32(vmaxq_f32(m0, m1));
            float scale = amax * (1.0f / 127.0f);
            float inv = (amax > 0.0f) ? (127.0f / amax) : 0.0f;
            sm[g] = scale;

            for (int k = 0; k < 4; ++k) {
                int32x4_t i0 = vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xg + k * 16 + 0), inv));
                int32x4_t i1 = vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xg + k * 16 + 4), inv));
                int32x4_t i2 = vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xg + k * 16 + 8), inv));
                int32x4_t i3 = vcvtnq_s32_f32(vmulq_n_f32(vld1q_f32(xg + k * 16 + 12), inv));
                int16x8_t p01 = vcombine_s16(vqmovn_s32(i0), vqmovn_s32(i1));
                int16x8_t p23 = vcombine_s16(vqmovn_s32(i2), vqmovn_s32(i3));
                vst1q_s8(qg + k * 16, vcombine_s8(vqmovn_s16(p01), vqmovn_s16(p23)));
            }
#else
            float sum = 0.0f;
            float amax = 0.0f;
            for (int j = 0; j < 64; ++j) {
                sum += xg[j];
                float a = std::fabs(xg[j]);
                if (a > amax) amax = a;
            }
            sum_m[g] = sum;
            float scale = amax * (1.0f / 127.0f);
            float inv = (amax > 0.0f) ? (127.0f / amax) : 0.0f;
            sm[g] = scale;
            for (int j = 0; j < 64; ++j) {
                int v = static_cast<int>(std::lrintf(xg[j] * inv));
                if (v > 127) v = 127;
                else if (v < -127) v = -127;
                qg[j] = static_cast<int8_t>(v);
            }
#endif
        }
    }
    });
#if defined(KKC_USE_NEON_I8MM)
    if (M < 2) return;
    const size_t pairs = (static_cast<size_t>(M) + 1) / 2;
    sc.xq2.resize(pairs * NG * 128);
    sc.xsc2.resize(pairs * NG * 4);
    sc.xsum2.resize(pairs * NG * 4);
    pool.parallel_for(pairs, 8, [&](int, size_t p0, size_t p1) {
        for (size_t p = p0; p < p1; ++p) {
            const size_t m0 = p * 2;
            const bool two = m0 + 1 < static_cast<size_t>(M);
            for (size_t g = 0; g < NG; ++g) {
                const int8_t *a = sc.xq.data() + m0 * Dp + g * 64;
                int8_t *out = sc.xq2.data() + (p * NG + g) * 128;
                for (size_t k = 0; k < 64; k += 16) {
                    const int64x2_t va = vreinterpretq_s64_s8(vld1q_s8(a + k));
                    const int64x2_t vb = two ? vreinterpretq_s64_s8(vld1q_s8(a + Dp + k)) : vdupq_n_s64(0);
                    vst1q_s8(out + k * 2, vreinterpretq_s8_s64(vzip1q_s64(va, vb)));
                    vst1q_s8(out + k * 2 + 16, vreinterpretq_s8_s64(vzip2q_s64(va, vb)));
                }
                const size_t i0 = m0 * NG + g;
                float *so = sc.xsc2.data() + (p * NG + g) * 4;
                float *uo = sc.xsum2.data() + (p * NG + g) * 4;
                so[0] = so[2] = sc.xsc[i0];
                so[1] = so[3] = two ? sc.xsc[i0 + NG] : 0.0f;
                uo[0] = uo[2] = sc.xsum[i0];
                uo[1] = uo[3] = two ? sc.xsum[i0 + NG] : 0.0f;
            }
        }
    });
#endif
}

}  // namespace

void init_kernels() {
    std::call_once(g_init_flag, [] {
        for (uint32_t i = 0; i < 65536; ++i) {
            g_f16_lut[i] = fp16_to_fp32_slow(static_cast<uint16_t>(i));
        }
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

// ------------------------------------------------------------------ ThreadPool (Lock-free fast path!)

namespace {
// 次の仕事を寝ずに待つ時間。1回の変換の中では行列積が数十µs以内に続くので、その間は寝ない
// （寝て起きるほうが高くつく）。変換が終われば、すぐ寝て電池を使わない
constexpr auto kWorkerSpin = std::chrono::microseconds(100);
constexpr int kMainSpins = 2000;
}  // namespace

ThreadPool::ThreadPool(int n_threads)
    : n_threads_(std::max(1, n_threads)) {
    init_kernels();
    workers_.reserve(static_cast<size_t>(n_threads_ - 1));
    for (int t = 1; t < n_threads_; ++t) {
        workers_.emplace_back(&ThreadPool::worker_loop, this);
    }
}

ThreadPool::~ThreadPool() {
    {
        std::lock_guard<std::mutex> lk(mtx_);
        stop_.store(true, std::memory_order_seq_cst);
    }
    cv_start_.notify_all();
    for (auto &w : workers_) {
        if (w.joinable()) w.join();
    }
}

uint32_t ThreadPool::run_chunks() {
    uint64_t s = state_.load(std::memory_order_acquire);
    for (;;) {
        const uint32_t next = static_cast<uint32_t>((s >> 16) & 0xFFFFu);
        const uint32_t count = static_cast<uint32_t>(s & 0xFFFFu);
        if (next >= count) return static_cast<uint32_t>(s >> 32);
        if (!state_.compare_exchange_weak(s, s + (1ull << 16), std::memory_order_acq_rel, std::memory_order_acquire)) continue;
        (*task_)(static_cast<int>(next));
        done_.fetch_add(1, std::memory_order_release);
        s = state_.load(std::memory_order_acquire);
    }
}

void ThreadPool::dispatch(int n_chunks, const std::function<void(int)> &task) {
    task_ = &task;
    done_.store(0, std::memory_order_relaxed);
    const uint64_t id = (state_.load(std::memory_order_relaxed) >> 32) + 1;
    state_.store((id << 32) | static_cast<uint64_t>(n_chunks), std::memory_order_seq_cst);
    if (sleeping_.load(std::memory_order_seq_cst) > 0) {
        { std::lock_guard<std::mutex> lk(mtx_); }
        cv_start_.notify_all();
    }

    run_chunks();

    // ほかのスレッドが取った塊が終わるのだけを待つ
    int spins = 0;
    while (done_.load(std::memory_order_acquire) < n_chunks) {
        if (++spins < kMainSpins) {
            cpu_relax();
        } else {
            std::this_thread::yield();
        }
    }
}

void ThreadPool::worker_loop() {
    uint32_t seen = 0;
    const auto has_new = [&] { return static_cast<uint32_t>(state_.load(std::memory_order_seq_cst) >> 32) != seen; };
    while (!stop_.load(std::memory_order_acquire)) {
        if (has_new()) {
            seen = run_chunks();
            continue;
        }
        const auto until = std::chrono::steady_clock::now() + kWorkerSpin;
        bool found = false;
        while (!found && std::chrono::steady_clock::now() < until) {
            for (int i = 0; i < 64 && !found; ++i) {
                cpu_relax();
                found = has_new();
            }
        }
        if (found) continue;
        std::unique_lock<std::mutex> lk(mtx_);
        sleeping_.fetch_add(1, std::memory_order_seq_cst);
        cv_start_.wait(lk, [&] { return has_new() || stop_.load(std::memory_order_seq_cst); });
        sleeping_.fetch_sub(1, std::memory_order_seq_cst);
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
    int i = 0;
#if defined(__AVX512F__)
    const __m512 c_log2e = _mm512_set1_ps(1.44269504088896341f);
    const __m512 c_ln2_hi = _mm512_set1_ps(0.693359375f);
    const __m512 c_ln2_lo = _mm512_set1_ps(-2.12194440e-4f);
    const __m512 c_p1 = _mm512_set1_ps(1.0f);
    const __m512 c_p2 = _mm512_set1_ps(0.5f);
    const __m512 c_p3 = _mm512_set1_ps(0.16666667f);
    const __m512 c_p4 = _mm512_set1_ps(0.041666668f);
    const __m512 c_p5 = _mm512_set1_ps(0.008333334f);
    const __m512 c_min = _mm512_set1_ps(-80.0f);
    const __m512 c_max = _mm512_set1_ps(80.0f);
    const __m512i c_127 = _mm512_set1_epi32(127);
    for (; i + 16 <= n; i += 16) {
        __m512 va = _mm512_loadu_ps(a + i);
        __m512 vb = _mm512_loadu_ps(b + i);
        __m512 x = _mm512_max_ps(c_min, _mm512_min_ps(c_max, _mm512_sub_ps(_mm512_setzero_ps(), va)));
        __m512 fx = _mm512_roundscale_ps(_mm512_mul_ps(x, c_log2e), _MM_FROUND_TO_NEAREST_INT);
        __m512 r = _mm512_fnmadd_ps(fx, c_ln2_lo, _mm512_fnmadd_ps(fx, c_ln2_hi, x));
        __m512 poly = _mm512_fmadd_ps(r, c_p5, c_p4);
        poly = _mm512_fmadd_ps(poly, r, c_p3);
        poly = _mm512_fmadd_ps(poly, r, c_p2);
        poly = _mm512_fmadd_ps(poly, r, c_p1);
        poly = _mm512_fmadd_ps(poly, r, c_p1);
        __m512i emm = _mm512_slli_epi32(_mm512_add_epi32(_mm512_cvtps_epi32(fx), c_127), 23);
        __m512 ex = _mm512_mul_ps(poly, _mm512_castsi512_ps(emm));
        __m512 sig = _mm512_div_ps(c_p1, _mm512_add_ps(c_p1, ex));
        _mm512_storeu_ps(out + i, _mm512_mul_ps(_mm512_mul_ps(va, sig), vb));
    }
#elif defined(__AVX2__)
    const __m256 c_log2e = _mm256_set1_ps(1.44269504088896341f);
    const __m256 c_ln2_hi = _mm256_set1_ps(0.693359375f);
    const __m256 c_ln2_lo = _mm256_set1_ps(-2.12194440e-4f);
    const __m256 c_p1 = _mm256_set1_ps(1.0f);
    const __m256 c_p2 = _mm256_set1_ps(0.5f);
    const __m256 c_p3 = _mm256_set1_ps(0.16666667f);
    const __m256 c_p4 = _mm256_set1_ps(0.041666668f);
    const __m256 c_p5 = _mm256_set1_ps(0.008333334f);
    const __m256 c_min = _mm256_set1_ps(-80.0f);
    const __m256 c_max = _mm256_set1_ps(80.0f);
    const __m256i c_127 = _mm256_set1_epi32(127);
    for (; i + 8 <= n; i += 8) {
        __m256 va = _mm256_loadu_ps(a + i);
        __m256 vb = _mm256_loadu_ps(b + i);
        __m256 x = _mm256_max_ps(c_min, _mm256_min_ps(c_max, _mm256_sub_ps(_mm256_setzero_ps(), va)));
        __m256 fx = _mm256_round_ps(_mm256_mul_ps(x, c_log2e), _MM_FROUND_TO_NEAREST_INT | _MM_FROUND_NO_EXC);
        __m256 r = _mm256_fnmadd_ps(fx, c_ln2_lo, _mm256_fnmadd_ps(fx, c_ln2_hi, x));
        __m256 poly = _mm256_fmadd_ps(r, c_p5, c_p4);
        poly = _mm256_fmadd_ps(poly, r, c_p3);
        poly = _mm256_fmadd_ps(poly, r, c_p2);
        poly = _mm256_fmadd_ps(poly, r, c_p1);
        poly = _mm256_fmadd_ps(poly, r, c_p1);
        __m256i emm = _mm256_slli_epi32(_mm256_add_epi32(_mm256_cvtps_epi32(fx), c_127), 23);
        __m256 ex = _mm256_mul_ps(poly, _mm256_castsi256_ps(emm));
        __m256 sig = _mm256_div_ps(c_p1, _mm256_add_ps(c_p1, ex));
        _mm256_storeu_ps(out + i, _mm256_mul_ps(_mm256_mul_ps(va, sig), vb));
    }
#elif defined(KKC_USE_NEON)
    const float32x4_t c_log2e = vdupq_n_f32(1.44269504088896341f);
    const float32x4_t c_ln2_hi = vdupq_n_f32(0.693359375f);
    const float32x4_t c_ln2_lo = vdupq_n_f32(-2.12194440e-4f);
    const float32x4_t c_p1 = vdupq_n_f32(1.0f);
    const float32x4_t c_p2 = vdupq_n_f32(0.5f);
    const float32x4_t c_p3 = vdupq_n_f32(0.16666667f);
    const float32x4_t c_p4 = vdupq_n_f32(0.041666668f);
    const float32x4_t c_p5 = vdupq_n_f32(0.008333334f);
    const float32x4_t c_min = vdupq_n_f32(-80.0f);
    const float32x4_t c_max = vdupq_n_f32(80.0f);
    const int32x4_t c_127 = vdupq_n_s32(127);
    for (; i + 4 <= n; i += 4) {
        float32x4_t va = vld1q_f32(a + i);
        float32x4_t vb = vld1q_f32(b + i);
        float32x4_t x = vmaxq_f32(c_min, vminq_f32(c_max, vnegq_f32(va)));
        float32x4_t fx = vrndnq_f32(vmulq_f32(x, c_log2e));
        float32x4_t r = vfmsq_f32(vfmsq_f32(x, fx, c_ln2_hi), fx, c_ln2_lo);
        float32x4_t poly = vfmaq_f32(c_p4, r, c_p5);
        poly = vfmaq_f32(c_p3, poly, r);
        poly = vfmaq_f32(c_p2, poly, r);
        poly = vfmaq_f32(c_p1, poly, r);
        poly = vfmaq_f32(c_p1, poly, r);
        int32x4_t emm = vshlq_n_s32(vaddq_s32(vcvtnq_s32_f32(fx), c_127), 23);
        float32x4_t ex = vmulq_f32(poly, vreinterpretq_f32_s32(emm));
        float32x4_t sig = vdivq_f32(c_p1, vaddq_f32(c_p1, ex));
        vst1q_f32(out + i, vmulq_f32(vmulq_f32(va, sig), vb));
    }
#endif
    for (; i < n; ++i) {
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
            const size_t gbytes = 44;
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
            const size_t G = (w.group_size == 32u) ? 32u : 64u;
            const size_t NG = (D + G - 1) / G;
            if (G == 32u) {
                // Packed 6-bit G=32 layout (28B/group = 4B meta + 16B lo_hi + 8B hi2) used by v3 ng_table
                const size_t gbytes = 28;
                const uint8_t *rp = w.data + row * NG * gbytes;
                for (size_t g = 0; g < NG; ++g) {
                    const uint8_t *gp = rp + g * gbytes;
                    const float sc = fp16_to_fp32(load_u16(gp));
                    const float xm = fp16_to_fp32(load_u16(gp + 2));
                    const uint8_t *lh = gp + 4;
                    const uint8_t *h2 = gp + 20;
                    const size_t base = g * 32;
                    const size_t lim = std::min<size_t>(32, D - base);
#if defined(__AVX512F__)
                    if (lim == 32) {
                        const __m128i mask0f = _mm_set1_epi8(0x0F);
                        const __m128i mask30 = _mm_set1_epi8(0x30);
                        __m128i b = _mm_loadu_si128(reinterpret_cast<const __m128i *>(lh));
                        __m128i hv8 = _mm_loadl_epi64(reinterpret_cast<const __m128i *>(h2));
                        __m128i h_lo = _mm_unpacklo_epi64(
                            _mm_and_si128(_mm_slli_epi16(hv8, 4), mask30),
                            _mm_and_si128(_mm_slli_epi16(hv8, 2), mask30));
                        __m128i h_hi = _mm_unpacklo_epi64(
                            _mm_and_si128(hv8, mask30),
                            _mm_and_si128(_mm_srli_epi16(hv8, 2), mask30));
                        __m128i q0 = _mm_or_si128(_mm_and_si128(b, mask0f), h_lo);
                        __m128i q1 = _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b, 4), mask0f), h_hi);
                        __m512 vsc = _mm512_set1_ps(sc);
                        __m512 vxm = _mm512_set1_ps(xm);
                        _mm512_storeu_ps(out + base, _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(q0)), vsc, vxm));
                        _mm512_storeu_ps(out + base + 16, _mm512_fmadd_ps(_mm512_cvtepi32_ps(_mm512_cvtepu8_epi32(q1)), vsc, vxm));
                        continue;
                    }
#elif defined(KKC_USE_NEON)
                    if (lim == 32) {
                        const uint8x16_t mask0f = vdupq_n_u8(0x0F);
                        const uint8x8_t mask30_8 = vdup_n_u8(0x30);
                        uint8x16_t b = vld1q_u8(lh);
                        uint8x8_t hv8 = vld1_u8(h2);
                        uint8x16_t h_lo = vcombine_u8(vand_u8(vshl_n_u8(hv8, 4), mask30_8),
                                                      vand_u8(vshl_n_u8(hv8, 2), mask30_8));
                        uint8x16_t h_hi = vcombine_u8(vand_u8(hv8, mask30_8),
                                                      vand_u8(vshr_n_u8(hv8, 2), mask30_8));
                        uint8x16_t q[2] = {
                            vorrq_u8(vandq_u8(b, mask0f), h_lo),
                            vorrq_u8(vshrq_n_u8(b, 4), h_hi),
                        };
                        float32x4_t vxm = vdupq_n_f32(xm);
                        for (int blk = 0; blk < 2; ++blk) {
                            uint16x8_t lo = vmovl_u8(vget_low_u8(q[blk]));
                            uint16x8_t hi = vmovl_u8(vget_high_u8(q[blk]));
                            vst1q_f32(out + base + blk * 16 + 0, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_low_u16(lo))), sc));
                            vst1q_f32(out + base + blk * 16 + 4, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_high_u16(lo))), sc));
                            vst1q_f32(out + base + blk * 16 + 8, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_low_u16(hi))), sc));
                            vst1q_f32(out + base + blk * 16 + 12, vfmaq_n_f32(vxm, vcvtq_f32_u32(vmovl_u16(vget_high_u16(hi))), sc));
                        }
                        continue;
                    }
#endif
                    for (size_t j = 0; j < lim; ++j) {
                        uint32_t lo = (j < 16) ? (lh[j] & 0x0Fu) : (lh[j - 16] >> 4);
                        uint32_t hi = (h2[j & 7] >> ((j >> 3) * 2)) & 0x03u;
                        uint32_t q = lo | (hi << 4);
                        out[base + j] = static_cast<float>(q) * sc + xm;
                    }
                }
                return;
            }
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

// ------------------------------------------------------------------ Inner-loop Batched INT8 GEMV/GEMM Kernels

namespace {

// ---- F32 (M-batched weight reuse) ----
void gemm_f32_rows(const float *w, size_t D, size_t r0, size_t r1, const float *x, int M, float *y, size_t R) {
    for (size_t r = r0; r < r1; ++r) {
        const float *wr = w + r * D;
        for (int m = 0; m < M; ++m) {
            y[static_cast<size_t>(m) * R + r] = dot_f32(wr, x + static_cast<size_t>(m) * D, static_cast<int>(D));
        }
    }
}

// ---- F16 (M-batched weight reuse) ----
void gemm_f16_rows(const uint16_t *w, size_t D, size_t r0, size_t r1, const float *x, int M, float *y, size_t R) {
    for (size_t r = r0; r < r1; ++r) {
        const uint16_t *wr = w + r * D;
        for (int m = 0; m < M; ++m) {
            y[static_cast<size_t>(m) * R + r] = dot_f32_f16(x + static_cast<size_t>(m) * D, wr, static_cast<int>(D));
        }
    }
}

// Unified INT8 group-64 batched GEMM template!
// Unpacker(row, group) produces 64 non-negative uint8/int8 weights in [0..63] + (sc_w, eff_xm_w) ONCE,
// then runs 4-token micro-batched INT8 dot products (AVX-512 VNNI / AVX2 / ARM64 NEON dotprod / scalar).
template <typename UnpackGroupFn>
inline void gemm_q8_batched_impl(size_t NG, size_t r0, size_t r1,
                                 const Q8Scratch &scratch,
                                 int M, float *y, size_t R,
                                 UnpackGroupFn &&unpack_group) {
    const size_t Dp = NG * 64;
    const int8_t *xq = scratch.xq.data();
    const float *xsc = scratch.xsc.data();
    const float *xsum = scratch.xsum.data();
    (void)Dp; (void)xq; (void)xsc; (void)xsum;

#if defined(KKC_USE_AVX512_VNNI)
    const __m512i vzero = _mm512_setzero_si512();
    // Tile rows into 64-row L1D-resident blocks so weights load from RAM/L3 ONCE across all M tokens!
    for (size_t rb = r0; rb < r1; rb += 64) {
        const size_t re = std::min(rb + 64, r1);
        int m = 0;
        for (; m + 4 <= M; m += 4) {
            const int8_t *q0 = xq + static_cast<size_t>(m + 0) * Dp;
            const int8_t *q1 = xq + static_cast<size_t>(m + 1) * Dp;
            const int8_t *q2 = xq + static_cast<size_t>(m + 2) * Dp;
            const int8_t *q3 = xq + static_cast<size_t>(m + 3) * Dp;
            const float *s0 = xsc + static_cast<size_t>(m + 0) * NG;
            const float *s1 = xsc + static_cast<size_t>(m + 1) * NG;
            const float *s2 = xsc + static_cast<size_t>(m + 2) * NG;
            const float *s3 = xsc + static_cast<size_t>(m + 3) * NG;
            const float *u0 = xsum + static_cast<size_t>(m + 0) * NG;
            const float *u1 = xsum + static_cast<size_t>(m + 1) * NG;
            const float *u2 = xsum + static_cast<size_t>(m + 2) * NG;
            const float *u3 = xsum + static_cast<size_t>(m + 3) * NG;
            float *y0 = y + static_cast<size_t>(m + 0) * R;
            float *y1 = y + static_cast<size_t>(m + 1) * R;
            float *y2 = y + static_cast<size_t>(m + 2) * R;
            float *y3 = y + static_cast<size_t>(m + 3) * R;

            for (size_t r = rb; r < re; ++r) {
                __m512 acc0 = _mm512_setzero_ps();
                __m512 acc1 = _mm512_setzero_ps();
                __m512 acc2 = _mm512_setzero_ps();
                __m512 acc3 = _mm512_setzero_ps();
                float b0 = 0.0f, b1 = 0.0f, b2 = 0.0f, b3 = 0.0f;

                for (size_t g = 0; g < NG; ++g) {
                    float sc_w = 0.0f, eff_xm = 0.0f;
                    __m512i wq = unpack_group(r, g, sc_w, eff_xm);
                    const size_t goff = g * 64;

                    __m512i d0 = _mm512_dpbusd_epi32(vzero, wq, _mm512_loadu_si512(q0 + goff));
                    __m512i d1 = _mm512_dpbusd_epi32(vzero, wq, _mm512_loadu_si512(q1 + goff));
                    __m512i d2 = _mm512_dpbusd_epi32(vzero, wq, _mm512_loadu_si512(q2 + goff));
                    __m512i d3 = _mm512_dpbusd_epi32(vzero, wq, _mm512_loadu_si512(q3 + goff));

                    acc0 = _mm512_fmadd_ps(_mm512_set1_ps(sc_w * s0[g]), _mm512_cvtepi32_ps(d0), acc0);
                    acc1 = _mm512_fmadd_ps(_mm512_set1_ps(sc_w * s1[g]), _mm512_cvtepi32_ps(d1), acc1);
                    acc2 = _mm512_fmadd_ps(_mm512_set1_ps(sc_w * s2[g]), _mm512_cvtepi32_ps(d2), acc2);
                    acc3 = _mm512_fmadd_ps(_mm512_set1_ps(sc_w * s3[g]), _mm512_cvtepi32_ps(d3), acc3);

                    b0 += eff_xm * u0[g];
                    b1 += eff_xm * u1[g];
                    b2 += eff_xm * u2[g];
                    b3 += eff_xm * u3[g];
                }
                y0[r] = _mm512_reduce_add_ps(acc0) + b0;
                y1[r] = _mm512_reduce_add_ps(acc1) + b1;
                y2[r] = _mm512_reduce_add_ps(acc2) + b2;
                y3[r] = _mm512_reduce_add_ps(acc3) + b3;
            }
        }
        if (m + 2 <= M) {
            const int8_t *q0 = xq + static_cast<size_t>(m + 0) * Dp;
            const int8_t *q1 = xq + static_cast<size_t>(m + 1) * Dp;
            const float *s0 = xsc + static_cast<size_t>(m + 0) * NG;
            const float *s1 = xsc + static_cast<size_t>(m + 1) * NG;
            const float *u0 = xsum + static_cast<size_t>(m + 0) * NG;
            const float *u1 = xsum + static_cast<size_t>(m + 1) * NG;
            float *y0 = y + static_cast<size_t>(m + 0) * R;
            float *y1 = y + static_cast<size_t>(m + 1) * R;
            for (size_t r = rb; r < re; ++r) {
                __m512 acc0 = _mm512_setzero_ps();
                __m512 acc1 = _mm512_setzero_ps();
                float b0 = 0.0f, b1 = 0.0f;
                for (size_t g = 0; g < NG; ++g) {
                    float sc_w = 0.0f, eff_xm = 0.0f;
                    __m512i wq = unpack_group(r, g, sc_w, eff_xm);
                    const size_t goff = g * 64;
                    __m512i d0 = _mm512_dpbusd_epi32(vzero, wq, _mm512_loadu_si512(q0 + goff));
                    __m512i d1 = _mm512_dpbusd_epi32(vzero, wq, _mm512_loadu_si512(q1 + goff));
                    acc0 = _mm512_fmadd_ps(_mm512_set1_ps(sc_w * s0[g]), _mm512_cvtepi32_ps(d0), acc0);
                    acc1 = _mm512_fmadd_ps(_mm512_set1_ps(sc_w * s1[g]), _mm512_cvtepi32_ps(d1), acc1);
                    b0 += eff_xm * u0[g];
                    b1 += eff_xm * u1[g];
                }
                y0[r] = _mm512_reduce_add_ps(acc0) + b0;
                y1[r] = _mm512_reduce_add_ps(acc1) + b1;
            }
            m += 2;
        }
        if (m < M) {
            const int8_t *q0 = xq + static_cast<size_t>(m) * Dp;
            const float *s0 = xsc + static_cast<size_t>(m) * NG;
            const float *u0 = xsum + static_cast<size_t>(m) * NG;
            float *y0 = y + static_cast<size_t>(m) * R;
            for (size_t r = rb; r < re; ++r) {
                __m512 acc0 = _mm512_setzero_ps();
                float b0 = 0.0f;
                for (size_t g = 0; g < NG; ++g) {
                    float sc_w = 0.0f, eff_xm = 0.0f;
                    __m512i wq = unpack_group(r, g, sc_w, eff_xm);
                    __m512i d0 = _mm512_dpbusd_epi32(vzero, wq, _mm512_loadu_si512(q0 + g * 64));
                    acc0 = _mm512_fmadd_ps(_mm512_set1_ps(sc_w * s0[g]), _mm512_cvtepi32_ps(d0), acc0);
                    b0 += eff_xm * u0[g];
                }
                y0[r] = _mm512_reduce_add_ps(acc0) + b0;
            }
        }
    }

#elif defined(__AVX2__)
    const __m256i ones16 = _mm256_set1_epi16(1);
    auto dot64_avx2 = [&](__m256i wlo, __m256i whi, const int8_t *xg) -> __m256 {
        __m256i p0 = _mm256_maddubs_epi16(wlo, _mm256_loadu_si256(reinterpret_cast<const __m256i *>(xg)));
        __m256i p1 = _mm256_maddubs_epi16(whi, _mm256_loadu_si256(reinterpret_cast<const __m256i *>(xg + 32)));
        return _mm256_cvtepi32_ps(_mm256_madd_epi16(_mm256_add_epi16(p0, p1), ones16));
    };
    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const int8_t *q0 = xq + static_cast<size_t>(m + 0) * Dp;
        const int8_t *q1 = xq + static_cast<size_t>(m + 1) * Dp;
        const int8_t *q2 = xq + static_cast<size_t>(m + 2) * Dp;
        const int8_t *q3 = xq + static_cast<size_t>(m + 3) * Dp;
        const float *s0 = xsc + static_cast<size_t>(m + 0) * NG;
        const float *s1 = xsc + static_cast<size_t>(m + 1) * NG;
        const float *s2 = xsc + static_cast<size_t>(m + 2) * NG;
        const float *s3 = xsc + static_cast<size_t>(m + 3) * NG;
        const float *u0 = xsum + static_cast<size_t>(m + 0) * NG;
        const float *u1 = xsum + static_cast<size_t>(m + 1) * NG;
        const float *u2 = xsum + static_cast<size_t>(m + 2) * NG;
        const float *u3 = xsum + static_cast<size_t>(m + 3) * NG;
        float *y0 = y + static_cast<size_t>(m + 0) * R;
        float *y1 = y + static_cast<size_t>(m + 1) * R;
        float *y2 = y + static_cast<size_t>(m + 2) * R;
        float *y3 = y + static_cast<size_t>(m + 3) * R;
        for (size_t r = r0; r < r1; ++r) {
            __m256 acc0 = _mm256_setzero_ps(), acc1 = _mm256_setzero_ps();
            __m256 acc2 = _mm256_setzero_ps(), acc3 = _mm256_setzero_ps();
            float b0 = 0.0f, b1 = 0.0f, b2 = 0.0f, b3 = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                float sc_w = 0.0f, eff_xm = 0.0f;
                __m256i wlo, whi;
                unpack_group(r, g, sc_w, eff_xm, wlo, whi);
                const size_t goff = g * 64;
                acc0 = _mm256_fmadd_ps(_mm256_set1_ps(sc_w * s0[g]), dot64_avx2(wlo, whi, q0 + goff), acc0);
                acc1 = _mm256_fmadd_ps(_mm256_set1_ps(sc_w * s1[g]), dot64_avx2(wlo, whi, q1 + goff), acc1);
                acc2 = _mm256_fmadd_ps(_mm256_set1_ps(sc_w * s2[g]), dot64_avx2(wlo, whi, q2 + goff), acc2);
                acc3 = _mm256_fmadd_ps(_mm256_set1_ps(sc_w * s3[g]), dot64_avx2(wlo, whi, q3 + goff), acc3);
                b0 += eff_xm * u0[g]; b1 += eff_xm * u1[g];
                b2 += eff_xm * u2[g]; b3 += eff_xm * u3[g];
            }
            y0[r] = hsum256_ps(acc0) + b0;
            y1[r] = hsum256_ps(acc1) + b1;
            y2[r] = hsum256_ps(acc2) + b2;
            y3[r] = hsum256_ps(acc3) + b3;
        }
    }
    for (; m < M; ++m) {
        const int8_t *q0 = xq + static_cast<size_t>(m) * Dp;
        const float *s0 = xsc + static_cast<size_t>(m) * NG;
        const float *u0 = xsum + static_cast<size_t>(m) * NG;
        float *y0 = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            __m256 acc0 = _mm256_setzero_ps();
            float b0 = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                float sc_w = 0.0f, eff_xm = 0.0f;
                __m256i wlo, whi;
                unpack_group(r, g, sc_w, eff_xm, wlo, whi);
                acc0 = _mm256_fmadd_ps(_mm256_set1_ps(sc_w * s0[g]), dot64_avx2(wlo, whi, q0 + g * 64), acc0);
                b0 += eff_xm * u0[g];
            }
            y0[r] = hsum256_ps(acc0) + b0;
        }
    }

#elif defined(KKC_USE_NEON_DOTPROD)
#if defined(KKC_USE_NEON_I8MM)
    // smmla で2行×2トークンを一度に掛ける。1トークンだけなら下の sdot のほうが速い。重みは64行ずつ L1D に置いたまま全トークンへ使い回す
    if (M >= 2) {
        const size_t pairs = (static_cast<size_t>(M) + 1) / 2;
        auto store2 = [&](float32x4_t v, size_t p, size_t r, bool two_rows) {
            const size_t m0 = p * 2;
            const bool two = m0 + 1 < static_cast<size_t>(M);
            float *y0 = y + m0 * R;
            y0[r] = vgetq_lane_f32(v, 0);
            if (two) y0[R + r] = vgetq_lane_f32(v, 1);
            if (two_rows) {
                y0[r + 1] = vgetq_lane_f32(v, 2);
                if (two) y0[R + r + 1] = vgetq_lane_f32(v, 3);
            }
        };
        // 一度に NP 組（2*NP トークン）を進める
        auto run = [&](auto np_tag, size_t p, size_t rb, size_t re) {
            constexpr size_t NP = decltype(np_tag)::value;
            const int8_t *xp[NP];
            const float *sp[NP];
            const float *up[NP];
            for (size_t i = 0; i < NP; ++i) {
                xp[i] = scratch.xq2.data() + (p + i) * NG * 128;
                sp[i] = scratch.xsc2.data() + (p + i) * NG * 4;
                up[i] = scratch.xsum2.data() + (p + i) * NG * 4;
            }
            for (size_t r = rb; r < re; r += 2) {
                const bool two_rows = r + 1 < re;
                float32x4_t acc[NP], bias[NP];
                for (size_t i = 0; i < NP; ++i) acc[i] = bias[i] = vdupq_n_f32(0.0f);
                for (size_t g = 0; g < NG; ++g) {
                    float sa = 0.0f, ea = 0.0f, sb = 0.0f, eb = 0.0f;
                    int8x16_t a[4], b[4];
                    unpack_group(r, g, sa, ea, a[0], a[1], a[2], a[3]);
                    if (two_rows) {
                        unpack_group(r + 1, g, sb, eb, b[0], b[1], b[2], b[3]);
                    } else {
                        b[0] = b[1] = b[2] = b[3] = vdupq_n_s8(0);
                    }
                    int8x16_t w[8];
                    for (int k = 0; k < 4; ++k) {
                        w[k * 2] = vreinterpretq_s8_s64(vzip1q_s64(vreinterpretq_s64_s8(a[k]), vreinterpretq_s64_s8(b[k])));
                        w[k * 2 + 1] = vreinterpretq_s8_s64(vzip2q_s64(vreinterpretq_s64_s8(a[k]), vreinterpretq_s64_s8(b[k])));
                    }
                    const float32x4_t vs = vcombine_f32(vdup_n_f32(sa), vdup_n_f32(sb));
                    const float32x4_t ve = vcombine_f32(vdup_n_f32(ea), vdup_n_f32(eb));
                    for (size_t i = 0; i < NP; ++i) {
                        const int8_t *x = xp[i] + g * 128;
                        int32x4_t d0 = vdupq_n_s32(0), d1 = vdupq_n_s32(0);
                        for (int k = 0; k < 8; k += 2) {
                            d0 = vmmlaq_s32(d0, w[k], vld1q_s8(x + k * 16));
                            d1 = vmmlaq_s32(d1, w[k + 1], vld1q_s8(x + k * 16 + 16));
                        }
                        acc[i] = vfmaq_f32(acc[i], vcvtq_f32_s32(vaddq_s32(d0, d1)), vmulq_f32(vs, vld1q_f32(sp[i] + g * 4)));
                        bias[i] = vfmaq_f32(bias[i], ve, vld1q_f32(up[i] + g * 4));
                    }
                }
                for (size_t i = 0; i < NP; ++i) store2(vaddq_f32(acc[i], bias[i]), p + i, r, two_rows);
            }
        };
        for (size_t rb = r0; rb < r1; rb += 64) {
            const size_t re = std::min(rb + 64, r1);
            size_t p = 0;
            for (; p + 4 <= pairs; p += 4) run(std::integral_constant<size_t, 4>{}, p, rb, re);
            for (; p + 2 <= pairs; p += 2) run(std::integral_constant<size_t, 2>{}, p, rb, re);
            if (p < pairs) run(std::integral_constant<size_t, 1>{}, p, rb, re);
        }
        return;
    }
#endif
    // 群ごとに整数で足し切ってから float にする。smmla の経路と丸めが一致し、まとめ方で点数が変わらない
    auto run_sdot = [&](auto nt_tag, size_t m, size_t rb, size_t re) {
        constexpr size_t NT = decltype(nt_tag)::value;
        for (size_t r = rb; r < re; ++r) {
            float acc[NT] = {}, bias[NT] = {};
            for (size_t g = 0; g < NG; ++g) {
                float sc_w = 0.0f, eff_xm = 0.0f;
                int8x16_t w0, w1, w2, w3;
                unpack_group(r, g, sc_w, eff_xm, w0, w1, w2, w3);
                for (size_t i = 0; i < NT; ++i) {
                    const int8_t *x = xq + (m + i) * Dp + g * 64;
                    int32x4_t d0 = vdotq_s32(vdupq_n_s32(0), w0, vld1q_s8(x));
                    int32x4_t d1 = vdotq_s32(vdupq_n_s32(0), w1, vld1q_s8(x + 16));
                    d0 = vdotq_s32(d0, w2, vld1q_s8(x + 32));
                    d1 = vdotq_s32(d1, w3, vld1q_s8(x + 48));
                    const float d = static_cast<float>(vaddvq_s32(vaddq_s32(d0, d1)));
                    acc[i] = std::fma(d, sc_w * xsc[(m + i) * NG + g], acc[i]);
                    bias[i] = std::fma(eff_xm, xsum[(m + i) * NG + g], bias[i]);
                }
            }
            for (size_t i = 0; i < NT; ++i) y[(m + i) * R + r] = acc[i] + bias[i];
        }
    };
    // 64-row L1D cache blocking for ARM64 mobile caches (weights stay resident in L1D across all M tokens!)
    for (size_t rb = r0; rb < r1; rb += 64) {
        const size_t re = std::min(rb + 64, r1);
        size_t m = 0;
        for (; m + 4 <= static_cast<size_t>(M); m += 4) run_sdot(std::integral_constant<size_t, 4>{}, m, rb, re);
        for (; m < static_cast<size_t>(M); ++m) run_sdot(std::integral_constant<size_t, 1>{}, m, rb, re);
    }

#else
    // Generic scalar fallback with 4-token weight reuse
    uint8_t wbuf[64];
    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const int8_t *q0 = xq + static_cast<size_t>(m + 0) * Dp;
        const int8_t *q1 = xq + static_cast<size_t>(m + 1) * Dp;
        const int8_t *q2 = xq + static_cast<size_t>(m + 2) * Dp;
        const int8_t *q3 = xq + static_cast<size_t>(m + 3) * Dp;
        const float *s0 = xsc + static_cast<size_t>(m + 0) * NG;
        const float *s1 = xsc + static_cast<size_t>(m + 1) * NG;
        const float *s2 = xsc + static_cast<size_t>(m + 2) * NG;
        const float *s3 = xsc + static_cast<size_t>(m + 3) * NG;
        const float *u0 = xsum + static_cast<size_t>(m + 0) * NG;
        const float *u1 = xsum + static_cast<size_t>(m + 1) * NG;
        const float *u2 = xsum + static_cast<size_t>(m + 2) * NG;
        const float *u3 = xsum + static_cast<size_t>(m + 3) * NG;
        float *y0 = y + static_cast<size_t>(m + 0) * R;
        float *y1 = y + static_cast<size_t>(m + 1) * R;
        float *y2 = y + static_cast<size_t>(m + 2) * R;
        float *y3 = y + static_cast<size_t>(m + 3) * R;
        for (size_t r = r0; r < r1; ++r) {
            float a0 = 0.0f, a1 = 0.0f, a2 = 0.0f, a3 = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                float sc_w = 0.0f, eff_xm = 0.0f;
                unpack_group(r, g, sc_w, eff_xm, wbuf);
                const size_t goff = g * 64;
                int32_t d0 = 0, d1 = 0, d2 = 0, d3 = 0;
                for (int j = 0; j < 64; ++j) {
                    const int32_t wv = static_cast<int32_t>(wbuf[j]);
                    d0 += wv * q0[goff + j];
                    d1 += wv * q1[goff + j];
                    d2 += wv * q2[goff + j];
                    d3 += wv * q3[goff + j];
                }
                a0 += (sc_w * s0[g]) * static_cast<float>(d0) + eff_xm * u0[g];
                a1 += (sc_w * s1[g]) * static_cast<float>(d1) + eff_xm * u1[g];
                a2 += (sc_w * s2[g]) * static_cast<float>(d2) + eff_xm * u2[g];
                a3 += (sc_w * s3[g]) * static_cast<float>(d3) + eff_xm * u3[g];
            }
            y0[r] = a0; y1[r] = a1; y2[r] = a2; y3[r] = a3;
        }
    }
    for (; m < M; ++m) {
        const int8_t *q0 = xq + static_cast<size_t>(m) * Dp;
        const float *s0 = xsc + static_cast<size_t>(m) * NG;
        const float *u0 = xsum + static_cast<size_t>(m) * NG;
        float *y0 = y + static_cast<size_t>(m) * R;
        for (size_t r = r0; r < r1; ++r) {
            float a0 = 0.0f;
            for (size_t g = 0; g < NG; ++g) {
                float sc_w = 0.0f, eff_xm = 0.0f;
                unpack_group(r, g, sc_w, eff_xm, wbuf);
                const size_t goff = g * 64;
                int32_t d0 = 0;
                for (int j = 0; j < 64; ++j) d0 += static_cast<int32_t>(wbuf[j]) * q0[goff + j];
                a0 += (sc_w * s0[g]) * static_cast<float>(d0) + eff_xm * u0[g];
            }
            y0[r] = a0;
        }
    }
#endif
}

// ---- QASYM_4 (G=64) ----
void gemm_q4_rows(const uint8_t *data, size_t NG, size_t r0, size_t r1,
                  const Q8Scratch &sc, int M, float *y, size_t R) {
    constexpr size_t gbytes = 36;
#if defined(KKC_USE_AVX512_VNNI)
    const __m256i mask0f = _mm256_set1_epi8(0x0F);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm) -> __m512i {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            __m256i b = _mm256_loadu_si256(reinterpret_cast<const __m256i *>(gp + 4));
            __m256i lo = _mm256_and_si256(b, mask0f);
            __m256i hi = _mm256_and_si256(_mm256_srli_epi16(b, 4), mask0f);
            return _mm512_inserti64x4(_mm512_castsi256_si512(lo), hi, 1);
        });
#elif defined(__AVX2__)
    const __m256i mask0f = _mm256_set1_epi8(0x0F);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, __m256i &wlo, __m256i &whi) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            __m256i b = _mm256_loadu_si256(reinterpret_cast<const __m256i *>(gp + 4));
            wlo = _mm256_and_si256(b, mask0f);
            whi = _mm256_and_si256(_mm256_srli_epi16(b, 4), mask0f);
        });
#elif defined(KKC_USE_NEON_DOTPROD)
    const uint8x16_t mask0f = vdupq_n_u8(0x0F);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, int8x16_t &w0, int8x16_t &w1, int8x16_t &w2, int8x16_t &w3) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            uint8x16_t b0 = vld1q_u8(gp + 4);
            uint8x16_t b1 = vld1q_u8(gp + 20);
            w0 = vreinterpretq_s8_u8(vandq_u8(b0, mask0f));
            w1 = vreinterpretq_s8_u8(vandq_u8(b1, mask0f));
            w2 = vreinterpretq_s8_u8(vshrq_n_u8(b0, 4));
            w3 = vreinterpretq_s8_u8(vshrq_n_u8(b1, 4));
        });
#else
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, uint8_t *wbuf) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            const uint8_t *lh = gp + 4;
            for (int j = 0; j < 32; ++j) {
                wbuf[j] = lh[j] & 0x0Fu;
                wbuf[j + 32] = lh[j] >> 4;
            }
        });
#endif
}

// ---- QASYM_5 (G=64) ----
void gemm_q5_rows(const uint8_t *data, size_t NG, size_t r0, size_t r1,
                  const Q8Scratch &sc, int M, float *y, size_t R) {
    constexpr size_t gbytes = 44;
#if defined(KKC_USE_AVX512_VNNI)
    const __m256i mask0f = _mm256_set1_epi8(0x0F);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm) -> __m512i {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            __m256i b = _mm256_loadu_si256(reinterpret_cast<const __m256i *>(gp + 4));
            __m256i lo = _mm256_and_si256(b, mask0f);
            __m256i hi = _mm256_and_si256(_mm256_srli_epi16(b, 4), mask0f);
            __m512i q4 = _mm512_inserti64x4(_mm512_castsi256_si512(lo), hi, 1);
            const uint64_t hi1 = load_u64(gp + 36);
            return _mm512_or_si512(q4, _mm512_maskz_set1_epi8(static_cast<__mmask64>(hi1), 16));
        });
#elif defined(__AVX2__)
    const __m256i mask0f = _mm256_set1_epi8(0x0F);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, __m256i &wlo, __m256i &whi) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            __m256i b = _mm256_loadu_si256(reinterpret_cast<const __m256i *>(gp + 4));
            const uint64_t hi1 = load_u64(gp + 36);
            wlo = _mm256_or_si256(_mm256_and_si256(b, mask0f),
                                  avx2_bits32_to_u8(static_cast<uint32_t>(hi1), 16));
            whi = _mm256_or_si256(_mm256_and_si256(_mm256_srli_epi16(b, 4), mask0f),
                                  avx2_bits32_to_u8(static_cast<uint32_t>(hi1 >> 32), 16));
        });
#elif defined(KKC_USE_NEON_DOTPROD)
    const uint8x16_t mask0f = vdupq_n_u8(0x0F);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, int8x16_t &w0, int8x16_t &w1, int8x16_t &w2, int8x16_t &w3) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            uint8x16_t b0 = vld1q_u8(gp + 4);
            uint8x16_t b1 = vld1q_u8(gp + 20);
            uint8x16_t h0, h1, h2, h3;
            neon_bits64_to_4x16(load_u64(gp + 36), 16, h0, h1, h2, h3);
            w0 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(b0, mask0f), h0));
            w1 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(b1, mask0f), h1));
            w2 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(b0, 4), h2));
            w3 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(b1, 4), h3));
        });
#else
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, uint8_t *wbuf) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            const uint8_t *lh = gp + 4;
            const uint64_t hi1 = load_u64(gp + 36);
            for (int j = 0; j < 32; ++j) {
                wbuf[j] = static_cast<uint8_t>((lh[j] & 0x0Fu) | (static_cast<uint32_t>((hi1 >> j) & 1ull) << 4));
                wbuf[j + 32] = static_cast<uint8_t>((lh[j] >> 4) | (static_cast<uint32_t>((hi1 >> (j + 32)) & 1ull) << 4));
            }
        });
#endif
}

// ---- QASYM_6 (G=64) ----
void gemm_q6_rows(const uint8_t *data, size_t NG, size_t r0, size_t r1,
                  const Q8Scratch &sc, int M, float *y, size_t R) {
    constexpr size_t gbytes = 52;
#if defined(KKC_USE_AVX512_VNNI)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
    const __m128i mask30 = _mm_set1_epi8(0x30);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm) -> __m512i {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            __m128i b0 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(gp + 4));
            __m128i b1 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(gp + 20));
            __m128i hv = _mm_loadu_si128(reinterpret_cast<const __m128i *>(gp + 36));
            __m128i q0 = _mm_or_si128(_mm_and_si128(b0, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 4), mask30));
            __m128i q1 = _mm_or_si128(_mm_and_si128(b1, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 2), mask30));
            __m128i q2 = _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b0, 4), mask0f), _mm_and_si128(hv, mask30));
            __m128i q3 = _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b1, 4), mask0f), _mm_and_si128(_mm_srli_epi16(hv, 2), mask30));
            __m256i q01 = _mm256_inserti128_si256(_mm256_castsi128_si256(q0), q1, 1);
            __m256i q23 = _mm256_inserti128_si256(_mm256_castsi128_si256(q2), q3, 1);
            return _mm512_inserti64x4(_mm512_castsi256_si512(q01), q23, 1);
        });
#elif defined(__AVX2__)
    const __m128i mask0f = _mm_set1_epi8(0x0F);
    const __m128i mask30 = _mm_set1_epi8(0x30);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, __m256i &wlo, __m256i &whi) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            __m128i b0 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(gp + 4));
            __m128i b1 = _mm_loadu_si128(reinterpret_cast<const __m128i *>(gp + 20));
            __m128i hv = _mm_loadu_si128(reinterpret_cast<const __m128i *>(gp + 36));
            __m128i q0 = _mm_or_si128(_mm_and_si128(b0, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 4), mask30));
            __m128i q1 = _mm_or_si128(_mm_and_si128(b1, mask0f), _mm_and_si128(_mm_slli_epi16(hv, 2), mask30));
            __m128i q2 = _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b0, 4), mask0f), _mm_and_si128(hv, mask30));
            __m128i q3 = _mm_or_si128(_mm_and_si128(_mm_srli_epi16(b1, 4), mask0f), _mm_and_si128(_mm_srli_epi16(hv, 2), mask30));
            wlo = _mm256_inserti128_si256(_mm256_castsi128_si256(q0), q1, 1);
            whi = _mm256_inserti128_si256(_mm256_castsi128_si256(q2), q3, 1);
        });
#elif defined(KKC_USE_NEON_DOTPROD)
    const uint8x16_t mask0f = vdupq_n_u8(0x0F);
    const uint8x16_t mask30 = vdupq_n_u8(0x30);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, int8x16_t &w0, int8x16_t &w1, int8x16_t &w2, int8x16_t &w3) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            uint8x16_t b0 = vld1q_u8(gp + 4);
            uint8x16_t b1 = vld1q_u8(gp + 20);
            uint8x16_t hv = vld1q_u8(gp + 36);
            w0 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(b0, mask0f), vandq_u8(vshlq_n_u8(hv, 4), mask30)));
            w1 = vreinterpretq_s8_u8(vorrq_u8(vandq_u8(b1, mask0f), vandq_u8(vshlq_n_u8(hv, 2), mask30)));
            w2 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(b0, 4), vandq_u8(hv, mask30)));
            w3 = vreinterpretq_s8_u8(vorrq_u8(vshrq_n_u8(b1, 4), vandq_u8(vshrq_n_u8(hv, 2), mask30)));
        });
#else
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, uint8_t *wbuf) {
            const uint8_t *gp = data + (r * NG + g) * gbytes;
            sc_w = half_to_float(load_u16(gp));
            eff_xm = half_to_float(load_u16(gp + 2));
            const uint8_t *lh = gp + 4;
            const uint8_t *h2 = gp + 36;
            for (int j = 0; j < 64; ++j) {
                uint32_t lo = (j < 32) ? (lh[j] & 0x0Fu) : (lh[j - 32] >> 4);
                uint32_t hi = (h2[j & 15] >> ((j >> 4) * 2)) & 0x03u;
                wbuf[j] = static_cast<uint8_t>(lo | (hi << 4));
            }
        });
#endif
}

// ---- MATQUANT_BP4 (G=64, runtime active_bits in {2, 3, 4}, true zero-touch bit-plane slicing!) ----
template <int ACTIVE_BITS>
void gemm_matquant_bp4_rows(const uint8_t *data, size_t R, size_t NG, size_t r0, size_t r1,
                            const Q8Scratch &sc, int M, float *y, const uint8_t *unpacked) {
    (void)unpacked;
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

#if defined(KKC_USE_AVX512_VNNI)
    const __m512i v4 = _mm512_set1_epi8(4);
    const __m512i v2 = _mm512_set1_epi8(2);
    const __m512i v1 = _mm512_set1_epi8(1);
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm) -> __m512i {
            const size_t idx = r * NG + g;
            sc_w = half_to_float(meta[2 * idx]);
            eff_xm = half_to_float(meta[2 * idx + 1]) + kMid * sc_w;
            __m512i q = _mm512_maskz_set1_epi8(static_cast<__mmask64>(plane3[idx]), 8);
            q = _mm512_mask_add_epi8(q, static_cast<__mmask64>(plane2[idx]), q, v4);
            if constexpr (ACTIVE_BITS >= 3) {
                q = _mm512_mask_add_epi8(q, static_cast<__mmask64>(plane1[idx]), q, v2);
            }
            if constexpr (ACTIVE_BITS >= 4) {
                q = _mm512_mask_add_epi8(q, static_cast<__mmask64>(plane0[idx]), q, v1);
            }
            return q;
        });
#elif defined(__AVX2__)
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, __m256i &wlo, __m256i &whi) {
            const size_t idx = r * NG + g;
            sc_w = half_to_float(meta[2 * idx]);
            eff_xm = half_to_float(meta[2 * idx + 1]) + kMid * sc_w;
            const uint64_t p3 = plane3[idx];
            const uint64_t p2 = plane2[idx];
            wlo = _mm256_or_si256(avx2_bits32_to_u8(static_cast<uint32_t>(p3), 8),
                                  avx2_bits32_to_u8(static_cast<uint32_t>(p2), 4));
            whi = _mm256_or_si256(avx2_bits32_to_u8(static_cast<uint32_t>(p3 >> 32), 8),
                                  avx2_bits32_to_u8(static_cast<uint32_t>(p2 >> 32), 4));
            if constexpr (ACTIVE_BITS >= 3) {
                const uint64_t p1 = plane1[idx];
                wlo = _mm256_or_si256(wlo, avx2_bits32_to_u8(static_cast<uint32_t>(p1), 2));
                whi = _mm256_or_si256(whi, avx2_bits32_to_u8(static_cast<uint32_t>(p1 >> 32), 2));
            }
            if constexpr (ACTIVE_BITS >= 4) {
                const uint64_t p0 = plane0[idx];
                wlo = _mm256_or_si256(wlo, avx2_bits32_to_u8(static_cast<uint32_t>(p0), 1));
                whi = _mm256_or_si256(whi, avx2_bits32_to_u8(static_cast<uint32_t>(p0 >> 32), 1));
            }
        });
#elif defined(KKC_USE_NEON_DOTPROD)
    if (unpacked) {
        // 2・3ビットは、4ビット値の下位ビットを落としたものと同じ
        const uint8x16_t keep = vdupq_n_u8(ACTIVE_BITS == 2 ? 0x0C : (ACTIVE_BITS == 3 ? 0x0E : 0x0F));
        gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
            [&](size_t r, size_t g, float &sc_w, float &eff_xm, int8x16_t &w0, int8x16_t &w1, int8x16_t &w2, int8x16_t &w3) {
                const size_t idx = r * NG + g;
                sc_w = half_to_float(meta[2 * idx]);
                eff_xm = half_to_float(meta[2 * idx + 1]) + kMid * sc_w;
                const uint8_t *u = unpacked + idx * 64;
                w0 = vreinterpretq_s8_u8(vandq_u8(vld1q_u8(u), keep));
                w1 = vreinterpretq_s8_u8(vandq_u8(vld1q_u8(u + 16), keep));
                w2 = vreinterpretq_s8_u8(vandq_u8(vld1q_u8(u + 32), keep));
                w3 = vreinterpretq_s8_u8(vandq_u8(vld1q_u8(u + 48), keep));
            });
        return;
    }
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, int8x16_t &w0, int8x16_t &w1, int8x16_t &w2, int8x16_t &w3) {
            const size_t idx = r * NG + g;
            sc_w = half_to_float(meta[2 * idx]);
            eff_xm = half_to_float(meta[2 * idx + 1]) + kMid * sc_w;
            uint8x16_t a0, a1, a2, a3, b0, b1, b2, b3;
            neon_bits64_to_4x16(plane3[idx], 8, a0, a1, a2, a3);
            neon_bits64_to_4x16(plane2[idx], 4, b0, b1, b2, b3);
            a0 = vorrq_u8(a0, b0); a1 = vorrq_u8(a1, b1);
            a2 = vorrq_u8(a2, b2); a3 = vorrq_u8(a3, b3);
            if constexpr (ACTIVE_BITS >= 3) {
                neon_bits64_to_4x16(plane1[idx], 2, b0, b1, b2, b3);
                a0 = vorrq_u8(a0, b0); a1 = vorrq_u8(a1, b1);
                a2 = vorrq_u8(a2, b2); a3 = vorrq_u8(a3, b3);
            }
            if constexpr (ACTIVE_BITS >= 4) {
                neon_bits64_to_4x16(plane0[idx], 1, b0, b1, b2, b3);
                a0 = vorrq_u8(a0, b0); a1 = vorrq_u8(a1, b1);
                a2 = vorrq_u8(a2, b2); a3 = vorrq_u8(a3, b3);
            }
            w0 = vreinterpretq_s8_u8(a0); w1 = vreinterpretq_s8_u8(a1);
            w2 = vreinterpretq_s8_u8(a2); w3 = vreinterpretq_s8_u8(a3);
        });
#else
    gemm_q8_batched_impl(NG, r0, r1, sc, M, y, R,
        [&](size_t r, size_t g, float &sc_w, float &eff_xm, uint8_t *wbuf) {
            const size_t idx = r * NG + g;
            sc_w = half_to_float(meta[2 * idx]);
            eff_xm = half_to_float(meta[2 * idx + 1]) + kMid * sc_w;
            const uint64_t p3 = plane3[idx];
            const uint64_t p2 = plane2[idx];
            const uint64_t p1 = (ACTIVE_BITS >= 3) ? plane1[idx] : 0ull;
            const uint64_t p0 = (ACTIVE_BITS >= 4) ? plane0[idx] : 0ull;
            for (int j = 0; j < 64; ++j) {
                uint8_t q = static_cast<uint8_t>((((p3 >> j) & 1ull) << 3) | (((p2 >> j) & 1ull) << 2));
                if constexpr (ACTIVE_BITS >= 3) q |= static_cast<uint8_t>(((p1 >> j) & 1ull) << 1);
                if constexpr (ACTIVE_BITS >= 4) q |= static_cast<uint8_t>((p0 >> j) & 1ull);
                wbuf[j] = q;
            }
        });
#endif
}

}  // namespace

bool matquant_prefers_unpacked() {
#if defined(KKC_USE_NEON_DOTPROD)
    return true;
#else
    return false;
#endif
}

size_t matquant_unpacked_size(const TensorView &w) {
    if (w.dtype != KKCL_DTYPE_MATQUANT_BP4 || w.ndim != 2 || (w.group_size != 0 && w.group_size != 64)) return 0;
    const size_t N = w.rows() * ((w.cols() + 63) / 64);
    if (w.data_bytes < align_up(N * 4) + 3 * align_up(N * 8) + N * 8) return 0;
    return N * 64;
}

void unpack_matquant_bp4(const TensorView &w, uint8_t *out) {
    const size_t N = matquant_unpacked_size(w) / 64;
    const size_t off_p3 = align_up(N * 4);
    const size_t p_stride = align_up(N * 8);
    const uint64_t *planes[4];  // 値の 8, 4, 2, 1 の位
    for (size_t k = 0; k < 4; ++k) planes[k] = reinterpret_cast<const uint64_t *>(w.data + off_p3 + k * p_stride);
    for (size_t i = 0; i < N; ++i) {
        const uint64_t p3 = planes[0][i], p2 = planes[1][i], p1 = planes[2][i], p0 = planes[3][i];
        for (int j = 0; j < 64; ++j) {
            out[i * 64 + static_cast<size_t>(j)] = static_cast<uint8_t>(
                (((p3 >> j) & 1ull) << 3) | (((p2 >> j) & 1ull) << 2) | (((p1 >> j) & 1ull) << 1) | ((p0 >> j) & 1ull));
        }
    }
}

void linear_forward(ThreadPool &pool,
                    const TensorView &w,
                    const float *x,
                    int M,
                    float *y,
                    int active_bits) {
    const size_t R = w.rows();
    const size_t D = w.cols();
    // 1つの塊が小さすぎると受け渡しのほうが高くつくので、掛け算の回数で下限を決める
    constexpr size_t kMinChunkMacs = 48 * 1024;
    const size_t row_macs = std::max<size_t>(1, D * static_cast<size_t>(M));
    const size_t kGrain = std::max<size_t>(16, (kMinChunkMacs + row_macs - 1) / row_macs);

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
    if (G == 64u && (w.dtype == KKCL_DTYPE_MATQUANT_BP4 ||
                     w.dtype == KKCL_DTYPE_QASYM_4 ||
                     w.dtype == KKCL_DTYPE_QASYM_5 ||
                     w.dtype == KKCL_DTYPE_QASYM_6)) {
        const size_t NG = (D + 63) / 64;
        Q8Scratch &sc = g_q8_scratch;
        quantize_x_q8_64(pool, x, M, D, sc);

        if (w.dtype == KKCL_DTYPE_MATQUANT_BP4) {
            const int b = std::max(2, std::min(4, active_bits));
            if (b == 2) {
                pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                    gemm_matquant_bp4_rows<2>(w.data, R, NG, r0, r1, sc, M, y, w.unpacked);
                });
            } else if (b == 3) {
                pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                    gemm_matquant_bp4_rows<3>(w.data, R, NG, r0, r1, sc, M, y, w.unpacked);
                });
            } else {
                pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                    gemm_matquant_bp4_rows<4>(w.data, R, NG, r0, r1, sc, M, y, w.unpacked);
                });
            }
            return;
        }
        if (w.dtype == KKCL_DTYPE_QASYM_4) {
            pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                gemm_q4_rows(w.data, NG, r0, r1, sc, M, y, R);
            });
            return;
        }
        if (w.dtype == KKCL_DTYPE_QASYM_5) {
            pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                gemm_q5_rows(w.data, NG, r0, r1, sc, M, y, R);
            });
            return;
        }
        if (w.dtype == KKCL_DTYPE_QASYM_6) {
            pool.parallel_for(R, kGrain, [&](int, size_t r0, size_t r1) {
                gemm_q6_rows(w.data, NG, r0, r1, sc, M, y, R);
            });
            return;
        }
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
