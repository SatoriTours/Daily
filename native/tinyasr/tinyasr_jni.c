/* JNI bridge for TinyASR (Apache-2.0, https://github.com/dkaraush/tinyasr). */
#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include "tinyasr.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "TinyASR", __VA_ARGS__)
#else
#define LOGW(...) ((void)0)
#endif

#define MAX_PUSH_SAMPLES 8192

typedef struct {
    tinyasr_models *models;
} ModelBox;

typedef struct {
    tinyasr_file *file;
} FileBox;

static int big_core_count(void) {
    int count = 0;
    int max_capacity = 0;
    int capacities[CPU_SETSIZE];
    for (int i = 0; i < CPU_SETSIZE; i++) {
        char path[96];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
        FILE *f = fopen(path, "r");
        if (!f) break;
        int value = 0;
        if (fscanf(f, "%d", &value) == 1) capacities[i] = value; else capacities[i] = 0;
        fclose(f);
        if (capacities[i] > max_capacity) max_capacity = capacities[i];
    }
    if (max_capacity <= 0) return 0;
    for (int i = 0; i < CPU_SETSIZE; i++) {
        char path[96];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
        if (access(path, F_OK) != 0) break;
        if (capacities[i] * 10 >= max_capacity * 9) count++;
    }
    return count;
}

static int pin_to_big_cores(cpu_set_t *saved) {
    if (sched_getaffinity(0, sizeof(*saved), saved) != 0) return 0;
    int max_capacity = 0;
    int caps[CPU_SETSIZE];
    for (int i = 0; i < CPU_SETSIZE; i++) caps[i] = 0;
    for (int i = 0; i < CPU_SETSIZE; i++) {
        char path[96];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", i);
        FILE *f = fopen(path, "r");
        if (!f) break;
        int value = 0;
        if (fscanf(f, "%d", &value) == 1) caps[i] = value;
        fclose(f);
        if (caps[i] > max_capacity) max_capacity = caps[i];
    }
    if (max_capacity <= 0) return 0;
    cpu_set_t set;
    CPU_ZERO(&set);
    int count = 0;
    for (int i = 0; i < CPU_SETSIZE; i++) {
        if (caps[i] > 0 && caps[i] * 10 >= max_capacity * 9) {
            CPU_SET(i, &set);
            count++;
        }
    }
    if (count == 0) return 0;
    if (sched_setaffinity(0, sizeof(set), &set) != 0) return 0;
    return 1;
}

static void restore_affinity(int changed, const cpu_set_t *saved) {
    if (changed) sched_setaffinity(0, sizeof(*saved), saved);
}

static char *copy_c_string(JNIEnv *env, jstring value) {
    if (!value) return strdup("");
    const char *chars = (*env)->GetStringUTFChars(env, value, NULL);
    if (!chars) return NULL;
    char *copy = strdup(chars);
    (*env)->ReleaseStringUTFChars(env, value, chars);
    return copy;
}

static void throw_state(JNIEnv *env, const char *message) {
    if ((*env)->ExceptionCheck(env)) return;
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls) (*env)->ThrowNew(env, cls, message ? message : "TinyASR failure");
}

JNIEXPORT jint JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeVersion(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)tinyasr_version();
}

JNIEXPORT jlong JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeLoad(
        JNIEnv *env, jobject thiz, jstring asrPath, jstring vadPath, jstring paraPath) {
    (void)thiz;
    char *asr = copy_c_string(env, asrPath);
    char *vad = copy_c_string(env, vadPath);
    char *para = copy_c_string(env, paraPath ? paraPath : NULL);
    if (!asr || !vad || !para) {
        free(asr); free(vad); free(para);
        throw_state(env, "Out of memory");
        return 0;
    }
    char err[512];
    err[0] = 0;
    tinyasr_models *models = tinyasr_load_file(asr, vad, err, sizeof(err));
    if (!models) {
        LOGW("model load failed: %s", err[0] ? err : "unknown");
        throw_state(env, err[0] ? err : "TinyASR model load failed");
        free(asr); free(vad); free(para);
        return 0;
    }
    if (para[0] != 0) {
        err[0] = 0;
        if (!tinyasr_set_para_file(models, para, err, sizeof(err))) {
            LOGW("paragraph model load failed: %s", err[0] ? err : "unknown");
            tinyasr_free(models);
            throw_state(env, err[0] ? err : "TinyASR paragraph model load failed");
            free(asr); free(vad); free(para);
            return 0;
        }
    }
    int big = big_core_count();
    tinyasr_set_threads(models, (uint32_t)(big > 0 ? (big > 4 ? 4 : big) : 1));
    free(asr); free(vad); free(para);
    ModelBox *box = (ModelBox *)malloc(sizeof(ModelBox));
    if (!box) {
        tinyasr_free(models);
        throw_state(env, "Out of memory");
        return 0;
    }
    box->models = models;
    return (jlong)(intptr_t)box;
}

