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

import java.util.ArrayList;
import java.util.List;

/**
 * Foreground service that owns the camera connections (one {@link CameraSession} per
 * camera). Audio of every camera keeps playing while the screen is off or the app is
 * in background; video is decoded only for cameras the activity gives a Surface.
 */
public class StreamService extends Service implements CameraSession.Owner {
    private static final String TAG = "BabyCamService";
    public static final String ACTION_START = "com.babycam.START";
    public static final String ACTION_STOP = "com.babycam.STOP";
    public static final String ACTION_MUTE = "com.babycam.MUTE";
    public static final String ACTION_RESTART = "com.babycam.RESTART";
    private static final int NOTIF_ID = 1;
    private static final long ALARM_AFTER_MS = 20000;

    /** Events for the activity, always delivered on the main thread. */
    public interface Listener {
        /** The list of cameras changed (settings saved, service restarted). */
        void onCamerasChanged();
        void onStatus(int cam, String text, boolean live);
        void onLevel(int cam, float level);
        void onVideoSize(int cam, int w, int h);
        void onTalkState(int cam, boolean active, String error);
        void onMuteChanged(int cam, boolean muted);
        void onAllMutedChanged(boolean muted);
    }

    public interface ResultCallback<T> {
        void onResult(T value, String error);
    }

