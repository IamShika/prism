// Glue between Kotlin (export/Lame.kt) and the LAME MP3 encoder in cpp/lame.
// One encoder is a pointer handed to Kotlin as a Long; Kotlin must call close() exactly once.
#include <jni.h>
#include <stdint.h>
#include "lame/lame.h"

#define LAME(name) Java_com_prism_musicplayer_export_Lame_##name

// Starts a constant-bitrate stereo encoder. Returns 0 if it can't.
JNIEXPORT jlong JNICALL LAME(open)(JNIEnv *env, jclass cls, jint inRate, jint outRate, jint kbps) {
    lame_t g = lame_init();
    if (!g) return 0;
    lame_set_num_channels(g, 2);
    lame_set_in_samplerate(g, inRate);
    lame_set_out_samplerate(g, outRate);
    lame_set_brate(g, kbps);
    lame_set_VBR(g, vbr_off);
    lame_set_quality(g, 2); // 2 = near the best quality; 0 and 1 are much slower for no audible gain
    if (lame_init_params(g) < 0) {
        lame_close(g);
        return 0;
    }
    return (jlong)(intptr_t)g;
}

// Encodes `frames` stereo frames (interleaved floats, -1..1) starting at frame `offset`.
// Returns the number of MP3 bytes written to `out`, or a negative LAME error.
JNIEXPORT jint JNICALL LAME(encode)(JNIEnv *env, jclass cls, jlong handle, jfloatArray pcm,
                                    jint offset, jint frames, jbyteArray out) {
    lame_t g = (lame_t)(intptr_t)handle;
    jsize outSize = (*env)->GetArrayLength(env, out);
    jfloat *in = (*env)->GetPrimitiveArrayCritical(env, pcm, NULL);
    if (!in) return -100;
    jbyte *dst = (*env)->GetPrimitiveArrayCritical(env, out, NULL);
    if (!dst) {
        (*env)->ReleasePrimitiveArrayCritical(env, pcm, in, JNI_ABORT);
        return -100;
    }
    int n = lame_encode_buffer_interleaved_ieee_float(g, in + (size_t)offset * 2, frames,
                                                       (unsigned char *)dst, outSize);
    (*env)->ReleasePrimitiveArrayCritical(env, out, dst, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, pcm, in, JNI_ABORT);
    return n;
}

// Writes the last MP3 frames still inside the encoder. Returns the number of bytes.
JNIEXPORT jint JNICALL LAME(flush)(JNIEnv *env, jclass cls, jlong handle, jbyteArray out) {
    lame_t g = (lame_t)(intptr_t)handle;
    jsize outSize = (*env)->GetArrayLength(env, out);
    jbyte *dst = (*env)->GetPrimitiveArrayCritical(env, out, NULL);
    if (!dst) return -100;
    int n = lame_encode_flush(g, (unsigned char *)dst, outSize);
    (*env)->ReleasePrimitiveArrayCritical(env, out, dst, 0);
    return n;
}

// The "Info" frame that goes at the very start of the file once everything is encoded
// (length and encoder delay, so players show the right duration and start without a gap).
// Returns its size, or 0 if there is none or `out` is too small.
JNIEXPORT jint JNICALL LAME(tag)(JNIEnv *env, jclass cls, jlong handle, jbyteArray out) {
    lame_t g = (lame_t)(intptr_t)handle;
    jsize outSize = (*env)->GetArrayLength(env, out);
    jbyte *dst = (*env)->GetPrimitiveArrayCritical(env, out, NULL);
    if (!dst) return 0;
    size_t n = lame_get_lametag_frame(g, (unsigned char *)dst, (size_t)outSize);
    (*env)->ReleasePrimitiveArrayCritical(env, out, dst, 0);
    return n > (size_t)outSize ? 0 : (jint)n;
}

JNIEXPORT void JNICALL LAME(close)(JNIEnv *env, jclass cls, jlong handle) {
    lame_close((lame_t)(intptr_t)handle);
}
