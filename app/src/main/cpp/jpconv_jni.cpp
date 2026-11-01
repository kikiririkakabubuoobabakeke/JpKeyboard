// Kotlin（dev.jpkeyboard.engine.NativeConverter）と変換の中核をつなぐ。ここには変換の処理を書かない。
#include <jni.h>

#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <thread>
#include <unistd.h>

#include <algorithm>
#include <string>
#include <vector>

#include <android/log.h>

#include "jpconv.h"
#include "llama.h"

namespace {

std::string to_utf8(JNIEnv *env, jstring s) {
    if (!s) return {};
    // GetStringUTFChars は修正 UTF-8 なので、UTF-16 から自前で変換する（絵文字などのサロゲートペア対策）
    const jsize len = env->GetStringLength(s);
    const jchar *chars = env->GetStringChars(s, nullptr);
    std::string out;
    out.reserve(len * 3);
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

jstring from_utf8(JNIEnv *env, const std::string &s) {
    std::u16string u;
    size_t i = 0;
    while (i < s.size()) {
        const auto b = static_cast<unsigned char>(s[i]);
        uint32_t cp;
        int n;
        if (b < 0x80) { cp = b; n = 1; }
        else if ((b & 0xE0) == 0xC0) { cp = b & 0x1F; n = 2; }
        else if ((b & 0xF0) == 0xE0) { cp = b & 0x0F; n = 3; }
        else { cp = b & 0x07; n = 4; }
        for (int k = 1; k < n && i + k < s.size(); ++k) cp = (cp << 6) | (static_cast<unsigned char>(s[i + k]) & 0x3F);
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
ggml_log_level g_llama_log_min = GGML_LOG_LEVEL_WARN;

jpconv_model *handle(jlong h) { return reinterpret_cast<jpconv_model *>(h); }

// llama.cpp のログは標準エラーに出るので、Android では見えない。警告以上を logcat（JpKbd.llama）に回す。
// 入力の中身は llama.cpp のログには出ない
void llama_to_logcat(ggml_log_level level, const char *text, void *) {
    static ggml_log_level last = GGML_LOG_LEVEL_INFO;
    if (level != GGML_LOG_LEVEL_CONT) last = level;
    if (last < g_llama_log_min) return;
    __android_log_write(last >= GGML_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR : last >= GGML_LOG_LEVEL_WARN ? ANDROID_LOG_WARN : ANDROID_LOG_INFO,
                        "JpKbd.llama", text);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_load(JNIEnv *env, jobject, jstring path, jint threads, jint seqMax, jint nCtx,
                                                jint gpuLayers) {
    const std::string p = to_utf8(env, path);
    g_llama_log_min = gpuLayers > 0 ? GGML_LOG_LEVEL_INFO : GGML_LOG_LEVEL_WARN;
    llama_log_set(llama_to_logcat, nullptr);
    if (gpuLayers > 0) redirect_stderr_to_logcat();
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers};
    return reinterpret_cast<jlong>(jpconv_model_load(p.c_str(), &params));
}

// zenz 以外（LFM3 など）のモデルを読む。トークナイザーの上書きをしない。
JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_loadRaw(JNIEnv *env, jobject, jstring path, jint threads, jint seqMax,
                                                   jint nCtx, jint gpuLayers) {
    const std::string p = to_utf8(env, path);
    g_llama_log_min = gpuLayers > 0 ? GGML_LOG_LEVEL_INFO : GGML_LOG_LEVEL_WARN;
    llama_log_set(llama_to_logcat, nullptr);
    if (gpuLayers > 0) redirect_stderr_to_logcat();
    jpconv_model_params params{threads, seqMax, nCtx, gpuLayers, 1};
    return reinterpret_cast<jlong>(jpconv_model_load(p.c_str(), &params));
}

// GPU の機能を個別に止める環境変数（GGML_VK_DISABLE_... など）を入れる。モデルを読み込む前に呼ぶ
JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_setEnv(JNIEnv *env, jobject, jstring name, jstring value) {
    setenv(to_utf8(env, name).c_str(), to_utf8(env, value).c_str(), 1);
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
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    const std::string t = to_utf8(env, topic), s = to_utf8(env, style), pref = to_utf8(env, preference);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str(), t.c_str(), s.c_str(), pref.c_str()};
    jpconv_generate_params gp{branches, includeNoContext ? 1 : 0, maxTokens};
    const int max_candidates = env->GetArrayLength(scoresOut);
    std::vector<char> buf(16 * 1024);
    std::vector<float> scores(max_candidates);
    const int n = jpconv_generate(handle(h), &cond, rd.c_str(), &gp, buf.data(), static_cast<int>(buf.size()),
                                  scores.data(), max_candidates);
    if (n < 0) return nullptr;
    jobjectArray out = env->NewObjectArray(n, env->FindClass("java/lang/String"), nullptr);
    for (int i = 0, off = 0; i < n; ++i) {
        std::string s(buf.data() + off);
        off += static_cast<int>(s.size()) + 1;
        jstring js = from_utf8(env, s);
        env->SetObjectArrayElement(out, i, js);
        env->DeleteLocalRef(js);
    }
    env->SetFloatArrayRegion(scoresOut, 0, n, scores.data());
    return out;
}

// zenz 以外のモデルに生のプロンプトを渡し、貪欲法の続きを返す。打ち切り・失敗なら null
JNIEXPORT jstring JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_generateRaw(JNIEnv *env, jobject, jlong h, jstring prompt, jint maxTokens) {
    const std::string p = to_utf8(env, prompt);
    std::vector<char> buf(16 * 1024);
    const int n = jpconv_generate_raw(handle(h), p.c_str(), maxTokens, buf.data(), static_cast<int>(buf.size()));
    if (n < 0) return nullptr;
    return from_utf8(env, std::string(buf.data(), static_cast<size_t>(n)));
}

// 戻り値：各候補の対数確率。打ち切り・失敗なら null
JNIEXPORT jfloatArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_score(JNIEnv *env, jobject, jlong h,
                                                  jstring profile, jstring left, jstring right, jstring reading,
                                                  jobjectArray candidates) {
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str()};
    const int n = env->GetArrayLength(candidates);
    std::vector<std::string> cands(n);
    std::vector<const char *> ptrs(n);
    for (int i = 0; i < n; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(candidates, i));
        cands[i] = to_utf8(env, js);
        env->DeleteLocalRef(js);
        ptrs[i] = cands[i].c_str();
    }
    std::vector<float> scores(n);
    if (jpconv_score(handle(h), &cond, rd.c_str(), ptrs.data(), n, scores.data()) != JPCONV_OK) return nullptr;
    jfloatArray out = env->NewFloatArray(n);
    env->SetFloatArrayRegion(out, 0, n, scores.data());
    return out;
}

// 戻り値：打ちかけの読みの続きとして予想した読み（カタカナ）。予想できなければ空文字列、失敗・打ち切りなら null
JNIEXPORT jstring JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_predictReading(JNIEnv *env, jobject, jlong h,
                                                           jstring profile, jstring left, jstring right, jstring reading,
                                                           jobjectArray firstOptions, jint maxChars, jfloatArray confidenceOut) {
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str()};
    const int n = firstOptions ? env->GetArrayLength(firstOptions) : 0;
    std::vector<std::string> opts(n);
    std::vector<const char *> ptrs(n);
    for (int i = 0; i < n; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(firstOptions, i));
        opts[i] = to_utf8(env, js);
        env->DeleteLocalRef(js);
        ptrs[i] = opts[i].c_str();
    }
    char out[512];
    std::vector<float> confidence(maxChars > 0 ? maxChars : 0);
    const int k = jpconv_predict_reading_from(handle(h), &cond, rd.c_str(), ptrs.data(), n, maxChars, out, sizeof(out),
                                              confidence.data());
    if (k < 0) return nullptr;
    if (confidenceOut != nullptr) {
        const jsize room = env->GetArrayLength(confidenceOut);
        env->SetFloatArrayRegion(confidenceOut, 0, std::min<jsize>(k, room), confidence.data());
    }
    return from_utf8(env, out);
}

