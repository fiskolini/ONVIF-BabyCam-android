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
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.IBinder;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Main screen. Focus view: one camera large, with a chip strip on top to switch
 * camera (or swipe the video). Grid view: every camera at once, each with its own
 * mute button. Sound of all cameras plays in both views.
 */
public class MainActivity extends Activity implements StreamService.Listener {

    private static final int MAX = Config.MAX_CAMERAS;
    private static final String PREFS = "babycam";

    private StreamService service;
    private boolean bound;
    private boolean openedSettings;

    // per-camera state, mirrored from the service
    private int camCount = 0;
    private int selected = 0;
    private boolean gridMode;
    private final String[] names = new String[MAX];
    private final String[] status = new String[MAX];
    private final boolean[] live = new boolean[MAX];
    private final boolean[] muted = new boolean[MAX];
    private final float[] level = new float[MAX];
    private final int[] videoW = {16, 16, 16, 16}, videoH = {9, 9, 9, 9};
    private final String[] nightMode = new String[MAX];
    private boolean allMuted;
    private int talkingCam = -1;

    // one TextureView per camera; moved between the focus box and the grid cells
    private final TextureView[] textures = new TextureView[MAX];
    private final Surface[] surfaces = new Surface[MAX];

    // pinch-to-zoom state (view transform on the focused TextureView)
    private static final float MAX_ZOOM = 6f, DOUBLE_TAP_ZOOM = 2.5f;
    private float zoom = 1f, panX = 0f, panY = 0f;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector gestureDetector;

