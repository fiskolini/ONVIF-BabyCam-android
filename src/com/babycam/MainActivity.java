package com.babycam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.IBinder;
import android.view.Gravity;
import android.view.MotionEvent;
import android.graphics.SurfaceTexture;
import android.view.GestureDetector;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public class MainActivity extends Activity implements StreamService.Listener, TextureView.SurfaceTextureListener {

    private StreamService service;
    private boolean bound;
    private TextureView surfaceView;

    // pinch-to-zoom state (applied as a view transform on the TextureView)
    private static final float MAX_ZOOM = 6f, DOUBLE_TAP_ZOOM = 2.5f;
    private float zoom = 1f, panX = 0f, panY = 0f;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;
    private FrameLayout videoBox;
    private TextView statusText, nightBtn, muteBtn, talkBtn;
    private ProgressBar level;
    private LinearLayout controls;
    private android.view.Surface pendingSurface;
    private int videoW = 16, videoH = 9;
    private boolean surfaceReady;
    private boolean openedSettings;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((StreamService.LocalBinder) binder).get();
            service.setListener(MainActivity.this);
            talkBtn.setText(talkLabel());
            if (getSharedPreferences("babycam", MODE_PRIVATE).getBoolean("autoMuted", false)) {
                getSharedPreferences("babycam", MODE_PRIVATE).edit().putBoolean("autoMuted", false).apply();
                autoMutedForEwelink = false;
                service.setMuted(false);
            }
            if (surfaceReady) service.setSurface(pendingSurface);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        buildUi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        Config c = Config.load(this);
        if (!c.isConfigured()) {
            statusText.setText("Not set up yet — tap Settings");
            if (!openedSettings) {
                openedSettings = true;
                startActivity(new Intent(this, SettingsActivity.class));
            }
            return;
        }
        Intent i = new Intent(this, StreamService.class).setAction(StreamService.ACTION_START);
        startService(i);
        bound = bindService(new Intent(this, StreamService.class), conn, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        if (service != null) {
            service.setListener(null);
            service.setSurface(null);
            service.stopTalk();
        }
        if (bound) {
            unbindService(conn);
            bound = false;
        }
        service = null;
        super.onStop();
    }

    /* ---------------- UI ---------------- */

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private TextView button(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(14));
        b.setBackground(bg);
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        return b;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        // video area
        videoBox = new FrameLayout(this);
        surfaceView = new TextureView(this);
        surfaceView.setSurfaceTextureListener(this);
        videoBox.addView(surfaceView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        videoBox.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) fitVideo();
            }
        });
        setupZoomGestures();

        statusText = new TextView(this);
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(13);
        statusText.setShadowLayer(4, 0, 0, Color.BLACK);
        statusText.setPadding(dp(10), dp(8), dp(10), dp(8));
        videoBox.addView(statusText, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));

        level = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        level.setMax(100);
        level.setProgressTintList(android.content.res.ColorStateList.valueOf(Color.rgb(120, 220, 140)));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6), Gravity.BOTTOM);
        lp.setMargins(dp(10), 0, dp(10), dp(6));
        videoBox.addView(level, lp);

        root.addView(videoBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // controls
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setBackgroundColor(Color.rgb(24, 26, 32));
        controls.setPadding(dp(8), dp(8), dp(8), dp(8));
        controls.setGravity(Gravity.CENTER_VERTICAL);

        // left: action buttons
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        int blue = Color.rgb(52, 84, 140), gray = Color.rgb(58, 62, 72), red = Color.rgb(150, 50, 50);

        muteBtn = button("Sound: ON", blue);
        muteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null) service.setMuted(!service.isMuted());
            }
        });
        talkBtn = button(talkLabel(), Color.rgb(40, 120, 80));
        talkBtn.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (Config.load(MainActivity.this).talkViaEwelink) {
                    // This camera only talks through its own app: hand over to eWeLink.
                    if (e.getAction() == MotionEvent.ACTION_DOWN) v.setPressed(true);
                    else if (e.getAction() == MotionEvent.ACTION_UP) { v.setPressed(false); openEwelink(); }
                    else if (e.getAction() == MotionEvent.ACTION_CANCEL) v.setPressed(false);
                    return true;
                }
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
                        return true;
                    }
                    if (service != null) {
                        talkBtn.setText("Connecting…");
                        service.startTalk();
                    }
                    v.setPressed(true);
                } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    if (service != null) service.stopTalk();
                    v.setPressed(false);
                }
                return true;
            }
        });
        nightBtn = button("Night vision…", gray);
        nightBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showNightDialog();
            }
        });
        TextView presetsBtn = button("Positions…", gray);
        presetsBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPresets();
            }
        });

        LinearLayout row1 = row(), row2 = row(), row3 = row();
        row1.addView(muteBtn, weight());
        row1.addView(talkBtn, weight());
        row2.addView(nightBtn, weight());
        row2.addView(presetsBtn, weight());
        TextView settingsBtn = button("Settings", gray);
        settingsBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        TextView stopBtn = button("Stop", red);
        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startService(new Intent(MainActivity.this, StreamService.class).setAction(StreamService.ACTION_STOP));
                finish();
            }
        });
        row3.addView(settingsBtn, weight());
        row3.addView(stopBtn, weight());
        actions.addView(row1);
        actions.addView(row2);
        actions.addView(row3);
        controls.addView(actions, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // right: d-pad
        GridLayout pad = new GridLayout(this);
        pad.setColumnCount(3);
        pad.setRowCount(3);
        int sz = dp(54);
        addPad(pad, null, 0, 0, sz);
        addPad(pad, "▲", 0, 1, sz).setOnTouchListener(ptz(0, 1));
        addPad(pad, null, 0, 2, sz);
        addPad(pad, "◀", 1, 0, sz).setOnTouchListener(ptz(-1, 0));
        TextView home = addPad(pad, "⌂", 1, 1, sz);
        home.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null) service.gotoPreset(null);
            }
        });
        addPad(pad, "▶", 1, 2, sz).setOnTouchListener(ptz(1, 0));
        addPad(pad, null, 2, 0, sz);
        addPad(pad, "▼", 2, 1, sz).setOnTouchListener(ptz(0, -1));
        addPad(pad, null, 2, 2, sz);
        LinearLayout.LayoutParams padLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        padLp.leftMargin = dp(8);
        controls.addView(pad, padLp);

        root.addView(controls, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        return r;
    }

    private LinearLayout.LayoutParams weight() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(50), 1f);
        p.setMargins(dp(4), dp(4), dp(4), dp(4));
        return p;
    }

    private TextView addPad(GridLayout g, String label, int r, int c, int sz) {
        TextView v;
        if (label == null) {
            v = new TextView(this);
        } else {
            v = button(label, Color.rgb(70, 74, 88));
            v.setTextSize(20);
        }
        GridLayout.LayoutParams p = new GridLayout.LayoutParams(GridLayout.spec(r), GridLayout.spec(c));
        p.width = sz;
        p.height = sz;
        p.setMargins(dp(2), dp(2), dp(2), dp(2));
        g.addView(v, p);
        return v;
    }

    private View.OnTouchListener ptz(final float x, final float y) {
        return new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (service == null) return true;
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    v.setPressed(true);
                    service.ptzMove(x, y);
                } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    v.setPressed(false);
                    service.ptzStop();
                }
                return true;
            }
        };
    }

    /* ---------------- pinch-to-zoom / pan ---------------- */

    private void setupZoomGestures() {
        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                zoomAround(zoom * d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(MotionEvent e) {
                controls.setVisibility(controls.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
                return true;
            }

            @Override
            public boolean onDoubleTap(MotionEvent e) {
                if (zoom > 1.01f) resetZoom();
                else zoomAround(DOUBLE_TAP_ZOOM, e.getX(), e.getY());
                return true;
            }

            @Override
            public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                if (zoom <= 1.01f || scaleDetector.isInProgress()) return false;
                panX -= dx;
                panY -= dy;
                applyZoom();
                return true;
            }
        });
        videoBox.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                scaleDetector.onTouchEvent(e);
                gestureDetector.onTouchEvent(e);
                return true;
            }
        });
    }

    /** Zoom to newZoom keeping the point under (fx, fy) (videoBox coordinates) fixed. */
    private void zoomAround(float newZoom, float fx, float fy) {
        newZoom = Math.max(1f, Math.min(MAX_ZOOM, newZoom));
        float cx = fx - videoBox.getWidth() / 2f, cy = fy - videoBox.getHeight() / 2f;
        float k = newZoom / zoom;
        panX = cx - (cx - panX) * k;
        panY = cy - (cy - panY) * k;
        zoom = newZoom;
        applyZoom();
    }

    private void resetZoom() {
        zoom = 1f;
        panX = panY = 0f;
        applyZoom();
    }

    /** Clamp pan so the zoomed video always covers the area it can, then apply. */
    private void applyZoom() {
        float sw = surfaceView.getWidth() * zoom, sh = surfaceView.getHeight() * zoom;
        float maxX = Math.max(0f, (sw - videoBox.getWidth()) / 2f);
        float maxY = Math.max(0f, (sh - videoBox.getHeight()) / 2f);
        panX = Math.max(-maxX, Math.min(maxX, panX));
        panY = Math.max(-maxY, Math.min(maxY, panY));
        surfaceView.setScaleX(zoom);
        surfaceView.setScaleY(zoom);
        surfaceView.setTranslationX(panX);
        surfaceView.setTranslationY(panY);
    }

    private void fitVideo() {
        int bw = videoBox.getWidth(), bh = videoBox.getHeight();
        if (bw == 0 || bh == 0 || videoW == 0 || videoH == 0) return;
        int w = bw, h = bw * videoH / videoW;
        if (h > bh) { h = bh; w = bh * videoW / videoH; }
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (p.width != w || p.height != h) {
            p.width = w;
            p.height = h;
            p.gravity = Gravity.CENTER;
            surfaceView.setLayoutParams(p);
            surfaceView.post(new Runnable() { public void run() { applyZoom(); } });
        }
    }

    private void showNightDialog() {
        if (service == null) return;
        final String[] labels = {"Auto (switch by light level)", "Night — infrared (black & white)", "Day — colour (IR off)"};
        final String[] modes = {"AUTO", "OFF", "ON"};
        new AlertDialog.Builder(this)
                .setTitle("Night vision")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (service == null) return;
                        service.setNightMode(modes[which], new StreamService.ResultCallback<String>() {
                            @Override
                            public void onResult(String mode, String error) {
                                if (error != null) toast("Night vision: " + error);
                                else { toast("Night vision set"); updateNightLabel(mode); }
                            }
                        });
                    }
                }).show();
    }

    private void updateNightLabel(String mode) {
        if (mode == null) return;
        String l = "AUTO".equals(mode) ? "Auto" : "OFF".equals(mode) ? "IR" : "ON".equals(mode) ? "Colour" : mode;
        nightBtn.setText("Night: " + l);
    }

    private void showPresets() {
        if (service == null) return;
        toast("Loading positions…");
        service.getPresets(new StreamService.ResultCallback<List<Onvif.Preset>>() {
            @Override
            public void onResult(final List<Onvif.Preset> presets, String error) {
                if (error != null) { toast("Positions: " + error); return; }
                final String[] items = new String[presets.size() + 1];
                items[0] = "Home position";
                for (int i = 0; i < presets.size(); i++) items[i + 1] = presets.get(i).toString();
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Go to position")
                        .setItems(items, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                if (service == null) return;
                                service.gotoPreset(which == 0 ? null : presets.get(which - 1).token);
                            }
                        }).show();
            }
        });
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            toast("Microphone allowed — hold the button to talk");
        } else {
            toast("Microphone permission is needed to talk");
        }
    }

    /* ---------------- TextureView surface ---------------- */

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
        pendingSurface = new Surface(st);
        surfaceReady = true;
        if (service != null) service.setSurface(pendingSurface);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        surfaceReady = false;
        if (service != null) service.setSurface(null);
        pendingSurface = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture st) {
    }

    /* ---------------- StreamService.Listener ---------------- */

    @Override
    public void onStatus(String text, boolean live) {
        statusText.setText((live ? "● " : "○ ") + text);
        statusText.setTextColor(live ? Color.rgb(150, 240, 160) : Color.rgb(255, 200, 120));
        if (live && service != null) {
            service.getNightMode(new StreamService.ResultCallback<String>() {
                @Override
                public void onResult(String mode, String error) {
                    updateNightLabel(mode);
                }
            });
        }
    }

    @Override
    public void onLevel(float l) {
        level.setProgress((int) (l * 100));
    }

    @Override
    public void onVideoSize(int w, int h) {
        videoW = w;
        videoH = h;
        fitVideo();
    }

    @Override
    public void onTalkState(boolean active, String error) {
        talkBtn.setText(active ? "Talking… (release)" : talkLabel());
        if (error == null) return;
        boolean noBackchannel = error.contains("talk-back") || error.contains("refused two-way");
        if (!noBackchannel) { toast("Talk: " + error); return; }
        Config.setTalkViaEwelink(this, true);
        talkBtn.setText(talkLabel());
        new AlertDialog.Builder(this)
                .setTitle("Talk uses eWeLink on this camera")
                .setMessage("This camera's firmware only offers two-way audio through its own eWeLink app, "
                        + "not over ONVIF. From now on the Talk button opens eWeLink. BabyCam mutes itself "
                        + "while you're there (to avoid echo) and unmutes when you come back.\n\n"
                        + "If a future firmware adds ONVIF talk-back, run Settings → Test & auto-detect and "
                        + "the button switches back to built-in talk.")
                .setPositiveButton("Open eWeLink", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) { openEwelink(); }
                })
                .setNegativeButton("OK", null)
                .show();
    }

    private String talkLabel() {
        return Config.load(this).talkViaEwelink ? "Talk (eWeLink)" : "Hold to talk";
    }

    private static final String EWELINK_PKG = "com.coolkit";
    private boolean autoMutedForEwelink;

    private void openEwelink() {
        Intent i = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(EWELINK_PKG)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            if (service != null && !service.isMuted()) {
                service.setMuted(true);
                autoMutedForEwelink = true;
                getSharedPreferences("babycam", MODE_PRIVATE).edit().putBoolean("autoMuted", true).apply();
            }
            startActivity(i);
            toast("Talk in eWeLink — BabyCam is muted until you come back");
        } catch (android.content.ActivityNotFoundException ex) {
            if (autoMutedForEwelink && service != null) service.setMuted(false);
            autoMutedForEwelink = false;
            getSharedPreferences("babycam", MODE_PRIVATE).edit().putBoolean("autoMuted", false).apply();
            toast("eWeLink app is not installed on this phone");
        }
    }

    @Override
    public void onMuteChanged(boolean muted) {
        muteBtn.setText(muted ? "Sound: OFF" : "Sound: ON");
    }
}
