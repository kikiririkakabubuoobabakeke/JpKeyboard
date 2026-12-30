// Kotlin（dev.jpkeyboard.engine.NativeConverter）と変換の中核をつなぐ。ここには変換の処理を書かない。
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <string_view>
#include <thread>
#include <unistd.h>
#include <vector>

#include <android/log.h>

#include "jpconv.h"
#include "jpconv_loop_adapter.h"
#include "llama.h"

namespace {

static_assert(sizeof(jint) == sizeof(int), "jint must match int");
static_assert(sizeof(jint) == sizeof(uint32_t), "jint must match uint32_t");
static_assert(sizeof(jfloat) == sizeof(float), "jfloat must match float");

jclass g_string_class = nullptr;

jclass string_class(JNIEnv *env) {
    if (g_string_class) return g_string_class;
    return env->FindClass("java/lang/String");
}

constexpr size_t kInitialOutBuf = 16 * 1024;
constexpr size_t kMaxOutBuf = 256 * 1024;

std::vector<char> &tls_out_buf() {
    thread_local std::vector<char> buf(kInitialOutBuf);
    return buf;
}

template <class Fn>
int call_with_growing_buf(std::vector<char> &buf, Fn &&fn) {
    if (buf.size() < kInitialOutBuf) buf.resize(kInitialOutBuf);
    while (true) {
        const int rc = fn(buf.data(), static_cast<int>(buf.size()));
        if (rc != JPCONV_ERR_BUFFER) return rc;
        if (buf.size() >= kMaxOutBuf) return JPCONV_ERR_BUFFER;
        buf.resize(std::min(buf.size() * 2, kMaxOutBuf));
    }
}

std::string to_utf8(JNIEnv *env, jstring s) {
    if (!s) return {};
    // GetStringUTFChars は修正 UTF-8 なので、UTF-16 から自前で変換する（絵文字などのサロゲートペア対策）
    const jsize len = env->GetStringLength(s);
    if (len <= 0) return {};
    const jchar *chars = env->GetStringChars(s, nullptr);
    if (!chars) return {};
    std::string out;
    out.reserve(static_cast<size_t>(len) * 3);
    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (chars[i + 1] - 0xDC00);
            ++i;
        } else if (cp >= 0xD800 && cp <= 0xDFFF) {
            continue;  // 片割れのサロゲートは捨てる
        }
        if (cp < 0x80) out += static_cast<char>(cp);
        else if (cp < 0x800) { out += static_cast<char>(0xC0 | (cp >> 6)); out += static_cast<char>(0x80 | (cp & 0x3F)); }
        else if (cp < 0x10000) { out += static_cast<char>(0xE0 | (cp >> 12)); out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F)); out += static_cast<char>(0x80 | (cp & 0x3F)); }
        else { out += static_cast<char>(0xF0 | (cp >> 18)); out += static_cast<char>(0x80 | ((cp >> 12) & 0x3F)); out += static_cast<char>(0x80 | ((cp >> 6) & 0x3F)); out += static_cast<char>(0x80 | (cp & 0x3F)); }
    }
    env->ReleaseStringChars(s, chars);
    return out;
}

jstring from_utf8(JNIEnv *env, std::string_view s) {
    std::u16string u;
    u.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        const auto b0 = static_cast<unsigned char>(s[i]);
        if (b0 < 0x80) {
            u += static_cast<char16_t>(b0);
            ++i;
            continue;
        }
        uint32_t cp = 0;
        uint32_t min_cp = 0;
        size_t n = 0;
        if ((b0 & 0xE0) == 0xC0) { cp = b0 & 0x1F; min_cp = 0x80; n = 2; }
        else if ((b0 & 0xF0) == 0xE0) { cp = b0 & 0x0F; min_cp = 0x800; n = 3; }
        else if ((b0 & 0xF8) == 0xF0) { cp = b0 & 0x07; min_cp = 0x10000; n = 4; }
        else {
            u += static_cast<char16_t>(0xFFFD);
            ++i;
            continue;
        }
        bool valid = (i + n <= s.size());
        if (valid) {
            for (size_t k = 1; k < n; ++k) {
                const auto bk = static_cast<unsigned char>(s[i + k]);
                if ((bk & 0xC0) != 0x80) { valid = false; break; }
                cp = (cp << 6) | (bk & 0x3F);
            }
        }
        if (!valid || cp < min_cp || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            u += static_cast<char16_t>(0xFFFD);
            ++i;
            continue;
        }
        i += n;
        if (cp >= 0x10000) {
            cp -= 0x10000;
            u += static_cast<char16_t>(0xD800 + (cp >> 10));
            u += static_cast<char16_t>(0xDC00 + (cp & 0x3FF));
        } else {
            u += static_cast<char16_t>(cp);
        }
    }
    return env->NewString(reinterpret_cast<const jchar *>(u.data()), static_cast<jsize>(u.size()));
}

