package com.babycam;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service that owns the camera connection. Audio keeps playing while
 * the screen is off or the app is in background; video is decoded only while
 * the activity provides a Surface.
 */
public class StreamService extends Service {
    private static final String TAG = "BabyCamService";
    public static final String ACTION_START = "com.babycam.START";
    public static final String ACTION_STOP = "com.babycam.STOP";
    public static final String ACTION_MUTE = "com.babycam.MUTE";
    public static final String ACTION_RESTART = "com.babycam.RESTART";
    private static final int NOTIF_ID = 1;

    public interface Listener {
        void onStatus(String text, boolean live);
        void onLevel(float level);
        void onVideoSize(int w, int h);
        void onTalkState(boolean active, String error);
        void onMuteChanged(boolean muted);
    }

    public interface ResultCallback<T> {
        void onResult(T value, String error);
    }

    public class LocalBinder extends Binder {
        public StreamService get() { return StreamService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService onvifExec = Executors.newSingleThreadExecutor();

    private volatile Listener listener;
    private volatile boolean wantRunning;
    private volatile int generation;
    private volatile boolean live;
    private volatile String status = "Idle";
    private volatile boolean muted;
    private volatile Surface surface;
    private volatile int videoW, videoH;

    private Thread streamThread;
    private volatile RtspClient client;
    private volatile VideoDecoder video;
    private volatile AudioPlayer audio;
    private Talkback talk;
    private Onvif onvif;
    private Config cfg;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private long lostSince = 0;
    private boolean everLive = false;
    private ToneGenerator tone;

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        if (ACTION_STOP.equals(action)) {
            stopStreaming();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            restart();
            return START_STICKY;
        }
        if (ACTION_MUTE.equals(action)) {
            setMuted(!muted);
            return START_STICKY;
        }
        startStreaming();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopStreaming();
        onvifExec.shutdownNow();
        super.onDestroy();
    }

    /* ---------------- public API for the activity ---------------- */

    public void setListener(Listener l) {
        listener = l;
        if (l != null) {
            l.onStatus(status, live);
            l.onMuteChanged(muted);
            if (videoW > 0) l.onVideoSize(videoW, videoH);
        }
    }

    public boolean isRunning() { return wantRunning; }

    public boolean isMuted() { return muted; }

    public void setSurface(Surface s) {
        surface = s;
        VideoDecoder v = video;
        if (v != null) v.setSurface(s);
    }

    public void setMuted(boolean m) {
        muted = m;
        AudioPlayer a = audio;
        if (a != null) a.setMuted(m);
        updateNotification();
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { public void run() { l.onMuteChanged(muted); } });
    }

    public synchronized void startStreaming() {
        cfg = Config.load(this);
        startForeground(NOTIF_ID, buildNotification());
        if (wantRunning) return;
        if (!cfg.isConfigured()) {
            setStatus("Not configured — open Settings", false);
            return;
        }
        wantRunning = true;
        acquireLocks();
        onvif = null;
        final int gen = ++generation;
        streamThread = new Thread(new Runnable() {
            @Override
            public void run() {
                streamLoop(gen);
            }
        }, "rtsp-stream");
        streamThread.start();
        main.removeCallbacks(watchdog);
        main.postDelayed(watchdog, 5000);
    }

    /** Re-read settings and reconnect. */
    public synchronized void restart() {
        stopStreaming();
        startStreaming();
    }

    public synchronized void stopStreaming() {
        wantRunning = false;
        generation++;
        main.removeCallbacks(watchdog);
        stopTalk();
        RtspClient c = client;
        if (c != null) { c.teardown(); c.close(); }
        if (streamThread != null) streamThread.interrupt();
        streamThread = null;
        releaseLocks();
        live = false;
        setStatus("Stopped", false);
    }

