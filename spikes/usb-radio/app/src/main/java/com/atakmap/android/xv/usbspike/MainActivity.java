package com.atakmap.android.xv.usbspike;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Radio-bridge spike: take exclusive ownership of the BTECH APRS-K1 Pro
 * (AB13X UAC1) and stream audio to/from it without Android's audio stack.
 *
 * Drive from adb:
 *   adb shell am start -n com.atakmap.android.xv.usbspike/.MainActivity --es action info|claim|devices|record|tone|release
 *   adb logcat -s USBRADIO
 */
public class MainActivity extends Activity {
    private static final String TAG = "USBRADIO";
    private static final String ACTION_PERM = "com.atakmap.android.xv.usbspike.PERM";
    private static final int VID = 0x0020, PID = 0x1610;
    private static final int RATE = 48000;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView logView;
    private UsbManager usb;
    private UsbDevice dev;
    private UsbDeviceConnection conn;

    // Parsed from raw descriptors.
    private final StreamInfo out = new StreamInfo();
    private final StreamInfo in = new StreamInfo();

    static final class StreamInfo {
        int iface = -1, ep = -1, maxPkt, channels, subframe, bits;
        String rates = "";
        UsbInterface alt0, alt1;
    }

    private final BroadcastReceiver permReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            log("USB permission " + (ok ? "granted" : "DENIED"));
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        usb = (UsbManager) getSystemService(USB_SERVICE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        String[] actions = {"info", "claim", "devices", "record", "monitor", "tone", "release"};
        for (String a : actions) {
            Button btn = new Button(this);
            btn.setText(a);
            btn.setOnClickListener(v -> run(a));
            col.addView(btn);
        }
        logView = new TextView(this);
        logView.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(logView);
        col.addView(sv);
        setContentView(col);

        IntentFilter f = new IntentFilter(ACTION_PERM);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permReceiver, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(permReceiver, f);
        handle(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handle(i);
    }

    @Override protected void onDestroy() {
        unregisterReceiver(permReceiver);
        super.onDestroy();
    }

    private volatile int monSecs = 30;
    private volatile int monThr = -50;
    private volatile String sayText = "";
    private volatile int leadMs = 500;
    private volatile float speechRate = 0.7f;
    private volatile int peakPct = 65;
    // PTT keep-alive: constant tone under the whole transmission so the cable's
    // audio-triggered keying does not drop in the pauses between words.
    private volatile int holdHz = 18000;
    private volatile int holdPct = 10;
    private volatile int tailMs = 400;

    private void handle(Intent i) {
        String a = i == null ? null : i.getStringExtra("action");
        if (i != null) {
            monSecs = i.getIntExtra("secs", 30);
            monThr = i.getIntExtra("thr", -50);
            String t = i.getStringExtra("text");
            if (t != null) sayText = t;
            leadMs = i.getIntExtra("lead", 500);
            leadExplicit = i.hasExtra("lead");
            markers = i.getIntExtra("markers", 1) != 0;
            String gl = i.getStringExtra("gaps");
            if (gl != null) gapList = gl;
            String ll = i.getStringExtra("levels");
            if (ll != null) levelList = ll;
            speechRate = i.getIntExtra("rate", 70) / 100f;
            peakPct = i.getIntExtra("peak", 65);
            holdHz = i.getIntExtra("holdhz", 18000);
            holdPct = i.getIntExtra("holdpct", 10);
            tailMs = i.getIntExtra("tail", 400);
        }
        run(a == null ? "info" : a);
    }

    /**
     * Holds the cable's PTT open with only the keep-alive tone (optionally after
     * a short 1 kHz beep, lead ms). KEYS THE RADIO. Capped at 15 s.
     */
    private void hold() {
        if (!ensureClaimed()) return;
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        int secs = Math.max(1, Math.min(15, monSecs > 0 ? monSecs : 5));
        int leadFrames = RATE * Math.max(0, leadMs == 500 && !leadExplicit ? 0 : leadMs) / 1000;
        int total = RATE * secs + leadFrames;
        byte[] pcm = new byte[total * 4];
        ByteBuffer ob = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        double amp = holdPct / 100.0;
        for (int i = 0; i < total; i++) {
            double s = amp * Math.sin(2 * Math.PI * holdHz * (double) i / RATE);
            if (i < leadFrames) s += 0.25 * Math.sin(2 * Math.PI * 1000.0 * i / RATE);
            short v = (short) Math.round(Math.max(-1, Math.min(1, s)) * 32767);
            ob.putShort(v).putShort(v);
        }
        conn.setInterface(out.alt1);
        setRate(out.ep);
        log("HOLD " + secs + " s: " + holdHz + " Hz @ " + holdPct + "% tone only, lead beep "
                + (leadFrames * 1000 / RATE) + " ms");
        int n = UsbIso.play(conn.getFileDescriptor(), out.ep, pcm, (RATE / 1000) * 4);
        conn.setInterface(out.alt0);
        log("hold returned " + n + " — released");
    }

    private volatile String levelList = "10,5,3,2,1,0.5,0.25";

    /**
     * Minimum-level probe: 1.2 s keep-alive tone bursts at descending levels (percent
     * of full scale), 600 ms apart so the radio unkeys between them. KEYS THE RADIO.
     */
    private void levels() {
        if (!ensureClaimed()) return;
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        String[] parts = levelList.split(",");
        int segMs = 1500, gapMs = 600;
        long totalMs = (long) parts.length * segMs + (long) (parts.length - 1) * gapMs;
        if (totalMs > 15000) { log("level pattern too long — refusing"); return; }
        int total = (int) (RATE * totalMs / 1000);
        byte[] pcm = new byte[total * 4];
        ByteBuffer ob = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        int segF = RATE * segMs / 1000, gapF = RATE * gapMs / 1000;
        final int beepAt = RATE * 900 / 1000, beepF = RATE * 150 / 1000;
        for (int k = 0; k < parts.length; k++) {
            double amp = Double.parseDouble(parts[k].trim()) / 100.0;
            int start = k * (segF + gapF);
            for (int i = 0; i < segF; i++) {
                double s = amp * Math.sin(2 * Math.PI * holdHz * (double) i / RATE);
                // Audible marker 0.9 s into the burst, after the quiet tone alone had its chance to key.
                int d = i - beepAt;
                if (markers && d >= 0 && d < beepF) {
                    double env = Math.min(1.0, Math.min(d, beepF - d) / (RATE * 0.005));
                    s += 0.25 * env * Math.sin(2 * Math.PI * (600 + 150 * k) * (double) d / RATE);
                }
                short v = (short) Math.round(s * 32767);
                ob.putShort((start + i) * 4, v).putShort((start + i) * 4 + 2, v);
            }
        }
        conn.setInterface(out.alt1);
        setRate(out.ep);
        log("LEVELS probe " + totalMs + " ms at " + holdHz + " Hz: bursts at % " + levelList);
        int n = UsbIso.play(conn.getFileDescriptor(), out.ep, pcm, (RATE / 1000) * 4);
        conn.setInterface(out.alt0);
        log("levels returned " + n + " — released");
    }

    private volatile boolean leadExplicit = false;
    private volatile boolean markers = true;
    private volatile String gapList = "100,200,300,400,600,800,1000";

    /**
     * Release-time probe: keep-alive tone with silent gaps of increasing length.
     * A gap longer than the cable's hang time lets the radio unkey (squelch burst
     * on a monitoring radio). KEYS THE RADIO. Total capped at 15 s.
     */
    private void gaps() {
        if (!ensureClaimed()) return;
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        String[] parts = gapList.split(",");
        int segMs = 800, firstMs = 1500;
        long totalMs = firstMs + (long) parts.length * segMs;
        int[] g = new int[parts.length];
        for (int k = 0; k < parts.length; k++) { g[k] = Integer.parseInt(parts[k].trim()); totalMs += g[k]; }
        if (totalMs > 15000) { log("gap pattern too long (" + totalMs + " ms) — refusing"); return; }
        int total = (int) (RATE * totalMs / 1000);
        byte[] pcm = new byte[total * 4];
        ByteBuffer ob = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        // Build on/off timeline in frames.
        boolean[] on = new boolean[total];
        int[] segStart = new int[g.length + 1];
        int pos = 0;
        int seg = RATE * firstMs / 1000;
        for (int k = 0; k <= g.length; k++) {
            segStart[k] = pos;
            for (int i = 0; i < seg && pos < total; i++) on[pos++] = true;
            if (k < g.length) pos += RATE * g[k] / 1000;
            seg = RATE * segMs / 1000;
        }
        double amp = holdPct / 100.0;
        final int beepF = RATE * 120 / 1000;
        for (int i = 0; i < total; i++) {
            double s = on[i] ? amp * Math.sin(2 * Math.PI * holdHz * (double) i / RATE) : 0;
            // Audible marker: rising-pitch beep at the start of each tone segment.
            for (int k = 0; k <= g.length; k++) {
                int d = i - segStart[k];
                if (markers && d >= 0 && d < beepF) {
                    double env = Math.min(1.0, Math.min(d, beepF - d) / (RATE * 0.005));
                    s += 0.25 * env * Math.sin(2 * Math.PI * (600 + 150 * k) * (double) d / RATE);
                }
            }
            short v = (short) Math.round(s * 32767);
            ob.putShort(v).putShort(v);
        }
        conn.setInterface(out.alt1);
        setRate(out.ep);
        log("GAPS probe " + totalMs + " ms: first tone " + firstMs + " ms, then " + segMs
                + " ms tones separated by gaps (ms) " + gapList);
        int n = UsbIso.play(conn.getFileDescriptor(), out.ep, pcm, (RATE / 1000) * 4);
        conn.setInterface(out.alt0);
        log("gaps returned " + n + " — released");
    }

    /**
     * Speaks sayText with the phone's TTS, prefixed by a keying beep, and sends
     * it to the radio. KEYS THE RADIO. Text comes from the adb extra, never source.
     */
    private void say() throws Exception {
        if (!ensureClaimed()) return;
        if (sayText.isEmpty()) { log("no text"); return; }
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        final java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(1);
        final int[] status = {-1};
        final android.speech.tts.TextToSpeech[] tts = new android.speech.tts.TextToSpeech[1];
        tts[0] = new android.speech.tts.TextToSpeech(getApplicationContext(), s -> { status[0] = s; ready.countDown(); });
        if (!ready.await(8, java.util.concurrent.TimeUnit.SECONDS) || status[0] != android.speech.tts.TextToSpeech.SUCCESS) {
            log("TTS not available (status " + status[0] + ")");
            return;
        }
        File wav = new File(getCacheDir(), "say.wav");
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        tts[0].setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { done.countDown(); }
            @Override public void onError(String id) { done.countDown(); }
        });
        tts[0].setSpeechRate(speechRate);
        tts[0].synthesizeToFile(sayText, null, wav, "say");
        if (!done.await(15, java.util.concurrent.TimeUnit.SECONDS) || wav.length() < 100) {
            log("TTS synth failed");
            tts[0].shutdown();
            return;
        }
        tts[0].shutdown();

