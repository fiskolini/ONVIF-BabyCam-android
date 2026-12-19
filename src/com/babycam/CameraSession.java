package com.babycam;

import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One camera's connection: RTSP stream with reconnect/backoff, its video decoder and
 * audio player, ONVIF controls and talk-back. {@link StreamService} owns up to four.
 */
public class CameraSession {
    private static final String TAG = "BabyCamSession";

    /** Events sent to the owning service (from any thread). */
    interface Owner {
        void onSessionStatus(CameraSession s);
        void onSessionLevel(CameraSession s, float level);
        void onSessionVideoSize(CameraSession s, int w, int h);
        void onSessionTalkState(CameraSession s, boolean active, String error);
        void onSessionError(CameraSession s, String message);
    }

    public final int index;
    public final Config cfg;
    private final Owner owner;
    private final ExecutorService onvifExec = Executors.newSingleThreadExecutor();

    private volatile boolean wantRunning;
    private volatile int generation;
    private volatile boolean live;
    private volatile String status = "Idle";
    private volatile boolean muted;      // this camera's own mute (remembered)
    private volatile boolean allMuted;   // "mute all" from the notification / grid
    private volatile boolean ducked;     // someone is talking
    private volatile Surface surface;
    private volatile int videoW, videoH;
    private volatile float level;

    private Thread streamThread;
    private volatile RtspClient client;
    private volatile VideoDecoder video;
    private volatile AudioPlayer audio;
    private Talkback talk;
    private volatile Onvif onvif;

    volatile long lostSince = 0;
    volatile boolean everLive = false;

    CameraSession(int index, Config cfg, Owner owner) {
        this.index = index;
        this.cfg = cfg;
        this.owner = owner;
        this.muted = cfg.muted;
    }

    /* ---------------- state ---------------- */

    public String name() { return cfg.displayName(index); }

    public boolean isLive() { return live; }

    public String status() { return status; }

    public boolean isMuted() { return muted; }

    public float level() { return level; }

    public int videoWidth() { return videoW; }

    public int videoHeight() { return videoH; }

    public boolean isConfigured() { return cfg.isConfigured(); }

    /* ---------------- audio ---------------- */

    void setMuted(boolean m) {
        muted = m;
        applyMute();
    }

    void setAllMuted(boolean m) {
        allMuted = m;
        applyMute();
    }

    void setDucked(boolean d) {
        ducked = d;
        AudioPlayer a = audio;
        if (a != null) a.setDucked(d);
    }

    private void applyMute() {
        AudioPlayer a = audio;
        if (a != null) a.setMuted(muted || allMuted);
    }

    /* ---------------- video ---------------- */

    private final Object surfaceLock = new Object();

    void setSurface(Surface s) {
        synchronized (surfaceLock) {
            surface = s;
            VideoDecoder v = video;
            if (v != null) v.setSurface(s);
        }
    }

    /* ---------------- connection ---------------- */

    synchronized void start() {
        if (wantRunning) return;
        if (!cfg.isConfigured()) {
            setStatus("Not configured", false);
            return;
        }
        wantRunning = true;
        onvif = null;
        final int gen = ++generation;
        streamThread = new Thread(new Runnable() {
            @Override
            public void run() {
                streamLoop(gen);
            }
        }, "rtsp-stream-" + index);
        streamThread.start();
    }

    synchronized void stop() {
        wantRunning = false;
        generation++;
        stopTalk();
        RtspClient c = client;
        if (c != null) { c.teardown(); c.close(); }
        if (streamThread != null) streamThread.interrupt();
        streamThread = null;
        live = false;
        status = "Stopped";
    }

    void shutdown() {
        stop();
        onvifExec.shutdownNow();
    }

    private boolean alive(int gen) {
        return wantRunning && gen == generation;
    }

