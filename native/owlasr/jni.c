// Owlbit JNI bridge to tinyasr (Apache-2.0, github.com/dkaraush/tinyasr). Class: dev.pocketcode.studio.Asr
#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <time.h>
#include "tinyasr.h"
#include "tinylid.h"

static char g_err[512];

static double mono_clock(void) {
    struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec + t.tv_nsec / 1e9;
}
static int pin_to_big_cores(void) {
    int cap[256], n = 0, max = 0, big = 0;
    for (; n < 256; n++) {
        char path[64]; snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r"); if (!f) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0; fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set; CPU_ZERO(&set);
    for (int i = 0; i < n; i++) if (max > 0 && cap[i] * 10 >= max * 9) { CPU_SET(i, &set); big++; }
    if (big > 0) sched_setaffinity(0, sizeof set, &set);
    return big;
}
static jstring js(JNIEnv *e, const char *s) { return s ? (*e)->NewStringUTF(e, s) : NULL; }

JNIEXPORT jint JNICALL Java_dev_pocketcode_studio_Asr_version(JNIEnv *e, jclass c) { return (jint) tinyasr_version(); }
JNIEXPORT jstring JNICALL Java_dev_pocketcode_studio_Asr_lastError(JNIEnv *e, jclass c) { return js(e, g_err); }

JNIEXPORT jlong JNICALL Java_dev_pocketcode_studio_Asr_load(JNIEnv *e, jclass c, jstring asr, jstring vad, jstring par) {
    const char *a = (*e)->GetStringUTFChars(e, asr, 0), *v = (*e)->GetStringUTFChars(e, vad, 0);
    g_err[0] = 0;
    tinyasr_models *m = tinyasr_load_file(a, v, g_err, sizeof g_err);
    (*e)->ReleaseStringUTFChars(e, asr, a); (*e)->ReleaseStringUTFChars(e, vad, v);
    if (m && par) {
        const char *p = (*e)->GetStringUTFChars(e, par, 0);
        char perr[256]; tinyasr_set_para_file(m, p, perr, sizeof perr);
        (*e)->ReleaseStringUTFChars(e, par, p);
    }
    return (jlong)(intptr_t) m;
}
JNIEXPORT jint JNICALL Java_dev_pocketcode_studio_Asr_pinAndThreads(JNIEnv *e, jclass c, jlong m) {
    int big = pin_to_big_cores();
    tinyasr_set_threads((tinyasr_models *)(intptr_t) m, big > 0 ? (big > 2 ? 2 : big) : 1);
    return big;
}
JNIEXPORT jstring JNICALL Java_dev_pocketcode_studio_Asr_langs(JNIEnv *e, jclass c, jlong h) {
    tinyasr_models *m = (tinyasr_models *)(intptr_t) h;
    char buf[1024]; buf[0] = 0;
    uint32_t n = tinyasr_lang_count(m);
    for (uint32_t i = 0; i < n; i++) {
        const char *l = tinyasr_lang(m, i); if (!l) continue;
        if (buf[0]) strncat(buf, ",", sizeof buf - strlen(buf) - 1);
        strncat(buf, l, sizeof buf - strlen(buf) - 1);
    }
    return js(e, buf);
}
JNIEXPORT void JNICALL Java_dev_pocketcode_studio_Asr_free(JNIEnv *e, jclass c, jlong m) { tinyasr_free((tinyasr_models *)(intptr_t) m); }

JNIEXPORT jlong JNICALL Java_dev_pocketcode_studio_Asr_session(JNIEnv *e, jclass c, jlong m, jstring lang) {
    const char *l = (*e)->GetStringUTFChars(e, lang, 0);
    g_err[0] = 0;
    tinyasr_session *s = tinyasr_session_new((tinyasr_models *)(intptr_t) m, l, mono_clock, 0, 0, g_err, sizeof g_err);
    (*e)->ReleaseStringUTFChars(e, lang, l);
    return (jlong)(intptr_t) s;
}
JNIEXPORT jstring JNICALL Java_dev_pocketcode_studio_Asr_push(JNIEnv *e, jclass c, jlong s, jfloatArray pcm, jint n) {
    jfloat *p = (*e)->GetFloatArrayElements(e, pcm, 0);
    const char *r = tinyasr_session_push((tinyasr_session *)(intptr_t) s, p, (size_t) n);
    jstring out = js(e, r);
    (*e)->ReleaseFloatArrayElements(e, pcm, p, JNI_ABORT);
    return out;
}
JNIEXPORT jstring JNICALL Java_dev_pocketcode_studio_Asr_finish(JNIEnv *e, jclass c, jlong s) {
    return js(e, tinyasr_session_finish((tinyasr_session *)(intptr_t) s));
}
JNIEXPORT void JNICALL Java_dev_pocketcode_studio_Asr_freeSession(JNIEnv *e, jclass c, jlong s) {
    tinyasr_session_free((tinyasr_session *)(intptr_t) s);
}

// ---- tinylid: which installed language is spoken (one language per recognition) ----
static uint8_t *read_all(const char *path, size_t *len) {
    FILE *f = fopen(path, "rb"); if (!f) return NULL;
    fseek(f, 0, SEEK_END); long n = ftell(f); fseek(f, 0, SEEK_SET);
    uint8_t *b = n > 0 ? malloc((size_t) n) : NULL;
    if (b && fread(b, 1, (size_t) n, f) != (size_t) n) { free(b); b = NULL; }
    fclose(f); *len = b ? (size_t) n : 0; return b;
}
JNIEXPORT jlong JNICALL Java_dev_pocketcode_studio_Asr_lidLoad(JNIEnv *e, jclass c, jstring lid, jstring vad) {
    const char *l = (*e)->GetStringUTFChars(e, lid, 0), *v = (*e)->GetStringUTFChars(e, vad, 0);
    size_t ln = 0, vn = 0; uint8_t *lb = read_all(l, &ln), *vb = read_all(v, &vn);
    (*e)->ReleaseStringUTFChars(e, lid, l); (*e)->ReleaseStringUTFChars(e, vad, v);
    TinylidModel *m = lb ? tinylid_load(lb, ln) : NULL;
    if (m && vb) tinylid_set_vad(m, vb, vn);
    free(lb); free(vb);
    return (jlong)(intptr_t) m;
}
JNIEXPORT jstring JNICALL Java_dev_pocketcode_studio_Asr_lidDetect(JNIEnv *e, jclass c, jlong h, jfloatArray pcm, jint n, jstring cands) {
    const char *cs = (*e)->GetStringUTFChars(e, cands, 0);
    jfloat *p = (*e)->GetFloatArrayElements(e, pcm, 0);
    char lang[32]; float pr = 0; char out[64]; out[0] = 0;
    int r = tinylid_detect((TinylidModel *)(intptr_t) h, p, (size_t) n, cs, lang, sizeof lang, &pr);
    (*e)->ReleaseFloatArrayElements(e, pcm, p, JNI_ABORT);
    (*e)->ReleaseStringUTFChars(e, cands, cs);
    if (r == 1) snprintf(out, sizeof out, "%s|%.3f", lang, pr);
    return js(e, out);
}
