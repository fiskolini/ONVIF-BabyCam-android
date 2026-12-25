package com.babycam;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/** Small hand-drawn UI kit: palette, vector icons, tile buttons and a round D-pad. */
public final class Ui {
    private Ui() {}

    /* ---------------- palette ---------------- */
    public static final int BG = Color.rgb(11, 13, 18);
    public static final int PANEL = Color.rgb(20, 23, 31);
    public static final int TILE = Color.rgb(32, 36, 48);
    public static final int TILE_PRESSED = Color.rgb(46, 52, 68);
    public static final int TEXT = Color.rgb(232, 234, 240);
    public static final int SUBTEXT = Color.rgb(150, 158, 178);
    public static final int ACCENT = Color.rgb(84, 132, 240);
    public static final int GREEN = Color.rgb(52, 190, 120);
    public static final int AMBER = Color.rgb(255, 196, 92);
    public static final int RED = Color.rgb(232, 88, 84);

    /* ---------------- icons ---------------- */
    public enum Icon { SPEAKER, SPEAKER_OFF, MIC, MOON, BOOKMARK, GEAR, POWER, HOME, CHEVRON, GRID }

    /** Draws an icon designed on a 24x24 grid into the square at (cx,cy) with the given size. */
    public static void drawIcon(Canvas c, Icon icon, float cx, float cy, float size, int color, float rotationDeg) {
        float s = size / 24f;
        c.save();
        c.translate(cx - size / 2f, cy - size / 2f);
        c.scale(s, s);
        if (rotationDeg != 0) c.rotate(rotationDeg, 12, 12);
        Paint st = new Paint(Paint.ANTI_ALIAS_FLAG);
        st.setStyle(Paint.Style.STROKE);
        st.setStrokeWidth(2f);
        st.setStrokeCap(Paint.Cap.ROUND);
        st.setStrokeJoin(Paint.Join.ROUND);
        st.setColor(color);
        Paint fl = new Paint(Paint.ANTI_ALIAS_FLAG);
        fl.setStyle(Paint.Style.FILL);
        fl.setColor(color);
        Path p = new Path();
        switch (icon) {
            case SPEAKER:
            case SPEAKER_OFF:
                p.moveTo(3, 9); p.lineTo(7, 9); p.lineTo(12, 5); p.lineTo(12, 19); p.lineTo(7, 15); p.lineTo(3, 15); p.close();
                c.drawPath(p, st);
                if (icon == Icon.SPEAKER) {
                    c.drawArc(new RectF(10, 8, 18, 16), -50, 100, false, st);
                    c.drawArc(new RectF(9, 4.5f, 22, 19.5f), -50, 100, false, st);
                } else {
                    c.drawLine(16, 9, 22, 15, st);
                    c.drawLine(22, 9, 16, 15, st);
                }
                break;
            case MIC:
                c.drawRoundRect(new RectF(9, 2.5f, 15, 14), 3, 3, st);
                c.drawArc(new RectF(5, 6, 19, 18), 0, 180, false, st);
                c.drawLine(12, 18, 12, 21.5f, st);
                c.drawLine(8.5f, 21.5f, 15.5f, 21.5f, st);
                break;
            case MOON:
                p.moveTo(20, 14.5f);
                p.cubicTo(18.6f, 15.3f, 17, 15.7f, 15.3f, 15.7f);
                p.cubicTo(10.4f, 15.7f, 6.5f, 11.8f, 6.5f, 6.9f);
                p.cubicTo(6.5f, 5.3f, 6.9f, 3.9f, 7.6f, 2.7f);
                p.cubicTo(4.2f, 4.1f, 2, 7.5f, 2, 11.3f);
                p.cubicTo(2, 16.6f, 6.3f, 21, 11.7f, 21);
                p.cubicTo(15.4f, 21, 18.6f, 18.4f, 20, 14.5f);
                p.close();
                c.drawPath(p, st);
                break;
            case BOOKMARK:
                p.moveTo(6, 3.5f); p.lineTo(18, 3.5f); p.lineTo(18, 21); p.lineTo(12, 16.5f); p.lineTo(6, 21); p.close();
                c.drawPath(p, st);
                break;
            case GEAR:
                c.drawCircle(12, 12, 3.2f, st);
                c.drawCircle(12, 12, 7, st);
                st.setStrokeWidth(3.4f);
                st.setStrokeCap(Paint.Cap.SQUARE);
                for (int i = 0; i < 8; i++) {
                    double a = Math.PI / 4 * i;
                    c.drawLine((float) (12 + 7 * Math.cos(a)), (float) (12 + 7 * Math.sin(a)),
                            (float) (12 + 9.2 * Math.cos(a)), (float) (12 + 9.2 * Math.sin(a)), st);
                }
                break;
            case POWER:
                c.drawArc(new RectF(4, 4.5f, 20, 20.5f), -55, 290, false, st);
                c.drawLine(12, 2.5f, 12, 11, st);
                break;
            case HOME:
                p.moveTo(4, 11); p.lineTo(12, 4); p.lineTo(20, 11);
                c.drawPath(p, st);
                p.reset();
                p.moveTo(6.5f, 9.5f); p.lineTo(6.5f, 20); p.lineTo(17.5f, 20); p.lineTo(17.5f, 9.5f);
                c.drawPath(p, st);
                c.drawRect(10.5f, 14.5f, 13.5f, 20, fl);
                break;
            case GRID:
                c.drawRoundRect(new RectF(3.5f, 3.5f, 10.5f, 10.5f), 1.5f, 1.5f, st);
                c.drawRoundRect(new RectF(13.5f, 3.5f, 20.5f, 10.5f), 1.5f, 1.5f, st);
                c.drawRoundRect(new RectF(3.5f, 13.5f, 10.5f, 20.5f), 1.5f, 1.5f, st);
                c.drawRoundRect(new RectF(13.5f, 13.5f, 20.5f, 20.5f), 1.5f, 1.5f, st);
                break;
            case CHEVRON: // points up
                st.setStrokeWidth(2.6f);
                p.moveTo(6, 15); p.lineTo(12, 9); p.lineTo(18, 15);
                c.drawPath(p, st);
                break;
        }
        c.restore();
    }