jobjectArray pack_string_array(JNIEnv *env, const char *buf, size_t buf_size, int n) {
    jclass cls = string_class(env);
    if (!cls || env->ExceptionCheck()) return nullptr;
    jobjectArray out = env->NewObjectArray(n, cls, nullptr);
    if (!out || env->ExceptionCheck()) return nullptr;
    size_t off = 0;
    for (int i = 0; i < n; ++i) {
        if (off >= buf_size) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        const char *p = buf + off;
        const void *nul = std::memchr(p, '\0', buf_size - off);
        const size_t len = nul ? static_cast<size_t>(static_cast<const char *>(nul) - p) : (buf_size - off);
        jstring js = from_utf8(env, std::string_view(p, len));
        if (!js || env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        env->SetObjectArrayElement(out, i, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        off += len + 1;
    }
    return out;
}

// llama.cpp の Vulkan の部分は、失敗の理由を標準エラーに直接書く。Android では見えないので logcat（JpKbd.stderr）に回す
void redirect_stderr_to_logcat() {
    static std::once_flag once;
    std::call_once(once, [] {
        int fds[2];
        if (pipe(fds) != 0) return;
        dup2(fds[1], STDERR_FILENO);
        close(fds[1]);
        std::setvbuf(stderr, nullptr, _IOLBF, 0);
        std::thread([fd = fds[0]] {
            FILE *in = fdopen(fd, "r");
            char line[512];
            while (in && std::fgets(line, sizeof(line), in)) __android_log_write(ANDROID_LOG_WARN, "JpKbd.stderr", line);
        }).detach();
    });
}

// GPU を使うときは、どの機能が使われたか分かるように情報のログも出す
std::atomic<int> g_llama_log_min{GGML_LOG_LEVEL_WARN};

jpconv_model *handle(jlong h) { return reinterpret_cast<jpconv_model *>(h); }

// llama.cpp のログは標準エラーに出るので、Android では見えない。警告以上を logcat（JpKbd.llama）に回す。
// 入力の中身は llama.cpp のログには出ない
void llama_to_logcat(ggml_log_level level, const char *text, void *) {
    static std::atomic<int> last{GGML_LOG_LEVEL_INFO};
    int cur;
    if (level != GGML_LOG_LEVEL_CONT) {
        cur = static_cast<int>(level);
        last.store(cur, std::memory_order_relaxed);
    } else {
        cur = last.load(std::memory_order_relaxed);
    }
    if (cur < g_llama_log_min.load(std::memory_order_relaxed)) return;
    __android_log_write(cur >= GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR
                                                    : cur >= GGML_LOG_LEVEL_WARN ? ANDROID_LOG_WARN : ANDROID_LOG_INFO,
                        "JpKbd.llama", text ? text : "");
}

void init_llama_logging(jint gpuLayers) {
    g_llama_log_min.store(gpuLayers > 0 ? GGML_LOG_LEVEL_INFO : GGML_LOG_LEVEL_WARN, std::memory_order_relaxed);
    static std::once_flag log_once;
    std::call_once(log_once, [] { llama_log_set(llama_to_logcat, nullptr); });
    if (gpuLayers > 0) redirect_stderr_to_logcat();
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (!vm || vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass local = env->FindClass("java/lang/String");
    if (!local) return JNI_ERR;
    g_string_class = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    if (!g_string_class) return JNI_ERR;
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *) {
    JNIEnv *env = nullptr;
    if (!vm || vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK || !env) return;
    if (g_string_class) {
        env->DeleteGlobalRef(g_string_class);
        g_string_class = nullptr;
    }
}

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_load(JNIEnv *env, jobject, jstring path, jint threads, jint seqMax, jint nCtx,
                                                jint gpuLayers) {
    if (!path) return 0;
    const std::string p = to_utf8(env, path);
    init_llama_logging(gpuLayers);
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers, 0, 0, 0};
    return reinterpret_cast<jlong>(jpconv_model_load(p.c_str(), &params));
}

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_loadEx(JNIEnv *env, jobject, jstring path, jint threads, jint seqMax, jint nCtx,
                                                  jint gpuLayers, jint nOutputsMax, jboolean kvQ8) {
    if (!path) return 0;
    const std::string p = to_utf8(env, path);
    init_llama_logging(gpuLayers);
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers, 0, nOutputsMax, kvQ8 ? 1 : 0};
    return reinterpret_cast<jlong>(jpconv_model_load(p.c_str(), &params));
}

// 開いてあるファイル（APK）の offset バイト目から始まるモデルを読む。書き出したファイルを使わずに済む
JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_loadFd(JNIEnv *, jobject, jint fd, jlong offset, jint threads, jint seqMax,
                                                  jint nCtx, jint gpuLayers) {
    init_llama_logging(gpuLayers);
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers, 0, 0, 0};
    return reinterpret_cast<jlong>(jpconv_model_load_fd(fd, offset, &params));
}

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_loadFdEx(JNIEnv *, jobject, jint fd, jlong offset, jint threads, jint seqMax,
                                                    jint nCtx, jint gpuLayers, jint nOutputsMax, jboolean kvQ8) {
    init_llama_logging(gpuLayers);
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers, 0, nOutputsMax, kvQ8 ? 1 : 0};
    return reinterpret_cast<jlong>(jpconv_model_load_fd(fd, offset, &params));
}

// zenz 以外（LFM3 など）のモデルを読む。トークナイザーの上書きをしない。
JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_loadRaw(JNIEnv *env, jobject, jstring path, jint threads, jint seqMax,
                                                   jint nCtx, jint gpuLayers) {
    if (!path) return 0;
    const std::string p = to_utf8(env, path);
    init_llama_logging(gpuLayers);
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers, 1, 0, 0};
    return reinterpret_cast<jlong>(jpconv_model_load(p.c_str(), &params));
}

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_loadRawEx(JNIEnv *env, jobject, jstring path, jint threads, jint seqMax,
                                                     jint nCtx, jint gpuLayers, jint nOutputsMax, jboolean kvQ8) {
    if (!path) return 0;
    const std::string p = to_utf8(env, path);
    init_llama_logging(gpuLayers);
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers, 1, nOutputsMax, kvQ8 ? 1 : 0};
    return reinterpret_cast<jlong>(jpconv_model_load(p.c_str(), &params));
}