JNIEXPORT void JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeFree(JNIEnv *env, jobject thiz, jlong handle) {
    (void)env; (void)thiz;
    ModelBox *box = (ModelBox *)(intptr_t)handle;
    if (!box) return;
    if (box->models) tinyasr_free(box->models);
    free(box);
}

JNIEXPORT jlong JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeFileNew(
        JNIEnv *env, jobject thiz, jlong modelHandle, jstring language) {
    (void)thiz;
    ModelBox *box = (ModelBox *)(intptr_t)modelHandle;
    if (!box || !box->models) {
        throw_state(env, "Model is not loaded");
        return 0;
    }
    char *lang = copy_c_string(env, language);
    if (!lang) {
        throw_state(env, "Out of memory");
        return 0;
    }
    char err[512];
    err[0] = 0;
    tinyasr_file *file = tinyasr_file_new(box->models, lang, 0, err, sizeof(err));
    free(lang);
    if (!file) {
        LOGW("file transcription init failed: %s", err[0] ? err : "unknown");
        throw_state(env, err[0] ? err : "TinyASR file init failed");
        return 0;
    }
    FileBox *fileBox = (FileBox *)malloc(sizeof(FileBox));
    if (!fileBox) {
        tinyasr_file_free(file);
        throw_state(env, "Out of memory");
        return 0;
    }
    fileBox->file = file;
    return (jlong)(intptr_t)fileBox;
}

JNIEXPORT void JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeFilePush(
        JNIEnv *env, jobject thiz, jlong fileHandle, jfloatArray samples, jint length) {
    (void)thiz;
    FileBox *box = (FileBox *)(intptr_t)fileHandle;
    if (!box || !box->file || !samples) return;
    if (length <= 0) return;
    jint count = length > MAX_PUSH_SAMPLES ? MAX_PUSH_SAMPLES : length;
    jfloat local[MAX_PUSH_SAMPLES];
    (*env)->GetFloatArrayRegion(env, samples, 0, count, local);
    if ((*env)->ExceptionCheck(env)) return;
    cpu_set_t saved;
    int pinned = pin_to_big_cores(&saved);
    tinyasr_file_push(box->file, local, (size_t)count);
    restore_affinity(pinned, &saved);
}

JNIEXPORT void JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeFileFinish(
        JNIEnv *env, jobject thiz, jlong fileHandle) {
    (void)env; (void)thiz;
    FileBox *box = (FileBox *)(intptr_t)fileHandle;
    if (!box || !box->file) return;
    cpu_set_t saved;
    int pinned = pin_to_big_cores(&saved);
    tinyasr_file_finish(box->file);
    restore_affinity(pinned, &saved);
}

JNIEXPORT jstring JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeFileNext(
        JNIEnv *env, jobject thiz, jlong fileHandle) {
    (void)thiz;
    FileBox *box = (FileBox *)(intptr_t)fileHandle;
    if (!box || !box->file) return NULL;
    cpu_set_t saved;
    int pinned = pin_to_big_cores(&saved);
    const char *result = tinyasr_file_next(box->file);
    jstring out = NULL;
    if (result) {
        out = (*env)->NewStringUTF(env, result);
    }
    restore_affinity(pinned, &saved);
    return out;
}

JNIEXPORT jfloat JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeFileProgress(
        JNIEnv *env, jobject thiz, jlong fileHandle) {
    (void)env; (void)thiz;
    FileBox *box = (FileBox *)(intptr_t)fileHandle;
    if (!box || !box->file) return -1.0f;
    return (jfloat)tinyasr_file_progress(box->file);
}

JNIEXPORT void JNICALL Java_com_dailysatori_platform_TinyAsrNative_nativeFileFree(
        JNIEnv *env, jobject thiz, jlong fileHandle) {
    (void)env; (void)thiz;
    FileBox *box = (FileBox *)(intptr_t)fileHandle;
    if (!box) return;
    if (box->file) tinyasr_file_free(box->file);
    free(box);
}