// 戻り値：語の残りの候補（カタカナ、確率の高い順）。scoresOut に対数確率、
// endProbOut[0] に「打った読みのままで語が終わる確率」を入れる。失敗・打ち切りなら null
JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_predictWords(JNIEnv *env, jobject, jlong h,
                                                         jstring profile, jstring left, jstring right, jstring reading,
                                                         jobjectArray firstOptions, jint nWords, jint maxChars,
                                                         jfloatArray scoresOut, jfloatArray endProbOut) {
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str()};
    const int n = firstOptions ? env->GetArrayLength(firstOptions) : 0;
    std::vector<std::string> opts(n);
    std::vector<const char *> ptrs(n);
    for (int i = 0; i < n; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(firstOptions, i));
        opts[i] = to_utf8(env, js);
        env->DeleteLocalRef(js);
        ptrs[i] = opts[i].c_str();
    }
    char buf[1024];
    std::vector<float> scores(nWords > 0 ? nWords : 0);
    float end_prob = 0;
    const int k = jpconv_predict_words(handle(h), &cond, rd.c_str(), ptrs.data(), n, nWords, maxChars, buf, sizeof(buf),
                                       scores.data(), &end_prob);
    if (k < 0) return nullptr;
    if (scoresOut) env->SetFloatArrayRegion(scoresOut, 0, std::min<jsize>(k, env->GetArrayLength(scoresOut)), scores.data());
    if (endProbOut && env->GetArrayLength(endProbOut) > 0) env->SetFloatArrayRegion(endProbOut, 0, 1, &end_prob);
    jobjectArray out = env->NewObjectArray(k, env->FindClass("java/lang/String"), nullptr);
    for (int i = 0, off = 0; i < k; ++i) {
        std::string s(buf + off);
        off += static_cast<int>(s.size()) + 1;
        jstring js = from_utf8(env, s);
        env->SetObjectArrayElement(out, i, js);
        env->DeleteLocalRef(js);
    }
    return out;
}