// 既存モデルの重み・語彙を共有して新しい推論コンテキストだけを作る
JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_fork(JNIEnv *, jobject, jlong h, jint threads, jint seqMax, jint nCtx,
                                                jint nOutputsMax, jboolean kvQ8) {
    if (!h) return 0;
    jpconv_model_params params{threads, seqMax, nCtx, 0, 0, nOutputsMax, kvQ8 ? 1 : 0};
    return reinterpret_cast<jlong>(jpconv_model_fork(handle(h), &params));
}

// GPU の機能を個別に止める環境変数（GGML_VK_DISABLE_... など）を入れる。モデルを読み込む前に呼ぶ
JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_setEnv(JNIEnv *env, jobject, jstring name, jstring value) {
    if (!name || !value) return;
    const std::string n = to_utf8(env, name);
    const std::string v = to_utf8(env, value);
    if (!n.empty()) setenv(n.c_str(), v.c_str(), 1);
}

JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_free(JNIEnv *, jobject, jlong h) {
    jpconv_model_free(handle(h));
}

JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_cancel(JNIEnv *, jobject, jlong h) {
    jpconv_cancel(handle(h));
}

// 戻り値：候補の配列。scoresOut に各候補の対数確率を入れる。打ち切り・失敗なら null
JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_generate(JNIEnv *env, jobject, jlong h,
                                                     jstring profile, jstring left, jstring right, jstring reading,
                                                     jstring topic, jstring style, jstring preference,
                                                     jint branches, jboolean includeNoContext, jint maxTokens,
                                                     jfloatArray scoresOut) {
    if (!h || !reading || !scoresOut) return nullptr;
    const int max_candidates = env->GetArrayLength(scoresOut);
    if (max_candidates <= 0) return nullptr;
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    const std::string t = to_utf8(env, topic), s = to_utf8(env, style), pref = to_utf8(env, preference);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str(), t.c_str(), s.c_str(), pref.c_str()};
    jpconv_generate_params gp{branches, includeNoContext ? 1 : 0, maxTokens};
    auto &buf = tls_out_buf();
    std::vector<float> scores(static_cast<size_t>(max_candidates));
    const int n = call_with_growing_buf(buf, [&](char *out_buf, int out_size) {
        return jpconv_generate(handle(h), &cond, rd.c_str(), &gp, out_buf, out_size, scores.data(), max_candidates);
    });
    if (n < 0) return nullptr;
    jobjectArray out = pack_string_array(env, buf.data(), buf.size(), n);
    if (!out) return nullptr;
    if (n > 0) {
        env->SetFloatArrayRegion(scoresOut, 0, n, scores.data());
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}

// zenz 以外のモデルに生のプロンプトを渡し、貪欲法の続きを返す。打ち切り・失敗なら null
JNIEXPORT jstring JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_generateRaw(JNIEnv *env, jobject, jlong h, jstring prompt, jint maxTokens) {
    if (!h || !prompt || maxTokens <= 0) return nullptr;
    const std::string p = to_utf8(env, prompt);
    auto &buf = tls_out_buf();
    const int n = call_with_growing_buf(buf, [&](char *out_buf, int out_size) {
        return jpconv_generate_raw(handle(h), p.c_str(), maxTokens, out_buf, out_size);
    });
    if (n < 0) return nullptr;
    jstring res = from_utf8(env, std::string_view(buf.data(), static_cast<size_t>(n)));
    return env->ExceptionCheck() ? nullptr : res;
}

// 戻り値：各候補の対数確率。打ち切り・失敗なら null
JNIEXPORT jfloatArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_score(JNIEnv *env, jobject, jlong h,
                                                  jstring profile, jstring left, jstring right, jstring reading,
                                                  jobjectArray candidates) {
    if (!h || !reading || !candidates) return nullptr;
    const int n = env->GetArrayLength(candidates);
    if (n <= 0) return nullptr;
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str(), nullptr, nullptr, nullptr};
    std::vector<std::string> cands(static_cast<size_t>(n));
    std::vector<const char *> ptrs(static_cast<size_t>(n));
    for (int i = 0; i < n; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(candidates, i));
        if (env->ExceptionCheck()) return nullptr;
        cands[i] = to_utf8(env, js);
        if (js) env->DeleteLocalRef(js);
        ptrs[i] = cands[i].c_str();
    }
    std::vector<float> scores(static_cast<size_t>(n));
    if (jpconv_score(handle(h), &cond, rd.c_str(), ptrs.data(), n, scores.data()) != JPCONV_OK) return nullptr;
    jfloatArray out = env->NewFloatArray(n);
    if (!out || env->ExceptionCheck()) return nullptr;
    env->SetFloatArrayRegion(out, 0, n, scores.data());
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(out);
        return nullptr;
    }
    return out;
}