    /* ---------------- tile button ---------------- */

    /** Rounded tile with an icon on top and a label underneath. */
    public static class Tile extends View {
        private Icon icon;
        private String label;
        private int iconColor = TEXT;
        private int fill = TILE;
        private boolean highlighted;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;

        public Tile(Context c, Icon icon, String label) {
            super(c);
            this.icon = icon;
            this.label = label;
            density = c.getResources().getDisplayMetrics().density;
            text.setColor(TEXT);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(12.5f * density);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            setClickable(true);
        }

        public void setLabel(String l) { label = l; invalidate(); }

        public void setIcon(Icon i) { icon = i; invalidate(); }

        public void setIconColor(int c) { iconColor = c; invalidate(); }

        /** Filled with the given colour (e.g. while talking / muted), or normal when 0. */
        public void setHighlight(int color) {
            highlighted = color != 0;
            fill = highlighted ? color : TILE;
            invalidate();
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = 16 * density;
            int color = fill;
            if (isPressed()) color = highlighted ? blend(fill, Color.WHITE, 0.15f) : TILE_PRESSED;
            bg.setColor(color);
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, bg);
            float iconSize = Math.min(26 * density, h * 0.36f);
            float textH = text.getTextSize();
            float gap = 6 * density;
            float total = iconSize + gap + textH;
            float top = (h - total) / 2f;
            drawIcon(c, icon, w / 2f, top + iconSize / 2f, iconSize, highlighted ? Color.WHITE : iconColor, 0);
            String l = label;
            float maxW = w - 12 * density;
            if (text.measureText(l) > maxW) {
                while (l.length() > 1 && text.measureText(l + "…") > maxW) l = l.substring(0, l.length() - 1);
                l = l + "…";
            }
            text.setColor(highlighted ? Color.WHITE : TEXT);
            c.drawText(l, w / 2f, top + iconSize + gap + textH * 0.8f, text);
        }
    }

    static int blend(int a, int b, float t) {
        return Color.rgb((int) (Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                (int) (Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                (int) (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    /* ---------------- camera chip ---------------- */

    /**
     * One camera in the switcher strip: its name, a small sound meter, and red text when
     * it is offline. Selected = accent fill. With no name it shows only an icon (grid chip).
     */
    public static class CameraChip extends View {
        private String name;
        private Icon icon;
        private float level;
        private boolean selected, live = true, muted;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;

        public CameraChip(Context c, String name, Icon icon) {
            super(c);
            this.name = name;
            this.icon = icon;
            density = c.getResources().getDisplayMetrics().density;
            text.setTextSize(12f * density);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            setClickable(true);
        }

        public void setName(String n) { name = n; invalidate(); }

        public void setLevel(float l) {
            if (Math.abs(l - level) < 0.01f) return;
            level = l;
            invalidate();
        }

        public void setChipSelected(boolean s) { selected = s; invalidate(); }

        public void setLive(boolean l) { live = l; invalidate(); }

        public void setMuted(boolean m) { muted = m; invalidate(); }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = 10 * density, pad = 8 * density;
            int fill = selected ? ACCENT : TILE;
            if (isPressed()) fill = blend(fill, Color.WHITE, 0.12f);
            bg.setColor(fill);
            c.drawRoundRect(new RectF(0, 0, w, h), r, r, bg);
            if (name == null) {
                drawIcon(c, icon, w / 2f, h / 2f, Math.min(20 * density, h * 0.5f), TEXT, 0);
                return;
            }
            float iconSize = muted ? 12 * density : 0;
            String l = name;
            float maxW = w - 2 * pad - (iconSize > 0 ? iconSize + 4 * density : 0);
            if (text.measureText(l) > maxW) {
                while (l.length() > 1 && text.measureText(l + "…") > maxW) l = l.substring(0, l.length() - 1);
                l = l + "…";
            }
            text.setColor(live ? (selected ? Color.WHITE : TEXT) : RED);
            float ty = h * 0.44f;
            c.drawText(l, pad, ty, text);
            if (muted) drawIcon(c, Icon.SPEAKER_OFF, w - pad - iconSize / 2f, ty - iconSize * 0.35f, iconSize,
                    selected ? Color.WHITE : SUBTEXT, 0);
            float by = h * 0.68f, bh = 3 * density;
            if (!live) {
                text.setTextSize(10f * density);
                text.setColor(RED);
                c.drawText("offline", pad, by + bh * 1.5f, text);
                text.setTextSize(12f * density);
                return;
            }
            bar.setColor(selected ? Color.argb(80, 255, 255, 255) : Color.argb(40, 255, 255, 255));
            RectF track = new RectF(pad, by, w - pad, by + bh);
            c.drawRoundRect(track, bh, bh, bar);
            float lv = muted ? 0 : level;
            if (lv > 0.01f) {
                bar.setColor(selected ? Color.WHITE : (lv > 0.8f ? AMBER : GREEN));
                c.drawRoundRect(new RectF(pad, by, pad + (w - 2 * pad) * lv, by + bh), bh, bh, bar);
            }
        }
    }

    /* ---------------- small round icon button ---------------- */

    /** Round, translucent button with one icon, for drawing over video. */
    public static class IconButton extends View {
        private Icon icon;
        private int iconColor = TEXT;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);

        public IconButton(Context c, Icon icon) {
            super(c);
            this.icon = icon;
            setClickable(true);
        }

        public void setIcon(Icon i, int color) { icon = i; iconColor = color; invalidate(); }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight(), r = Math.min(w, h) / 2f;
            bg.setColor(isPressed() ? Color.argb(230, 46, 52, 68) : Color.argb(190, 11, 13, 18));
            c.drawCircle(w / 2f, h / 2f, r, bg);
            drawIcon(c, icon, w / 2f, h / 2f, r * 1.1f, iconColor, 0);
        }
    }

    /* ---------------- round D-pad ---------------- */

    public interface PadListener {
        /** dx/dy in {-1,0,1}; y up = +1. Called with pressed=true on touch down and false on release. */
        void onMove(int dx, int dy, boolean pressed);

        void onHome();
    }

    public static class DPad extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hi = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint center = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private PadListener listener;
        private int active = -1; // 0 up, 1 right, 2 down, 3 left, 4 home

        public DPad(Context c) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            ring.setColor(TILE);
            hi.setColor(TILE_PRESSED);
            center.setColor(PANEL);
        }

        private int maxSize = Integer.MAX_VALUE;

        public void setListener(PadListener l) { listener = l; }

        public void setMaxSize(int px) { maxSize = px; requestLayout(); }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
            int s = Math.min(w, h);
            if (MeasureSpec.getMode(hSpec) == MeasureSpec.UNSPECIFIED) s = w;
            if (MeasureSpec.getMode(wSpec) == MeasureSpec.UNSPECIFIED) s = h;
            s = Math.min(s, maxSize);
            setMeasuredDimension(s, s);
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight());
            float cx = getWidth() / 2f, cy = getHeight() / 2f, R = s / 2f - 2 * density, r = R * 0.38f;
            c.drawCircle(cx, cy, R, ring);
            if (active >= 0 && active < 4) {
                RectF o = new RectF(cx - R, cy - R, cx + R, cy + R);
                float start = new float[]{-135, -45, 45, 135}[active];
                c.drawArc(o, start, 90, true, hi);
            }
            // separators
            Paint sep = new Paint(Paint.ANTI_ALIAS_FLAG);
            sep.setColor(PANEL);
            sep.setStrokeWidth(2 * density);
            for (int i = 0; i < 4; i++) {
                double a = Math.PI / 4 + Math.PI / 2 * i;
                c.drawLine(cx + (float) (r * Math.cos(a)), cy + (float) (r * Math.sin(a)),
                        cx + (float) (R * Math.cos(a)), cy + (float) (R * Math.sin(a)), sep);
            }
            center.setColor(active == 4 ? TILE_PRESSED : PANEL);
            c.drawCircle(cx, cy, r, center);
            float off = (R + r) / 2f, icon = R * 0.34f;
            drawIcon(c, Icon.CHEVRON, cx, cy - off, icon, TEXT, 0);
            drawIcon(c, Icon.CHEVRON, cx + off, cy, icon, TEXT, 90);
            drawIcon(c, Icon.CHEVRON, cx, cy + off, icon, TEXT, 180);
            drawIcon(c, Icon.CHEVRON, cx - off, cy, icon, TEXT, 270);
            drawIcon(c, Icon.HOME, cx, cy, r * 0.9f, SUBTEXT, 0);
        }

        private int zoneAt(float x, float y) {
            float s = Math.min(getWidth(), getHeight());
            float dx = x - getWidth() / 2f, dy = y - getHeight() / 2f, R = s / 2f, r = R * 0.38f;
            double d = Math.sqrt(dx * dx + dy * dy);
            if (d > R * 1.1) return -1;
            if (d < r) return 4;
            if (Math.abs(dy) > Math.abs(dx)) return dy < 0 ? 0 : 2;
            return dx > 0 ? 1 : 3;
        }

        private static final int[][] DIR = {{0, 1}, {1, 0}, {0, -1}, {-1, 0}};

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    active = zoneAt(e.getX(), e.getY());
                    // a held arrow must not turn into a scroll of the controls around it
                    if (active >= 0) getParent().requestDisallowInterceptTouchEvent(true);
                    if (active >= 0 && active < 4 && listener != null) listener.onMove(DIR[active][0], DIR[active][1], true);
                    if (active >= 0) performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                    invalidate();
                    return active >= 0;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (active >= 0 && active < 4 && listener != null) listener.onMove(DIR[active][0], DIR[active][1], false);
                    if (active == 4 && e.getActionMasked() == MotionEvent.ACTION_UP && zoneAt(e.getX(), e.getY()) == 4
                            && listener != null) listener.onHome();
                    active = -1;
                    invalidate();
                    return true;
            }
            return true;
        }
    }
}
