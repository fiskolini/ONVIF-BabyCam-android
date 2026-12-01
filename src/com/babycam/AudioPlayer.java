package com.babycam;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Decodes camera audio (G.711 u-law/A-law, L16, AAC) and plays it through AudioTrack
 * on its own thread. Also computes a sound level for the on-screen meter.
 */
public class AudioPlayer {
    private static final String TAG = "BabyCamAudio";

    public interface LevelListener {
        void onLevel(float level0to1);
    }

    private final String codec;
    private final int clockRate;
    private final int channels;
    private final String aacConfig;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<byte[]>(200);
    private volatile boolean running = true;
    private volatile boolean muted;
    private volatile boolean ducked;
    private volatile float gain = 1f;
    private final LevelListener levelListener;
    private Thread thread;

    public AudioPlayer(String codec, int clockRate, int channels, String aacConfig, LevelListener l) {
        this.codec = codec;
        this.clockRate = clockRate;
        this.channels = Math.max(1, channels);
        this.aacConfig = aacConfig;
        this.levelListener = l;
    }

    public static boolean isSupported(String codec) {
        return codec.equals("PCMU") || codec.equals("PCMA") || codec.equals("L16") || codec.equals("MPEG4-GENERIC");
    }

    public void setMuted(boolean m) { muted = m; }

    public void setDucked(boolean d) { ducked = d; }

    public void setGain(float g) { gain = g; }

