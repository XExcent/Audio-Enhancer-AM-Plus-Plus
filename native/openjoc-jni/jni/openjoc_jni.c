/*
 * OpenJOC JNI bridge for AM++ Audio Enhancer ("Atmos" module).
 *
 * Thin adapter over the OpenJOC C ABI (openjoc.h, ABI 1.7, OpenJOC 0.21.1).
 * It only moves bytes and status codes between Java and the C ABI; every
 * decode/render decision stays in OpenJOC. Rust panics are already contained at
 * the C ABI boundary ("every exported operation contains Rust panics"), so this
 * layer never sees unwinding; it forwards the resulting status code instead.
 *
 * Contract with the Kotlin side (com.excent.audioenhancer.atmos.OpenJocNative):
 *   - one handle is used by exactly one thread at a time;
 *   - a failing call returns an openjoc_status value (or 0 / NULL), never a
 *     Java exception, so the caller can log and fall back to native playback;
 *   - ByteBuffers passed in are direct; the native side reads [address, address+capacity).
 *
 * OpenJOC is Apache-2.0, Copyright chyinan and OpenJOC contributors.
 * This file is part of Audio Enhancer for AM++ (GPL-3.0).
 */
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "openjoc.h"

#define OJ_LOG_TAG "OpenJocJni"

#ifdef __ANDROID__
#include <android/log.h>
#define OJ_LOGE(fmt, ...) __android_log_print(ANDROID_LOG_ERROR, OJ_LOG_TAG, fmt, ##__VA_ARGS__)
#else
/* Desktop build of the same bridge for host-side tests. */
#define OJ_LOGE(fmt, ...) fprintf(stderr, OJ_LOG_TAG ": " fmt "\n", ##__VA_ARGS__)
#endif

/* Unused on desktop; kept so both builds share one source. */
#define OJ_PTS_NONE INT64_MIN

typedef struct {
    openjoc_stream_decoder *decoder;
} oj_handle;

static oj_handle *oj_get(jlong handle) {
    return (oj_handle *)(intptr_t)handle;
}

static jstring oj_last_error_string(JNIEnv *env, openjoc_stream_decoder *decoder, int status) {
    const char *message = decoder ? openjoc_stream_decoder_last_error(decoder) : NULL;
    char fallback[64];
    if (message == NULL || message[0] == '\0') {
        snprintf(fallback, sizeof(fallback), "OpenJOC status %d", status);
        message = fallback;
    }
    jstring result = (*env)->NewStringUTF(env, message);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    return result;
}

JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeAbiVersion(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)openjoc_get_abi_version();
}

/*
 * class OpenJocNative
 *   nativeCreate(renderMode, hrtfPreset, lfePolicy, dialnormMode, downmix, validationProfile,
 *                virtualLayout: String?): Long      // 0 on failure
 * renderMode: 0 speaker / 1 stereo / 2 binaural (openjoc_render_mode)
 */