    public class LocalBinder extends Binder {
        public StreamService get() { return StreamService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile Listener listener;
    private volatile boolean wantRunning;
    private volatile List<CameraSession> sessions = new ArrayList<CameraSession>();
    private final Surface[] surfaces = new Surface[Config.MAX_CAMERAS];
    private volatile boolean allMuted;
    private boolean alertOnDisconnect = true;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private ToneGenerator tone;

    private final CameraSession.ResultPoster poster = new CameraSession.ResultPoster() {
        @Override
        public <T> void post(final ResultCallback<T> cb, final T value, final String err) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    cb.onResult(value, err);
                }
            });
        }
    };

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
            setAllMuted(!allMuted);
            return START_STICKY;
        }
        startStreaming();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopStreaming();
        for (CameraSession s : sessions) s.shutdown();
        super.onDestroy();
    }

    /* ---------------- public API for the activity ---------------- */

    public void setListener(Listener l) {
        listener = l;
        if (l == null) return;
        l.onCamerasChanged();
        l.onAllMutedChanged(allMuted);
        for (CameraSession s : sessions) {
            l.onStatus(s.index, s.status(), s.isLive());
            l.onMuteChanged(s.index, s.isMuted());
            if (s.videoWidth() > 0) l.onVideoSize(s.index, s.videoWidth(), s.videoHeight());
        }
    }

    public boolean isRunning() { return wantRunning; }

    public int cameraCount() { return sessions.size(); }

    public String cameraName(int cam) {
        CameraSession s = session(cam);
        return s != null ? s.name() : "Camera " + (cam + 1);
    }

    public boolean isLive(int cam) {
        CameraSession s = session(cam);
        return s != null && s.isLive();
    }

    public String status(int cam) {
        CameraSession s = session(cam);
        return s != null ? s.status() : "";
    }

    public boolean talkViaEwelink(int cam) {
        CameraSession s = session(cam);
        return s != null && s.cfg.talkViaEwelink;
    }

    public void setTalkViaEwelink(int cam, boolean v) {
        CameraSession s = session(cam);
        if (s != null) s.cfg.talkViaEwelink = v;
        Config.setTalkViaEwelink(this, cam, v);
    }

    /** Gives camera {@code cam} somewhere to draw video, or null to stop decoding it. */
    public void setSurface(int cam, Surface s) {
        if (cam < 0 || cam >= surfaces.length) return;
        surfaces[cam] = s;
        CameraSession cs = session(cam);
        if (cs != null) cs.setSurface(s);
    }

    public boolean isMuted(int cam) {
        CameraSession s = session(cam);
        return s != null && s.isMuted();
    }

    /** Mutes one camera. Remembered across restarts. */
    public void setMuted(final int cam, final boolean m) {
        CameraSession s = session(cam);
        if (s == null) return;
        s.setMuted(m);
        s.cfg.muted = m;
        Config.setMuted(this, cam, m);
        updateNotification();
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { public void run() { l.onMuteChanged(cam, m); } });
    }

    public boolean isAllMuted() { return allMuted; }

    /** Mutes every camera at once (notification button, grid). Not remembered. */
    public void setAllMuted(final boolean m) {
        allMuted = m;
        for (CameraSession s : sessions) s.setAllMuted(m);
        updateNotification();
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { public void run() { l.onAllMutedChanged(m); } });
    }

    public synchronized void startStreaming() {
        startForeground(NOTIF_ID, buildNotification());
        if (wantRunning) return;
        alertOnDisconnect = Config.alertOnDisconnect(this);
        for (CameraSession old : sessions) old.shutdown(); // replaced below
        List<Config> cfgs = Config.loadAll(this);
        List<CameraSession> list = new ArrayList<CameraSession>();
        for (int i = 0; i < cfgs.size(); i++) {
            CameraSession s = new CameraSession(i, cfgs.get(i), this);
            s.setAllMuted(allMuted);
            s.setSurface(surfaces[i]);
            list.add(s);
        }
        sessions = list;
        notifyCamerasChanged();
        if (!Config.isConfigured(this)) {
            updateNotification();
            return;
        }
        wantRunning = true;
        acquireLocks();
        for (CameraSession s : list) s.start();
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
        main.removeCallbacks(watchdog);
        stopAlarm();
        for (CameraSession s : sessions) s.stop();
        releaseLocks();
        final Listener l = listener;
        for (final CameraSession s : sessions) {
            if (l != null) main.post(new Runnable() { public void run() { l.onStatus(s.index, "Stopped", false); } });
        }
    }

    private CameraSession session(int cam) {
        List<CameraSession> list = sessions;
        return cam >= 0 && cam < list.size() ? list.get(cam) : null;
    }

    private void notifyCamerasChanged() {
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { public void run() { l.onCamerasChanged(); } });
    }

    /* ---------------- CameraSession.Owner ---------------- */

    @Override
    public void onSessionStatus(final CameraSession s) {
        final String text = s.status();
        final boolean live = s.isLive();
        if (live) stopAlarmIfAllBack();
        main.post(new Runnable() {
            @Override
            public void run() {
                Listener l = listener;
                if (l != null && isCurrent(s)) l.onStatus(s.index, text, live);
                updateNotification();
            }
        });
    }

    @Override
    public void onSessionLevel(final CameraSession s, final float level) {
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { public void run() { if (isCurrent(s)) l.onLevel(s.index, level); } });
    }

    @Override
    public void onSessionVideoSize(final CameraSession s, final int w, final int h) {
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { public void run() { if (isCurrent(s)) l.onVideoSize(s.index, w, h); } });
    }

    @Override
    public void onSessionTalkState(final CameraSession s, final boolean active, final String error) {
        if (!active) setDuckedAll(false);
        final Listener l = listener;
        if (l != null) main.post(new Runnable() { public void run() { l.onTalkState(s.index, active, error); } });
    }

    @Override
    public void onSessionError(CameraSession s, final String message) {
        final String msg = s.name() + ": " + message;
        main.post(new Runnable() {
            @Override
            public void run() {
                android.widget.Toast.makeText(StreamService.this, msg, android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }

    private boolean isCurrent(CameraSession s) {
        return session(s.index) == s;
    }

    /* ---------------- watchdog ---------------- */

    /** Beeps while any camera has been unreachable for >20 s (baby-monitor safety). */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (!wantRunning) return;
            if (alertOnDisconnect && longestOffline() != null) {
                try {
                    if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_ALARM, 80);
                    tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600);
                } catch (Exception ignored) {
                }
                updateNotification();
                main.postDelayed(this, 10000);
            } else {
                main.postDelayed(this, 5000);
            }
        }
    };

    /** The camera that has been down the longest, past the alarm delay, or null. */
    private CameraSession longestOffline() {
        long now = SystemClock.elapsedRealtime();
        CameraSession worst = null;
        for (CameraSession s : sessions) {
            if (!s.isLive() && s.everLive && s.lostSince > 0 && now - s.lostSince > ALARM_AFTER_MS) {
                if (worst == null || s.lostSince < worst.lostSince) worst = s;
            }
        }
        return worst;
    }

    private void stopAlarmIfAllBack() {
        if (longestOffline() == null) stopAlarm();
    }

    private void stopAlarm() {
        if (tone != null) try { tone.stopTone(); } catch (Exception ignored) {}
    }

    /* ---------------- talk ---------------- */

    /** Talks to one camera. Every camera's sound is turned down meanwhile to avoid echo. */
    public synchronized void startTalk(int cam) {
        CameraSession target = session(cam);
        if (target == null) return;
        for (CameraSession s : sessions) if (s != target) s.stopTalk();
        setDuckedAll(true);
        target.startTalk();
    }

    public synchronized void stopTalk() {
        for (CameraSession s : sessions) s.stopTalk();
        setDuckedAll(false);
    }

    private void setDuckedAll(boolean d) {
        for (CameraSession s : sessions) s.setDucked(d);
    }

    /* ---------------- ONVIF (PTZ / night mode) ---------------- */

    public void ptzMove(int cam, float x, float y) {
        CameraSession s = session(cam);
        if (s != null) s.ptzMove(x, y);
    }

    public void ptzStop(int cam) {
        CameraSession s = session(cam);
        if (s != null) s.ptzStop();
    }

    public void getPresets(int cam, ResultCallback<List<Onvif.Preset>> cb) {
        CameraSession s = session(cam);
        if (s != null) s.getPresets(cb, poster);
    }

    public void gotoPreset(int cam, String token) {
        CameraSession s = session(cam);
        if (s != null) s.gotoPreset(token);
    }

    public void getNightMode(int cam, ResultCallback<String> cb) {
        CameraSession s = session(cam);
        if (s != null) s.getNightMode(cb, poster);
    }

    public void setNightMode(int cam, String mode, ResultCallback<String> cb) {
        CameraSession s = session(cam);
        if (s != null) s.setNightMode(mode, cb, poster);
    }

    /* ---------------- notification / locks ---------------- */

    /** "Live" for one camera; "3/4 live · Guest offline" for several. */
    private String summary() {
        List<CameraSession> list = sessions;
        boolean any = false;
        for (CameraSession s : list) any |= s.isConfigured();
        if (!any) return "Not configured — open Settings";
        if (!wantRunning) return "Stopped";
        if (list.size() == 1) return list.get(0).status();
        int live = 0;
        List<String> down = new ArrayList<String>();
        for (CameraSession s : list) {
            if (s.isLive()) live++;
            else down.add(s.name());
        }
        StringBuilder b = new StringBuilder();
        b.append(live).append('/').append(list.size()).append(" live");
        if (!down.isEmpty()) {
            b.append(" · ");
            for (int i = 0; i < down.size(); i++) b.append(i > 0 ? ", " : "").append(down.get(i));
            b.append(" offline");
        }
        return b.toString();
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
        String muteLabel = sessions.size() > 1 ? (allMuted ? "Unmute all" : "Mute all") : (allMuted ? "Unmute" : "Mute");
        Notification.Builder b = newBuilder()
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("BabyCam" + (allMuted ? " (muted)" : ""))
                .setContentText(summary())
                .setContentIntent(pOpen)
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_HIGH)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(0, muteLabel, pMute)
                .addAction(0, sessions.size() > 1 ? "Stop all" : "Stop", pStop);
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
