#include <jni.h>
#include <string>
#include <vector>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>

extern "C" {
#include "tinyasr.h"
#include "tinylid.h"
}

// All calls below use only the C API shown in the upstream headers / reference harness:
// tinyasr_load_file, tinyasr_set_threads, tinyasr_file_new/push/next/finish/free, tinyasr_free,
// tinylid_load, tinylid_set_vad, tinylid_detect.

static std::string g_err;

static bool slurp(const char *path, std::vector<uint8_t> &out) {
    FILE *f = fopen(path, "rb");
    if (!f) return false;
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    rewind(f);
    out.resize(static_cast<size_t>(n));
    size_t r = fread(out.data(), 1, out.size(), f);
    fclose(f);
    return r == out.size();
}

struct Lid {
    TinylidModel *m = nullptr;
    std::vector<uint8_t> model;
    std::vector<uint8_t> vad;   // kept alive for the whole process on purpose
};

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_pouya_povia_services_TinyAsrEngine_nativeInit(JNIEnv *env, jobject, jstring model, jstring vad, jint threads) {
    const char *mp = env->GetStringUTFChars(model, nullptr);
    const char *vp = env->GetStringUTFChars(vad, nullptr);
    char err[512] = {0};
    tinyasr_models *m = tinyasr_load_file(mp, vp, err, sizeof err);
    env->ReleaseStringUTFChars(model, mp);
    env->ReleaseStringUTFChars(vad, vp);
    if (m == nullptr) {
        g_err = err;
        return 0;
    }
    tinyasr_set_threads(m, static_cast<uint32_t>(threads));
    return reinterpret_cast<jlong>(m);
}

JNIEXPORT void JNICALL
Java_com_pouya_povia_services_TinyAsrEngine_nativeFree(JNIEnv *, jobject, jlong ptr) {
    if (ptr != 0) tinyasr_free(reinterpret_cast<tinyasr_models *>(ptr));
}

JNIEXPORT jstring JNICALL
Java_com_pouya_povia_services_TinyAsrEngine_nativeLastError(JNIEnv *env, jobject) {
    std::string s = g_err;
    for (auto &c : s) if (static_cast<unsigned char>(c) > 127) c = '?';
    return env->NewStringUTF(s.c_str());
}

/** Returns the recognized words as JSON lines (one JSON array of {text,start,end} per line), UTF-8 bytes. */
JNIEXPORT jbyteArray JNICALL
Java_com_pouya_povia_services_TinyAsrEngine_nativeTranscribe(JNIEnv *env, jobject, jlong ptr, jfloatArray pcm, jstring lang) {
    auto *m = reinterpret_cast<tinyasr_models *>(ptr);
    if (m == nullptr) return nullptr;
    const size_t n = static_cast<size_t>(env->GetArrayLength(pcm));
    jfloat *data = env->GetFloatArrayElements(pcm, nullptr);
    const char *l = env->GetStringUTFChars(lang, nullptr);

    char err[512] = {0};
    tinyasr_file *f = tinyasr_file_new(m, l, 0, err, sizeof err);
    env->ReleaseStringUTFChars(lang, l);
    std::string out;
    if (f == nullptr) {
        g_err = err;
    } else {
        const size_t chunk = 16000;
        const char *js;
        for (size_t off = 0; off < n; off += chunk) {
            tinyasr_file_push(f, data + off, off + chunk > n ? n - off : chunk);
            while ((js = tinyasr_file_next(f)) != nullptr) { out += js; out += '\n'; }
        }
        tinyasr_file_finish(f);
        while ((js = tinyasr_file_next(f)) != nullptr) { out += js; out += '\n'; }
        tinyasr_file_free(f);
    }
    env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);
    if (f == nullptr) return nullptr;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(out.size()));
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(out.size()), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}

JNIEXPORT jlong JNICALL
Java_com_pouya_povia_services_TinyAsrEngine_nativeLidInit(JNIEnv *env, jobject, jstring lidPath, jstring vadPath) {
    const char *lp = env->GetStringUTFChars(lidPath, nullptr);
    const char *vp = env->GetStringUTFChars(vadPath, nullptr);
    auto *l = new Lid();
    bool ok = slurp(lp, l->model) && slurp(vp, l->vad);
    env->ReleaseStringUTFChars(lidPath, lp);
    env->ReleaseStringUTFChars(vadPath, vp);
    if (ok) {
        l->m = tinylid_load(l->model.data(), l->model.size());
        if (l->m != nullptr) tinylid_set_vad(l->m, l->vad.data(), l->vad.size());
    }
    if (!ok || l->m == nullptr) {
        delete l;
        return 0;
    }
    return reinterpret_cast<jlong>(l);
}

/** Returns the detected language code among [cands] (e.g. "fa,en"), or "" if unsure. */
JNIEXPORT jstring JNICALL
Java_com_pouya_povia_services_TinyAsrEngine_nativeDetect(JNIEnv *env, jobject, jlong ptr, jfloatArray pcm, jstring cands) {
    auto *l = reinterpret_cast<Lid *>(ptr);
    if (l == nullptr) return env->NewStringUTF("");
    const size_t n = static_cast<size_t>(env->GetArrayLength(pcm));
    jfloat *data = env->GetFloatArrayElements(pcm, nullptr);
    const char *c = env->GetStringUTFChars(cands, nullptr);
    char lang[32] = {0};
    float p = 0;
    int rc = tinylid_detect(l->m, data, n, c, lang, sizeof lang, &p);
    env->ReleaseStringUTFChars(cands, c);
    env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);
    return env->NewStringUTF(rc == 1 ? lang : "");
}

}  // extern "C"