        // Read the WAV (16-bit PCM) and convert to 48 kHz stereo, peak-normalised.
        byte[] w = java.nio.file.Files.readAllBytes(wav.toPath());
        ByteBuffer bb = ByteBuffer.wrap(w).order(ByteOrder.LITTLE_ENDIAN);
        int ch = bb.getShort(22), rate = bb.getInt(24), bits = bb.getShort(34);
        int dataPos = 12;
        while (dataPos + 8 < w.length && !(w[dataPos] == 'd' && w[dataPos + 1] == 'a' && w[dataPos + 2] == 't' && w[dataPos + 3] == 'a')) {
            dataPos += 8 + bb.getInt(dataPos + 4);
        }
        int dataLen = Math.min(bb.getInt(dataPos + 4), w.length - dataPos - 8);
        log("TTS wav: " + rate + " Hz, " + ch + " ch, " + bits + "-bit, " + dataLen + " B");
        if (bits != 16) { log("unsupported TTS format"); return; }
        int srcFrames = dataLen / (2 * ch);
        double[] mono = new double[srcFrames];
        double peak = 1;
        for (int i = 0; i < srcFrames; i++) {
            mono[i] = bb.getShort(dataPos + 8 + i * 2 * ch) / 32768.0;
            peak = Math.max(peak, Math.abs(mono[i]) * 32768.0);
        }
        double gain = (peakPct / 100.0) / (peak / 32768.0);
        int outFrames = (int) ((long) srcFrames * RATE / rate);
        int leadFrames = RATE * leadMs / 1000;
        int tailFrames = RATE * tailMs / 1000;
        int total = leadFrames + outFrames + tailFrames;
        if (total > RATE * 12) { log("clip too long (" + total / RATE + " s) — refusing"); return; }
        byte[] pcm = new byte[total * 4];
        ByteBuffer ob = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        double holdAmp = holdHz > 0 ? holdPct / 100.0 : 0;
        for (int i = 0; i < total; i++) {
            double s;
            if (i < leadFrames) s = 0.25 * Math.sin(2 * Math.PI * 1000.0 * i / RATE);
            else if (i < leadFrames + outFrames) {
                double pos = (double) (i - leadFrames) * rate / RATE;
                int i0 = (int) pos;
                int i1 = Math.min(i0 + 1, srcFrames - 1);
                double fr = pos - i0;
                s = (mono[Math.min(i0, srcFrames - 1)] * (1 - fr) + mono[i1] * fr) * gain;
            } else s = 0;
            s += holdAmp * Math.sin(2 * Math.PI * holdHz * (double) i / RATE);
            short v = (short) Math.max(-32768, Math.min(32767, Math.round(s * 32767)));
            ob.putShort(v).putShort(v);
        }
        conn.setInterface(out.alt1);
        setRate(out.ep);
        log("TRANSMITTING " + String.format("%.1f", total / (double) RATE) + " s (lead beep " + leadMs
                + " ms, hold " + holdHz + " Hz @ " + holdPct + "%, tail " + tailMs + " ms)");
        int n = UsbIso.play(conn.getFileDescriptor(), out.ep, pcm, (RATE / 1000) * 4);
        conn.setInterface(out.alt0);
        log("play returned " + n + " — done");
    }

    /**
     * Local monitor: radio RX -> software squelch -> phone's normal audio output.
     * Proves the operator can hear the radio with no server involved.
     */
    private void monitor() {
        if (!ensureClaimed()) return;
        final int frameBytes = in.channels * in.subframe;
        final int chunkFrames = RATE / 5; // 200 ms
        byte[] buf = new byte[chunkFrames * frameBytes];
        int minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack at = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(minBuf, chunkFrames * 2 * 4))
                .build();
        AudioDeviceInfo routed = at.getRoutedDevice();
        log("monitor " + monSecs + " s, squelch " + monThr + " dBFS; playback routed to "
                + (routed == null ? "?" : routed.getProductName() + " type=" + routed.getType()));
        at.play();
        conn.setInterface(in.alt1);
        setRate(in.ep);
        long end = System.currentTimeMillis() + monSecs * 1000L;
        boolean open = false;
        long lastLoud = 0, openedAt = 0;
        int chunk = 0;
        double maxDb = -120;
        while (System.currentTimeMillis() < end) {
            int n = UsbIso.record(conn.getFileDescriptor(), in.ep, buf, in.maxPkt);
            if (n <= 0) { log("monitor read failed " + n); break; }
            short[] pcm = toMono16(buf, n, in.channels, in.subframe);
            double sum = 0;
            for (short v : pcm) sum += (double) v * v;
            double db = 20 * Math.log10(Math.max(Math.sqrt(sum / Math.max(1, pcm.length)), 1) / 32768.0);
            maxDb = Math.max(maxDb, db);
            long now = System.currentTimeMillis();
            if (db > monThr) {
                lastLoud = now;
                if (!open) { open = true; openedAt = now; log(String.format("SQUELCH OPEN  (%.1f dBFS)", db)); }
            } else if (open && now - lastLoud > 400) {
                open = false;
                log("SQUELCH CLOSED after " + (now - openedAt) + " ms");
            }
            if (open) at.write(pcm, 0, pcm.length);
            if (++chunk % 5 == 0) { log(String.format("level max %.1f dBFS over last 1 s", maxDb)); maxDb = -120; }
        }
        conn.setInterface(in.alt0);
        at.stop();
        at.release();
        log("monitor done");
    }

    private void run(String action) {
        io.execute(() -> {
            try {
                switch (action) {
                    case "info": info(); break;
                    case "claim": claim(); break;
                    case "devices": devices(); break;
                    case "record": record(5); break;
                    case "tone": tone(Math.max(1, Math.min(10, monSecs))); break;
                    case "monitor": monitor(); break;
                    case "say": say(); break;
                    case "hold": hold(); break;
                    case "gaps": gaps(); break;
                    case "levels": levels(); break;
                    case "release": release(); break;
                    default: log("unknown action " + action);
                }
            } catch (Throwable t) {
                log("ERROR in " + action + ": " + t);
            }
        });
    }

    // ---- actions ---------------------------------------------------------

    private boolean find() {
        dev = null;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (d.getVendorId() == VID && d.getProductId() == PID) dev = d;
        }
        if (dev == null) { log("cable not found"); return false; }
        if (!usb.hasPermission(dev)) {
            Intent pi = new Intent(ACTION_PERM).setPackage(getPackageName());
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            usb.requestPermission(dev, PendingIntent.getBroadcast(this, 0, pi, flags));
            log("requested USB permission — tap Allow on the phone, then retry");
            return false;
        }
        return true;
    }

    private void info() {
        if (!find()) return;
        log("found " + dev.getProductName() + " ifaces=" + dev.getInterfaceCount());
        UsbDeviceConnection c = conn != null ? conn : usb.openDevice(dev);
        byte[] raw = c.getRawDescriptors();
        StringBuilder hex = new StringBuilder();
        for (byte x : raw) hex.append(String.format("%02x", x & 0xff));
        log("raw descriptors (" + raw.length + " B): " + hex);
        parse(raw);
        log("OUT: iface=" + out.iface + " ep=0x" + Integer.toHexString(out.ep) + " maxPkt=" + out.maxPkt
                + " ch=" + out.channels + " subframe=" + out.subframe + " bits=" + out.bits + " rates=" + out.rates);
        log("IN:  iface=" + in.iface + " ep=0x" + Integer.toHexString(in.ep) + " maxPkt=" + in.maxPkt
                + " ch=" + in.channels + " subframe=" + in.subframe + " bits=" + in.bits + " rates=" + in.rates);
        if (c != conn) c.close();
        devices();
    }

    private void claim() {
        if (!find()) return;
        if (conn == null) conn = usb.openDevice(dev);
        parse(conn.getRawDescriptors());
        mapInterfaces();
        // Claim every audio interface with force=true: this detaches the
        // kernel's snd-usb-audio driver, so Android stops seeing an audio device.
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface ui = dev.getInterface(i);
            if (ui.getAlternateSetting() != 0) continue;
            if (ui.getInterfaceClass() != UsbConstants.USB_CLASS_AUDIO) continue;
            log("claim iface " + ui.getId() + " -> " + conn.claimInterface(ui, true));
        }
        setRate(out.ep);
        setRate(in.ep);
        log("claimed fd=" + conn.getFileDescriptor());
        sleep(500);
        devices();
    }

    private void devices() {
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        int usbCount = 0;
        for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_ALL)) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_USB_HEADSET || t == AudioDeviceInfo.TYPE_USB_DEVICE) {
                usbCount++;
                log("Android audio sees USB device: " + d.getProductName() + " sink=" + d.isSink());
            }
        }
        log(usbCount == 0 ? "Android audio sees NO USB audio device (exclusive)" : usbCount + " USB audio endpoints visible to Android");
    }

    private void record(int seconds) throws IOException {
        if (!ensureClaimed()) return;
        int frameBytes = in.channels * in.subframe;
        byte[] buf = new byte[RATE * frameBytes * seconds];
        conn.setInterface(in.alt1);
        setRate(in.ep);
        log("recording " + seconds + " s ...");
        int n = UsbIso.record(conn.getFileDescriptor(), in.ep, buf, in.maxPkt);
        conn.setInterface(in.alt0);
        if (n < 0) { log("record failed errno=" + (-n)); return; }
        short[] pcm = toMono16(buf, n, in.channels, in.subframe);
        log("captured " + n + " B = " + pcm.length + " frames; " + levels(pcm));
        File f = new File(getExternalFilesDir(null), "rx.wav");
        writeWav(f, pcm, RATE);
        log("saved " + f.getAbsolutePath());
    }

    private void tone(int seconds) {
        if (!ensureClaimed()) return;
        int frames = RATE * seconds;
        int frameBytes = out.channels * out.subframe;
        byte[] pcm = new byte[frames * frameBytes];
        for (int i = 0; i < frames; i++) {
            double s = 0.25 * Math.sin(2 * Math.PI * 1000.0 * i / RATE);
            int v = (int) (s * Integer.MAX_VALUE);
            for (int ch = 0; ch < out.channels; ch++) {
                int base = i * frameBytes + ch * out.subframe;
                for (int k = 0; k < out.subframe; k++) {
                    pcm[base + k] = (byte) (v >>> (8 * (4 - out.subframe + k)));
                }
            }
        }
        int pktLen = (RATE / 1000) * frameBytes;
        conn.setInterface(out.alt1);
        setRate(out.ep);
        long t0 = System.nanoTime();
        log("playing 1 kHz tone " + seconds + " s, pktLen=" + pktLen);
        int n = UsbIso.play(conn.getFileDescriptor(), out.ep, pcm, pktLen);
        log("play returned " + n + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        conn.setInterface(out.alt0);
    }

    private void release() {
        if (conn == null) { log("not claimed"); return; }
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface ui = dev.getInterface(i);
            if (ui.getAlternateSetting() == 0) conn.releaseInterface(ui);
        }
        conn.close();
        conn = null;
        log("released");
        sleep(500);
        devices();
    }

    // ---- helpers ---------------------------------------------------------

    private boolean ensureClaimed() {
        if (conn == null) claim();
        if (conn == null || out.ep < 0 || in.ep < 0) { log("not ready"); return false; }
        return true;
    }

    private void mapInterfaces() {
        for (int i = 0; i < dev.getInterfaceCount(); i++) {
            UsbInterface ui = dev.getInterface(i);
            StreamInfo s = ui.getId() == out.iface ? out : ui.getId() == in.iface ? in : null;
            if (s == null) continue;
            if (ui.getAlternateSetting() == 0) s.alt0 = ui;
            else if (s.alt1 == null) s.alt1 = ui;
        }
    }

    /** UAC1 SET_CUR SAMPLING_FREQ_CONTROL on an endpoint. */
    private void setRate(int ep) {
        if (conn == null || ep < 0) return;
        byte[] d = {(byte) (RATE & 0xff), (byte) ((RATE >> 8) & 0xff), (byte) ((RATE >> 16) & 0xff)};
        int r = conn.controlTransfer(0x22, 0x01, 0x0100, ep, d, 3, 1000);
        log("set rate ep 0x" + Integer.toHexString(ep) + " -> " + r);
    }

    /** Walks UAC1 descriptors to find streaming endpoints and their PCM format. */
    private void parse(byte[] raw) {
        int ifNum = -1, ifAlt = 0, ifSub = 0;
        StreamInfo cur = null;
        int pos = 0;
        while (pos + 2 <= raw.length) {
            int len = raw[pos] & 0xff, type = raw[pos + 1] & 0xff;
            if (len < 2 || pos + len > raw.length) break;
            if (type == 0x04) { // INTERFACE
                ifNum = raw[pos + 2] & 0xff;
                ifAlt = raw[pos + 3] & 0xff;
                ifSub = raw[pos + 6] & 0xff;
                cur = null;
            } else if (type == 0x05 && ifSub == 2 && ifAlt > 0) { // ENDPOINT in AS
                int addr = raw[pos + 2] & 0xff;
                int mps = (raw[pos + 4] & 0xff) | ((raw[pos + 5] & 0xff) << 8);
                StreamInfo s = (addr & 0x80) != 0 ? in : out;
                if (s.ep < 0) { s.ep = addr; s.maxPkt = mps; s.iface = ifNum; }
                cur = s;
            } else if (type == 0x24 && ifSub == 2 && ifAlt > 0 && (raw[pos + 2] & 0xff) == 0x02) {
                // FORMAT_TYPE I: belongs to the interface's endpoint that follows.
                StreamInfo pending = new StreamInfo();
                pending.channels = raw[pos + 4] & 0xff;
                pending.subframe = raw[pos + 5] & 0xff;
                pending.bits = raw[pos + 6] & 0xff;
                int nf = raw[pos + 7] & 0xff;
                StringBuilder r = new StringBuilder();
                if (nf == 0) r.append("continuous ");
                int count = nf == 0 ? 2 : nf;
                for (int k = 0; k < count && pos + 8 + 3 * k + 2 < pos + len; k++) {
                    int o = pos + 8 + 3 * k;
                    r.append((raw[o] & 0xff) | ((raw[o + 1] & 0xff) << 8) | ((raw[o + 2] & 0xff) << 16)).append(' ');
                }
                pending.rates = r.toString().trim();
                pendingFormat[ifNum & 0x0f] = pending;
            }
            if (type == 0x05 && cur != null && cur.channels == 0) {
                StreamInfo p = pendingFormat[ifNum & 0x0f];
                if (p != null) {
                    cur.channels = p.channels; cur.subframe = p.subframe; cur.bits = p.bits; cur.rates = p.rates;
                }
            }
            pos += len;
        }
    }

    private final StreamInfo[] pendingFormat = new StreamInfo[16];

    private static short[] toMono16(byte[] b, int n, int channels, int subframe) {
        int frameBytes = channels * subframe;
        int frames = n / frameBytes;
        short[] s = new short[frames];
        for (int i = 0; i < frames; i++) {
            int base = i * frameBytes; // channel 0
            int hi = b[base + subframe - 1];
            int lo = subframe >= 2 ? b[base + subframe - 2] & 0xff : 0;
            s[i] = (short) ((hi << 8) | lo);
        }
        return s;
    }

    private static String levels(short[] s) {
        if (s.length == 0) return "no samples";
        double sum = 0; int peak = 0;
        for (short v : s) { sum += (double) v * v; peak = Math.max(peak, Math.abs((int) v)); }
        double rms = Math.sqrt(sum / s.length);
        return String.format("peak %.1f dBFS, rms %.1f dBFS",
                20 * Math.log10(Math.max(peak, 1) / 32768.0), 20 * Math.log10(Math.max(rms, 1) / 32768.0));
    }

    private static void writeWav(File f, short[] pcm, int rate) throws IOException {
        ByteBuffer h = ByteBuffer.allocate(44 + pcm.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        h.put("RIFF".getBytes()).putInt(36 + pcm.length * 2).put("WAVE".getBytes())
                .put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1)
                .putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
                .put("data".getBytes()).putInt(pcm.length * 2);
        for (short v : pcm) h.putShort(v);
        try (FileOutputStream o = new FileOutputStream(f)) { o.write(h.array()); }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    private void log(String s) {
        Log.i(TAG, s);
        ui.post(() -> logView.append(s + "\n"));
    }
}