    public void start() {
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    playLoop();
                } catch (Exception e) {
                    Log.e(TAG, "audio loop crashed", e);
                }
            }
        }, "audio-player");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    public void stop() {
        running = false;
        if (thread != null) thread.interrupt();
    }

    /** RTP packet from network thread. */
    public void onRtp(byte[] buf, int off, int len) {
        if (len < 12) return;
        int cc = buf[off] & 0x0f;
        boolean ext = (buf[off] & 0x10) != 0;
        boolean pad = (buf[off] & 0x20) != 0;
        int p = off + 12 + cc * 4;
        int end = off + len;
        if (ext) {
            if (p + 4 > end) return;
            int extLen = ((buf[p + 2] & 0xff) << 8) | (buf[p + 3] & 0xff);
            p += 4 + extLen * 4;
        }
        if (pad) end -= buf[end - 1] & 0xff;
        if (p >= end) return;
        byte[] payload = new byte[end - p];
        System.arraycopy(buf, p, payload, 0, payload.length);
        if (!queue.offer(payload)) {
            // too much latency built up: drop the backlog
            queue.clear();
            queue.offer(payload);
        }
    }

    private void playLoop() throws Exception {
        AudioTrack track = null;
        int trackRate = 0, trackCh = 0;
        MediaCodec aac = null;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int aacRate = clockRate, aacCh = channels;

        if (codec.equals("MPEG4-GENERIC")) {
            aac = MediaCodec.createDecoderByType("audio/mp4a-latm");
            MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", clockRate, channels);
            if (aacConfig != null) f.setByteBuffer("csd-0", ByteBuffer.wrap(hex(aacConfig)));
            f.setInteger(MediaFormat.KEY_IS_ADTS, 0);
            aac.configure(f, null, null, 0);
            aac.start();
        }

        try {
            while (running) {
                byte[] pkt = queue.poll(500, TimeUnit.MILLISECONDS);
                if (pkt == null) {
                    if (levelListener != null) levelListener.onLevel(0f);
                    continue;
                }
                short[] pcm = null;
                int rate = clockRate, ch = channels;
                if (codec.equals("PCMU")) {
                    pcm = new short[pkt.length];
                    for (int i = 0; i < pkt.length; i++) pcm[i] = G711.ulaw2linear(pkt[i]);
                } else if (codec.equals("PCMA")) {
                    pcm = new short[pkt.length];
                    for (int i = 0; i < pkt.length; i++) pcm[i] = G711.alaw2linear(pkt[i]);
                } else if (codec.equals("L16")) {
                    pcm = new short[pkt.length / 2];
                    for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (((pkt[2 * i] & 0xff) << 8) | (pkt[2 * i + 1] & 0xff));
                } else if (aac != null) {
                    // RFC 3640 AAC-hbr: AU-headers-length(16) + N * (13 bit size + 3 bit index)
                    if (pkt.length < 4) continue;
                    int hdrBits = ((pkt[0] & 0xff) << 8) | (pkt[1] & 0xff);
                    int nAu = hdrBits / 16;
                    int dataOff = 2 + (hdrBits + 7) / 8;
                    for (int a = 0; a < nAu; a++) {
                        int h = ((pkt[2 + a * 2] & 0xff) << 8) | (pkt[3 + a * 2] & 0xff);
                        int size = h >> 3;
                        if (dataOff + size > pkt.length) break;
                        int idx = aac.dequeueInputBuffer(20000);
                        if (idx >= 0) {
                            ByteBuffer ib = aac.getInputBuffer(idx);
                            ib.clear();
                            ib.put(pkt, dataOff, size);
                            aac.queueInputBuffer(idx, 0, size, 0, 0);
                        }
                        dataOff += size;
                    }
                    ShortBuffer collected = ShortBuffer.allocate(8192);
                    while (true) {
                        int o = aac.dequeueOutputBuffer(info, 5000);
                        if (o >= 0) {
                            ByteBuffer ob = aac.getOutputBuffer(o);
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            ShortBuffer sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer();
                            if (collected.remaining() < sb.remaining()) {
                                ShortBuffer bigger = ShortBuffer.allocate(collected.capacity() + sb.remaining() + 4096);
                                collected.flip();
                                bigger.put(collected);
                                collected = bigger;
                            }
                            collected.put(sb);
                            aac.releaseOutputBuffer(o, false);
                        } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            MediaFormat of = aac.getOutputFormat();
                            aacRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                            aacCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                        } else {
                            break;
                        }
                    }
                    collected.flip();
                    pcm = new short[collected.remaining()];
                    collected.get(pcm);
                    rate = aacRate;
                    ch = aacCh;
                }
                if (pcm == null || pcm.length == 0) continue;

                // level meter (RMS, before gain)
                if (levelListener != null) {
                    double sum = 0;
                    for (short s : pcm) sum += (double) s * s;
                    double rms = Math.sqrt(sum / pcm.length) / 32768.0;
                    // map to 0..1 on a dB-ish scale (-60dB .. 0dB)
                    double db = 20 * Math.log10(Math.max(rms, 1e-6));
                    levelListener.onLevel((float) Math.max(0, Math.min(1, (db + 60) / 60)));
                }

                if (track == null || rate != trackRate || ch != trackCh) {
                    if (track != null) { track.release(); }
                    trackRate = rate;
                    trackCh = ch;
                    int chCfg = ch == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
                    int min = AudioTrack.getMinBufferSize(rate, chCfg, AudioFormat.ENCODING_PCM_16BIT);
                    int bufSize = Math.max(min * 2, rate * ch * 2 / 4); // ~250ms
                    track = new AudioTrack(AudioManager.STREAM_MUSIC, rate, chCfg,
                            AudioFormat.ENCODING_PCM_16BIT, bufSize, AudioTrack.MODE_STREAM);
                    track.play();
                    Log.i(TAG, String.format(Locale.US, "AudioTrack %s %dHz %dch", codec, rate, ch));
                }

                float g = (muted || ducked) ? 0f : gain;
                if (g != 1f) {
                    for (int i = 0; i < pcm.length; i++) {
                        float v = pcm[i] * g;
                        if (v > 32767) v = 32767;
                        if (v < -32768) v = -32768;
                        pcm[i] = (short) v;
                    }
                }
                track.write(pcm, 0, pcm.length);
            }
        } finally {
            if (track != null) { try { track.stop(); } catch (Exception ignored) {} track.release(); }
            if (aac != null) { try { aac.stop(); } catch (Exception ignored) {} aac.release(); }
        }
    }

    private static byte[] hex(String s) {
        s = s.trim();
        byte[] r = new byte[s.length() / 2];
        for (int i = 0; i < r.length; i++) r[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return r;
    }
}
