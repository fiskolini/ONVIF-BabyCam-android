package com.babycam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URL;
import java.util.List;
import java.util.Locale;

public class SettingsActivity extends Activity {

    public static final String EXTRA_CAMERA = "camera";

    private int cam = -1;                 // camera being edited; -1 = camera list
    private Boolean detectedTalkViaEwelink; // result of the last test, applied on save
    private LinearLayout list;
    private EditText name, host, port, user, pass, rtsp;
    private RadioButton mainStream, subStream;
    private SeekBar gain, speed;
    private TextView gainLabel, speedLabel, log;
    private CheckBox alert;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        cam = getIntent().getIntExtra(EXTRA_CAMERA, -1);
        if (cam < 0) {
            buildCameraList();
            if (Config.count(this) == 0) editCamera(0);
        } else {
            buildCameraForm();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (cam < 0) refreshCameraList();
    }

    private LinearLayout page() {
        ScrollView sv = new ScrollView(this);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        l.setPadding(pad, pad, pad, pad);
        sv.addView(l);
        setContentView(sv);
        return l;
    }

    /* ---------------- camera list ---------------- */

    private void buildCameraList() {
        setTitle("BabyCam settings");
        LinearLayout l = page();
        l.addView(label("Cameras"));
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        l.addView(list);

        alert = new CheckBox(this);
        alert.setText("Beep if a camera connection is lost for more than 20 s");
        alert.setChecked(Config.alertOnDisconnect(this));
        alert.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton b, boolean on) {
                Config.setAlertOnDisconnect(SettingsActivity.this, on);
                restartService();
            }
        });
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(16);
        l.addView(alert, alp);

        Button battery = new Button(this);
        battery.setText("Allow running in background (battery)");
        battery.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestBatteryExemption();
            }
        });
        l.addView(battery);
    }

    private void refreshCameraList() {
        if (list == null) return;
        list.removeAllViews();
        List<Config> cams = Config.loadAll(this);
        for (int i = 0; i < cams.size(); i++) {
            Config c = cams.get(i);
            final int index = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(Ui.TILE);
            bg.setCornerRadius(dp(12));
            row.setBackground(bg);
            TextView title = new TextView(this);
            title.setText(c.displayName(i) + "  ›");
            title.setTextColor(Ui.TEXT);
            title.setTextSize(16);
            row.addView(title);
            TextView sub = new TextView(this);
            String where = c.host.length() > 0 ? c.host : c.effectiveRtspUrl().replaceAll("//[^@/]*@", "//");
            sub.setText(where + " · " + (c.stream == 1 ? "Low" : "HD") + (c.muted ? " · sound off" : ""));
            sub.setTextColor(Ui.SUBTEXT);
            sub.setTextSize(13);
            row.addView(sub);
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    editCamera(index);
                }
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            p.bottomMargin = dp(8);
            list.addView(row, p);
        }
        Button add = new Button(this);
        final int n = cams.size();
        add.setText(n < Config.MAX_CAMERAS ? "+ Add camera (" + n + " of " + Config.MAX_CAMERAS + ")"
                : "4 of 4 cameras — remove one to add another");
        add.setEnabled(n < Config.MAX_CAMERAS);
        add.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                editCamera(n);
            }
        });
        list.addView(add);
    }

    private void editCamera(int index) {
        startActivity(new Intent(this, SettingsActivity.class).putExtra(EXTRA_CAMERA, index));
    }

    private void restartService() {
        if (Config.isConfigured(this)) {
            startService(new Intent(this, StreamService.class).setAction(StreamService.ACTION_RESTART));
        }
    }

    /* ---------------- one camera ---------------- */

    private void buildCameraForm() {
        final boolean isNew = cam >= Config.count(this);
        Config c = Config.load(this, cam);
        setTitle(isNew ? "Add camera" : c.displayName(cam));
        LinearLayout l = page();

        l.addView(note("1. In eWeLink: camera → Settings → More settings → ONVIF/RTSP → enable it. "
                + "Note the IP, ONVIF port, username and password shown there.\n"
                + "2. Fill them in below (or tap Find camera), then Test & auto-detect."));

        Button discover = new Button(this);
        discover.setText("Find camera on Wi-Fi");
        discover.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                discover();
            }
        });
        l.addView(discover);

        name = field(l, "Name (e.g. Nursery)", c.name, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        name.setHint(c.displayName(cam));
        host = field(l, "Camera IP address", c.host, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        port = field(l, "ONVIF port", String.valueOf(c.onvifPort), InputType.TYPE_CLASS_NUMBER);
        user = field(l, "Username", c.user, InputType.TYPE_CLASS_TEXT);
        pass = field(l, "Password", c.pass, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        l.addView(label("Stream quality"));
        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.HORIZONTAL);
        mainStream = new RadioButton(this);
        mainStream.setText("HD 1080p");
        mainStream.setId(View.generateViewId());
        subStream = new RadioButton(this);
        subStream.setText("Low (saves battery/Wi-Fi)");
        subStream.setId(View.generateViewId());
        rg.addView(mainStream);
        rg.addView(subStream);
        (c.stream == 1 ? subStream : mainStream).setChecked(true);
        rg.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                // stream URL depends on profile; clear auto value so it is re-detected / defaulted
                rtsp.setText("");
            }
        });
        l.addView(rg);

        rtsp = field(l, "RTSP URL (auto — leave empty for default)", c.rtspUrl, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        rtsp.setHint("rtsp://IP:554/av_stream/ch0");

        gainLabel = label("");
        l.addView(gainLabel);
        gain = new SeekBar(this);
        gain.setMax(30); // 1.0x .. 4.0x
        gain.setProgress(Math.round((c.gain - 1f) * 10));
        gain.setOnSeekBarChangeListener(simpleSeek());
        l.addView(gain);

        speedLabel = label("");
        l.addView(speedLabel);
        speed = new SeekBar(this);
        speed.setMax(9); // 0.1 .. 1.0
        speed.setProgress(Math.round(c.ptzSpeed * 10) - 1);
        speed.setOnSeekBarChangeListener(simpleSeek());
        l.addView(speed);
        updateLabels();

        Button test = new Button(this);
        test.setText("Test & auto-detect");
        test.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                test();
            }
        });
        l.addView(test);

        Button save = new Button(this);
        save.setText("Save & connect");
        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
                restartService();
                finish();
            }
        });
        l.addView(save);

        if (!isNew) {
            Button delete = new Button(this);
            delete.setText("Remove this camera");
            delete.setTextColor(Ui.RED);
            delete.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    confirmRemove();
                }
            });
            l.addView(delete);
        }

        log = new TextView(this);
        log.setTextIsSelectable(true);
        log.setTypeface(android.graphics.Typeface.MONOSPACE);
        log.setTextSize(12);
        log.setPadding(0, dp(12), 0, 0);
        l.addView(log);
    }

    private void confirmRemove() {
        new AlertDialog.Builder(this)
                .setTitle("Remove " + Config.load(this, cam).displayName(cam) + "?")
                .setMessage("Its settings are deleted. You can add it again later.")
                .setPositiveButton("Remove", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        Config.remove(SettingsActivity.this, cam);
                        if (Config.isConfigured(SettingsActivity.this)) restartService();
                        else startService(new Intent(SettingsActivity.this, StreamService.class).setAction(StreamService.ACTION_STOP));
                        finish();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private SeekBar.OnSeekBarChangeListener simpleSeek() {
        return new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) { updateLabels(); }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        };
    }

    private void updateLabels() {
        gainLabel.setText(String.format(Locale.US, "Volume boost: %.1fx", 1f + gain.getProgress() / 10f));
        speedLabel.setText(String.format(Locale.US, "Pan/tilt speed: %d%%", (speed.getProgress() + 1) * 10));
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setPadding(0, dp(12), 0, dp(2));
        t.setTextColor(Color.GRAY);
        return t;
    }

    private TextView note(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    private EditText field(LinearLayout l, String labelText, String value, int type) {
        l.addView(label(labelText));
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setText(value);
        l.addView(e, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return e;
    }

    private Config read() {
        Config c = Config.load(this, cam);
        c.name = name.getText().toString().trim();
        c.host = host.getText().toString().trim();
        try { c.onvifPort = Integer.parseInt(port.getText().toString().trim()); } catch (Exception e) { c.onvifPort = 80; }
        c.user = user.getText().toString().trim();
        c.pass = pass.getText().toString();
        c.rtspUrl = rtsp.getText().toString().trim();
        c.stream = subStream.isChecked() ? 1 : 0;
        c.gain = 1f + gain.getProgress() / 10f;
        c.ptzSpeed = (speed.getProgress() + 1) / 10f;
        if (detectedTalkViaEwelink != null) c.talkViaEwelink = detectedTalkViaEwelink;
        return c;
    }

    private void save() {
        Config.save(this, cam, read());
        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
    }

    private void append(final String s) {
        main.post(new Runnable() {
            @Override
            public void run() {
                log.append(s + "\n");
            }
        });
    }

    private void discover() {
        log.setText("Searching for ONVIF cameras…\n");
        new Thread(new Runnable() {
            @Override
            public void run() {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                WifiManager.MulticastLock lock = wm.createMulticastLock("babycam-discovery");
                lock.acquire();
                final List<String> found;
                try {
                    found = Onvif.discover(3500);
                } finally {
                    lock.release();
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (found.isEmpty()) {
                            log.append("No cameras answered. Make sure ONVIF is enabled in eWeLink and the phone is on the same Wi-Fi, then type the IP manually.\n");
                            return;
                        }
                        final String[] items = found.toArray(new String[0]);
                        new AlertDialog.Builder(SettingsActivity.this)
                                .setTitle("Cameras found")
                                .setItems(items, new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int which) {
                                        try {
                                            URL u = new URL(items[which]);
                                            host.setText(u.getHost());
                                            port.setText(String.valueOf(u.getPort() == -1 ? 80 : u.getPort()));
                                            log.append("Selected " + items[which] + "\n");
                                        } catch (Exception ignored) {
                                        }
                                    }
                                }).show();
                    }
                });
            }
        }).start();
    }

    private void test() {
        final Config c = read();
        log.setText("");
        new Thread(new Runnable() {
            @Override
            public void run() {
                // ONVIF
                if (c.host.length() > 0) {
                    append("ONVIF http://" + c.host + ":" + c.onvifPort + " …");
                    try {
                        Onvif o = new Onvif(c.host, c.onvifPort, c.user, c.pass);
                        o.init(c.stream);
                        append("  ✓ connected, " + o.profileTokens.size() + " profile(s), using " + o.profileToken);
                        append("  PTZ (moving): " + (o.hasPtz() ? "yes" : "no"));
                        append("  Imaging (night mode): " + (o.imagingUrl != null ? "yes" : "no"));
                        try {
                            String ir = o.getIrCut();
                            if (ir != null) append("  IR cut filter now: " + ir);
                        } catch (Exception e) {
                            append("  IR cut filter: " + e.getMessage());
                        }
                        try {
                            final String uri = o.getStreamUri();
                            append("  Stream URI: " + uri);
                            if (c.rtspUrl.length() == 0) {
                                c.rtspUrl = uri;
                                main.post(new Runnable() { public void run() { rtsp.setText(uri); } });
                            }
                        } catch (Exception e) {
                            append("  GetStreamUri failed: " + e.getMessage());
                        }
                    } catch (Exception e) {
                        append("  ✗ " + e.getMessage());
                        append("  (Video/audio can still work over RTSP; check port & credentials for controls.)");
                    }
                }
                // RTSP
                String url = c.effectiveRtspUrl();
                append("RTSP " + url.replaceAll("//[^@/]*@", "//") + " …");
                try {
                    RtspClient r = new RtspClient(url, c.user, c.pass);
                    r.connect(6000);
                    RtspClient.Sdp sdp = r.describe(false);
                    for (RtspClient.Sdp.Media m : sdp.media) {
                        append("  ✓ " + m.type + ": " + m.codec + "/" + m.clockRate
                                + (m.type.equals("audio") && !AudioPlayer.isSupported(m.codec) && !m.isBackchannel() ? " (unsupported)" : ""));
                    }
                    r.close();
                } catch (Exception e) {
                    append("  ✗ " + e.getMessage());
                }
                // Backchannel (talk)
                try {
                    RtspClient r = new RtspClient(url, c.user, c.pass);
                    r.connect(6000);
                    RtspClient.Sdp sdp = r.describe(true);
                    boolean ok = false;
                    for (RtspClient.Sdp.Media m : sdp.media) {
                        if ("audio".equals(m.type) && m.isBackchannel()) {
                            ok = true;
                            append("  Talk (ONVIF backchannel): yes, " + m.codec + "/" + m.clockRate);
                        }
                    }
                    if (!ok) append("  Talk (ONVIF backchannel): not offered by this camera/firmware → Talk button will open eWeLink");
                    detectedTalkViaEwelink = !ok;
                    r.close();
                } catch (Exception e) {
                    append("  Talk (ONVIF backchannel): no — " + e.getMessage() + " → Talk button will open eWeLink");
                    if (e instanceof RtspClient.RtspException) detectedTalkViaEwelink = true;
                }
                append("Done. Tap “Save & connect”.");
            }
        }).start();
    }

    private void requestBatteryExemption() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "Already allowed ✓", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }
}
