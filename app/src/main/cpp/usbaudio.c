// USB Audio Class 1 duplex isochronous streaming over usbfs, driven by the
// file descriptor of an Android UsbDeviceConnection (the audio interfaces
// claimed with force, so the kernel audio driver is detached for this
// device only).
//
// One I/O thread owns the usbfs fd for reaping, so URBs for both endpoints
// are never stolen by a second reaper. The Java side talks to two mono
// 16-bit ring buffers (TX toward the radio, RX from the radio):
//   - TX: Java writes samples, the thread pads with digital silence when the
//     ring is empty (silence does not key an audio-triggered radio).
//   - RX: the thread pushes channel 0 of each IN packet, Java reads.
// Packets are 1 ms (full-speed SOF); the cable's endpoints are synchronous,
// so every OUT packet carries exactly rate/1000 frames.
//
// Written in-house on purpose: no libusb (LGPL) in the plugin.

#include <jni.h>
#include <errno.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <linux/usbdevice_fs.h>
#include <android/log.h>

#define TAG "XvUsbAudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

#define NURBS 8
#define PKTS 8
#define RING_SAMPLES 48000 /* one second of mono audio each way */
#define MAX_CONSECUTIVE_ERRORS 200

typedef struct {
    short *buf;
    int head;  /* read index */
    int count; /* samples stored */
} ring_t;

typedef struct {
    int fd;
    int outEp, inEp;
    int outCh, outPktBytes; /* OUT: channels, bytes per 1 ms packet */
    int inMaxPkt, inFrameBytes;
    volatile int running;
    volatile int done;
    volatile int dead;
    int users; /* JNI calls in flight; guarded by g_engines_mu */
    pthread_t th;
    pthread_mutex_t mu;
    pthread_cond_t cv;
    ring_t tx, rx;
    struct usbdevfs_urb *outUrbs[NURBS];
    struct usbdevfs_urb *inUrbs[NURBS];
    long long outUrbsDone, inUrbsDone, urbErrors, pktErrors, rxOverflow, txPadSamples;
} engine_t;

/* Handles are small table indices, not pointers: Android's tagged pointers can have the sign bit set. */
#define MAX_ENGINES 8
static engine_t *g_engines[MAX_ENGINES];
static pthread_mutex_t g_engines_mu = PTHREAD_MUTEX_INITIALIZER;

static pthread_cond_t g_engines_cv = PTHREAD_COND_INITIALIZER;

/* Looks the engine up and pins it so close cannot free it mid-call. */
static engine_t *acquire_engine(jlong h) {
    if (h < 1 || h > MAX_ENGINES) return NULL;
    pthread_mutex_lock(&g_engines_mu);
    engine_t *e = g_engines[h - 1];
    if (e) e->users++;
    pthread_mutex_unlock(&g_engines_mu);
    return e;
}

static void release_engine(engine_t *e) {
    pthread_mutex_lock(&g_engines_mu);
    e->users--;
    pthread_cond_broadcast(&g_engines_cv);
    pthread_mutex_unlock(&g_engines_mu);
}

/* Returns a handle (1..MAX_ENGINES) or 0 when the table is full. */
static jlong register_engine(engine_t *e) {
    jlong h = 0;
    pthread_mutex_lock(&g_engines_mu);
    for (int i = 0; i < MAX_ENGINES; i++) {
        if (!g_engines[i]) { g_engines[i] = e; h = i + 1; break; }
    }
    pthread_mutex_unlock(&g_engines_mu);
    return h;
}

static void unregister_engine(jlong h) {
    if (h < 1 || h > MAX_ENGINES) return;
    pthread_mutex_lock(&g_engines_mu);
    g_engines[h - 1] = NULL;
    pthread_mutex_unlock(&g_engines_mu);
}

static void ring_init(ring_t *r) {
    r->buf = calloc(RING_SAMPLES, sizeof(short));
    r->head = 0;
    r->count = 0;
}

/* Drops the oldest samples when full. Returns samples dropped. */
static int ring_push(ring_t *r, const short *src, int n) {
    int dropped = 0;
    if (n > RING_SAMPLES) { dropped += n - RING_SAMPLES; src += n - RING_SAMPLES; n = RING_SAMPLES; }
    int free = RING_SAMPLES - r->count;
    if (n > free) {
        int drop = n - free;
        r->head = (r->head + drop) % RING_SAMPLES;
        r->count -= drop;
        dropped += drop;
    }
    int tail = (r->head + r->count) % RING_SAMPLES;
    for (int i = 0; i < n; i++) r->buf[(tail + i) % RING_SAMPLES] = src[i];
    r->count += n;
    return dropped;
}

