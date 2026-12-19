package com.babycam;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings of one camera. Up to {@link #MAX_CAMERAS} are stored, each under its own
 * key prefix ("cam0_host", "cam1_host"…). Settings from the single-camera versions
 * (plain "host", "user"…) become camera 1 the first time they are read.
 */
public class Config {
    public static final int MAX_CAMERAS = 4;
    private static final String PREFS = "babycam";

    public String name = "";
    public String host = "";
    public int onvifPort = 80;
    public String user = "admin";
    public String pass = "";
    public String rtspUrl = "";      // auto-filled from ONVIF, or manual override
    public int stream = 0;           // 0 = main (HD), 1 = sub (SD)
    public float gain = 1.5f;        // playback volume boost
    public float ptzSpeed = 0.5f;
    public boolean talkViaEwelink = false; // camera has no ONVIF backchannel
    public boolean muted = false;    // this camera's sound is off (remembered)

    /* ---------------- all cameras ---------------- */

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static List<Config> loadAll(Context c) {
        SharedPreferences p = prefs(c);
        migrate(p);
        int n = Math.min(MAX_CAMERAS, p.getInt("camCount", 0));
        List<Config> list = new ArrayList<Config>();
        for (int i = 0; i < n; i++) list.add(read(p, key(i)));
        return list;
    }

    /** One camera, or a blank one if the index is past the end. */
    public static Config load(Context c, int index) {
        List<Config> all = loadAll(c);
        return index >= 0 && index < all.size() ? all.get(index) : new Config();
    }

    public static void saveAll(Context c, List<Config> list) {
        SharedPreferences p = prefs(c);
        SharedPreferences.Editor e = p.edit();
        int n = Math.min(MAX_CAMERAS, list.size());
        for (int i = 0; i < n; i++) write(e, key(i), list.get(i));
        for (int i = n; i < MAX_CAMERAS; i++) clear(e, key(i));
        e.putInt("camCount", n).apply();
    }

    /** Saves camera {@code index}; an index equal to the count adds a camera. */
    public static void save(Context c, int index, Config cfg) {
        List<Config> all = loadAll(c);
        if (index >= 0 && index < all.size()) all.set(index, cfg);
        else if (all.size() < MAX_CAMERAS) all.add(cfg);
        saveAll(c, all);
    }

    public static void remove(Context c, int index) {
        List<Config> all = loadAll(c);
        if (index >= 0 && index < all.size()) all.remove(index);
        saveAll(c, all);
    }

    public static int count(Context c) {
        SharedPreferences p = prefs(c);
        migrate(p);
        return Math.min(MAX_CAMERAS, p.getInt("camCount", 0));
    }

    public static boolean isConfigured(Context c) {
        for (Config k : loadAll(c)) if (k.isConfigured()) return true;
        return false;
    }

    public static void setTalkViaEwelink(Context c, int index, boolean v) {
        prefs(c).edit().putBoolean(key(index) + "talkViaEwelink", v).apply();
    }

    public static void setMuted(Context c, int index, boolean v) {
        prefs(c).edit().putBoolean(key(index) + "muted", v).apply();
    }

    /* ---------------- shared settings ---------------- */

    public static boolean alertOnDisconnect(Context c) {
        return prefs(c).getBoolean("alert", true);
    }

    public static void setAlertOnDisconnect(Context c, boolean v) {
        prefs(c).edit().putBoolean("alert", v).apply();
    }

    /* ---------------- storage ---------------- */

    private static String key(int i) {
        return "cam" + i + "_";
    }

    /** Moves the single-camera settings of version 5 and older to camera 1. */
    private static void migrate(SharedPreferences p) {
        if (p.contains("camCount")) return;
        Config old = read(p, "");
        SharedPreferences.Editor e = p.edit();
        if (old.isConfigured()) {
            old.name = "";
            write(e, key(0), old);
            e.putInt("camCount", 1);
        } else {
            e.putInt("camCount", 0);
        }
        e.commit();
    }

    private static Config read(SharedPreferences p, String k) {
        Config c = new Config();
        c.name = p.getString(k + "name", c.name);
        c.host = p.getString(k + "host", c.host);
        c.onvifPort = p.getInt(k + "onvifPort", c.onvifPort);
        c.user = p.getString(k + "user", c.user);
        c.pass = p.getString(k + "pass", c.pass);
        c.rtspUrl = p.getString(k + "rtspUrl", c.rtspUrl);
        c.stream = p.getInt(k + "stream", c.stream);
        c.gain = p.getFloat(k + "gain", c.gain);
        c.ptzSpeed = p.getFloat(k + "ptzSpeed", c.ptzSpeed);
        c.talkViaEwelink = p.getBoolean(k + "talkViaEwelink", c.talkViaEwelink);
        c.muted = p.getBoolean(k + "muted", c.muted);
        return c;
    }

    private static void write(SharedPreferences.Editor e, String k, Config c) {
        e.putString(k + "name", c.name.trim())
                .putString(k + "host", c.host.trim())
                .putInt(k + "onvifPort", c.onvifPort)
                .putString(k + "user", c.user.trim())
                .putString(k + "pass", c.pass)
                .putString(k + "rtspUrl", c.rtspUrl.trim())
                .putInt(k + "stream", c.stream)
                .putFloat(k + "gain", c.gain)
                .putFloat(k + "ptzSpeed", c.ptzSpeed)
                .putBoolean(k + "talkViaEwelink", c.talkViaEwelink)
                .putBoolean(k + "muted", c.muted);
    }

    private static void clear(SharedPreferences.Editor e, String k) {
        for (String f : new String[]{"name", "host", "onvifPort", "user", "pass", "rtspUrl", "stream",
                "gain", "ptzSpeed", "talkViaEwelink", "muted"}) {
            e.remove(k + f);
        }
    }

    /* ---------------- one camera ---------------- */

    public boolean isConfigured() {
        return host.trim().length() > 0 || rtspUrl.trim().length() > 0;
    }

    public String displayName(int index) {
        return name.trim().length() > 0 ? name.trim() : "Camera " + (index + 1);
    }

    /** SONOFF CAM-PT2 paths: /av_stream/ch0 (1080p) and /av_stream/ch1 (360p). */
    public String effectiveRtspUrl() {
        if (rtspUrl.trim().length() > 0) return rtspUrl.trim();
        return "rtsp://" + host.trim() + ":554/av_stream/ch" + (stream == 1 ? 1 : 0);
    }

    public String onvifHost() {
        if (host.trim().length() > 0) return host.trim();
        try {
            String u = rtspUrl.trim().replaceFirst("^rtsp://([^@/]*@)?", "");
            return u.split("[:/]")[0];
        } catch (Exception e) {
            return "";
        }
    }
}
