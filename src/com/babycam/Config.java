package com.babycam;

import android.content.Context;
import android.content.SharedPreferences;

public class Config {
    public String host = "";
    public int onvifPort = 80;
    public String user = "admin";
    public String pass = "";
    public String rtspUrl = "";      // auto-filled from ONVIF, or manual override
    public int stream = 0;           // 0 = main (HD), 1 = sub (SD)
    public float gain = 1.5f;        // playback volume boost
    public boolean alertOnDisconnect = true;
    public float ptzSpeed = 0.5f;
    public boolean talkViaEwelink = false; // camera has no ONVIF backchannel

    public static Config load(Context c) {
        SharedPreferences p = c.getSharedPreferences("babycam", Context.MODE_PRIVATE);
        Config k = new Config();
        k.host = p.getString("host", k.host);
        k.onvifPort = p.getInt("onvifPort", k.onvifPort);
        k.user = p.getString("user", k.user);
        k.pass = p.getString("pass", k.pass);
        k.rtspUrl = p.getString("rtspUrl", k.rtspUrl);
        k.stream = p.getInt("stream", k.stream);
        k.gain = p.getFloat("gain", k.gain);
        k.alertOnDisconnect = p.getBoolean("alert", k.alertOnDisconnect);
        k.ptzSpeed = p.getFloat("ptzSpeed", k.ptzSpeed);
        k.talkViaEwelink = p.getBoolean("talkViaEwelink", k.talkViaEwelink);
        return k;
    }

    public void save(Context c) {
        c.getSharedPreferences("babycam", Context.MODE_PRIVATE).edit()
                .putString("host", host.trim())
                .putInt("onvifPort", onvifPort)
                .putString("user", user.trim())
                .putString("pass", pass)
                .putString("rtspUrl", rtspUrl.trim())
                .putInt("stream", stream)
                .putFloat("gain", gain)
                .putBoolean("alert", alertOnDisconnect)
                .putFloat("ptzSpeed", ptzSpeed)
                .putBoolean("talkViaEwelink", talkViaEwelink)
                .apply();
    }

    public static void setTalkViaEwelink(android.content.Context c, boolean v) {
        c.getSharedPreferences("babycam", android.content.Context.MODE_PRIVATE).edit().putBoolean("talkViaEwelink", v).apply();
    }

    public boolean isConfigured() {
        return host.trim().length() > 0 || rtspUrl.trim().length() > 0;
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
