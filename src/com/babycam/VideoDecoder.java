package com.babycam;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Base64;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Depacketizes H.264 RTP (RFC 6184: single NAL, STAP-A, FU-A) into access units
 * and decodes them with MediaCodec onto a Surface. Decoding only happens while
 * a Surface is attached, so the stream keeps running (for audio) in background.
 */
public class VideoDecoder {
    private static final String TAG = "BabyCamVideo";
    private static final byte[] START = {0, 0, 0, 1};

    public interface SizeListener {
        void onVideoSize(int width, int height);
    }

    private static class Frame {
        byte[] data;
        boolean key;
        long ptsUs;
    }

    private final BlockingQueue<Frame> queue = new ArrayBlockingQueue<Frame>(60);
    private volatile Surface surface;
    private volatile boolean surfaceChanged;
    private volatile boolean running = true;
    private final SizeListener sizeListener;
    private Thread thread;

    // depacketizer state
    private final ByteArrayOutputStream au = new ByteArrayOutputStream(256 * 1024);
    private ByteArrayOutputStream fu;
    private boolean auKey;
    private long auTs = -1;
    private byte[] sps, pps;
    private boolean dropUntilKey = false;
    private long firstTs = -1;
    private long tsWraps = 0;
    private long lastTs = -1;

    public VideoDecoder(SizeListener l) {
        this.sizeListener = l;
    }

    public void setSprop(String spropParameterSets) {
        if (spropParameterSets == null) return;
        try {
            for (String s : spropParameterSets.split(",")) {
                byte[] nal = Base64.decode(s.trim(), Base64.DEFAULT);
                if (nal.length == 0) continue;
                int t = nal[0] & 0x1f;
                if (t == 7) sps = nal;
                else if (t == 8) pps = nal;
            }
        } catch (Exception e) {
            Log.w(TAG, "bad sprop", e);
        }
    }