    // views
    private LinearLayout chipBar;
    private final List<Ui.CameraChip> chips = new ArrayList<Ui.CameraChip>();
    private Ui.CameraChip gridChip;
    private FrameLayout content;
    private LinearLayout focusPane, gridPane, gridRows, dots, controls;
    private FrameLayout videoBox, padBox;
    private ScrollView sideScroll; // holds the controls in landscape
    private Ui.DPad pad;
    private boolean landscape, controlsShown = true;
    private TextView statusText;
    private ProgressBar levelBar;
    private Ui.Tile muteTile, talkTile, nightTile, stopTile, allSoundTile, gridStopTile;
    private final GridCell[] cells = new GridCell[MAX];

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((StreamService.LocalBinder) binder).get();
            service.setListener(MainActivity.this);
            if (prefs().getBoolean("autoMuted", false)) {
                prefs().edit().putBoolean("autoMuted", false).apply();
                autoMutedForEwelink = false;
                service.setAllMuted(false);
            }
            pushSurfaces();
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
        selected = prefs().getInt("selectedCam", 0);
        gridMode = prefs().getBoolean("gridMode", false);
        buildUi();
        loadCamerasFromConfig();
    }

    @Override
    protected void onStart() {
        super.onStart();
        loadCamerasFromConfig();
        if (!Config.isConfigured(this)) {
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
            for (int i = 0; i < MAX; i++) service.setSurface(i, null);
            service.stopTalk();
        }
        if (bound) {
            unbindService(conn);
            bound = false;
        }
        service = null;
        prefs().edit().putInt("selectedCam", selected).putBoolean("gridMode", gridMode).apply();
        super.onStop();
    }

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    /** Fills names and the chip strip from settings, before the service answers. */
    private void loadCamerasFromConfig() {
        List<Config> cfgs = Config.loadAll(this);
        for (int i = 0; i < cfgs.size(); i++) {
            names[i] = cfgs.get(i).displayName(i);
            muted[i] = cfgs.get(i).muted;
        }
        setCameraCount(cfgs.size());
    }

    /* ---------------- UI ---------------- */

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        // camera switcher strip (hidden with one camera)
        chipBar = new LinearLayout(this);
        chipBar.setOrientation(LinearLayout.HORIZONTAL);
        chipBar.setPadding(dp(8), dp(8), dp(8), dp(4));
        root.addView(chipBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        buildFocusPane();
        buildGridPane();
        content.addView(focusPane, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        content.addView(gridPane, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private void buildFocusPane() {
        focusPane = new LinearLayout(this);
        focusPane.setOrientation(LinearLayout.VERTICAL);

        // video area: 16:9 in portrait, all the space beside the controls in landscape
        videoBox = new FrameLayout(this) {
            @Override
            protected void onMeasure(int wSpec, int hSpec) {
                if (landscape) {
                    super.onMeasure(wSpec, hSpec);
                    return;
                }
                int w = MeasureSpec.getSize(wSpec);
                super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(w * 9 / 16, MeasureSpec.EXACTLY));
            }
        };
        videoBox.setBackgroundColor(Color.BLACK);
        videoBox.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l == or - ol && b - t == ob - ot) return;
                // posted: layout requests made during a layout pass can get lost
                videoBox.post(new Runnable() {
                    @Override
                    public void run() {
                        fitFocusVideo();
                        applyZoom();
                    }
                });
            }
        });
        setupGestures();

        statusText = new TextView(this);
        statusText.setTextColor(Ui.TEXT);
        statusText.setTextSize(13);
        statusText.setPadding(dp(10), dp(5), dp(12), dp(5));
        statusText.setBackground(pill(Color.argb(190, 11, 13, 18)));
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        slp.setMargins(dp(10), dp(10), 0, 0);
        videoBox.addView(statusText, slp);

        levelBar = levelBar();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(5), Gravity.BOTTOM);
        lp.setMargins(dp(12), 0, dp(12), dp(8));
        videoBox.addView(levelBar, lp);
        focusPane.addView(videoBox);

        // page dots: which camera of how many
        dots = new LinearLayout(this);
        dots.setGravity(Gravity.CENTER);
        dots.setPadding(0, dp(6), 0, 0);
        focusPane.addView(dots, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)));

        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(10), dp(6), dp(10), dp(10));

        muteTile = new Ui.Tile(this, Ui.Icon.SPEAKER, "Sound on");
        muteTile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null) service.setMuted(selected, !muted[selected]);
            }
        });
        talkTile = new Ui.Tile(this, Ui.Icon.MIC, "Hold to talk");
        talkTile.setOnTouchListener(talkTouch());
        nightTile = new Ui.Tile(this, Ui.Icon.MOON, "Night");
        nightTile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showNightDialog();
            }
        });
        Ui.Tile presetsTile = new Ui.Tile(this, Ui.Icon.BOOKMARK, "Positions");
        presetsTile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPresets();
            }
        });
        Ui.Tile settingsTile = settingsTile();
        stopTile = stopTile();

        controls.addView(tileRow(muteTile, talkTile, nightTile));
        controls.addView(tileRow(presetsTile, settingsTile, stopTile));

        pad = new Ui.DPad(this);
        pad.setListener(new Ui.PadListener() {
            @Override
            public void onMove(int dx, int dy, boolean pressed) {
                if (service == null) return;
                if (pressed) service.ptzMove(selected, dx, dy);
                else service.ptzStop(selected);
            }

            @Override
            public void onHome() {
                if (service != null) service.gotoPreset(selected, null);
            }
        });
        padBox = new FrameLayout(this);
        padBox.addView(pad, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        sideScroll = new ScrollView(this);
        focusPane.addView(sideScroll);
        applyOrientation(getResources().getConfiguration());
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        applyOrientation(c);
    }

    /**
     * Portrait: video on top, controls below. Landscape: video on the left, controls in a
     * scrolling column on the right, D-pad first so it is reachable without scrolling.
     */
    private void applyOrientation(Configuration c) {
        landscape = c.orientation == Configuration.ORIENTATION_LANDSCAPE;
        final int match = ViewGroup.LayoutParams.MATCH_PARENT, wrap = ViewGroup.LayoutParams.WRAP_CONTENT;
        detach(controls);
        detach(padBox);
        focusPane.setOrientation(landscape ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        LinearLayout.LayoutParams plp;
        if (landscape) {
            pad.setMaxSize(dp(190));
            plp = new LinearLayout.LayoutParams(match, wrap);
            plp.bottomMargin = dp(8);
            controls.addView(padBox, 0, plp);
            videoBox.setLayoutParams(new LinearLayout.LayoutParams(0, match, 1f));
            int side = Math.min(dp(300), dp(c.screenWidthDp * 0.42f));
            sideScroll.setLayoutParams(new LinearLayout.LayoutParams(side, match));
            sideScroll.addView(controls, new FrameLayout.LayoutParams(match, wrap));
            sideScroll.scrollTo(0, 0);
        } else {
            pad.setMaxSize(dp(260));
            plp = new LinearLayout.LayoutParams(match, 0, 1f);
            plp.topMargin = dp(16);
            controls.addView(padBox, plp);
            videoBox.setLayoutParams(new LinearLayout.LayoutParams(match, wrap));
            focusPane.addView(controls, new LinearLayout.LayoutParams(match, 0, 1f));
        }
        showControls(controlsShown);
        rebuildDots();
    }

    private void showControls(boolean show) {
        controlsShown = show;
        controls.setVisibility(show ? View.VISIBLE : View.GONE);
        sideScroll.setVisibility(show && landscape ? View.VISIBLE : View.GONE);
    }

    private void buildGridPane() {
        gridPane = new LinearLayout(this);
        gridPane.setOrientation(LinearLayout.VERTICAL);
        gridPane.setPadding(dp(6), dp(2), dp(6), dp(10));

        gridRows = new LinearLayout(this);
        gridRows.setOrientation(LinearLayout.VERTICAL);
        gridPane.addView(gridRows, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        for (int i = 0; i < MAX; i++) cells[i] = new GridCell(i);

        View spacer = new View(this);
        gridPane.addView(spacer, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        allSoundTile = new Ui.Tile(this, Ui.Icon.SPEAKER, "All sound on");
        allSoundTile.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service != null) service.setAllMuted(!allMuted);
            }
        });
        gridStopTile = stopTile();
        LinearLayout row = tileRow(allSoundTile, settingsTile(), gridStopTile);
        row.setPadding(dp(4), 0, dp(4), 0);
        gridPane.addView(row);
    }

    private Ui.Tile settingsTile() {
        Ui.Tile t = new Ui.Tile(this, Ui.Icon.GEAR, "Settings");
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        return t;
    }

    private Ui.Tile stopTile() {
        Ui.Tile t = new Ui.Tile(this, Ui.Icon.POWER, "Stop");
        t.setIconColor(Ui.RED);
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startService(new Intent(MainActivity.this, StreamService.class).setAction(StreamService.ACTION_STOP));
                finish();
            }
        });
        return t;
    }

    private LinearLayout tileRow(View a, View b, View c) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        for (View v : new View[]{a, b, c}) {
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(76), 1f);
            p.setMargins(dp(4), dp(4), dp(4), dp(4));
            r.addView(v, p);
        }
        return r;
    }

    private GradientDrawable pill(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(16));
        return d;
    }

    private ProgressBar levelBar() {
        ProgressBar p = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        p.setMax(100);
        p.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.GREEN));
        p.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        return p;
    }

    /* ---------------- cameras: chips, dots, textures ---------------- */

    private void setCameraCount(int n) {
        n = Math.max(0, Math.min(MAX, n));
        boolean changed = n != camCount;
        camCount = n;
        for (int i = n; i < MAX; i++) {
            names[i] = null;
            status[i] = null;
            live[i] = false;
            level[i] = 0;
            nightMode[i] = null;
        }
        if (selected >= n) selected = Math.max(0, n - 1);
        if (n <= 1) gridMode = false;
        for (int i = 0; i < n; i++) {
            if (names[i] == null) names[i] = "Camera " + (i + 1);
            if (status[i] == null) status[i] = "Connecting…";
            if (textures[i] == null) textures[i] = newTexture(i);
        }
        rebuildChips();
        rebuildDots();
        if (changed || gridRows.getChildCount() == 0) rebuildGrid();
        showMode();
    }

    private void rebuildChips() {
        chipBar.removeAllViews();
        chips.clear();
        chipBar.setVisibility(camCount > 1 ? View.VISIBLE : View.GONE);
        if (camCount <= 1) return;
        for (int i = 0; i < camCount; i++) {
            final int cam = i;
            Ui.CameraChip chip = new Ui.CameraChip(this, names[i], null);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    select(cam, false);
                }
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            p.rightMargin = dp(6);
            chipBar.addView(chip, p);
            chips.add(chip);
        }
        gridChip = new Ui.CameraChip(this, null, Ui.Icon.GRID);
        gridChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setGridMode(!gridMode);
            }
        });
        chipBar.addView(gridChip, new LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.MATCH_PARENT));
        refreshChips();
    }

    private void refreshChips() {
        for (int i = 0; i < chips.size(); i++) {
            Ui.CameraChip c = chips.get(i);
            c.setName(names[i]);
            c.setChipSelected(!gridMode && i == selected);
            c.setLive(live[i] || status[i] == null || status[i].startsWith("Connecting"));
            c.setMuted(muted[i] || allMuted);
            c.setLevel(level[i]);
        }
        if (gridChip != null) gridChip.setChipSelected(gridMode);
    }

    private void rebuildDots() {
        dots.removeAllViews();
        dots.setVisibility(camCount > 1 && !landscape ? View.VISIBLE : View.GONE);
        for (int i = 0; i < camCount; i++) {
            View d = new View(this);
            boolean on = i == selected;
            d.setBackground(pill(on ? Ui.ACCENT : Ui.TILE_PRESSED));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(on ? 16 : 5), dp(5));
            p.setMargins(dp(3), 0, dp(3), 0);
            dots.addView(d, p);
        }
    }

    private TextureView newTexture(final int cam) {
        TextureView t = new TextureView(this);
        t.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                surfaces[cam] = new Surface(st);
                if (service != null) service.setSurface(cam, surfaces[cam]);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (service != null) service.setSurface(cam, null);
                if (surfaces[cam] != null) surfaces[cam].release();
                surfaces[cam] = null;
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
        return t;
    }

    /** Hands the service the surfaces of the cameras that are on screen now. */
    private void pushSurfaces() {
        if (service == null) return;
        for (int i = 0; i < MAX; i++) {
            boolean onScreen = i < camCount && textures[i] != null && textures[i].getParent() != null;
            service.setSurface(i, onScreen ? surfaces[i] : null);
        }
    }

    private static void detach(View v) {
        ViewParent p = v.getParent();
        if (p instanceof ViewGroup) ((ViewGroup) p).removeView(v);
    }

    /** Puts every TextureView where the current mode wants it; the rest are detached (no decoding). */
    private void showMode() {
        if (gridMode && camCount > 1) {
            focusPane.setVisibility(View.GONE);
            gridPane.setVisibility(View.VISIBLE);
            for (int i = 0; i < MAX; i++) {
                if (textures[i] == null) continue;
                if (i < camCount) cells[i].attachVideo(textures[i]);
                else detach(textures[i]);
            }
        } else {
            gridPane.setVisibility(View.GONE);
            focusPane.setVisibility(View.VISIBLE);
            for (int i = 0; i < MAX; i++) {
                if (textures[i] == null) continue;
                if (i == selected && i < camCount) {
                    if (textures[i].getParent() != videoBox) {
                        detach(textures[i]);
                        resetZoomState(textures[i]);
                        videoBox.addView(textures[i], 0, new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
                    }
                } else {
                    detach(textures[i]);
                }
            }
            fitFocusVideo();
            refreshFocus();
        }
        refreshChips();
        pushSurfaces();
    }

    private void select(int cam, boolean fromSwipe) {
        if (cam < 0 || cam >= camCount) return;
        boolean wasGrid = gridMode;
        gridMode = false;
        if (cam == selected && !wasGrid) return;
        if (talkingCam >= 0 && service != null) service.stopTalk();
        selected = cam;
        rebuildDots();
        showMode();
        fetchNightMode();
    }

    private void setGridMode(boolean on) {
        if (talkingCam >= 0 && service != null) service.stopTalk();
        gridMode = on && camCount > 1;
        showMode();
    }

    @Override
    public void onBackPressed() {
        if (gridMode) setGridMode(false);
        else super.onBackPressed();
    }

    /* ---------------- focus view ---------------- */

    private void refreshFocus() {
        int i = selected;
        if (camCount == 0) return;
        String prefix = camCount > 1 ? names[i] + " · " : "";
        String s = status[i] != null ? status[i] : "";
        statusText.setText((live[i] ? "● " : "○ ") + prefix + s);
        statusText.setTextColor(live[i] ? Ui.TEXT : Ui.AMBER);
        levelBar.setProgress(muted[i] || allMuted ? 0 : (int) (level[i] * 100));
        boolean off = muted[i] || allMuted;
        muteTile.setIcon(off ? Ui.Icon.SPEAKER_OFF : Ui.Icon.SPEAKER);
        muteTile.setLabel(allMuted ? "All muted" : muted[i] ? "Sound off" : "Sound on");
        muteTile.setHighlight(off ? Ui.TILE_PRESSED : 0);
        if (talkingCam != i) talkTile.setLabel(talkLabel());
        updateNightLabel();
        stopTile.setLabel(camCount > 1 ? "Stop all" : "Stop");
    }

    private void setupGestures() {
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
                showControls(!controlsShown);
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

            @Override
            public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                // swipe left/right switches camera, when not zoomed in
                if (zoom > 1.01f || camCount < 2 || e1 == null || e2 == null) return false;
                float dx = e2.getX() - e1.getX(), dy = e2.getY() - e1.getY();
                if (Math.abs(dx) < dp(60) || Math.abs(dx) < Math.abs(dy) * 1.5f) return false;
                int next = (selected + (dx < 0 ? 1 : -1) + camCount) % camCount;
                select(next, true);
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

    private TextureView focusTexture() {
        return selected < camCount ? textures[selected] : null;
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

    private void resetZoomState(TextureView t) {
        zoom = 1f;
        panX = panY = 0f;
        t.setScaleX(1f);
        t.setScaleY(1f);
        t.setTranslationX(0f);
        t.setTranslationY(0f);
    }

    /** Clamp pan so the zoomed video always covers the area it can, then apply. */
    private void applyZoom() {
        TextureView t = focusTexture();
        if (t == null || t.getParent() != videoBox) return;
        float sw = t.getWidth() * zoom, sh = t.getHeight() * zoom;
        float maxX = Math.max(0f, (sw - videoBox.getWidth()) / 2f);
        float maxY = Math.max(0f, (sh - videoBox.getHeight()) / 2f);
        panX = Math.max(-maxX, Math.min(maxX, panX));
        panY = Math.max(-maxY, Math.min(maxY, panY));
        t.setScaleX(zoom);
        t.setScaleY(zoom);
        t.setTranslationX(panX);
        t.setTranslationY(panY);
    }

    private void fitFocusVideo() {
        final TextureView t = focusTexture();
        if (t == null || t.getParent() != videoBox) return;
        if (fit(videoBox, t, videoW[selected], videoH[selected])) {
            t.post(new Runnable() { public void run() { applyZoom(); } });
        }
    }

    /** Sizes a TextureView to the video's aspect ratio inside its box. True if it changed. */
    private static boolean fit(View box, TextureView t, int vw, int vh) {
        int bw = box.getWidth(), bh = box.getHeight();
        if (bw == 0 || bh == 0 || vw == 0 || vh == 0) return false;
        int w = bw, h = bw * vh / vw;
        if (h > bh) { h = bh; w = bh * vw / vh; }
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) t.getLayoutParams();
        if (p.width == w && p.height == h) return false;
        p.width = w;
        p.height = h;
        p.gravity = Gravity.CENTER;
        t.setLayoutParams(p);
        return true;
    }

    /* ---------------- grid view ---------------- */

    private void rebuildGrid() {
        gridRows.removeAllViews();
        int rows = camCount <= 2 ? camCount : 2;
        int cols = camCount <= 2 ? 1 : 2;
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < cols; c++) {
                int i = r * cols + c;
                if (i >= camCount) {
                    View empty = new View(this);
                    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    p.setMargins(dp(3), dp(3), dp(3), dp(3));
                    row.addView(empty, p);
                    continue;
                }
                detach(cells[i].root);
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                p.setMargins(dp(3), dp(3), dp(3), dp(3));
                row.addView(cells[i].root, p);
                cells[i].refresh();
            }
            gridRows.addView(row);
        }
    }

    /** One camera tile in the grid: video, name pill, mute button, sound meter. */
    private class GridCell {
        final int cam;
        final FrameLayout root, videoFrame;
        final TextView name, offline;
        final Ui.IconButton mute;
        final ProgressBar bar;

        GridCell(final int cam) {
            this.cam = cam;
            root = new FrameLayout(MainActivity.this) {
                @Override
                protected void onMeasure(int wSpec, int hSpec) {
                    int w = MeasureSpec.getSize(wSpec);
                    super.onMeasure(wSpec, MeasureSpec.makeMeasureSpec(w * 9 / 16, MeasureSpec.EXACTLY));
                }
            };
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.BLACK);
            bg.setCornerRadius(dp(10));
            root.setBackground(bg);
            root.setClipToOutline(true);
            root.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    select(cam, false);
                }
            });

            videoFrame = new FrameLayout(MainActivity.this);
            videoFrame.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    fitVideo();
                }
            });
            root.addView(videoFrame, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            offline = new TextView(MainActivity.this);
            offline.setTextColor(Ui.RED);
            offline.setTextSize(12);
            offline.setGravity(Gravity.CENTER);
            offline.setPadding(dp(8), 0, dp(8), 0);
            root.addView(offline, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

            name = new TextView(MainActivity.this);
            name.setTextColor(Ui.TEXT);
            name.setTextSize(12);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            name.setSingleLine(true);
            name.setPadding(dp(8), dp(3), dp(10), dp(3));
            name.setBackground(pill(Color.argb(190, 11, 13, 18)));
            FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
            nlp.setMargins(dp(6), dp(6), dp(40), 0);
            root.addView(name, nlp);

            mute = new Ui.IconButton(MainActivity.this, Ui.Icon.SPEAKER);
            mute.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (service != null) service.setMuted(cam, !muted[cam]);
                }
            });
            FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP | Gravity.END);
            mlp.setMargins(0, dp(4), dp(4), 0);
            root.addView(mute, mlp);

            bar = levelBar();
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM);
            blp.setMargins(dp(8), 0, dp(8), dp(6));
            root.addView(bar, blp);
        }

        void attachVideo(TextureView t) {
            if (t.getParent() == videoFrame) return;
            detach(t);
            t.setScaleX(1f);
            t.setScaleY(1f);
            t.setTranslationX(0f);
            t.setTranslationY(0f);
            videoFrame.addView(t, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
            fitVideo();
        }

        void fitVideo() {
            TextureView t = textures[cam];
            if (t != null && t.getParent() == videoFrame) fit(videoFrame, t, videoW[cam], videoH[cam]);
        }

        void refresh() {
            name.setText((live[cam] ? "● " : "○ ") + names[cam]);
            name.setTextColor(live[cam] ? Ui.TEXT : Ui.AMBER);
            boolean connecting = status[cam] == null || status[cam].startsWith("Connecting");
            offline.setText(live[cam] || connecting ? "" : status[cam]);
            boolean off = muted[cam] || allMuted;
            mute.setIcon(off ? Ui.Icon.SPEAKER_OFF : Ui.Icon.SPEAKER, off ? Ui.SUBTEXT : Ui.TEXT);
            bar.setProgress(off ? 0 : (int) (level[cam] * 100));
            GradientDrawable bg = (GradientDrawable) root.getBackground();
            bg.setStroke(level[cam] > 0.8f && !off ? dp(2) : 0, Ui.AMBER);
        }
    }

    private void refreshGrid() {
        allSoundTile.setIcon(allMuted ? Ui.Icon.SPEAKER_OFF : Ui.Icon.SPEAKER);
        allSoundTile.setLabel(allMuted ? "All muted" : "All sound on");
        allSoundTile.setHighlight(allMuted ? Ui.TILE_PRESSED : 0);
        gridStopTile.setLabel("Stop all");
        for (int i = 0; i < camCount; i++) cells[i].refresh();
    }

    /* ---------------- talk ---------------- */

    private View.OnTouchListener talkTouch() {
        return new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                int cam = selected;
                // keep the hold when the finger drifts, instead of scrolling the landscape controls
                if (e.getAction() == MotionEvent.ACTION_DOWN) v.getParent().requestDisallowInterceptTouchEvent(true);
                if (service != null && service.talkViaEwelink(cam)) {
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
                        talkTile.setLabel("Connecting…");
                        talkingCam = cam;
                        service.startTalk(cam);
                    }
                    v.setPressed(true);
                } else if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    if (service != null) service.stopTalk();
                    v.setPressed(false);
                }
                return true;
            }
        };
    }

    private String talkLabel() {
        return service != null && service.talkViaEwelink(selected) ? "Talk (eWeLink)" : "Hold to talk";
    }

    private static final String EWELINK_PKG = "com.coolkit";
    private boolean autoMutedForEwelink;

    private void openEwelink() {
        Intent i = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(EWELINK_PKG)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            if (service != null && !service.isAllMuted()) {
                service.setAllMuted(true);
                autoMutedForEwelink = true;
                prefs().edit().putBoolean("autoMuted", true).apply();
            }
            startActivity(i);
            toast("Talk in eWeLink — BabyCam is muted until you come back");
        } catch (android.content.ActivityNotFoundException ex) {
            if (autoMutedForEwelink && service != null) service.setAllMuted(false);
            autoMutedForEwelink = false;
            prefs().edit().putBoolean("autoMuted", false).apply();
            toast("eWeLink app is not installed on this phone");
        }
    }

    /* ---------------- night vision / positions ---------------- */

    private void showNightDialog() {
        if (service == null || camCount == 0) return;
        final int cam = selected;
        final String[] labels = {"Auto (switch by light level)", "Night — infrared (black & white)", "Day — colour (IR off)"};
        final String[] modes = {"AUTO", "OFF", "ON"};
        new AlertDialog.Builder(this)
                .setTitle("Night vision" + (camCount > 1 ? " · " + names[cam] : ""))
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (service == null) return;
                        service.setNightMode(cam, modes[which], new StreamService.ResultCallback<String>() {
                            @Override
                            public void onResult(String mode, String error) {
                                if (isFinishing() || isDestroyed()) return;
                                if (error != null) toast("Night vision: " + error);
                                else {
                                    toast("Night vision set");
                                    nightMode[cam] = mode;
                                    updateNightLabel();
                                }
                            }
                        });
                    }
                }).show();
    }

    private void fetchNightMode() {
        if (service == null || camCount == 0 || !live[selected]) return;
        final int cam = selected;
        service.getNightMode(cam, new StreamService.ResultCallback<String>() {
            @Override
            public void onResult(String mode, String error) {
                if (isFinishing() || isDestroyed()) return;
                if (mode != null) nightMode[cam] = mode;
                updateNightLabel();
            }
        });
    }

    private void updateNightLabel() {
        String mode = camCount > 0 ? nightMode[selected] : null;
        String l = mode == null ? null : "AUTO".equals(mode) ? "Auto" : "OFF".equals(mode) ? "IR" : "ON".equals(mode) ? "Colour" : mode;
        nightTile.setLabel(l == null ? "Night" : "Night · " + l);
    }

    private void showPresets() {
        if (service == null || camCount == 0) return;
        final int cam = selected;
        toast("Loading positions…");
        service.getPresets(cam, new StreamService.ResultCallback<List<Onvif.Preset>>() {
            @Override
            public void onResult(final List<Onvif.Preset> presets, String error) {
                if (isFinishing() || isDestroyed()) return;
                if (error != null) { toast("Positions: " + error); return; }
                final String[] items = new String[presets.size() + 1];
                items[0] = "Home position";
                for (int i = 0; i < presets.size(); i++) items[i + 1] = presets.get(i).toString();
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Go to position" + (camCount > 1 ? " · " + names[cam] : ""))
                        .setItems(items, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                if (service == null) return;
                                service.gotoPreset(cam, which == 0 ? null : presets.get(which - 1).token);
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

    /* ---------------- StreamService.Listener ---------------- */

    @Override
    public void onCamerasChanged() {
        if (service == null) return;
        int n = service.cameraCount();
        for (int i = 0; i < MAX; i++) nightMode[i] = null; // cameras may have changed order
        for (int i = 0; i < n; i++) {
            names[i] = service.cameraName(i);
            muted[i] = service.isMuted(i);
            status[i] = service.status(i);
            live[i] = service.isLive(i);
        }
        setCameraCount(n);
        refreshGrid();
        fetchNightMode();
    }

    @Override
    public void onStatus(int cam, String text, boolean isLive) {
        if (cam >= MAX) return;
        boolean becameLive = isLive && !live[cam];
        status[cam] = text;
        live[cam] = isLive;
        if (!isLive) level[cam] = 0;
        refreshChips();
        if (cam < camCount) cells[cam].refresh();
        if (cam == selected) {
            refreshFocus();
            if (becameLive) fetchNightMode();
        }
    }

    @Override
    public void onLevel(int cam, float l) {
        if (cam >= MAX) return;
        level[cam] = l;
        if (cam < chips.size()) chips.get(cam).setLevel(muted[cam] || allMuted ? 0 : l);
        if (gridMode && cam < camCount) cells[cam].refresh();
        if (cam == selected) levelBar.setProgress(muted[cam] || allMuted ? 0 : (int) (l * 100));
    }

    @Override
    public void onVideoSize(int cam, int w, int h) {
        if (cam >= MAX) return;
        videoW[cam] = w;
        videoH[cam] = h;
        if (cam == selected && !gridMode) fitFocusVideo();
        if (cam < camCount) cells[cam].fitVideo();
    }

    @Override
    public void onTalkState(int cam, boolean active, String error) {
        talkingCam = active ? cam : -1;
        if (cam == selected) talkTile.setLabel(active ? "Talking…" : talkLabel());
        talkTile.setHighlight(active ? Ui.GREEN : 0);
        if (error == null) return;
        boolean noBackchannel = error.contains("talk-back") || error.contains("refused two-way");
        if (!noBackchannel) { toast("Talk: " + error); return; }
        if (service != null) service.setTalkViaEwelink(cam, true);
        talkTile.setLabel(talkLabel());
        new AlertDialog.Builder(this)
                .setTitle("Talk uses eWeLink on this camera")
                .setMessage("This camera's firmware only offers two-way audio through its own eWeLink app, "
                        + "not over ONVIF. From now on the Talk button opens eWeLink for it. BabyCam mutes itself "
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

    @Override
    public void onMuteChanged(int cam, boolean m) {
        if (cam >= MAX) return;
        muted[cam] = m;
        refreshChips();
        if (cam < camCount) cells[cam].refresh();
        if (cam == selected) refreshFocus();
    }

    @Override
    public void onAllMutedChanged(boolean m) {
        allMuted = m;
        refreshChips();
        refreshGrid();
        refreshFocus();
    }
}