    private void streamLoop(final int gen) {
        int backoff = 2;
        while (alive(gen)) {
            RtspClient c = null;
            VideoDecoder v = null;
            AudioPlayer a = null;
            try {
                setStatus("Connecting…", false);
                c = new RtspClient(cfg.effectiveRtspUrl(), cfg.user, cfg.pass);
                client = c;
                c.connect(8000);
                RtspClient.Sdp sdp = c.describe(false);
                RtspClient.Sdp.Media vm = null, am = null;
                // We did not ask for the backchannel, but some cameras label normal tracks
                // "sendonly" (server's view), so prefer non-sendonly and fall back to any.
                for (RtspClient.Sdp.Media m : sdp.media) {
                    if (vm == null && "video".equals(m.type) && "H264".equals(m.codec)) vm = m;
                    if (am == null && "audio".equals(m.type) && !m.isBackchannel()) am = m;
                }
                if (am == null) {
                    for (RtspClient.Sdp.Media m : sdp.media) if ("audio".equals(m.type)) { am = m; break; }
                }
                String audioNote = "";
                if (am != null && !AudioPlayer.isSupported(am.codec)) {
                    audioNote = " (audio codec " + am.codec + " not supported)";
                    am = null;
                }
                if (vm == null && am == null) throw new IOException("No playable H.264 video or audio in stream");
                final int vch = 0, ach = 2;
                if (vm != null) c.setup(sdp, vm, vch, false);
                if (am != null) c.setup(sdp, am, ach, false);
                c.play(false);
                c.setReadTimeout(10000);

                if (vm != null) {
                    v = new VideoDecoder(new VideoDecoder.SizeListener() {
                        @Override
                        public void onVideoSize(int w, int h) {
                            videoW = w;
                            videoH = h;
                            owner.onSessionVideoSize(CameraSession.this, w, h);
                        }
                    });
                    v.setSprop(vm.fmtp.get("sprop-parameter-sets"));
                    synchronized (surfaceLock) {
                        v.setSurface(surface);
                        video = v;
                    }
                    v.start();
                }
                if (am != null) {
                    a = new AudioPlayer(am.codec, am.clockRate, am.channels, am.fmtp.get("config"),
                            new AudioPlayer.LevelListener() {
                                @Override
                                public void onLevel(float l) {
                                    level = l;
                                    owner.onSessionLevel(CameraSession.this, l);
                                }
                            });
                    a.setMuted(muted || allMuted);
                    a.setDucked(ducked);
                    a.setGain(cfg.gain);
                    a.start();
                    audio = a;
                }
                backoff = 2;
                everLive = true;
                lostSince = 0;
                setStatus((am != null ? "Live" : "Live (no audio)") + audioNote, true);

                final VideoDecoder fv = v;
                final AudioPlayer fa = a;
                final RtspClient fc = c;
                final int vChan = vm != null ? vch : -1;
                final int aChan = am != null ? ach : -1;
                final long kaInterval = Math.max(10, Math.min(30, c.getSessionTimeout() / 2)) * 1000L;
                final long[] lastKa = {SystemClock.elapsedRealtime()};
                c.readLoop(new RtspClient.PacketListener() {
                    @Override
                    public void onRtp(int channel, byte[] buf, int off, int len) {
                        if (channel == vChan && fv != null) fv.onRtp(buf, off, len);
                        else if (channel == aChan && fa != null) fa.onRtp(buf, off, len);
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastKa[0] > kaInterval) {
                            lastKa[0] = now;
                            try { fc.sendKeepAlive(); } catch (IOException ignored) {}
                        }
                    }
                });
            } catch (Exception e) {
                if (alive(gen)) {
                    Log.w(TAG, "camera " + index + " stream error", e);
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    if (e instanceof RtspClient.RtspException && ((RtspClient.RtspException) e).status == 401) {
                        msg = "Wrong username/password";
                    }
                    if (alive(gen)) {
                        if (live || lostSince == 0) lostSince = SystemClock.elapsedRealtime();
                    }
                    setStatus("Offline: " + msg + " — retrying in " + backoff + "s", false);
                }
            } finally {
                if (v != null) v.stop();
                if (a != null) a.stop();
                if (video == v) video = null;
                if (audio == a) audio = null;
                level = 0;
                if (c != null) c.close();
                if (client == c) client = null;
                if (alive(gen)) {
                    if (live || lostSince == 0) lostSince = SystemClock.elapsedRealtime();
                    if (live) setStatus("Offline — reconnecting", false);
                }
            }
            if (!alive(gen)) break;
            try { Thread.sleep(backoff * 1000L); } catch (InterruptedException ie) { break; }
            backoff = Math.min(backoff * 2, 15);
        }
    }

    private void setStatus(String s, boolean isLive) {
        status = s;
        live = isLive;
        owner.onSessionStatus(this);
    }

    /* ---------------- talk ---------------- */

    synchronized void startTalk() {
        if (talk != null) return;
        final Talkback[] self = new Talkback[1];
        self[0] = new Talkback(cfg.effectiveRtspUrl(), cfg.user, cfg.pass, new Talkback.Callback() {
            @Override
            public void onTalkState(boolean active, String error) {
                synchronized (CameraSession.this) {
                    if (talk != self[0]) return; // an older press reporting late
                    if (!active) talk = null;
                }
                owner.onSessionTalkState(CameraSession.this, active, error);
            }
        });
        talk = self[0];
        talk.start();
    }

    synchronized void stopTalk() {
        if (talk != null) talk.stop();
    }

    synchronized boolean isTalking() {
        return talk != null;
    }

    /* ---------------- ONVIF (PTZ / night mode) ---------------- */

    private Onvif onvif() throws IOException {
        Onvif o = onvif;
        if (o == null || !o.isInitialized()) {
            o = new Onvif(cfg.onvifHost(), cfg.onvifPort, cfg.user, cfg.pass);
            o.init(cfg.stream);
            onvif = o;
        }
        return o;
    }

    void ptzMove(final float x, final float y) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    onvif().continuousMove(x * cfg.ptzSpeed, y * cfg.ptzSpeed);
                } catch (Exception e) {
                    onvif = null;
                    owner.onSessionError(CameraSession.this, "Move failed: " + e.getMessage());
                }
            }
        });
    }

    void ptzStop() {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    onvif().stop();
                } catch (Exception e) {
                    onvif = null;
                }
            }
        });
    }

    void getPresets(final StreamService.ResultCallback<List<Onvif.Preset>> cb, final ResultPoster poster) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                List<Onvif.Preset> r = null;
                String err = null;
                try { r = onvif().getPresets(); } catch (Exception e) { onvif = null; err = e.getMessage(); }
                poster.post(cb, r, err);
            }
        });
    }

    void gotoPreset(final String token) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (token == null) onvif().gotoHome(); else onvif().gotoPreset(token);
                } catch (Exception e) {
                    onvif = null;
                    owner.onSessionError(CameraSession.this, "Preset failed: " + e.getMessage());
                }
            }
        });
    }

    void getNightMode(final StreamService.ResultCallback<String> cb, final ResultPoster poster) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                String r = null, err = null;
                try { r = onvif().getIrCut(); } catch (Exception e) { onvif = null; err = e.getMessage(); }
                poster.post(cb, r, err);
            }
        });
    }

    void setNightMode(final String mode, final StreamService.ResultCallback<String> cb, final ResultPoster poster) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try { onvif().setIrCut(mode); } catch (Exception e) { onvif = null; err = e.getMessage(); }
                poster.post(cb, mode, err);
            }
        });
    }

    /** Delivers an ONVIF result on the main thread. */
    interface ResultPoster {
        <T> void post(StreamService.ResultCallback<T> cb, T value, String err);
    }
}
