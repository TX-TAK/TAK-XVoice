// Minimal USB Audio Class 1 isochronous streaming over usbfs, driven by the
// file descriptor from Android's UsbDeviceConnection. Spike code: proves
// that XV can own the cable without the kernel audio driver.
//
// Packets are 1 ms (full-speed SOF). The cable's endpoints are
// synchronous, so OUT packets carry exactly rate/1000 frames each.

#include <jni.h>
#include <errno.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <android/log.h>

#define TAG "USBRADIO"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define NURBS 8
#define PKTS 8

static struct usbdevfs_urb *urb_alloc(int ep, int pktLen) {
    struct usbdevfs_urb *u =
        calloc(1, sizeof(*u) + PKTS * sizeof(struct usbdevfs_iso_packet_desc));
    if (!u) return NULL;
    u->buffer = calloc(PKTS, (size_t) pktLen);
    if (!u->buffer) { free(u); return NULL; }
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->endpoint = (unsigned char) ep;
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->buffer_length = PKTS * pktLen;
    u->number_of_packets = PKTS;
    for (int i = 0; i < PKTS; i++) u->iso_frame_desc[i].length = (unsigned) pktLen;
    return u;
}

static void urb_free(struct usbdevfs_urb *u) {
    if (!u) return;
    free(u->buffer);
    free(u);
}

static void urb_reset(struct usbdevfs_urb *u, int pktLen) {
    u->status = 0;
    u->actual_length = 0;
    u->error_count = 0;
    u->start_frame = 0;
    u->buffer_length = PKTS * pktLen;
    u->number_of_packets = PKTS;
    for (int i = 0; i < PKTS; i++) {
        u->iso_frame_desc[i].length = (unsigned) pktLen;
        u->iso_frame_desc[i].actual_length = 0;
        u->iso_frame_desc[i].status = 0;
    }
}

static int reap(int fd, struct usbdevfs_urb **out) {
    void *p = NULL;
    for (;;) {
        if (ioctl(fd, USBDEVFS_REAPURB, &p) == 0) { *out = p; return 0; }
        if (errno == EINTR) continue;
        return -errno;
    }
}

// Streams pcm to the OUT endpoint. pktLen = bytes per 1 ms packet.
// Returns bytes sent, or a negative errno.
JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_usbspike_UsbIso_play(JNIEnv *env, jclass clazz, jint fd, jint ep,
                                                 jbyteArray pcm, jint pktLen) {
    jsize total = (*env)->GetArrayLength(env, pcm);
    jbyte *data = (*env)->GetByteArrayElements(env, pcm, NULL);
    struct usbdevfs_urb *urbs[NURBS] = {0};
    int inFlight = 0, rc = 0;
    jsize off = 0;
    const int urbBytes = PKTS * pktLen;
    int gaps = 0, reaped = 0, pktErrs = 0;

    for (int i = 0; i < NURBS; i++) {
        urbs[i] = urb_alloc(ep, pktLen);
        if (!urbs[i]) { rc = -ENOMEM; goto done; }
    }
    for (int i = 0; i < NURBS && off < total; i++) {
        int n = (total - off) < urbBytes ? (total - off) : urbBytes;
        memset(urbs[i]->buffer, 0, (size_t) urbBytes);
        memcpy(urbs[i]->buffer, data + off, (size_t) n);
        off += n;
        urb_reset(urbs[i], pktLen);
        if (ioctl(fd, USBDEVFS_SUBMITURB, urbs[i]) < 0) { rc = -errno; LOGE("submit: %d", errno); goto drain; }
        inFlight++;
    }
    while (inFlight > 0) {
        struct usbdevfs_urb *u = NULL;
        int r = reap(fd, &u);
        if (r < 0) { rc = r; LOGE("reap: %d", -r); goto done; }
        inFlight--;
        if (u->status != 0) LOGE("out urb status %d", u->status);
        pktErrs += u->error_count;
        reaped++;
        if (off < total) {
            int n = (total - off) < urbBytes ? (total - off) : urbBytes;
            memset(u->buffer, 0, (size_t) urbBytes);
            memcpy(u->buffer, data + off, (size_t) n);
            off += n;
            urb_reset(u, pktLen);
            if (ioctl(fd, USBDEVFS_SUBMITURB, u) < 0) { rc = -errno; LOGE("resubmit: %d", errno); goto drain; }
            inFlight++;
        }
    }
    rc = (int) off;
    LOGI("play finished: %d urbs, %d stream gaps, %d packet errors", reaped, gaps, pktErrs);
    goto done;

drain:
    while (inFlight > 0) {
        struct usbdevfs_urb *u = NULL;
        if (reap(fd, &u) < 0) break;
        inFlight--;
    }
done:
    for (int i = 0; i < NURBS; i++) urb_free(urbs[i]);
    (*env)->ReleaseByteArrayElements(env, pcm, data, JNI_ABORT);
    return rc;
}

// Captures from the IN endpoint until `out` is full. maxPkt = endpoint
// wMaxPacketSize. Returns bytes captured, or a negative errno.
JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_usbspike_UsbIso_record(JNIEnv *env, jclass clazz, jint fd, jint ep,
                                                   jbyteArray out, jint maxPkt) {
    jsize want = (*env)->GetArrayLength(env, out);
    jbyte *dst = (*env)->GetByteArrayElements(env, out, NULL);
    struct usbdevfs_urb *urbs[NURBS] = {0};
    int inFlight = 0, rc = 0;
    jsize got = 0;
    int stopping = 0;

    for (int i = 0; i < NURBS; i++) {
        urbs[i] = urb_alloc(ep, maxPkt);
        if (!urbs[i]) { rc = -ENOMEM; goto done; }
        urb_reset(urbs[i], maxPkt);
        if (ioctl(fd, USBDEVFS_SUBMITURB, urbs[i]) < 0) { rc = -errno; LOGE("submit in: %d", errno); goto drain; }
        inFlight++;
    }
    while (inFlight > 0) {
        struct usbdevfs_urb *u = NULL;
        int r = reap(fd, &u);
        if (r < 0) { rc = r; LOGE("reap in: %d", -r); goto done; }
        inFlight--;
        if (u->status != 0) LOGE("in urb status %d", u->status);
        for (int p = 0; p < u->number_of_packets; p++) {
            int n = (int) u->iso_frame_desc[p].actual_length;
            if (n <= 0 || got >= want) continue;
            if (n > want - got) n = want - got;
            memcpy(dst + got, (char *) u->buffer + p * maxPkt, (size_t) n);
            got += n;
        }
        if (got >= want) stopping = 1;
        if (!stopping) {
            urb_reset(u, maxPkt);
            if (ioctl(fd, USBDEVFS_SUBMITURB, u) < 0) { rc = -errno; LOGE("resubmit in: %d", errno); goto drain; }
            inFlight++;
        }
    }
    rc = (int) got;
    goto done;

drain:
    while (inFlight > 0) {
        struct usbdevfs_urb *u = NULL;
        if (reap(fd, &u) < 0) break;
        inFlight--;
    }
done:
    for (int i = 0; i < NURBS; i++) urb_free(urbs[i]);
    (*env)->ReleaseByteArrayElements(env, out, dst, 0);
    return rc;
}
