// JNI bridge to Google's libsbc (third_party/libsbc, Apache-2.0) for the
// Bluetooth handheld radio bridge: one handle holds an encoder and a decoder
// for mono SBC, so transmit and receive keep separate state.

#include <jni.h>
#include <stdlib.h>
#include <string.h>

#include "sbc.h"

struct xvsbc {
    sbc_t enc;
    sbc_t dec;
    struct sbc_frame frame; // encoder parameters
};

static enum sbc_freq freq_of(int hz) {
    switch (hz) {
        case 16000: return SBC_FREQ_16K;
        case 32000: return SBC_FREQ_32K;
        case 44100: return SBC_FREQ_44K1;
        default: return SBC_FREQ_48K;
    }
}

JNIEXPORT jlong JNICALL
Java_com_atakmap_android_xv_radio_bt_NativeSbc_nativeOpen(
        JNIEnv *env, jclass cls, jint rate_hz, jint subbands, jint blocks, jint bitpool, jboolean snr) {
    (void) env; (void) cls;
    if ((subbands != 4 && subbands != 8) || (blocks != 4 && blocks != 8 && blocks != 12 && blocks != 16)) return 0;
    struct xvsbc *h = calloc(1, sizeof(*h));
    if (!h) return 0;
    h->frame.msbc = false;
    h->frame.freq = freq_of(rate_hz);
    h->frame.mode = SBC_MODE_MONO;
    h->frame.bam = snr ? SBC_BAM_SNR : SBC_BAM_LOUDNESS;
    h->frame.nsubbands = subbands;
    h->frame.nblocks = blocks;
    h->frame.bitpool = bitpool;
    if (sbc_get_frame_size(&h->frame) == 0) {
        free(h);
        return 0;
    }
    sbc_reset(&h->enc);
    sbc_reset(&h->dec);
    return (jlong) (intptr_t) h;
}

JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_radio_bt_NativeSbc_nativeFrameBytes(JNIEnv *env, jclass cls, jlong handle) {
    (void) env; (void) cls;
    struct xvsbc *h = (struct xvsbc *) (intptr_t) handle;
    return h ? (jint) sbc_get_frame_size(&h->frame) : -1;
}

// Encodes nblocks * nsubbands samples into one frame; returns its size or -1.
JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_radio_bt_NativeSbc_nativeEncode(
        JNIEnv *env, jclass cls, jlong handle, jshortArray pcm, jbyteArray out) {
    (void) cls;
    struct xvsbc *h = (struct xvsbc *) (intptr_t) handle;
    if (!h) return -1;
    int n = h->frame.nblocks * h->frame.nsubbands;
    unsigned size = sbc_get_frame_size(&h->frame);
    if ((*env)->GetArrayLength(env, pcm) < n || (unsigned) (*env)->GetArrayLength(env, out) < size) return -1;
    int16_t in[SBC_MAX_SAMPLES];
    uint8_t buf[512];
    if (size > sizeof(buf)) return -1;
    (*env)->GetShortArrayRegion(env, pcm, 0, n, in);
    if (sbc_encode(&h->enc, in, 1, NULL, 0, &h->frame, buf, size) != 0) return -1;
    (*env)->SetByteArrayRegion(env, out, 0, (jsize) size, (const jbyte *) buf);
    return (jint) size;
}

// Decodes whole frames from data[off, off+len) into out; returns samples written, or -1 if the first frame
// is not SBC. Stops at a truncated frame or when out is full; consumed[0] gets the bytes used, so the caller
// can continue from there.
JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_radio_bt_NativeSbc_nativeDecode(
        JNIEnv *env, jclass cls, jlong handle, jbyteArray data, jint off, jint len, jshortArray out,
        jintArray consumed) {
    (void) cls;
    struct xvsbc *h = (struct xvsbc *) (intptr_t) handle;
    if (!h || off < 0 || len < 0 || off + len > (*env)->GetArrayLength(env, data)) return -1;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return -1;
    jsize cap = (*env)->GetArrayLength(env, out);
    const uint8_t *p = (const uint8_t *) bytes + off;
    const uint8_t *end = p + len;
    int written = 0;
    int16_t pcm[SBC_MAX_SAMPLES];
    while (end - p >= SBC_PROBE_SIZE) {
        struct sbc_frame f;
        if (sbc_probe(p, &f) != 0) {
            if (written == 0) written = -1;
            break;
        }
        unsigned size = sbc_get_frame_size(&f);
        int n = f.nblocks * f.nsubbands;
        if (size == 0 || (unsigned) (end - p) < size || written + n > cap) break;
        if (sbc_decode(&h->dec, p, size, &f, pcm, 1, NULL, 0) != 0) {
            if (written == 0) written = -1;
            break;
        }
        (*env)->SetShortArrayRegion(env, out, written, n, pcm);
        written += n;
        p += size;
    }
    jint used = (jint) (p - ((const uint8_t *) bytes + off));
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    if ((*env)->GetArrayLength(env, consumed) > 0) (*env)->SetIntArrayRegion(env, consumed, 0, 1, &used);
    return written;
}

JNIEXPORT void JNICALL
Java_com_atakmap_android_xv_radio_bt_NativeSbc_nativeClose(JNIEnv *env, jclass cls, jlong handle) {
    (void) env; (void) cls;
    free((void *) (intptr_t) handle);
}