// 戻り値：hint（すでにある変換結果）を下書きにして reading を変換した結果。下書きと合っている部分はまとめて確かめるので、
// 一から書くより速い。予測変換で、伸ばした読みを変換するときに使う。失敗・打ち切りなら null
JNIEXPORT jstring JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_convertWithHint(JNIEnv *env, jobject, jlong h,
                                                            jstring profile, jstring left, jstring right, jstring reading,
                                                            jstring hint, jint maxTokens) {
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    const std::string hn = to_utf8(env, hint);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str()};
    jpconv_refine_params rp{maxTokens, 0, 0, 0, nullptr, 0, 0, 1};
    const char *drafts[1] = {hn.c_str()};
    char out[1024];
    float score;
    const int n = jpconv_refine(handle(h), handle(h), &cond, rd.c_str(), drafts, hn.empty() ? 0 : 1, &rp, out, sizeof(out), &score, 1);
    if (n <= 0) return nullptr;
    return from_utf8(env, out);
}

// 戻り値：確かめ直した候補の配列（検証役の確率の高い順）。scoresOut に各候補の対数確率を入れる。打ち切り・失敗なら null
JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_refine(JNIEnv *env, jobject, jlong drafter, jlong verifier,
                                                   jstring profile, jstring left, jstring right, jstring reading,
                                                   jstring topic, jstring style, jstring preference,
                                                   jobjectArray drafts, jint maxTokens, jint alternatives,
                                                   jlong dict, jfloat dictWeight, jfloat userWordBonus,
                                                   jfloatArray scoresOut) {
    const std::string p = to_utf8(env, profile), l = to_utf8(env, left), r = to_utf8(env, right), rd = to_utf8(env, reading);
    const std::string t = to_utf8(env, topic), s = to_utf8(env, style), pref = to_utf8(env, preference);
    jpconv_conditions cond{p.c_str(), l.c_str(), r.c_str(), t.c_str(), s.c_str(), pref.c_str()};
    const int n_drafts = env->GetArrayLength(drafts);
    std::vector<std::string> cands(n_drafts);
    std::vector<const char *> ptrs(n_drafts);
    for (int i = 0; i < n_drafts; ++i) {
        auto js = static_cast<jstring>(env->GetObjectArrayElement(drafts, i));
        cands[i] = to_utf8(env, js);
        env->DeleteLocalRef(js);
        ptrs[i] = cands[i].c_str();
    }
    jpconv_refine_params rp{maxTokens, 0, alternatives, 0,
                            reinterpret_cast<jpconv_dict *>(dict), dictWeight, userWordBonus};
    const int max_candidates = env->GetArrayLength(scoresOut);
    std::vector<char> buf(16 * 1024);
    std::vector<float> scores(max_candidates);
    const int n = jpconv_refine(handle(drafter), handle(verifier), &cond, rd.c_str(), ptrs.data(), n_drafts, &rp,
                                buf.data(), static_cast<int>(buf.size()), scores.data(), max_candidates);
    if (n < 0) return nullptr;
    jobjectArray out = env->NewObjectArray(n, env->FindClass("java/lang/String"), nullptr);
    for (int i = 0, off = 0; i < n; ++i) {
        std::string s(buf.data() + off);
        off += static_cast<int>(s.size()) + 1;
        jstring js = from_utf8(env, s);
        env->SetObjectArrayElement(out, i, js);
        env->DeleteLocalRef(js);
    }
    env->SetFloatArrayRegion(scoresOut, 0, n, scores.data());
    return out;
}

JNIEXPORT jlong JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictLoad(JNIEnv *env, jobject, jstring path) {
    const std::string p = to_utf8(env, path);
    return reinterpret_cast<jlong>(jpconv_dict_load(p.c_str()));
}