JNIEXPORT jlong JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeCreate(JNIEnv *env, jclass clazz,
                                                              jint renderMode, jint hrtfPreset,
                                                              jint lfePolicy, jint dialnormMode,
                                                              jint downmix, jint validationProfile,
                                                              jstring virtualLayout) {
    (void)clazz;
    openjoc_decoder_config config;
    openjoc_status status = openjoc_decoder_config_init_v1_7(&config);
    if (status != OPENJOC_STATUS_OK) {
        OJ_LOGE("config init failed: %d", (int)status);
        return 0;
    }
    config.render_mode = (uint32_t)renderMode;
    config.downmix = (uint32_t)downmix;
    config.drc = OPENJOC_DRC_DISABLED;
    config.validation_profile = (uint32_t)validationProfile;
    config.lfe_policy = (uint32_t)lfePolicy;
    config.dialnorm_mode = (uint32_t)dialnormMode;
    config.hrtf_preset = (uint32_t)hrtfPreset;
    config.sofa_data = NULL;
    config.sofa_size = 0;

    const char *layout = NULL;
    if (virtualLayout != NULL) {
        layout = (*env)->GetStringUTFChars(env, virtualLayout, NULL);
        if (layout == NULL) {
            (*env)->ExceptionClear(env);
            return 0;
        }
    }
    config.virtual_layout = layout;
    /* Stereo downmix is a physical 2.0 render target; binaural keeps OpenJOC's
     * default virtual speaker layout (5.1, see the config descriptor) unless the
     * caller overrides it. */
    config.speaker_layout = (renderMode == OPENJOC_RENDER_STEREO) ? "2.0" : NULL;

    openjoc_stream_decoder *decoder = NULL;
    status = openjoc_stream_decoder_create(&config, &decoder);
    if (layout != NULL) {
        (*env)->ReleaseStringUTFChars(env, virtualLayout, layout);
    }
    if (status != OPENJOC_STATUS_OK || decoder == NULL) {
        OJ_LOGE("stream decoder create failed: %d", (int)status);
        return 0;
    }
    oj_handle *handle = (oj_handle *)calloc(1, sizeof(oj_handle));
    if (handle == NULL) {
        openjoc_stream_decoder_destroy(decoder);
        return 0;
    }
    handle->decoder = decoder;
    return (jlong)(intptr_t)handle;
}

JNIEXPORT void JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeDestroy(JNIEnv *env, jclass clazz,
                                                                jlong handle) {
    (void)env;
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return;
    }
    if (h->decoder != NULL) {
        openjoc_stream_decoder_destroy(h->decoder);
    }
    free(h);
}

JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeSendChunk(JNIEnv *env, jclass clazz,
                                                                  jlong handle, jobject data,
                                                                  jlong ptsSamples, jint flags) {
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL || data == NULL) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    const uint8_t *bytes = (const uint8_t *)(*env)->GetDirectBufferAddress(env, data);
    if (bytes == NULL) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    jlong capacity = (*env)->GetDirectBufferCapacity(env, data);
    if (capacity < 0) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    return (jint)openjoc_stream_decoder_send_chunk(h->decoder, bytes, (size_t)capacity,
                                                   (int64_t)ptsSamples, (uint32_t)flags);
}

/*
 * nativeReceiveFrame(handle, out: ByteBuffer, info: LongArray?): Int
 * Copies one interleaved float32 frame into `out`. On FRAME_AVAILABLE, info (when
 * provided, length >= 5) receives:
 *   [0] sampleCount, [1] ptsSamples, [2] sampleRate, [3] channelCount, [4] sampleFormat
 */
JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeReceiveFrame(JNIEnv *env, jclass clazz,
                                                                     jlong handle, jobject out,
                                                                     jlongArray info) {
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    openjoc_pcm_frame frame;
    openjoc_pcm_frame_init(&frame);
    openjoc_status status = openjoc_stream_decoder_receive_frame(h->decoder, &frame);
    if (status != OPENJOC_STATUS_FRAME_AVAILABLE) {
        return (jint)status;
    }
    float *destination = NULL;
    jlong capacity = 0;
    if (out != NULL) {
        destination = (float *)(*env)->GetDirectBufferAddress(env, out);
        capacity = (*env)->GetDirectBufferCapacity(env, out);
    }
    if (destination == NULL || capacity < 0 || (size_t)capacity < frame.data_len) {
        OJ_LOGE("output buffer too small: need %zu, have %lld", frame.data_len, (long long)capacity);
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    memcpy(destination, frame.data, frame.data_len);
    if (info != NULL && (*env)->GetArrayLength(env, info) >= 5) {
        jlong values[5];
        values[0] = (jlong)frame.sample_count;
        values[1] = (jlong)frame.pts_samples;
        values[2] = (jlong)frame.sample_rate;
        values[3] = (jlong)frame.channel_count;
        values[4] = (jlong)frame.sample_format;
        (*env)->SetLongArrayRegion(env, info, 0, 5, values);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            return OPENJOC_STATUS_INVALID_ARGUMENT;
        }
    }
    return (jint)status;
}

JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeDrain(JNIEnv *env, jclass clazz,
                                                              jlong handle) {
    (void)env;
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    return (jint)openjoc_stream_decoder_drain(h->decoder);
}

JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeFlush(JNIEnv *env, jclass clazz,
                                                              jlong handle) {
    (void)env;
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    return (jint)openjoc_stream_decoder_flush(h->decoder);
}

/* Seek / track boundary. The next chunk must start on a sync-frame boundary and
 * should carry its sample-domain PTS. */
JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeReset(JNIEnv *env, jclass clazz,
                                                              jlong handle) {
    (void)env;
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    return (jint)openjoc_stream_decoder_reset(h->decoder);
}

JNIEXPORT jstring JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeLastError(JNIEnv *env, jclass clazz,
                                                                  jlong handle) {
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return NULL;
    }
    return oj_last_error_string(env, h->decoder, OPENJOC_STATUS_OK);
}

/*
 * nativeOutputInfo(handle, info: LongArray): Int
 * On OK, info (length >= 4) receives [0] sampleFormat, [1] sampleRate,
 * [2] channelCount, [3] latencySamples.
 */
JNIEXPORT jint JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeOutputInfo(JNIEnv *env, jclass clazz,
                                                                   jlong handle, jlongArray info) {
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return OPENJOC_STATUS_INVALID_ARGUMENT;
    }
    openjoc_output_info output;
    openjoc_status status = openjoc_output_info_init(&output);
    if (status != OPENJOC_STATUS_OK) {
        return (jint)status;
    }
    status = openjoc_stream_decoder_get_output_info(h->decoder, &output);
    if (status != OPENJOC_STATUS_OK) {
        return (jint)status;
    }
    if (info != NULL && (*env)->GetArrayLength(env, info) >= 4) {
        jlong values[4];
        values[0] = (jlong)output.sample_format;
        values[1] = (jlong)output.sample_rate;
        values[2] = (jlong)output.channel_count;
        values[3] = (jlong)output.latency_samples;
        (*env)->SetLongArrayRegion(env, info, 0, 4, values);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            return OPENJOC_STATUS_INVALID_ARGUMENT;
        }
    }
    return (jint)status;
}

JNIEXPORT jstring JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeConfigDescriptor(JNIEnv *env, jclass clazz,
                                                                         jlong handle) {
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return NULL;
    }
    const char *descriptor = openjoc_stream_decoder_get_config_descriptor(h->decoder);
    if (descriptor == NULL) {
        return NULL;
    }
    jstring result = (*env)->NewStringUTF(env, descriptor);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    return result;
}

/* Live inspection JSON (profile, coverage, object binding state) for diagnostics. */
JNIEXPORT jstring JNICALL
Java_com_excent_audioenhancer_atmos_OpenJocNative_nativeInspectionJson(JNIEnv *env, jclass clazz,
                                                                       jlong handle) {
    (void)clazz;
    oj_handle *h = oj_get(handle);
    if (h == NULL) {
        return NULL;
    }
    size_t required = 0;
    openjoc_status status = openjoc_stream_decoder_copy_live_inspection_json(
        h->decoder, NULL, 0, &required);
    /* The sizing call answers OUTPUT_PENDING because no buffer was supplied. */
    if ((status != OPENJOC_STATUS_OK && status != OPENJOC_STATUS_OUTPUT_PENDING) || required == 0) {
        return NULL;
    }
    char *buffer = (char *)malloc(required);
    if (buffer == NULL) {
        return NULL;
    }
    status = openjoc_stream_decoder_copy_live_inspection_json(h->decoder, buffer, required, &required);
    if (status != OPENJOC_STATUS_OK) {
        free(buffer);
        return NULL;
    }
    jstring result = (*env)->NewStringUTF(env, buffer);
    free(buffer);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    return result;
}