// 戻り値：確かめ直した候補の配列（検証役の確率の高い順）。scoresOut に各候補の対数確率を入れる。打ち切り・失敗なら null
JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_refine(JNIEnv *env, jobject, jlong drafter, jlong verifier,
                                                   jstring profile, jstring left, jstring right, jstring reading,
                                                   jstring topic, jstring style, jstring preference,
                                                   jobjectArray drafts, jint maxTokens, jint alternatives,
                                                   jlong dict, jfloat dictWeight, jfloat userWordBonus,
                                                   jfloatArray scoresOut) {
    if (!verifier || !reading || !drafts || !scoresOut) return nullptr;
    const int max_candidates = env->GetArrayLength(scoresOut);
    if (max_candidates <= 0) return nullptr;
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    const std::string t = to_utf8(env, topic), s = to_utf8(env, style), pref = to_utf8(env, preference);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str(), t.c_str(), s.c_str(), pref.c_str()};
    const int n_drafts = env->GetArrayLength(drafts);
    std::vector<std::string> cands(static_cast<size_t>(n_drafts));
    std::vector<const char *> ptrs(static_cast<size_t>(n_drafts));
    for (int i = 0; i < n_drafts; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(drafts, i));
        if (env->ExceptionCheck()) return nullptr;
        cands[i] = to_utf8(env, js);
        if (js) env->DeleteLocalRef(js);
        ptrs[i] = cands[i].c_str();
    }
    jpconv_refine_params rp{maxTokens, 0, alternatives, 0,
                            reinterpret_cast<jpconv_dict *>(dict), dictWeight, userWordBonus};
    auto &buf = tls_out_buf();
    std::vector<float> scores(static_cast<size_t>(max_candidates));
    const int n = call_with_growing_buf(buf, [&](char *out_buf, int out_size) {
        return jpconv_refine(handle(drafter), handle(verifier), &cond, rd.c_str(), ptrs.data(), n_drafts, &rp,
                             out_buf, out_size, scores.data(), max_candidates);
    });
    if (n < 0) return nullptr;
    jobjectArray out = pack_string_array(env, buf.data(), buf.size(), n);
    if (!out) return nullptr;
    if (n > 0) {
        env->SetFloatArrayRegion(scoresOut, 0, n, scores.data());
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictLoad(JNIEnv *env, jobject, jstring path) {
    const std::string p = to_utf8(env, path);
    return reinterpret_cast<jlong>(jpconv_dict_load(p.c_str()));
}

// 開いてあるファイル（APK）の offset バイト目から length バイトを辞書として読む。失敗なら 0
JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictLoadFd(JNIEnv *, jobject, jint fd, jlong offset, jlong length) {
    return reinterpret_cast<jlong>(jpconv_dict_load_fd(fd, offset, length));
}

JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictFree(JNIEnv *, jobject, jlong h) {
    jpconv_dict_free(reinterpret_cast<jpconv_dict *>(h));
}

// 登録した語を入れ替える。戻り値は入った語の数
JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictSetUserWords(JNIEnv *env, jobject, jlong h,
                                                             jobjectArray readings, jobjectArray words) {
    if (!h || !readings || !words) return JPCONV_ERR_INVALID;
    const int n = env->GetArrayLength(readings);
    if (env->GetArrayLength(words) != n) return JPCONV_ERR_INVALID;
    std::vector<std::string> rs(static_cast<size_t>(n)), ws(static_cast<size_t>(n));
    std::vector<const char *> rp(static_cast<size_t>(n)), wp(static_cast<size_t>(n));
    for (int i = 0; i < n; ++i) {
        auto jr = static_cast<jstring>(env->GetObjectArrayElement(readings, i));
        auto jw = static_cast<jstring>(env->GetObjectArrayElement(words, i));
        if (env->ExceptionCheck()) {
            if (jr) env->DeleteLocalRef(jr);
            if (jw) env->DeleteLocalRef(jw);
            return JPCONV_ERR_INVALID;
        }
        rs[i] = to_utf8(env, jr);
        ws[i] = to_utf8(env, jw);
        if (jr) env->DeleteLocalRef(jr);
        if (jw) env->DeleteLocalRef(jw);
        rp[i] = rs[i].c_str();
        wp[i] = ws[i].c_str();
    }
    return jpconv_dict_set_user_words(reinterpret_cast<jpconv_dict *>(h), rp.data(), wp.data(), n);
}

// 位置ごとの打ち間違いの候補（隣のキー）を使って、打ち間違いを直した読みを求める。直す必要がなければ null。
// marginOut[0] に直す根拠の強さを入れる。kanaTable なら、濁点などの付け忘れの表（かなを直接打つ入力用）も使う
JNIEXPORT jstring JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictCorrectReadingEx(JNIEnv *env, jobject, jlong h, jstring reading,
                                                                 jintArray positions, jintArray chars, jfloatArray weights,
                                                                 jboolean kanaTable, jfloatArray marginOut) {
    if (!h || !reading || !positions || !chars || !weights) return nullptr;
    const jsize n = env->GetArrayLength(positions);
    if (env->GetArrayLength(chars) != n || env->GetArrayLength(weights) != n) return nullptr;
    const std::string rd = to_utf8(env, reading);
    std::vector<jint> pos(static_cast<size_t>(n)), cs(static_cast<size_t>(n));
    std::vector<jfloat> ws(static_cast<size_t>(n));
    if (n > 0) {
        env->GetIntArrayRegion(positions, 0, n, pos.data());
        env->GetIntArrayRegion(chars, 0, n, cs.data());
        env->GetFloatArrayRegion(weights, 0, n, ws.data());
        if (env->ExceptionCheck()) return nullptr;
    }
    auto &buf = tls_out_buf();
    float margin = 0;
    const int rc = call_with_growing_buf(buf, [&](char *out_buf, int out_size) {
        return jpconv_dict_correct_reading_ex(
            reinterpret_cast<jpconv_dict *>(h), rd.c_str(),
            reinterpret_cast<const int *>(pos.data()),
            reinterpret_cast<const uint32_t *>(cs.data()),
            ws.data(), static_cast<int>(n), kanaTable ? 1 : 0,
            out_buf, out_size, &margin);
    });
    if (rc != 1) return nullptr;
    if (marginOut != nullptr && env->GetArrayLength(marginOut) >= 1) {
        env->SetFloatArrayRegion(marginOut, 0, 1, &margin);
        if (env->ExceptionCheck()) return nullptr;
    }
    jstring res = from_utf8(env, std::string_view(buf.data()));
    return env->ExceptionCheck() ? nullptr : res;
}

// 戻り値：辞書だけで変換した候補（辞書の点数の高い順）。失敗なら null
JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictConvert(JNIEnv *env, jobject, jlong h, jstring reading, jint maxCandidates,
                                                       jfloatArray scoresOut) {
    if (!h || !reading || maxCandidates <= 0) return nullptr;
    const std::string rd = to_utf8(env, reading);
    auto &buf = tls_out_buf();
    std::vector<float> scores(static_cast<size_t>(maxCandidates));
    const int n = call_with_growing_buf(buf, [&](char *out_buf, int out_size) {
        return jpconv_dict_convert(reinterpret_cast<jpconv_dict *>(h), rd.c_str(), out_buf, out_size,
                                   scores.data(), maxCandidates);
    });
    if (n < 0) return nullptr;
    if (scoresOut != nullptr && n > 0) {
        const jsize room = env->GetArrayLength(scoresOut);
        if (room > 0) {
            env->SetFloatArrayRegion(scoresOut, 0, n < room ? n : room, scores.data());
            if (env->ExceptionCheck()) return nullptr;
        }
    }
    return pack_string_array(env, buf.data(), buf.size(), n);
}

JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictWordEnd(JNIEnv *env, jobject, jlong h, jstring reading, jint from,
                                                       jintArray cuts, jfloatArray cutConfidence) {
    if (!h || !reading) return JPCONV_ERR_INVALID;
    const jsize n = (cuts && cutConfidence)
                        ? std::min(env->GetArrayLength(cuts), env->GetArrayLength(cutConfidence))
                        : 0;
    std::vector<jint> cs(static_cast<size_t>(n));
    std::vector<jfloat> cc(static_cast<size_t>(n));
    if (n > 0) {
        env->GetIntArrayRegion(cuts, 0, n, cs.data());
        env->GetFloatArrayRegion(cutConfidence, 0, n, cc.data());
        if (env->ExceptionCheck()) return JPCONV_ERR_INVALID;
    }
    const std::string rd = to_utf8(env, reading);
    return jpconv_dict_word_end_at(reinterpret_cast<jpconv_dict *>(h), rd.c_str(), from,
                                   reinterpret_cast<const int *>(cs.data()), cc.data(), static_cast<int>(n));
}

JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictFirstClauseEnd(JNIEnv *env, jobject, jlong h, jstring reading) {
    if (!h || !reading) return JPCONV_ERR_INVALID;
    const std::string rd = to_utf8(env, reading);
    return jpconv_dict_first_clause_end(reinterpret_cast<jpconv_dict *>(h), rd.c_str());
}

// 戻り値：text（表示している変換結果）を語の並びとして読んだときの、最初の文節の終わり（文字数）。切れ目がなければ 0。
// text を語の並びとして読めなければ -1
JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictFirstClauseEndOf(JNIEnv *env, jobject, jlong h, jstring reading,
                                                                jstring text) {
    if (!h || !reading || !text) return -1;
    const std::string rd = to_utf8(env, reading);
    const std::string tx = to_utf8(env, text);
    int aligned = 0;
    const int end = jpconv_dict_first_clause_end_of(reinterpret_cast<jpconv_dict *>(h), rd.c_str(), tx.c_str(), &aligned);
    return aligned && end >= 0 ? end : -1;
}

// 戻り値：texts それぞれの、読みの先頭 prefixChars 文字ぶんに当たる部分。対応が付かないものは null。失敗なら null
JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictAlignPrefix(JNIEnv *env, jobject, jlong h, jstring reading,
                                                           jint prefixChars, jobjectArray texts) {
    if (!h || !reading || !texts) return nullptr;
    const std::string rd = to_utf8(env, reading);
    const int n = env->GetArrayLength(texts);
    std::vector<std::string> ts(static_cast<size_t>(n));
    std::vector<const char *> ptrs(static_cast<size_t>(n));
    for (int i = 0; i < n; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(texts, i));
        if (env->ExceptionCheck()) return nullptr;
        ts[i] = to_utf8(env, js);
        if (js) env->DeleteLocalRef(js);
        ptrs[i] = ts[i].c_str();
    }
    std::vector<int> offsets(static_cast<size_t>(n), -1);
    if (jpconv_dict_align_prefix(reinterpret_cast<jpconv_dict *>(h), rd.c_str(), prefixChars, ptrs.data(), n,
                                 offsets.data()) < 0) {
        return nullptr;
    }
    jclass cls = string_class(env);
    if (!cls || env->ExceptionCheck()) return nullptr;
    jobjectArray out = env->NewObjectArray(n, cls, nullptr);
    if (!out || env->ExceptionCheck()) return nullptr;
    for (int i = 0; i < n; ++i) {
        if (offsets[i] <= 0 || static_cast<size_t>(offsets[i]) > ts[i].size()) continue;
        jstring js = from_utf8(env, std::string_view(ts[i].data(), static_cast<size_t>(offsets[i])));
        if (!js || env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
        env->SetObjectArrayElement(out, i, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(out);
            return nullptr;
        }
    }
    return out;
}

// =========================================================================
// Looped Transformer KKC エンジン（dev.jpkeyboard.engine.NativeLoopConverter）
// =========================================================================

namespace {
jpconv_loop_engine *loop_handle(jlong h) { return reinterpret_cast<jpconv_loop_engine *>(h); }

void fill_loop_params(JNIEnv *env, jpconv_loop_params &p, jint threads, jint maxCtx, jboolean fp16Kv,
                      jintArray prefixBits, jintArray finalBits, jboolean omitEmptyLctx) {
    p = jpconv_loop_default_params();
    p.n_threads = threads > 0 ? threads : 4;
    p.max_ctx = maxCtx > 0 ? maxCtx : 512;
    p.fp16_kv = fp16Kv ? 1 : 0;
    p.omit_empty_lctx = omitEmptyLctx ? 1 : 0;
    if (prefixBits) {
        const jsize n = std::min<jsize>(8, env->GetArrayLength(prefixBits));
        if (n > 0) {
            jint tmp[8] = {};
            env->GetIntArrayRegion(prefixBits, 0, n, tmp);
            if (!env->ExceptionCheck()) {
                p.n_prefix_bits = static_cast<int>(n);
                for (jsize i = 0; i < n; ++i) p.prefix_bits[i] = tmp[i];
            }
        }
    }
    if (finalBits) {
        const jsize n = std::min<jsize>(8, env->GetArrayLength(finalBits));
        if (n > 0) {
            jint tmp[8] = {};
            env->GetIntArrayRegion(finalBits, 0, n, tmp);
            if (!env->ExceptionCheck()) {
                p.n_final_bits = static_cast<int>(n);
                for (jsize i = 0; i < n; ++i) p.final_bits[i] = tmp[i];
            }
        }
    }
}
struct LoopJniInputs {
    std::vector<std::string> e_surf, e_read, e_cls, e_ex;
    std::vector<std::vector<std::string>> e_sub;
    std::vector<std::vector<const char *>> e_sub_ptrs;
    std::vector<jint> e_slot;
    std::vector<kkc_loop_entry> entries;
    std::vector<std::string> s_strs;
    std::vector<kkc_loop_soft_char> soft_vec;
};

bool parse_loop_inputs(JNIEnv *env,
                       jobjectArray entrySurfaces, jobjectArray entryReadings,
                       jobjectArray entryClasses, jobjectArray entryRelated,
                       jobjectArray entryExamples, jintArray entrySlots,
                       jintArray softPositions, jobjectArray softChars,
                       jfloatArray softWeights,
                       LoopJniInputs &out) {
    if (entrySurfaces && entryReadings && entrySlots) {
        const jsize ne = std::min({env->GetArrayLength(entrySurfaces), env->GetArrayLength(entryReadings),
                                   env->GetArrayLength(entrySlots), static_cast<jsize>(16)});
        if (ne > 0) {
            out.e_surf.resize(static_cast<size_t>(ne));
            out.e_read.resize(static_cast<size_t>(ne));
            out.e_cls.resize(static_cast<size_t>(ne));
            out.e_slot.resize(static_cast<size_t>(ne));
            out.e_ex.resize(static_cast<size_t>(ne));
            out.e_sub.resize(static_cast<size_t>(ne));
            out.e_sub_ptrs.resize(static_cast<size_t>(ne));
            const auto string_at = [env](jobjectArray arr, jsize i) -> std::string {
                if (!arr || i >= env->GetArrayLength(arr)) return {};
                auto js = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
                std::string v = to_utf8(env, js);
                if (js) env->DeleteLocalRef(js);
                return v;
            };
            env->GetIntArrayRegion(entrySlots, 0, ne, out.e_slot.data());
            if (env->ExceptionCheck()) return false;
            const jsize nc = entryClasses ? env->GetArrayLength(entryClasses) : 0;
            for (jsize i = 0; i < ne; ++i) {
                auto js = static_cast<jstring>(env->GetObjectArrayElement(entrySurfaces, i));
                auto jr = static_cast<jstring>(env->GetObjectArrayElement(entryReadings, i));
                if (env->ExceptionCheck()) return false;
                out.e_surf[static_cast<size_t>(i)] = to_utf8(env, js);
                out.e_read[static_cast<size_t>(i)] = to_utf8(env, jr);
                if (js) env->DeleteLocalRef(js);
                if (jr) env->DeleteLocalRef(jr);
                if (entryClasses && i < nc) {
                    auto jc = static_cast<jstring>(env->GetObjectArrayElement(entryClasses, i));
                    if (env->ExceptionCheck()) return false;
                    out.e_cls[static_cast<size_t>(i)] = to_utf8(env, jc);
                    if (jc) env->DeleteLocalRef(jc);
                }
                kkc_loop_entry ce{};
                ce.surface = out.e_surf[static_cast<size_t>(i)].c_str();
                ce.reading = out.e_read[static_cast<size_t>(i)].c_str();
                ce.cls = out.e_cls[static_cast<size_t>(i)].empty() ? nullptr : out.e_cls[static_cast<size_t>(i)].c_str();
                ce.slot = out.e_slot[static_cast<size_t>(i)];
                // 関連語は改行でつないで渡される
                const std::string related = string_at(entryRelated, i);
                out.e_ex[static_cast<size_t>(i)] = string_at(entryExamples, i);
                if (env->ExceptionCheck()) return false;
                auto &subs = out.e_sub[static_cast<size_t>(i)];
                for (size_t from = 0; from < related.size();) {
                    const size_t to = std::min(related.find('\n', from), related.size());
                    if (to > from) subs.push_back(related.substr(from, to - from));
                    from = to + 1;
                }
                auto &sub_ptrs = out.e_sub_ptrs[static_cast<size_t>(i)];
                for (const auto &sub : subs) sub_ptrs.push_back(sub.c_str());
                ce.subs = sub_ptrs.empty() ? nullptr : sub_ptrs.data();
                ce.n_subs = static_cast<int>(sub_ptrs.size());
                ce.example = out.e_ex[static_cast<size_t>(i)].empty() ? nullptr : out.e_ex[static_cast<size_t>(i)].c_str();
                out.entries.push_back(ce);
            }
        }
    }
    if (softPositions && softChars && softWeights) {
        const jsize n_pos = env->GetArrayLength(softPositions);
        const jsize n_ch = env->GetArrayLength(softChars);
        const jsize n_w = env->GetArrayLength(softWeights);
        const jsize ns = std::min({n_pos, n_ch / 3, n_w / 3});
        if (ns > 0) {
            std::vector<jint> pos_buf(static_cast<size_t>(ns));
            std::vector<jfloat> w_buf(static_cast<size_t>(ns) * 3);
            env->GetIntArrayRegion(softPositions, 0, ns, pos_buf.data());
            env->GetFloatArrayRegion(softWeights, 0, ns * 3, w_buf.data());
            if (env->ExceptionCheck()) return false;
            out.s_strs.resize(static_cast<size_t>(ns) * 3);
            out.soft_vec.reserve(static_cast<size_t>(ns));
            for (jsize i = 0; i < ns; ++i) {
                kkc_loop_soft_char sc{};
                sc.char_pos = pos_buf[static_cast<size_t>(i)];
                int nc = 0;
                for (int j = 0; j < 3; ++j) {
                    const size_t idx = static_cast<size_t>(i) * 3 + static_cast<size_t>(j);
                    auto jc = static_cast<jstring>(env->GetObjectArrayElement(softChars, static_cast<jsize>(idx)));
                    if (env->ExceptionCheck()) return false;
                    out.s_strs[idx] = to_utf8(env, jc);
                    if (jc) env->DeleteLocalRef(jc);
                    if (!out.s_strs[idx].empty() && w_buf[idx] > 0.0f) {
                        sc.chars[nc] = out.s_strs[idx].c_str();
                        sc.weights[nc] = w_buf[idx];
                        ++nc;
                    }
                }
                if (nc > 0) {
                    sc.n_cands = nc;
                    out.soft_vec.push_back(sc);
                }
            }
        }
    }
    return true;
}
}  // namespace

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_load(JNIEnv *env, jobject, jstring path, jint threads, jint maxCtx,
                                                  jboolean fp16Kv, jintArray prefixBits, jintArray finalBits,
                                                  jboolean omitEmptyLctx) {
    if (!path) return 0;
    const std::string p_str = to_utf8(env, path);
    jpconv_loop_params params{};
    fill_loop_params(env, params, threads, maxCtx, fp16Kv, prefixBits, finalBits, omitEmptyLctx);
    if (env->ExceptionCheck()) return 0;
    return reinterpret_cast<jlong>(jpconv_loop_load(p_str.c_str(), &params));
}

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_loadFd(JNIEnv *env, jobject, jint fd, jlong offset, jlong length,
                                                    jint threads, jint maxCtx, jboolean fp16Kv,
                                                    jintArray prefixBits, jintArray finalBits,
                                                    jboolean omitEmptyLctx) {
    if (fd < 0 || offset < 0) return 0;
    jpconv_loop_params params{};
    fill_loop_params(env, params, threads, maxCtx, fp16Kv, prefixBits, finalBits, omitEmptyLctx);
    if (env->ExceptionCheck()) return 0;
    return reinterpret_cast<jlong>(jpconv_loop_load_fd(fd, static_cast<int64_t>(offset),
                                                       static_cast<int64_t>(length), &params));
}

JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_free(JNIEnv *, jobject, jlong h) {
    jpconv_loop_free(loop_handle(h));
}

JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_cancel(JNIEnv *, jobject, jlong h) {
    jpconv_loop_cancel(loop_handle(h));
}

JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_resetContext(JNIEnv *, jobject, jlong h) {
    jpconv_loop_reset_context(loop_handle(h));
}

JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_generate(JNIEnv *env, jobject, jlong h,
                                                      jstring left, jstring right, jstring reading, jstring hyp,
                                                      jobjectArray entrySurfaces, jobjectArray entryReadings,
                                                      jobjectArray entryClasses, jobjectArray entryRelated,
                                                      jobjectArray entryExamples, jintArray entrySlots,
                                                      jintArray softPositions, jobjectArray softChars,
                                                      jfloatArray softWeights,
                                                      jboolean isPrefix, jint beamSize, jint maxTokens,
                                                      jfloatArray scoresOut) {
    if (!h || !reading || !scoresOut) return nullptr;
    const std::string l = to_utf8(env, left);
    const std::string r = to_utf8(env, right);
    const std::string rd = to_utf8(env, reading);
    const std::string hp = to_utf8(env, hyp);

    LoopJniInputs in;
    if (!parse_loop_inputs(env, entrySurfaces, entryReadings, entryClasses, entryRelated, entryExamples, entrySlots,
                           softPositions, softChars, softWeights, in)) {
        return nullptr;
    }

    jpconv_conditions cond{};
    cond.left_context = l.c_str();
    cond.right_context = r.empty() ? nullptr : r.c_str();
    const int max_cands = env->GetArrayLength(scoresOut);
    if (max_cands <= 0) return nullptr;
    auto &buf = tls_out_buf();
    std::vector<float> scores(static_cast<size_t>(max_cands));

    const int n = call_with_growing_buf(buf, [&](char *out_buf, int out_size) {
        const int rc = jpconv_loop_generate(
            loop_handle(h), &cond, rd.c_str(), hp.empty() ? nullptr : hp.c_str(),
            in.entries.empty() ? nullptr : in.entries.data(), static_cast<int>(in.entries.size()),
            in.soft_vec.empty() ? nullptr : in.soft_vec.data(), static_cast<int>(in.soft_vec.size()),
            isPrefix ? 1 : 0, beamSize, maxTokens,
            out_buf, out_size, scores.data(), max_cands, nullptr);
        return rc == KKC_LOOP_ERR_BUFFER ? JPCONV_ERR_BUFFER : rc;
    });
    if (n < 0) return nullptr;
    if (n > 0) {
        env->SetFloatArrayRegion(scoresOut, 0, n, scores.data());
        if (env->ExceptionCheck()) return nullptr;
    }
    return pack_string_array(env, buf.data(), buf.size(), n);
}

JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_refine(JNIEnv *env, jobject, jlong h,
                                                    jstring left, jstring right, jstring reading, jstring hyp,
                                                    jobjectArray entrySurfaces, jobjectArray entryReadings,
                                                    jobjectArray entryClasses, jobjectArray entryRelated,
                                                    jobjectArray entryExamples, jintArray entrySlots,
                                                    jintArray softPositions, jobjectArray softChars,
                                                    jfloatArray softWeights,
                                                    jobjectArray drafts,
                                                    jboolean isPrefix, jint nAlternatives, jint maxTokens,
                                                    jfloatArray scoresOut) {
    if (!h || !reading || !scoresOut) return nullptr;
    const std::string l = to_utf8(env, left);
    const std::string r = to_utf8(env, right);
    const std::string rd = to_utf8(env, reading);
    const std::string hp = to_utf8(env, hyp);

    LoopJniInputs in;
    if (!parse_loop_inputs(env, entrySurfaces, entryReadings, entryClasses, entryRelated, entryExamples, entrySlots,
                           softPositions, softChars, softWeights, in)) {
        return nullptr;
    }

    std::vector<std::string> d_strs;
    std::vector<const char *> d_ptrs;
    if (drafts) {
        const jsize nd = env->GetArrayLength(drafts);
        d_strs.resize(static_cast<size_t>(nd));
        d_ptrs.reserve(static_cast<size_t>(nd));
        for (jsize i = 0; i < nd; ++i) {
            auto jd = static_cast<jstring>(env->GetObjectArrayElement(drafts, i));
            if (env->ExceptionCheck()) return nullptr;
            d_strs[static_cast<size_t>(i)] = to_utf8(env, jd);
            if (jd) env->DeleteLocalRef(jd);
            if (!d_strs[static_cast<size_t>(i)].empty()) {
                d_ptrs.push_back(d_strs[static_cast<size_t>(i)].c_str());
            }
        }
    }

    jpconv_conditions cond{};
    cond.left_context = l.c_str();
    cond.right_context = r.empty() ? nullptr : r.c_str();
    const int max_cands = env->GetArrayLength(scoresOut);
    if (max_cands <= 0) return nullptr;
    auto &buf = tls_out_buf();
    std::vector<float> scores(static_cast<size_t>(max_cands));

    const int n = call_with_growing_buf(buf, [&](char *out_buf, int out_size) {
        const int rc = jpconv_loop_refine(
            loop_handle(h), &cond, rd.c_str(), hp.empty() ? nullptr : hp.c_str(),
            in.entries.empty() ? nullptr : in.entries.data(), static_cast<int>(in.entries.size()),
            in.soft_vec.empty() ? nullptr : in.soft_vec.data(), static_cast<int>(in.soft_vec.size()),
            d_ptrs.empty() ? nullptr : d_ptrs.data(), static_cast<int>(d_ptrs.size()),
            isPrefix ? 1 : 0, nAlternatives, maxTokens,
            out_buf, out_size, scores.data(), max_cands, nullptr);
        return rc == KKC_LOOP_ERR_BUFFER ? JPCONV_ERR_BUFFER : rc;
    });
    if (n < 0) return nullptr;
    if (n > 0) {
        env->SetFloatArrayRegion(scoresOut, 0, n, scores.data());
        if (env->ExceptionCheck()) return nullptr;
    }
    return pack_string_array(env, buf.data(), buf.size(), n);
}

JNIEXPORT jfloatArray JNICALL
Java_dev_jpkeyboard_engine_NativeLoopConverter_score(JNIEnv *env, jobject, jlong h,
                                                   jstring left, jstring right, jstring reading, jstring hyp,
                                                   jobjectArray entrySurfaces, jobjectArray entryReadings,
                                                   jobjectArray entryClasses, jobjectArray entryRelated,
                                                   jobjectArray entryExamples, jintArray entrySlots,
                                                   jobjectArray candidates) {
    if (!h || !reading || !candidates) return nullptr;
    const std::string l = to_utf8(env, left);
    const std::string r = to_utf8(env, right);
    const std::string rd = to_utf8(env, reading);
    const std::string hp = to_utf8(env, hyp);
    const int n = env->GetArrayLength(candidates);
    if (n <= 0) return nullptr;
    LoopJniInputs in;
    if (!parse_loop_inputs(env, entrySurfaces, entryReadings, entryClasses, entryRelated, entryExamples, entrySlots,
                           nullptr, nullptr, nullptr, in)) {
        return nullptr;
    }
    std::vector<std::string> cands(static_cast<size_t>(n));
    std::vector<const char *> ptrs(static_cast<size_t>(n));
    for (int i = 0; i < n; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(candidates, i));
        if (env->ExceptionCheck()) return nullptr;
        cands[static_cast<size_t>(i)] = to_utf8(env, js);
        if (js) env->DeleteLocalRef(js);
        ptrs[static_cast<size_t>(i)] = cands[static_cast<size_t>(i)].c_str();
    }
    jpconv_conditions cond{};
    cond.left_context = l.c_str();
    cond.right_context = r.empty() ? nullptr : r.c_str();
    std::vector<float> scores(static_cast<size_t>(n));
    if (jpconv_loop_score(loop_handle(h), &cond, rd.c_str(), hp.empty() ? nullptr : hp.c_str(),
                          in.entries.empty() ? nullptr : in.entries.data(), static_cast<int>(in.entries.size()),
                          ptrs.data(), n, scores.data()) != KKC_LOOP_OK) {
        return nullptr;
    }
    jfloatArray out = env->NewFloatArray(n);
    if (!out || env->ExceptionCheck()) return nullptr;
    env->SetFloatArrayRegion(out, 0, n, scores.data());
    if (env->ExceptionCheck()) return nullptr;
    return out;
}

}  // extern "C"
