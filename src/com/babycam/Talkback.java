package com.babycam;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import java.util.Random;

/**
 * Push-to-talk via the ONVIF RTSP audio backchannel. Opens a second RTSP session
 * with "Require: www.onvif.org/ver20/backchannel", sets up the camera's
 * receiving (sendonly) audio track, and streams microphone audio as G.711.
 */
public class Talkback {
    private static final String TAG = "BabyCamTalk";

    public interface Callback {
        void onTalkState(boolean active, String error);
    }

    private final String url, user, pass;
    private final Callback cb;
    private volatile boolean running;
    private Thread thread;
    private RtspClient rtsp;

    public Talkback(String url, String user, String pass, Callback cb) {
        this.url = url;
        this.user = user;
        this.pass = pass;
        this.cb = cb;
    }

    public void start() {
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runTalk();
            }
        }, "talkback");
        thread.start();
    }

    public void stop() {
        running = false;
        RtspClient r = rtsp;
        if (r != null) {
            r.teardown();
            r.close();
        }
    }

    private void runTalk() {
        AudioRecord rec = null;
        String error = null;
        try {
            rtsp = new RtspClient(url, user, pass);
            rtsp.connect(5000);
            RtspClient.Sdp sdp;
            try {
                sdp = rtsp.describe(true);
            } catch (RtspClient.RtspException e) {
                throw new Exception("Camera refused two-way audio (" + e.getMessage() + ")");
            }
            RtspClient.Sdp.Media back = null;
            for (RtspClient.Sdp.Media m : sdp.media) {
                if ("audio".equals(m.type) && m.isBackchannel()) back = m; // last one = backchannel
            }
            if (back == null) {
                throw new Exception("This camera doesn't offer an ONVIF talk-back channel");
            }
            boolean ulaw = !"PCMA".equals(back.codec);
            if (!"PCMU".equals(back.codec) && !"PCMA".equals(back.codec)) {
                throw new Exception("Unsupported talk codec: " + back.codec);
            }
            rtsp.setup(sdp, back, 0, true);
            rtsp.play(true);
            // drain anything the camera sends on this session
            final RtspClient r = rtsp;
            Thread drain = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.readLoop(new RtspClient.PacketListener() {
                            @Override
                            public void onRtp(int channel, byte[] buf, int off, int len) { }
                        });
                    } catch (Exception ignored) {
                    }
                }
            }, "talk-drain");
            drain.setDaemon(true);
            drain.start();

            int rate = back.clockRate > 0 ? back.clockRate : 8000;
            int frame = rate / 50; // 20 ms
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, frame * 8));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new Exception("Microphone not available (permission?)");
            }
            rec.startRecording();
            if (cb != null) cb.onTalkState(true, null);

            short[] pcm = new short[frame];
            byte[] pkt = new byte[12 + frame];
            Random rnd = new Random();
            int seq = rnd.nextInt(65536);
            long ts = rnd.nextInt() & 0xffffffffL;
            int ssrc = rnd.nextInt();
            int pt = back.payloadType >= 0 ? back.payloadType : (ulaw ? 0 : 8);
            boolean first = true;
            while (running) {
                int n = 0;
                while (n < frame && running) {
                    int k = rec.read(pcm, n, frame - n);
                    if (k <= 0) break;
                    n += k;
                }
                if (n < frame) continue;
                pkt[0] = (byte) 0x80;
                pkt[1] = (byte) ((first ? 0x80 : 0) | (pt & 0x7f));
                first = false;
                pkt[2] = (byte) (seq >> 8);
                pkt[3] = (byte) seq;
                pkt[4] = (byte) (ts >> 24);
                pkt[5] = (byte) (ts >> 16);
                pkt[6] = (byte) (ts >> 8);
                pkt[7] = (byte) ts;
                pkt[8] = (byte) (ssrc >> 24);
                pkt[9] = (byte) (ssrc >> 16);
                pkt[10] = (byte) (ssrc >> 8);
                pkt[11] = (byte) ssrc;
                for (int i = 0; i < frame; i++) {
                    pkt[12 + i] = ulaw ? G711.linear2ulaw(pcm[i]) : G711.linear2alaw(pcm[i]);
                }
                rtsp.sendInterleaved(back.channel, pkt, pkt.length);
                seq = (seq + 1) & 0xffff;
                ts = (ts + frame) & 0xffffffffL;
            }
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "talkback failed", e);
                error = e.getMessage();
            }
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (Exception ignored) {}
                rec.release();
            }
            if (rtsp != null) {
                rtsp.teardown();
                rtsp.close();
            }
            running = false;
            if (cb != null) cb.onTalkState(false, error);
        }
    }
}