    public void start() {
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                decodeLoop();
            }
        }, "video-decoder");
        thread.start();
    }

    public void stop() {
        running = false;
        if (thread != null) thread.interrupt();
    }

    public void setSurface(Surface s) {
        surface = s;
        surfaceChanged = true;
        queue.clear();
    }

    public boolean hasSurface() {
        return surface != null;
    }

    /* ---------------- RTP input (network thread) ---------------- */

    public void onRtp(byte[] buf, int off, int len) {
        if (len < 12) return;
        int cc = buf[off] & 0x0f;
        boolean ext = (buf[off] & 0x10) != 0;
        boolean pad = (buf[off] & 0x20) != 0;
        boolean marker = (buf[off + 1] & 0x80) != 0;
        long ts = ((buf[off + 4] & 0xffL) << 24) | ((buf[off + 5] & 0xff) << 16) | ((buf[off + 6] & 0xff) << 8) | (buf[off + 7] & 0xff);
        int p = off + 12 + cc * 4;
        int end = off + len;
        if (ext) {
            if (p + 4 > end) return;
            int extLen = ((buf[p + 2] & 0xff) << 8) | (buf[p + 3] & 0xff);
            p += 4 + extLen * 4;
        }
        if (pad) end -= buf[end - 1] & 0xff;
        if (p >= end) return;

        if (auTs != -1 && ts != auTs && au.size() > 0) flushAu();
        auTs = ts;

        int nalType = buf[p] & 0x1f;
        if (nalType >= 1 && nalType <= 23) {
            addNal(buf, p, end - p);
        } else if (nalType == 24) { // STAP-A
            int q = p + 1;
            while (q + 2 <= end) {
                int sz = ((buf[q] & 0xff) << 8) | (buf[q + 1] & 0xff);
                q += 2;
                if (sz <= 0 || q + sz > end) break;
                addNal(buf, q, sz);
                q += sz;
            }
        } else if (nalType == 28) { // FU-A
            if (p + 2 > end) return;
            int fuHdr = buf[p + 1] & 0xff;
            boolean s = (fuHdr & 0x80) != 0;
            boolean e = (fuHdr & 0x40) != 0;
            int type = fuHdr & 0x1f;
            if (s) {
                fu = new ByteArrayOutputStream(64 * 1024);
                fu.write((buf[p] & 0xe0) | type);
            }
            if (fu != null) {
                fu.write(buf, p + 2, end - p - 2);
                if (e) {
                    byte[] nal = fu.toByteArray();
                    fu = null;
                    addNal(nal, 0, nal.length);
                }
            }
        }
        if (marker && au.size() > 0) flushAu();
    }

    private void addNal(byte[] b, int off, int len) {
        int t = b[off] & 0x1f;
        if (t == 7) { sps = copy(b, off, len); }
        if (t == 8) { pps = copy(b, off, len); }
        if (t == 5) auKey = true;
        au.write(START, 0, 4);
        au.write(b, off, len);
    }

    private static byte[] copy(byte[] b, int off, int len) {
        byte[] r = new byte[len];
        System.arraycopy(b, off, r, 0, len);
        return r;
    }

    private void flushAu() {
        byte[] data = au.toByteArray();
        boolean key = auKey;
        au.reset();
        auKey = false;
        if (surface == null) { dropUntilKey = true; return; }
        if (dropUntilKey && !key) return;
        // 90kHz timestamps -> microseconds (handle 32-bit wrap)
        if (lastTs != -1 && auTs < lastTs && lastTs - auTs > 0x80000000L) tsWraps++;
        lastTs = auTs;
        long ext = auTs + (tsWraps << 32);
        if (firstTs == -1) firstTs = ext;
        Frame f = new Frame();
        f.data = data;
        f.key = key;
        f.ptsUs = (ext - firstTs) * 1000L / 90;
        if (!queue.offer(f)) {
            // decoder is lagging: drop everything and wait for next keyframe
            queue.clear();
            dropUntilKey = true;
            if (key) { queue.offer(f); dropUntilKey = false; }
        } else if (key) {
            dropUntilKey = false;
        }
    }

    /* ---------------- decoding thread ---------------- */

    private void decodeLoop() {
        MediaCodec codec = null;
        Surface codecSurface = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                if (surfaceChanged) {
                    surfaceChanged = false;
                    if (codec != null) { releaseQuietly(codec); codec = null; }
                    codecSurface = surface;
                    dropUntilKey = true;
                }
                Frame f = queue.poll(200, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                if (codecSurface == null || !codecSurface.isValid()) continue;
                if (codec == null) {
                    if (!f.key || sps == null || pps == null) continue;
                    MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", 1920, 1080);
                    fmt.setByteBuffer("csd-0", ByteBuffer.wrap(concat(START, sps)));
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(concat(START, pps)));
                    codec = MediaCodec.createDecoderByType("video/avc");
                    codec.configure(fmt, codecSurface, null, 0);
                    codec.start();
                }
                int idx = codec.dequeueInputBuffer(50000);
                if (idx >= 0) {
                    ByteBuffer ib = codec.getInputBuffer(idx);
                    ib.clear();
                    if (f.data.length > ib.capacity()) {
                        codec.queueInputBuffer(idx, 0, 0, f.ptsUs, 0);
                    } else {
                        ib.put(f.data);
                        codec.queueInputBuffer(idx, 0, f.data.length, f.ptsUs, 0);
                    }
                }
                while (true) {
                    int o = codec.dequeueOutputBuffer(info, 0);
                    if (o >= 0) {
                        codec.releaseOutputBuffer(o, true);
                    } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat of = codec.getOutputFormat();
                        int w = of.getInteger(MediaFormat.KEY_WIDTH);
                        int h = of.getInteger(MediaFormat.KEY_HEIGHT);
                        if (of.containsKey("crop-right") && of.containsKey("crop-left")) {
                            w = of.getInteger("crop-right") - of.getInteger("crop-left") + 1;
                        }
                        if (of.containsKey("crop-bottom") && of.containsKey("crop-top")) {
                            h = of.getInteger("crop-bottom") - of.getInteger("crop-top") + 1;
                        }
                        if (sizeListener != null) sizeListener.onVideoSize(w, h);
                    } else {
                        break;
                    }
                }
            } catch (InterruptedException ie) {
                break;
            } catch (Exception e) {
                Log.w(TAG, "decoder error, resetting", e);
                if (codec != null) { releaseQuietly(codec); codec = null; }
                dropUntilKey = true;
            }
        }
        if (codec != null) releaseQuietly(codec);
    }

    private static void releaseQuietly(MediaCodec c) {
        try { c.stop(); } catch (Exception ignored) {}
        try { c.release(); } catch (Exception ignored) {}
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