static int ring_pop(ring_t *r, short *dst, int n) {
    if (n > r->count) n = r->count;
    for (int i = 0; i < n; i++) dst[i] = r->buf[(r->head + i) % RING_SAMPLES];
    r->head = (r->head + n) % RING_SAMPLES;
    r->count -= n;
    return n;
}

/* Rejects-new variant for TX so a stalled stream never silently drops the talker's audio. */
static int ring_push_nodrop(ring_t *r, const short *src, int n) {
    int free = RING_SAMPLES - r->count;
    if (n > free) n = free;
    if (n <= 0) return 0;
    int tail = (r->head + r->count) % RING_SAMPLES;
    for (int i = 0; i < n; i++) r->buf[(tail + i) % RING_SAMPLES] = src[i];
    r->count += n;
    return n;
}

static struct usbdevfs_urb *urb_alloc(int ep, int pktLen) {
    struct usbdevfs_urb *u = calloc(1, sizeof(*u) + PKTS * sizeof(struct usbdevfs_iso_packet_desc));
    if (!u) return NULL;
    u->buffer = calloc(PKTS, (size_t) pktLen);
    if (!u->buffer) { free(u); return NULL; }
    u->type = USBDEVFS_URB_TYPE_ISO;
    u->endpoint = (unsigned char) ep;
    u->flags = USBDEVFS_URB_ISO_ASAP;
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

/* Fills one OUT URB from the TX ring (mono -> outCh interleaved), padding with silence. */
static void fill_out(engine_t *e, struct usbdevfs_urb *u) {
    const int frames = PKTS * (e->outPktBytes / (e->outCh * 2));
    short mono[PKTS * 96];
    short *dst = (short *) u->buffer;
    int got;
    pthread_mutex_lock(&e->mu);
    got = ring_pop(&e->tx, mono, frames);
    pthread_mutex_unlock(&e->mu);
    if (got < frames) {
        memset(mono + got, 0, (size_t) (frames - got) * sizeof(short));
        e->txPadSamples += frames - got;
    }
    for (int i = 0; i < frames; i++)
        for (int c = 0; c < e->outCh; c++) dst[i * e->outCh + c] = mono[i];
    urb_reset(u, e->outPktBytes);
}

static void take_in(engine_t *e, struct usbdevfs_urb *u) {
    short tmp[PKTS * 96];
    int n = 0;
    for (int p = 0; p < u->number_of_packets; p++) {
        int len = (int) u->iso_frame_desc[p].actual_length;
        if (u->iso_frame_desc[p].status != 0) e->pktErrors++;
        if (len <= 0) continue;
        const unsigned char *src = (const unsigned char *) u->buffer + p * e->inMaxPkt;
        int frames = len / e->inFrameBytes;
        for (int f = 0; f < frames && n < (int) (sizeof(tmp) / sizeof(tmp[0])); f++) {
            const unsigned char *s = src + f * e->inFrameBytes; /* channel 0, little-endian 16-bit */
            tmp[n++] = (short) (s[0] | (s[1] << 8));
        }
    }
    if (n > 0) {
        pthread_mutex_lock(&e->mu);
        e->rxOverflow += ring_push(&e->rx, tmp, n);
        pthread_cond_broadcast(&e->cv);
        pthread_mutex_unlock(&e->mu);
    }
    urb_reset(u, e->inMaxPkt);
}

static void mark_dead(engine_t *e) {
    pthread_mutex_lock(&e->mu);
    e->dead = 1;
    pthread_cond_broadcast(&e->cv);
    pthread_mutex_unlock(&e->mu);
}

static void *io_thread(void *arg) {
    engine_t *e = (engine_t *) arg;
    int inFlight = 0, consecutiveErrors = 0;
    setpriority(PRIO_PROCESS, (id_t) syscall(SYS_gettid), -19); /* best effort */

    for (int i = 0; i < NURBS && e->running; i++) {
        urb_reset(e->inUrbs[i], e->inMaxPkt);
        if (ioctl(e->fd, USBDEVFS_SUBMITURB, e->inUrbs[i]) < 0) { LOGE("submit in: %d", errno); mark_dead(e); break; }
        inFlight++;
        fill_out(e, e->outUrbs[i]);
        if (ioctl(e->fd, USBDEVFS_SUBMITURB, e->outUrbs[i]) < 0) { LOGE("submit out: %d", errno); mark_dead(e); break; }
        inFlight++;
    }
    while (inFlight > 0) {
        struct usbdevfs_urb *u = NULL;
        int r = reap(e->fd, &u);
        if (r < 0) { LOGE("reap: %d", -r); mark_dead(e); break; }
        inFlight--;
        int isIn = (u->endpoint & 0x80) != 0;
        if (u->status != 0 && u->status != -ENOENT) {
            e->urbErrors++;
            if (u->status == -ENODEV || u->status == -ESHUTDOWN) mark_dead(e);
            if (++consecutiveErrors > MAX_CONSECUTIVE_ERRORS) mark_dead(e);
        } else if (u->status == 0) {
            consecutiveErrors = 0;
        }
        if (isIn) { e->inUrbsDone++; if (u->status == 0) take_in(e, u); else urb_reset(u, e->inMaxPkt); }
        else { e->outUrbsDone++; fill_out(e, u); }
        if (e->running && !e->dead) {
            if (ioctl(e->fd, USBDEVFS_SUBMITURB, u) < 0) {
                if (errno == ENODEV) mark_dead(e);
                LOGE("resubmit: %d", errno);
            } else {
                inFlight++;
            }
        }
    }
    if (e->running) mark_dead(e); /* ran out of URBs without being asked to stop */
    e->done = 1;
    return NULL;
}

static void free_engine(engine_t *e) {
    for (int i = 0; i < NURBS; i++) { urb_free(e->outUrbs[i]); urb_free(e->inUrbs[i]); }
    free(e->tx.buf);
    free(e->rx.buf);
    pthread_mutex_destroy(&e->mu);
    pthread_cond_destroy(&e->cv);
    free(e);
}

/* Returns a handle (> 0) or a negative errno. Interfaces must already be set to their streaming alt settings. */
JNIEXPORT jlong JNICALL
Java_com_atakmap_android_xv_radio_usb_UsbIso_nativeOpen(JNIEnv *env, jclass clazz, jint fd, jint outEp,
                                                        jint outChannels, jint outPktBytes, jint inEp,
                                                        jint inMaxPkt, jint inChannels, jint inSubframe) {
    if (outChannels < 1 || outChannels > 2 || outPktBytes != outChannels * 2 * 48 || inSubframe != 2 ||
        inChannels < 1 || inMaxPkt < inChannels * 2 || inMaxPkt > 1024)
        return -EINVAL;
    engine_t *e = calloc(1, sizeof(*e));
    if (!e) return -ENOMEM;
    e->fd = fd;
    e->outEp = outEp;
    e->inEp = inEp;
    e->outCh = outChannels;
    e->outPktBytes = outPktBytes;
    e->inMaxPkt = inMaxPkt;
    e->inFrameBytes = inChannels * inSubframe;
    pthread_mutex_init(&e->mu, NULL);
    pthread_cond_init(&e->cv, NULL);
    ring_init(&e->tx);
    ring_init(&e->rx);
    for (int i = 0; i < NURBS; i++) {
        e->outUrbs[i] = urb_alloc(outEp, outPktBytes);
        e->inUrbs[i] = urb_alloc(inEp, inMaxPkt);
        if (!e->outUrbs[i] || !e->inUrbs[i]) { free_engine(e); return -ENOMEM; }
    }
    jlong h = register_engine(e);
    if (h == 0) { free_engine(e); return -EMFILE; }
    e->running = 1;
    if (pthread_create(&e->th, NULL, io_thread, e) != 0) { unregister_engine(h); free_engine(e); return -EAGAIN; }
    return h;
}

/* Non-blocking: queues up to n mono samples, returns how many were accepted. */
JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_radio_usb_UsbIso_nativeWrite(JNIEnv *env, jclass clazz, jlong h,
                                                         jshortArray pcm, jint off, jint n) {
    engine_t *e = acquire_engine(h);
    if (!e) return -EINVAL;
    if (e->dead) { release_engine(e); return -ENODEV; }
    jshort *src = (*env)->GetShortArrayElements(env, pcm, NULL);
    pthread_mutex_lock(&e->mu);
    int took = ring_push_nodrop(&e->tx, src + off, n);
    pthread_mutex_unlock(&e->mu);
    (*env)->ReleaseShortArrayElements(env, pcm, src, JNI_ABORT);
    release_engine(e);
    return took;
}

/* Blocks up to timeoutMs for RX samples. Returns samples read, 0 on timeout, or -ENODEV once the link died. */
JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_radio_usb_UsbIso_nativeRead(JNIEnv *env, jclass clazz, jlong h,
                                                        jshortArray out, jint max, jint timeoutMs) {
    engine_t *e = acquire_engine(h);
    if (!e) return -ENODEV;
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += timeoutMs / 1000;
    ts.tv_nsec += (long) (timeoutMs % 1000) * 1000000L;
    if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
    short tmp[4800];
    if (max > 4800) max = 4800;
    int n = 0;
    pthread_mutex_lock(&e->mu);
    while (e->rx.count == 0 && !e->dead) {
        if (pthread_cond_timedwait(&e->cv, &e->mu, &ts) == ETIMEDOUT) break;
    }
    if (e->rx.count > 0) n = ring_pop(&e->rx, tmp, max);
    int dead = e->dead && n == 0;
    pthread_mutex_unlock(&e->mu);
    release_engine(e);
    if (dead) return -ENODEV;
    if (n > 0) (*env)->SetShortArrayRegion(env, out, 0, n, tmp);
    return n;
}

/* Samples waiting to be played. */
JNIEXPORT jint JNICALL
Java_com_atakmap_android_xv_radio_usb_UsbIso_nativeTxBuffered(JNIEnv *env, jclass clazz, jlong h) {
    engine_t *e = acquire_engine(h);
    if (!e) return 0;
    pthread_mutex_lock(&e->mu);
    int n = e->tx.count;
    pthread_mutex_unlock(&e->mu);
    release_engine(e);
    return n;
}

/* out: [outUrbs, inUrbs, urbErrors, packetErrors, rxOverflowSamples, txPadSamples, dead] */
JNIEXPORT void JNICALL
Java_com_atakmap_android_xv_radio_usb_UsbIso_nativeStats(JNIEnv *env, jclass clazz, jlong h, jlongArray out) {
    engine_t *e = acquire_engine(h);
    if (!e) return;
    if ((*env)->GetArrayLength(env, out) >= 7) {
        jlong v[7] = {e->outUrbsDone, e->inUrbsDone, e->urbErrors, e->pktErrors, e->rxOverflow, e->txPadSamples,
                      e->dead};
        (*env)->SetLongArrayRegion(env, out, 0, 7, v);
    }
    release_engine(e);
}

/*
 * Stops streaming and frees everything. The fd stays owned by the caller.
 * Returns false if the I/O thread did not exit: it may still use the fd, so
 * the caller must not close it.
 */
JNIEXPORT jboolean JNICALL
Java_com_atakmap_android_xv_radio_usb_UsbIso_nativeClose(JNIEnv *env, jclass clazz, jlong h) {
    if (h < 1 || h > MAX_ENGINES) return JNI_TRUE;
    pthread_mutex_lock(&g_engines_mu);
    engine_t *e = g_engines[h - 1];
    g_engines[h - 1] = NULL; /* no new call can find it */
    pthread_mutex_unlock(&g_engines_mu);
    if (!e) return JNI_TRUE;
    e->running = 0;
    mark_dead(e); /* wakes any reader blocked in nativeRead */
    pthread_mutex_lock(&g_engines_mu);
    while (e->users > 0) pthread_cond_wait(&g_engines_cv, &g_engines_mu);
    pthread_mutex_unlock(&g_engines_mu);
    /* A discard issued before a late resubmit would miss it, so keep discarding until the thread is out. */
    for (int tries = 0; !e->done && tries < 400; tries++) {
        for (int i = 0; i < NURBS; i++) {
            ioctl(e->fd, USBDEVFS_DISCARDURB, e->outUrbs[i]);
            ioctl(e->fd, USBDEVFS_DISCARDURB, e->inUrbs[i]);
        }
        usleep(5000);
    }
    if (e->done) {
        pthread_join(e->th, NULL);
        free_engine(e);
        return JNI_TRUE;
    }
    LOGE("io thread did not stop; leaking engine rather than freeing live buffers");
    return JNI_FALSE;
}