    /* ---------------- streaming ---------------- */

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
                        public void onVideoSize(final int w, final int h) {
                            videoW = w;
                            videoH = h;
                            final Listener l = listener;
                            if (l != null) main.post(new Runnable() { public void run() { l.onVideoSize(w, h); } });
                        }
                    });
                    v.setSprop(vm.fmtp.get("sprop-parameter-sets"));
                    v.setSurface(surface);
                    v.start();
                    video = v;
                }
                if (am != null) {
                    a = new AudioPlayer(am.codec, am.clockRate, am.channels, am.fmtp.get("config"),
                            new AudioPlayer.LevelListener() {
                                @Override
                                public void onLevel(final float level) {
                                    final Listener l = listener;
                                    if (l != null) main.post(new Runnable() { public void run() { l.onLevel(level); } });
                                }
                            });
                    a.setMuted(muted);
                    a.setGain(cfg.gain);
                    a.start();
                    audio = a;
                }
                backoff = 2;
                everLive = true;
                lostSince = 0;
                stopAlarm();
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
                    Log.w(TAG, "stream error", e);
                    String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    if (e instanceof RtspClient.RtspException && ((RtspClient.RtspException) e).status == 401) {
                        msg = "Wrong username/password";
                    }
                    setStatus("Disconnected: " + msg + " — retrying in " + backoff + "s", false);
                }
            } finally {
                if (v != null) v.stop();
                if (a != null) a.stop();
                if (video == v) video = null;
                if (audio == a) audio = null;
                if (c != null) c.close();
                if (client == c) client = null;
                if (alive(gen)) {
                    if (live || lostSince == 0) lostSince = SystemClock.elapsedRealtime();
                    live = false;
                }
            }
            if (!alive(gen)) break;
            try { Thread.sleep(backoff * 1000L); } catch (InterruptedException ie) { break; }
            backoff = Math.min(backoff * 2, 15);
        }
    }

    /** Beeps if the camera has been unreachable for >20 s (baby-monitor safety). */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!wantRunning) return;
            if (!live && everLive && cfg != null && cfg.alertOnDisconnect && lostSince > 0
                    && SystemClock.elapsedRealtime() - lostSince > 20000) {
                try {
                    if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_ALARM, 80);
                    tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600);
                } catch (Exception ignored) {
                }
                main.postDelayed(this, 10000);
            } else {
                main.postDelayed(this, 5000);
            }
        }
    };

    private void stopAlarm() {
        if (tone != null) try { tone.stopTone(); } catch (Exception ignored) {}
    }

    /* ---------------- talk ---------------- */

    public synchronized void startTalk() {
        if (talk != null || cfg == null) return;
        AudioPlayer a = audio;
        if (a != null) a.setDucked(true); // avoid echo / feedback while talking
        talk = new Talkback(cfg.effectiveRtspUrl(), cfg.user, cfg.pass, new Talkback.Callback() {
            @Override
            public void onTalkState(final boolean active, final String error) {
                if (!active) {
                    AudioPlayer ap = audio;
                    if (ap != null) ap.setDucked(false);
                    synchronized (StreamService.this) { talk = null; }
                }
                final Listener l = listener;
                if (l != null) main.post(new Runnable() { public void run() { l.onTalkState(active, error); } });
            }
        });
        talk.start();
    }

    public synchronized void stopTalk() {
        if (talk != null) {
            talk.stop();
        }
        AudioPlayer a = audio;
        if (a != null) a.setDucked(false);
    }

    /* ---------------- ONVIF (PTZ / night mode) ---------------- */

    private Onvif onvif() throws IOException {
        if (onvif == null || !onvif.isInitialized()) {
            Config c = cfg != null ? cfg : Config.load(this);
            Onvif o = new Onvif(c.onvifHost(), c.onvifPort, c.user, c.pass);
            o.init(c.stream);
            onvif = o;
        }
        return onvif;
    }

    public void ptzMove(final float x, final float y) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    float s = cfg != null ? cfg.ptzSpeed : 0.5f;
                    onvif().continuousMove(x * s, y * s);
                } catch (Exception e) {
                    onvif = null;
                    toastError("Move failed: " + e.getMessage());
                }
            }
        });
    }

    public void ptzStop() {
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

    public void getPresets(final ResultCallback<List<Onvif.Preset>> cb) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                List<Onvif.Preset> r = null;
                String err = null;
                try { r = onvif().getPresets(); } catch (Exception e) { onvif = null; err = e.getMessage(); }
                post(cb, r, err);
            }
        });
    }

    public void gotoPreset(final String token) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (token == null) onvif().gotoHome(); else onvif().gotoPreset(token);
                } catch (Exception e) {
                    onvif = null;
                    toastError("Preset failed: " + e.getMessage());
                }
            }
        });
    }

    public void getNightMode(final ResultCallback<String> cb) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                String r = null, err = null;
                try { r = onvif().getIrCut(); } catch (Exception e) { onvif = null; err = e.getMessage(); }
                post(cb, r, err);
            }
        });
    }

    public void setNightMode(final String mode, final ResultCallback<String> cb) {
        onvifExec.execute(new Runnable() {
            @Override
            public void run() {
                String err = null;
                try { onvif().setIrCut(mode); } catch (Exception e) { onvif = null; err = e.getMessage(); }
                post(cb, mode, err);
            }
        });
    }

    private <T> void post(final ResultCallback<T> cb, final T value, final String err) {
        main.post(new Runnable() {
            @Override
            public void run() {
                cb.onResult(value, err);
            }
        });
    }

    private void toastError(final String msg) {
        main.post(new Runnable() {
            @Override
            public void run() {
                android.widget.Toast.makeText(StreamService.this, msg, android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }

    /* ---------------- status / notification / locks ---------------- */

    private void setStatus(final String s, final boolean isLive) {
        status = s;
        live = isLive;
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null) l.onStatus(s, isLive);
                updateNotification();
            }
        });
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (wantRunning) nm.notify(NOTIF_ID, buildNotification());
    }

    private static final int PI_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    private static final String CHANNEL_ID = "babycam_stream";
    private boolean channelCreated;

    /**
     * Android 8+ requires a notification channel. We compile against API 23, so the
     * newer APIs are called via reflection (works on Android 6 through 16+).
     */
    private Notification.Builder newBuilder() {
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            try {
                if (!channelCreated) {
                    Class<?> chCls = Class.forName("android.app.NotificationChannel");
                    Object ch = chCls.getConstructor(String.class, CharSequence.class, int.class)
                            .newInstance(CHANNEL_ID, "Baby monitor stream", 2 /* IMPORTANCE_LOW: no sound */);
                    chCls.getMethod("setShowBadge", boolean.class).invoke(ch, false);
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    NotificationManager.class.getMethod("createNotificationChannel", chCls).invoke(nm, ch);
                    channelCreated = true;
                }
                return Notification.Builder.class.getConstructor(Context.class, String.class).newInstance(this, CHANNEL_ID);
            } catch (Exception e) {
                Log.w(TAG, "notification channel", e);
            }
        }
        return new Notification.Builder(this);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pOpen = PendingIntent.getActivity(this, 0, open, PI_FLAGS);
        PendingIntent pStop = PendingIntent.getService(this, 1,
                new Intent(this, StreamService.class).setAction(ACTION_STOP), PI_FLAGS);
        PendingIntent pMute = PendingIntent.getService(this, 2,
                new Intent(this, StreamService.class).setAction(ACTION_MUTE), PI_FLAGS);
        Notification.Builder b = newBuilder()
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("BabyCam" + (muted ? " (muted)" : ""))
                .setContentText(status)
                .setContentIntent(pOpen)
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(0, muted ? "Unmute" : "Mute", pMute)
                .addAction(0, "Stop", pStop);
        return b.build();
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BabyCam:stream");
                wakeLock.setReferenceCounted(false);
            }
            wakeLock.acquire();
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BabyCam:wifi");
                wifiLock.setReferenceCounted(false);
            }
            wifiLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "locks", e);
        }
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
    }
}