JNIEXPORT void JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictFree(JNIEnv *, jobject, jlong h) {
    jpconv_dict_free(reinterpret_cast<jpconv_dict *>(h));
}

// 登録した語を入れ替える。戻り値は入った語の数
JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictSetUserWords(JNIEnv *env, jobject, jlong h,
                                                             jobjectArray readings, jobjectArray words) {
    const int n = env->GetArrayLength(readings);
    if (env->GetArrayLength(words) != n) return JPCONV_ERR_INVALID;
    std::vector<std::string> rs(n), ws(n);
    std::vector<const char *> rp(n), wp(n);
    for (int i = 0; i < n; ++i) {
        auto jr = static_cast<jstring>(env->GetObjectArrayElement(readings, i));
        auto jw = static_cast<jstring>(env->GetObjectArrayElement(words, i));
        rs[i] = to_utf8(env, jr);
        ws[i] = to_utf8(env, jw);
        env->DeleteLocalRef(jr);
        env->DeleteLocalRef(jw);
        rp[i] = rs[i].c_str();
        wp[i] = ws[i].c_str();
    }
    return jpconv_dict_set_user_words(reinterpret_cast<jpconv_dict *>(h), rp.data(), wp.data(), n);
}

// 打ち間違いを直した読み。直す必要がなければ null。marginOut[0] に直す根拠の強さを入れる
JNIEXPORT jstring JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictCorrectReading(JNIEnv *env, jobject, jlong h, jstring reading,
                                                               jfloatArray marginOut) {
    const std::string rd = to_utf8(env, reading);
    std::vector<char> buf(4 * 1024);
    float margin = 0;
    const int rc = jpconv_dict_correct_reading(reinterpret_cast<jpconv_dict *>(h), rd.c_str(), buf.data(),
                                               static_cast<int>(buf.size()), &margin);
    if (rc != 1) return nullptr;
    env->SetFloatArrayRegion(marginOut, 0, 1, &margin);
    return from_utf8(env, std::string(buf.data()));
}

// 戻り値：辞書だけで変換した候補（辞書の点数の高い順）。失敗なら null
JNIEXPORT jobjectArray JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictConvert(JNIEnv *env, jobject, jlong h, jstring reading, jint maxCandidates,
                                                       jfloatArray scoresOut) {
    const std::string rd = to_utf8(env, reading);
    std::vector<char> buf(16 * 1024);
    std::vector<float> scores(maxCandidates > 0 ? maxCandidates : 0);
    const int n = jpconv_dict_convert(reinterpret_cast<jpconv_dict *>(h), rd.c_str(), buf.data(),
                                      static_cast<int>(buf.size()), scores.data(), maxCandidates);
    if (n < 0) return nullptr;
    if (scoresOut != nullptr) {
        const jsize room = env->GetArrayLength(scoresOut);
        env->SetFloatArrayRegion(scoresOut, 0, n < room ? n : room, scores.data());
    }
    jobjectArray out = env->NewObjectArray(n, env->FindClass("java/lang/String"), nullptr);
    for (int i = 0, off = 0; i < n; ++i) {
        std::string s(buf.data() + off);
        off += static_cast<int>(s.size()) + 1;
        jstring js = from_utf8(env, s);
        env->SetObjectArrayElement(out, i, js);
        env->DeleteLocalRef(js);
    }
    return out;
}

JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictWordEnd(JNIEnv *env, jobject, jlong h, jstring reading, jint from,
                                                       jintArray cuts, jfloatArray cutConfidence) {
    const jsize n = cuts ? env->GetArrayLength(cuts) : 0;
    std::vector<jint> cs(n);
    std::vector<jfloat> cc(n);
    if (n > 0) {
        env->GetIntArrayRegion(cuts, 0, n, cs.data());
        env->GetFloatArrayRegion(cutConfidence, 0, n, cc.data());
    }
    return jpconv_dict_word_end_at(reinterpret_cast<jpconv_dict *>(h), to_utf8(env, reading).c_str(), from,
                                   reinterpret_cast<const int *>(cs.data()), cc.data(), static_cast<int>(n));
}

JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictLastClauseEnd(JNIEnv *env, jobject, jlong h, jstring reading) {
    return jpconv_dict_last_clause_end(reinterpret_cast<jpconv_dict *>(h), to_utf8(env, reading).c_str());
}

JNIEXPORT jint JNICALL
Java_dev_jpkeyboard_engine_NativeConverter_dictFirstClauseEnd(JNIEnv *env, jobject, jlong h, jstring reading) {
    return jpconv_dict_first_clause_end(reinterpret_cast<jpconv_dict *>(h), to_utf8(env, reading).c_str());
}

}  // extern "C"
