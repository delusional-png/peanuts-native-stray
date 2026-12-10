package dev.nxnative.android;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import dev.peanuts.touch.ControlsDoc;
import dev.peanuts.touch.Defaults;
import dev.peanuts.touch.EditorModel;
import dev.peanuts.touch.LegacyLayout;

/**
 * The on-screen controls over the game's SurfaceView: a virtual Pro Controller drawn by the launcher and driven by the host. The view places each control from the
 * player's layout (ControlsDoc, pref "layout": one list of controls per screen shape, each with its centre, size and whether it is shown; a shape without one takes the
 * default, Defaults), hands the layout to the host (nxhost_touch_controls_set) and passes every touch on (nxhost_input_touch); the host decides what each touch
 * drives, a control (its buttons and sticks go to the game as the handheld controller, dm_input_set) or the game's touchscreen, so a touch on a control never reaches the
 * touchscreen. The view reads back what each control holds to draw it and to give a haptic tick on each press.
 * The small button at the top centre (faint, its touch area larger than its drawing) shows or hides the controls; holding it opens the in-game panel. Settings ›
 * Show / hide button (and the panel's controls rows) turns it off: the controls then always show (in Auto, while no gamepad is connected). They hide by themselves
 * while a gamepad is connected and come back when the last one goes.
 * The "On-screen controls" setting (Settings, the in-game panel; for every game): Auto (the default) draws nothing while a gamepad is connected, not even the show /
 * hide button or the panel's handle (Back or the gamepad's Home button opens the panel), and everything comes back when the last one goes; On keeps them with a gamepad
 * too; Off never draws them, and every touch is the game's touchscreen.
 */
final class TouchControls extends View {
    // DM_BTN_* of the D-pad (dm/host/dm_input.h, nn::hid::NpadButton order; ControlsDoc.PRESS has them all)
    private static final long LEFT = 1 << 12, UP = 1 << 13, RIGHT = 1 << 14, DOWN = 1 << 15;
    private static final int BUTTON = 0, STICK = 1, DPAD = 2, MAX = 24;   // input_map.h NXT_*, NXT_MAX
    private static final int SHAPE_ROUND = 0, SHAPE_SHOULDER = 1;

    private final boolean input;   // the host takes touches (nxhost_input_touch)
    private SharedPreferences prefs() { return Prefs.open(getContext(), "touch_controls"); }   // read again when the other process wrote it (Prefs.open)
    private boolean available;     // the host takes a layout (nxhost_touch_controls_set): the controls can be drawn
    private boolean shown = true, gamepad;
    private boolean button = true;   // the show / hide button is there (toggleButton): without it the controls are never hidden by it
    private int mode = MODE_AUTO;   // the "On-screen controls" setting (setMode)
    private float opacity, scale;
    private boolean haptics;

    // The layout in pixels, as the host has it (src: each one's index in the screen's list of controls)
    private int n;
    private final int[] kind = new int[MAX], stick = new int[MAX], shape = new int[MAX], src = new int[MAX];
    private final long[] buttons = new long[MAX];
    private final float[] cx = new float[MAX], cy = new float[MAX], r = new float[MAX];
    private final String[] label = new String[MAX];
    private float tx, ty, tr;      // the show / hide button
    private float picX, picY, picW = 1, picH = 1;   // the game's picture in the view, normalized

    // The player's layout, one per screen shape (prof: the view's size in steps of 40 units, so a foldable's two screens keep one each), and where the picture sits
    // in the free space (placeX, placeY: 0 left / top, 0.5 centred, 1 right / bottom; nxhost_picture_place, pref picture@<shape>)
    private String prof;
    private ControlsDoc doc = new ControlsDoc();
    private List<ControlsDoc.Control> list = new ArrayList<>();   // this screen's controls as drawn now
    private boolean placed;   // placed by the player (or moved over from the groups): kept where they are; the default is pushed apart where it overlaps
    private String source = "";   // for the log
    // A screen whose controls were moved in groups before each one was placed on its own (pref group<g>@<shape>, never deleted): drawn as it was, and written into
    // the layout as placed controls once the picture's place is known (pictureKnown: the game's picture settings came, so the side bars are what the player saw)
    private float[][] legacy;
    private boolean detach, pictureKnown;
    private float placeX = 0.5f, placeY = 0.5f;
    private boolean stretch;   // the replay stretches the picture over the whole view (DM_VK_STRETCH)
    private int pictureSize = PictureFit.SIZE_MAX;   // the picture's share of its fitted or stretched size (DM_VK_PICTURE_SIZE), %
    /** Stretch to screen and the picture size (GameActivity: from the game's environment at start, and the in-game panel's Picture rows while it runs, which send the
     *  host the same values): touches map to the rectangle the present draws (PictureFit.rect) */
    private float aspect = 16f / 9f;   // the picture's shape when fitted (DM_VK_PICTURE_ASPECT: 4:3 with Game settings › Aspect ratio 4:3)
    void setAspect(float a) { if (a > 0 && a != aspect) { aspect = a; layout(getWidth(), getHeight()); invalidate(); } }
    void setPicture(boolean on, int sizePct) {
        int sz = PictureFit.size(sizePct);
        boolean known = pictureKnown;
        pictureKnown = true;
        if (stretch == on && pictureSize == sz && (known || legacy == null)) return;
        stretch = on; pictureSize = sz;
        layout(getWidth(), getHeight()); invalidate();
    }
    // The layout editor (startEditLayout): touches move, size and hide the controls and move the picture instead of going to the host
    private boolean editing;
    private EditorModel editor;
    private static final int PICTURE = -2;
    private int dragI = -1, dragId = -1, pinchId = -1;   // dragI: a control (its index in the editor's list), PICTURE for the picture
    private boolean moved, sliding;
    private float downX, downY, startX, startY, lastX, lastY, pinchD0, pinchS0;
    private final RectF[] tool = new RectF[8];   // the editor's buttons along the top
    private static final String[] TOOL = {"Undo", "Grid", "Buttons", "Top", "Centre", "Bottom", "Reset", "Done"};
    private static final int T_UNDO = 0, T_GRID = 1, T_BUTTONS = 2, T_TOP = 3, T_RESET = 6, T_DONE = 7;
    private final RectF bar = new RectF(), slider = new RectF();   // the control bar of the control tapped (editor.selected)
    private final RectF[] barBtn = new RectF[6];
    private static final String[] BAR = {"−", "+", "Hide", "Reset", "Cancel", "OK"};
    private final DashPathEffect dash = new DashPathEffect(new float[] {6 * getResources().getDisplayMetrics().density, 4 * getResources().getDisplayMetrics().density}, 0);

    private final long[] pressed = new long[MAX], prev = new long[MAX];
    private final float[] sticks = new float[4];
    private int toggleId = -1;
    private boolean toggleLong;
    private final Runnable longPress = () -> { toggleLong = true; performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); settings(); };

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    TouchControls(Context c, boolean input) {
        super(c);
        this.input = input;
        opacity = prefs().getFloat("opacity", 0.6f);
        scale = prefs().getFloat("scale", 1f);
        haptics = prefs().getBoolean("haptics", true);
        shown = prefs().getBoolean("shown", true);
        line.setStyle(Paint.Style.STROKE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
        setHapticFeedbackEnabled(true);
    }


    private boolean pads, touchPlays;
    /** The controls can be drawn in this game (the host took their layout) */
    boolean available() { return available; }
    /** A gamepad connected (the controls hide) or the last one gone (they come back, unless the user hid them) */
    void setGamepad(boolean connected) { pads = connected; gamepadNow(); }
    /** The Players window gave the controls player 1 beside controllers (CtrlScreen): they stay shown in Auto while it holds */
    void setTouchPlays(boolean on) { touchPlays = on; gamepadNow(); }
    private void gamepadNow() {
        boolean connected = pads && !touchPlays;
        if (gamepad == connected) return;
        gamepad = connected;
        Native.note("on-screen controls " + (active() ? "shown" : "hidden") + (connected ? ": a gamepad is connected" : pads ? ": they are player 1 beside the gamepads" : ": no gamepad"));
        tell();
        apply();
    }

    private boolean active() { return visible() && (shown || !button) && (mode == MODE_ON || !gamepad); }

    static final int MODE_AUTO = 0, MODE_ON = 1, MODE_OFF = 2;
    static final String[] MODE_NAMES = {"Auto", "On", "Off"};
    /** The "On-screen controls" setting, kept for every game: Auto (hidden while a gamepad is connected), On or Off */
    static int mode(Context c) { int m = Prefs.open(c, "touch_controls").getInt("mode", MODE_AUTO); return m >= 0 && m < MODE_NAMES.length ? m : MODE_AUTO; }
    static void mode(Context c, int m) { Prefs.open(c, "touch_controls").edit().putInt("mode", m).commit(); }
    /** Settings › Show / hide button: the small button at the top centre that shows or hides the controls (on by default), for every game */
    static boolean toggleButton(Context c) { return Prefs.open(c, "touch_controls").getBoolean("button", true); }
    static void toggleButton(Context c, boolean on) { Prefs.open(c, "touch_controls").edit().putBoolean("button", on).commit(); }
    /** The in-game panel's switch: kept, and applied at once */
    void setToggleButton(boolean on) {
        toggleButton(getContext(), on);
        button = on;
        Native.note("on-screen controls: show / hide button " + (on ? "on" : "off"));
        apply();
    }

    /** Whether anything is drawn, the show / hide button included; onSwitch gets each change (GameActivity: the panel's handle) */
    private boolean visible() { return available && (mode == MODE_ON || mode == MODE_AUTO && !gamepad); }
    java.util.function.Consumer<Boolean> onSwitch;
    private boolean told = true;
    private void tell() { boolean v = mode == MODE_ON || mode == MODE_AUTO && !gamepad; if (v != told) { told = v; if (onSwitch != null) onSwitch.accept(v); } }

    void setMode(int m) {
        mode = m;
        Native.note("on-screen controls: " + MODE_NAMES[m] + " (" + (active() ? "shown" : "hidden") + ")");
        tell();
        apply();
    }

    private void apply() {
        if (input) Native.touchControlsEnable(active() && !editing);   // off: every touch in the picture is the game's touchscreen
        Arrays.fill(pressed, 0); Arrays.fill(prev, 0); Arrays.fill(sticks, 0);
        invalidate();
    }

    private void toggle() {
        shown = !shown;
        prefs().edit().putBoolean("shown", shown).commit();
        Native.note("on-screen controls " + (active() ? "shown" : "hidden") + " by the user");
        apply();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        layout(w, h);
    }

    // ---- Layout: each control where the player's layout (or the default) puts it, its radius in units of 1/135 inch × its size × the overall size ----
    private int add(int k, long b, int s, int sh, float x, float y, float rad, String lb) {
        if (n >= MAX) return -1;
        kind[n] = k; buttons[n] = b; stick[n] = s; shape[n] = sh; cx[n] = x; cy[n] = y; r[n] = rad; label[n] = lb;
        return n++;
    }

    /** Pixels per layout unit: 1/135 inch from the screen's physical dpi, which is a dp on the phone the layout was tuned on (Honor PNM-N49's outer screen, 405 dpi at
     *  density 3), so the controls keep their physical size whatever the display size setting; the dp when the screen reports a dpi far from its density */
    private float unit() {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float ppi = (dm.xdpi + dm.ydpi) / 2, u = ppi / 135f;
        return u > dm.density * 0.6f && u < dm.density * 1.6f ? u : dm.density;
    }

    /** Where the picture sits in the free space by default: the middle; in a portrait window (Settings › Screen rotation: Automatic) the top, so the controls have the free area below it */
    private float defY() { return getHeight() > getWidth() ? 0f : 0.5f; }

    private void layout(int w, int h) {
        if (w <= 0 || h <= 0) return;
        float dp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1, getResources().getDisplayMetrics()), u = unit();
        String key = Math.round(w / u / 40) + "x" + Math.round(h / u / 40);
        if (!key.equals(prof)) {   // a new screen shape (a fold, an unfold): its own layout; an open editor keeps what it has for the shape before and closes
            if (editor != null) {
                editor.okBar(); saveEdits();
                editing = false; editor = null; dragI = -1; dragId = -1; pinchId = -1; sliding = false;
                if (onEditEnd != null) onEditEnd.run();
            }
            prof = key; load();
        }
        float[] p = PictureFit.rect(w, h, placeX, placeY, stretch, pictureSize, aspect);
        picX = p[0]; picY = p[1]; picW = p[2]; picH = p[3];
        if (input) { Native.picturePlace(placeX, placeY); Native.touchLayout(w, h, picX, picY, picW, picH); }
        // On a short screen (under 340 units high) everything shrinks with it
        float fit = Math.min(1f, h / u / 340f), d = u * scale * fit, m = 14 * u;
        list = controls(w, h, u);
        float[][] at = ControlsDoc.place(list, w, h, d, !placed);
        n = 0;
        for (int i = 0; i < list.size(); i++) {
            ControlsDoc.Control c = list.get(i);
            if (at[2][i] <= 0) continue;   // hidden, or Home / Capture (not drawn yet)
            int k = ControlsDoc.STICK.equals(c.kind) ? STICK : ControlsDoc.DPAD.equals(c.kind) ? DPAD : BUTTON;
            int sh = c.id.equals("zl") || c.id.equals("l") || c.id.equals("zr") || c.id.equals("r") ? SHAPE_SHOULDER : SHAPE_ROUND;
            int j = add(k, c.bits(), c.id.equals("stick_r") ? 1 : 0, sh, at[0][i], at[1][i], at[2][i], label(c.id));
            if (j >= 0) src[j] = i;
        }
        tr = 10 * u; tx = w / 2f; ty = m + tr;   // small and faint (onDraw); its touch area is larger (onToggle)
        // The host's units: centres normalized to the view, radii in units of its height; a stick's grab ring is its own (input_map.c)
        float[] f = new float[n * 6];
        for (int i = 0; i < n; i++) {
            f[6 * i] = kind[i]; f[6 * i + 1] = buttons[i]; f[6 * i + 2] = stick[i];
            f[6 * i + 3] = cx[i] / w; f[6 * i + 4] = cy[i] / h; f[6 * i + 5] = r[i] / h;
        }
        int kept = input ? Native.touchControlsSet(f) : -1;
        boolean was = available;
        available = kept == n;
        if (!available && was != available) Native.note("on-screen controls: this host takes no layout (" + kept + "): not drawn");
        if (!editing) Native.note(String.format(java.util.Locale.ROOT, "on-screen controls: %d in a %dx%d view (%.1f dp high, %.2f px a unit, screen %s, %s), picture x %.3f y %.3f, size %.2f, opacity %.2f, %s",
                n, w, h, h / dp, u, prof, source, picX, picY, scale, opacity, active() ? "shown" : "hidden")
                + (stretch || pictureSize < PictureFit.SIZE_MAX ? ", picture " + (stretch ? "stretched" : "fitted") + " at " + pictureSize + " %" : ""));
        apply();
    }

    private static String label(String id) {
        switch (id) {
            case "minus": return "−";
            case "plus": return "+";
            case "stick_l": case "stick_r": case "dpad": return "";
            default: return id.toUpperCase(java.util.Locale.ROOT);
        }
    }

    /** A control's name in the editor's lists: its label, the sticks and the D-pad by name */
    private static String name(String id) {
        switch (id) {
            case "stick_l": return "Left stick";
            case "stick_r": return "Right stick";
            case "dpad": return "D-pad";
            default: return label(id);
        }
    }

    // ---- The player's layout, kept per screen shape ----
    /** This screen's controls: the editor's while it is open, the player's, a layout moved in groups before (moved over once the picture is known), or the default */
    private List<ControlsDoc.Control> controls(int w, int h, float u) {
        if (editor != null) { placed = true; return editor.controls(); }
        List<ControlsDoc.Control> cs = doc.screens.get(prof);
        if (cs != null) { placed = true; source = "placed by the player"; return cs; }
        if (legacy != null) {
            placed = true; source = "moved in groups";
            cs = LegacyLayout.controls(w, h, u, scale, picX, legacy, detach);
            if (pictureKnown && !unreadable) {   // a layout that cannot be read is never written over by itself
                saveScreen(cs);
                legacy = null;
                source = "moved over from its groups";
                Native.note("on-screen controls: screen " + prof + "'s layout moved over from its groups, each control kept where it was");
            }
            return cs;
        }
        placed = false; source = "the default";
        return Defaults.controls(w >= h, Defaults.band(h, u * scale * Math.min(1f, h / u / 340f)));
    }

    /** The saved layout could not be read the last time it was read: its text is kept in the pref "layout.bak" and nothing writes over it but the player's own edit */
    private boolean unreadable;

    private ControlsDoc readDoc() {
        String s = prefs().getString("layout", null);
        unreadable = false;
        if (s == null) return new ControlsDoc();
        try { return ControlsDoc.read(s); }
        catch (IllegalArgumentException e) {
            unreadable = true;
            String bak = prefs().getString("layout.bak", null);
            if (!s.equals(bak)) {   // a different unreadable text than the one kept: it is kept too, the one before moves to layout.bak2
                android.content.SharedPreferences.Editor ed = prefs().edit();
                if (bak != null) ed.putString("layout.bak2", bak);
                ed.putString("layout.bak", s).commit();   // the player's choices survive a downgrade or a bad control
            }
            Native.note("on-screen controls: the saved layout cannot be read (" + e.getMessage() + "): the default is used, the saved text is kept as layout.bak");
            return new ControlsDoc();
        }
    }

    /** This screen's controls into the layout, read again first so what another process kept for other screens stays */
    private void saveScreen(List<ControlsDoc.Control> cs) {
        ControlsDoc d = readDoc();
        d.screens.put(prof, ControlsDoc.copy(cs));
        prefs().edit().putString("layout", d.write()).commit();   // commit: the game process may end right after (Stop)
        doc = d;
    }

    private void load() {
        button = toggleButton(getContext());
        doc = readDoc();
        legacy = null;
        if (!doc.screens.containsKey(prof)) {   // the groups of the layout before: only a screen where one was moved or scaled is moved over
            float[][] g = new float[LegacyLayout.GROUPS][];
            for (int k = 0; k < LegacyLayout.GROUPS; k++) g[k] = LegacyLayout.group(prefs().getString("group" + k + "@" + prof, null));
            detach = Boolean.TRUE.equals(prefs().getAll().get("detach"));   // L3 / R3 apart from their sticks, as an earlier proposal kept it
            if (LegacyLayout.moved(g, detach)) legacy = g;
        }
        String[] v = prefs().getString("picture@" + prof, "0.5 " + defY()).split(" ");
        try { placeX = Float.parseFloat(v[0]); placeY = Float.parseFloat(v[1]); } catch (RuntimeException e) { placeX = 0.5f; placeY = defY(); }
    }

    private void savePicture() {
        prefs().edit().putString("picture@" + prof, placeX + " " + placeY).commit();   // commit: the game process may end right after (Stop)
    }

    private void relayout() { layout(getWidth(), getHeight()); }

    /** Where the picture sits vertically on this screen: 0 top, 0.5 centred, 1 bottom (the panel's Picture row); never scaled or cropped */
    float picturePosition() { return placeY; }
    void setPicturePosition(float y) {
        if (prof == null) return;   // not laid out yet
        placeY = Math.max(0, Math.min(1, y));
        relayout(); savePicture();
        Native.note(String.format(java.util.Locale.ROOT, "picture placed at y %.2f of the free space on screen %s", placeY, prof));
    }

    /** Run when the editor opens, before it draws: closes what opened it (the in-game panel sets it to its close) and hides what lies over the controls (Paused) */
    Runnable onEditStart;
    /** Run when the editor closes (Done): shows again what onEditStart hid */
    Runnable onEditEnd;

    boolean editing() { return editing; }

    /**
     * The layout editor: drag a control to move it (onto the grid when Grid is on), tap it for its bar (Size, Hide, Reset, Cancel, OK), put a second finger down
     * to resize it, drag the picture to move it into the black bars. Undo goes back step by step, Buttons shows or hides each control, Reset asks first. Each change
     * is kept for this screen shape at once
     */
    void startEditLayout() {
        if (editing || prof == null) return;
        if (onEditStart != null) onEditStart.run();
        // what is drawn now, so nothing jumps: the default's controls where it pushed them apart, every control kept inside the view
        List<ControlsDoc.Control> start = ControlsDoc.copy(list);
        int w = getWidth(), h = getHeight();
        for (int j = 0; j < n; j++) { start.get(src[j]).x = cx[j] / w; start.get(src[j]).y = cy[j] / h; }
        editor = new EditorModel(start, prefs().getBoolean("grid", true));
        editor.defaultBand = Defaults.band(getHeight(), unitSize());
        editing = true; shown = true; gamepad = false;
        Native.note("on-screen controls: the layout editor is open (screen " + prof + ", " + source + ")");
        relayout();
    }

    private void endEditLayout() {
        editor.okBar();
        saveEdits();
        Native.note("on-screen controls: layout kept for screen " + prof + (editor.changed() ? "" : " (unchanged)"));
        editing = false; editor = null; dragI = -1; dragId = -1; pinchId = -1; sliding = false;
        relayout();
        if (onEditEnd != null) onEditEnd.run();
    }

    /** The editor's controls into the layout, once anything was changed */
    private void saveEdits() { if (editor != null && editor.changed()) saveScreen(editor.controls()); }

    /** Pixels per layout unit at size 1, as layout() has it */
    private float unitSize() { float u = unit(); return u * scale * Math.min(1f, getHeight() / u / 340f); }

    private void resetLayout() {
        int w = getWidth(), h = getHeight();
        editor.okBar();
        editor.begin();
        editor.resetAll(w >= h);
        float[][] at = ControlsDoc.place(editor.controls(), w, h, unitSize(), true);   // where the default draws them, pushed apart as it is
        for (int i = 0; i < at[2].length; i++) if (at[2][i] > 0) { editor.get(i).x = at[0][i] / w; editor.get(i).y = at[1][i] / h; }
        placeX = 0.5f; placeY = defY();
        relayout(); savePicture(); saveEdits();
        Native.note("on-screen controls: screen " + prof + " reset to the default");
    }

    /** The picture's position on this screen (the in-game panel's Picture rows): Top / Centre / Bottom of the free space */
    void positionRows(Context ctx, LinearLayout box) {
        TextView t = new TextView(ctx);
        t.setText("Position (this screen)");
        android.widget.RadioGroup rg = new android.widget.RadioGroup(ctx);
        rg.setOrientation(LinearLayout.HORIZONTAL);
        String[] names = {"Top", "Centre", "Bottom"};
        float[] at = {0, 0.5f, 1};
        for (int i = 0; i < 3; i++) {
            android.widget.RadioButton b = new android.widget.RadioButton(ctx);
            b.setText(names[i]); b.setId(4100 + i);   // fixed: the panel is built again on each open and each look change (generateViewId would climb into the other rows' ids)
            rg.addView(b);
            if (Math.abs(placeY - at[i]) < 0.01f) b.setChecked(true);
            float y = at[i];
            b.setOnCheckedChangeListener((v, on) -> { if (on) setPicturePosition(y); });
        }
        box.addView(t); box.addView(rg);
    }

    // ---- The editor's touches ----
    private boolean editTouch(MotionEvent e) {
        int act = e.getActionMasked(), i = e.getActionIndex(), id = e.getPointerId(i);
        float x = e.getX(i), y = e.getY(i);
        int w = getWidth(), h = getHeight();
        switch (act) {
            case MotionEvent.ACTION_DOWN: {
                dragI = -1; moved = false; sliding = false; dragId = id; downX = lastX = x; downY = lastY = y;
                if (editor.barOpen() && bar.contains(x, y)) { moved = true; barTouch(x, y); return true; }   // moved: its lift is no tap beside the bar, which would close it
                if (!editor.barOpen()) for (int k = 0; k < tool.length; k++) if (tool[k] != null && tool[k].contains(x, y)) { toolTap(k); return true; }
                int j = EditorModel.hit(cx, cy, r, n, x, y, 10 * unit());
                if (j >= 0) { dragI = src[j]; startX = editor.get(dragI).x; startY = editor.get(dragI).y; }
                else if (x >= picX * w && x <= (picX + picW) * w && y >= picY * h && y <= (picY + picH) * h) dragI = PICTURE;
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (dragI >= 0 && pinchId < 0) {   // a second finger: the control's size
                    int j = e.findPointerIndex(dragId);
                    if (j < 0) return true;
                    pinchId = id; pinchD0 = (float) Math.hypot(x - e.getX(j), y - e.getY(j)); pinchS0 = editor.get(dragI).size;
                    if (!moved) { moved = true; editor.begin(); }
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                int j = e.findPointerIndex(dragId);
                if (j < 0) return true;
                float mx = e.getX(j), my = e.getY(j);
                if (sliding) { slide(mx); return true; }
                if (dragI == -1) return true;
                if (!moved) {   // a tap until the finger travels the system's touch slop
                    if (Math.hypot(mx - downX, my - downY) < ViewConfiguration.get(getContext()).getScaledTouchSlop()) return true;
                    moved = true;
                    if (dragI >= 0) editor.begin();
                }
                if (pinchId >= 0) {
                    int q = e.findPointerIndex(pinchId);
                    if (q >= 0 && pinchD0 > 0) editor.setSize(dragI, pinchS0 * (float) Math.hypot(mx - e.getX(q), my - e.getY(q)) / pinchD0);
                } else if (dragI >= 0) {
                    editor.moveTo(dragI, startX + (mx - downX) / w, startY + (my - downY) / h, w, h, GRID_DP * getResources().getDisplayMetrics().density);
                } else {
                    float fx = w * (1 - picW), fy = h * (1 - picH);
                    if (fx > 1) placeX = snap(placeX + (mx - lastX) / fx);
                    if (fy > 1) placeY = snap(placeY + (my - lastY) / fy);
                }
                lastX = mx; lastY = my;
                relayout();
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (id == pinchId) pinchId = -1;
                else if (id == dragId) editEnd(false);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                editEnd(act == MotionEvent.ACTION_UP);
                return true;
            default:
                return true;
        }
    }

    /** The editor's finger is up: a tap on a control opens its bar (a tap beside it closes an open one, keeping it), a drag is kept */
    private void editEnd(boolean up) {
        if (sliding) { sliding = false; saveEdits(); }
        else if (up && !moved && dragI >= 0) { editor.openBar(dragI); if (haptics) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); }
        else if (up && !moved && editor.barOpen()) { editor.okBar(); saveEdits(); }
        else if (moved && dragI == PICTURE) { placeX = snapEnd(placeX); placeY = snapEnd(placeY); relayout(); savePicture(); }
        else if (moved && dragI >= 0) saveEdits();
        dragI = -1; dragId = -1; pinchId = -1; moved = false;
        invalidate();
    }

    /** A touch on the control bar: its buttons, or the size slider (dragged until the finger is up) */
    private void barTouch(float x, float y) {
        int s = editor.selected();
        float pad = 8 * unit();
        if (x >= slider.left - pad && x <= slider.right + pad && y >= slider.top - pad && y <= slider.bottom + pad) { sliding = true; slide(x); return; }
        int k = -1;
        for (int b = 0; b < barBtn.length; b++) if (barBtn[b] != null && barBtn[b].contains(x, y)) k = b;
        if (k < 0) return;
        if (haptics) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        switch (k) {
            case 0: editor.setSize(s, editor.get(s).size - 0.1f); break;
            case 1: editor.setSize(s, editor.get(s).size + 0.1f); break;
            case 2: editor.setShown(s, false); editor.okBar(); break;
            case 3: editor.reset(s, getWidth() >= getHeight()); break;
            case 4: editor.cancelBar(); break;
            default: editor.okBar();
        }
        relayout(); saveEdits();
    }

    /** The size slider: 0.5× at its left end, 4.0× at its right */
    private void slide(float x) {
        float t = Math.max(0, Math.min(1, (x - slider.left) / Math.max(1, slider.width())));
        editor.setSize(editor.selected(), ControlsDoc.SIZE_MIN + t * (ControlsDoc.SIZE_MAX - ControlsDoc.SIZE_MIN));
        relayout();
    }

    /** The grid's step: a centre dragged with Grid on lands on a multiple of it */
    private static final float GRID_DP = 16;

    /** Buttons: every control with a switch, and Show all; one Undo step for what changes while it is open */
    private void buttonsDialog() {
        if (!(getContext() instanceof Activity)) return;
        List<Integer> at = new ArrayList<>();
        for (int i = 0; i < editor.controls().size(); i++) if (editor.get(i).host()) at.add(i);
        String[] names = new String[at.size()];
        boolean[] on = new boolean[at.size()];
        for (int k = 0; k < at.size(); k++) { names[k] = name(editor.get(at.get(k)).id); on[k] = editor.get(at.get(k)).shown; }
        boolean[] begun = {false};
        Runnable step = () -> { if (!begun[0]) { begun[0] = true; editor.begin(); } };
        new dev.peanuts.ui.Sheet(getContext()).setTitle("Buttons")
                .setMultiChoiceItems(names, on, (d, k, v) -> { step.run(); editor.setShown(at.get(k), v); relayout(); saveEdits(); })
                .setNeutralButton("Show all", (d, b) -> { step.run(); editor.showAll(); relayout(); saveEdits(); })
                .setPositiveButton("Done", null)
                .show();
    }

    // The picture's position: free while dragged (clamped), pulled to the top, the centre and the bottom near them
    private static float snap(float v) { return Math.max(0, Math.min(1, v)); }
    private static float snapEnd(float v) {
        for (float t : new float[] {0, 0.5f, 1}) if (Math.abs(v - t) < 0.06f) return t;
        return v;
    }

    private void toolTap(int k) {
        if (haptics) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        if (k == T_UNDO) { if (editor.undo()) { relayout(); saveEdits(); } }
        else if (k == T_GRID) { editor.grid = !editor.grid; prefs().edit().putBoolean("grid", editor.grid).commit(); }
        else if (k == T_BUTTONS) buttonsDialog();
        else if (k < T_RESET) { placeY = (k - T_TOP) * 0.5f; relayout(); savePicture(); }
        else if (k == T_RESET) {
            if (getContext() instanceof Activity)
                Ui.confirmDanger((Activity) getContext(), "Reset the layout?", "Every control on this screen goes back to its default place and size. The picture goes back to its default place.", "Reset", this::resetLayout);
        } else endEditLayout();
        invalidate();
    }

    // ---- Touches: the show / hide button is the launcher's; every other pointer goes to the host ----
    private void send(int action, int id, float x, float y) { if (input) Native.touch(action, id, x / getWidth(), y / getHeight()); }

    private boolean onToggle(float x, float y) { float dx = x - tx, dy = y - ty, g = tr * 2.4f; return button && visible() && dx * dx + dy * dy <= g * g; }   // 24 units: a 48 dp target

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (editing) return editTouch(e);
        int act = e.getActionMasked();
        switch (act) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex(), id = e.getPointerId(i);
                if (toggleId < 0 && onToggle(e.getX(i), e.getY(i))) {
                    toggleId = id; toggleLong = false;
                    postDelayed(longPress, 600);
                    if (haptics) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    return true;
                }
                send(act, id, e.getX(i), e.getY(i));
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < e.getPointerCount(); i++) if (e.getPointerId(i) != toggleId) send(act, e.getPointerId(i), e.getX(i), e.getY(i));
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int i = e.getActionIndex(), id = e.getPointerId(i);
                if (id == toggleId) {
                    toggleId = -1;
                    removeCallbacks(longPress);
                    if (!toggleLong && onToggle(e.getX(i), e.getY(i))) toggle();
                    return true;
                }
                send(act, id, e.getX(i), e.getY(i));
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                toggleId = -1;
                removeCallbacks(longPress);
                send(act, 0, 0, 0);
                break;
            default:
                return true;
        }
        poll();
        return true;
    }

    /** What the controls hold after a touch: a tick for each new press, a redraw when anything changed */
    private void poll() {
        if (!active()) return;
        float s0 = sticks[0], s1 = sticks[1], s2 = sticks[2], s3 = sticks[3];
        Native.touchControlsState(pressed, sticks);
        boolean changed = s0 != sticks[0] || s1 != sticks[1] || s2 != sticks[2] || s3 != sticks[3], tick = false;
        for (int i = 0; i < n; i++) {
            if (pressed[i] != prev[i]) changed = true;
            if ((pressed[i] & ~prev[i]) != 0) tick = true;
            prev[i] = pressed[i];
        }
        if (tick && haptics) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        if (changed) invalidate();
    }

    // ---- Drawing ----
    private int alpha(float a) { return Math.max(0, Math.min(255, Math.round(255 * a * opacity))); }

    @Override protected void onDraw(Canvas c) {
        if (!available || !visible() && !editing) return;
        float dp = getResources().getDisplayMetrics().density;
        line.setStrokeWidth(Math.max(1.5f, 1.6f * dp));
        if (editing) { drawControls(c); drawEditor(c, dp); return; }
        // The show / hide button (when it is on): a small pad outline, mostly transparent over the game, fainter still while the controls are hidden
        boolean on = active();
        if (button) {
            float ta = on ? 1f : 0.7f;
            fill.setColor(Color.argb(Math.round(255 * 0.15f * ta), 0, 0, 0));
            c.drawCircle(tx, ty, tr, fill);
            line.setColor(Color.argb(Math.round(255 * 0.4f * ta), 255, 255, 255));
            c.drawCircle(tx, ty, tr, line);
            rect.set(tx - tr * 0.6f, ty - tr * 0.3f, tx + tr * 0.6f, ty + tr * 0.35f);
            c.drawRoundRect(rect, tr * 0.3f, tr * 0.3f, line);
            if (!on) c.drawLine(tx - tr * 0.65f, ty + tr * 0.65f, tx + tr * 0.65f, ty - tr * 0.65f, line);
        }
        if (!on) return;
        drawControls(c);
    }

    private void drawControls(Canvas c) {
        for (int i = 0; i < n; i++) {
            boolean held = pressed[i] != 0;
            fill.setColor(held ? Color.argb(alpha(0.55f), 255, 255, 255) : Color.argb(alpha(0.35f), 0, 0, 0));
            line.setColor(Color.argb(alpha(0.9f), 255, 255, 255));
            if (kind[i] == STICK) drawStick(c, i);
            else if (kind[i] == DPAD) drawDpad(c, i);
            else {
                if (shape[i] == SHAPE_SHOULDER) {
                    rect.set(cx[i] - r[i], cy[i] - r[i] * 0.62f, cx[i] + r[i], cy[i] + r[i] * 0.62f);
                    c.drawRoundRect(rect, r[i] * 0.5f, r[i] * 0.5f, fill);
                    c.drawRoundRect(rect, r[i] * 0.5f, r[i] * 0.5f, line);
                } else {
                    c.drawCircle(cx[i], cy[i], r[i], fill);
                    c.drawCircle(cx[i], cy[i], r[i], line);
                }
                text.setColor(held ? Color.argb(alpha(1f), 0, 0, 0) : Color.argb(alpha(1f), 255, 255, 255));
                text.setTextSize(r[i] * (label[i].length() > 1 ? 0.72f : 0.95f));
                c.drawText(label[i], cx[i], cy[i] - (text.descent() + text.ascent()) / 2, text);
            }
        }
    }

    /** The editor: the picture's outline, each group's frame (the one held filled), the buttons along the top and what to do */
    private void drawEditor(Canvas c, float dp) {
        int w = getWidth(), h = getHeight();
        float u = unit(), sw = line.getStrokeWidth();
        line.setColor(Color.argb(200, 255, 210, 60));
        rect.set(picX * w, picY * h, (picX + picW) * w, (picY + picH) * h);
        if (dragI == PICTURE && moved) { fill.setColor(Color.argb(50, 255, 210, 60)); c.drawRect(rect, fill); }
        c.drawRect(rect, line);
        if (editor.grid) {   // the lines a dragged centre snaps to
            float g = GRID_DP * dp;
            line.setColor(Color.argb(36, 255, 255, 255)); line.setStrokeWidth(1);
            for (float gx = g; gx < w; gx += g) c.drawLine(gx, 0, gx, h, line);
            for (float gy = g; gy < h; gy += g) c.drawLine(0, gy, w, gy, line);
            line.setStrokeWidth(sw);
        }
        // The control held or tapped: a yellow ring, and dashed the area a touch reaches it in (the host's: a stick 1.4 times its radius, the D-pad 1.3)
        int s = dragI >= 0 ? dragI : editor.selected();
        for (int j = 0; j < n; j++) {
            if (src[j] != s) continue;
            float grab = kind[j] == STICK ? 1.4f : kind[j] == DPAD ? 1.3f : 1f;
            line.setColor(Color.rgb(255, 210, 60));
            line.setStrokeWidth(3 * dp); c.drawCircle(cx[j], cy[j], r[j] + 6 * dp, line);
            line.setStrokeWidth(1.5f * dp); line.setPathEffect(dash); c.drawCircle(cx[j], cy[j], r[j] * grab, line);
            line.setPathEffect(null); line.setStrokeWidth(sw);
        }
        float hintY;
        if (editor.barOpen()) hintY = drawBar(c, u);
        else {
            float m = 14 * u, gap = 8 * u, bh = 34 * u;
            int per = TOOL.length;
            while (per > 1 && per * 64 * u + (per - 1) * gap > w - 2 * m) per = (per + 1) / 2;   // in rows on a narrow screen
            float bw = Math.min(74 * u, (w - 2 * m - (per - 1) * gap) / per), x0 = (w - (per * bw + (per - 1) * gap)) / 2;
            for (int k = 0; k < TOOL.length; k++) {
                if (tool[k] == null) tool[k] = new RectF();
                float x = x0 + (k % per) * (bw + gap), y = m + (k / per) * (bh + gap);
                tool[k].set(x, y, x + bw, y + bh);
                boolean cur = k >= T_TOP && k < T_RESET && Math.abs(placeY - (k - T_TOP) * 0.5f) < 0.01f || k == T_GRID && editor.grid;
                drawButton(c, tool[k], TOOL[k], k == T_DONE ? 2 : cur ? 1 : k == T_UNDO && !editor.canUndo() ? 3 : 0, u);
            }
            hintY = tool[TOOL.length - 1].bottom + 22 * u;
        }
        text.setTextSize(13 * u);
        text.setColor(Color.argb(230, 255, 255, 255));
        String hint = dragI >= 0 ? name(editor.get(dragI).id) + String.format(java.util.Locale.ROOT, ": %.1f×", editor.get(dragI).size)
                : dragI == PICTURE ? "Picture: drag it into the black bars" : editor.barOpen() ? "" : "Drag a control to move it. Tap it for its size. Two fingers resize it.";
        if (!hint.isEmpty() && hintY < h) c.drawText(hint, w / 2f, hintY, text);
    }

    /** A button of the editor: 0 dark, 1 on (white), 2 the main one (yellow), 3 not usable now */
    private void drawButton(Canvas c, RectF b, String t, int style, float u) {
        fill.setColor(style == 2 ? Color.argb(230, 255, 210, 60) : style == 1 ? Color.argb(230, 255, 255, 255) : Color.argb(200, 40, 40, 40));
        c.drawRoundRect(b, 8 * u, 8 * u, fill);
        line.setColor(Color.argb(style == 3 ? 90 : 220, 255, 255, 255));
        c.drawRoundRect(b, 8 * u, 8 * u, line);
        text.setTextSize(Math.min(15 * u, b.width() * 0.21f));
        text.setColor(style == 1 || style == 2 ? Color.BLACK : Color.argb(style == 3 ? 110 : 255, 255, 255, 255));
        c.drawText(t, b.centerX(), b.centerY() - (text.descent() + text.ascent()) / 2, text);
    }

    /**
     * The control bar of the control tapped: its name, Size (−, the slider from 0.5× to 4.0×, +), then Hide, Reset, Cancel and OK. At the top of the view, or at its
     * bottom when the control sits in the top half. Returns where the hint line goes
     */
    private float drawBar(Canvas c, float u) {
        int w = getWidth(), h = getHeight();
        ControlsDoc.Control ctl = editor.get(editor.selected());
        float m = 14 * u, pad = 8 * u, rowH = 34 * u, gap = 8 * u;
        float bw = Math.min(w - 2 * m, 460 * u), bh = 3 * pad + 2 * rowH, left = (w - bw) / 2, top = ctl.y * h > h / 2f ? m : h - m - bh;
        bar.set(left, top, left + bw, top + bh);
        fill.setColor(Color.argb(225, 30, 30, 30));
        c.drawRoundRect(bar, 10 * u, 10 * u, fill);
        float y1 = top + pad, nameW = 72 * u, valW = 52 * u, btnW = rowH;
        text.setTextSize(15 * u); text.setColor(Color.WHITE);
        text.setTextAlign(Paint.Align.LEFT);
        c.drawText(name(ctl.id), left + pad, y1 + rowH / 2 - (text.descent() + text.ascent()) / 2, text);
        c.drawText(String.format(java.util.Locale.ROOT, "%.1f×", ctl.size), bar.right - pad - valW + 6 * u, y1 + rowH / 2 - (text.descent() + text.ascent()) / 2, text);
        text.setTextAlign(Paint.Align.CENTER);
        for (int b = 0; b < barBtn.length; b++) if (barBtn[b] == null) barBtn[b] = new RectF();
        barBtn[0].set(left + pad + nameW, y1, left + pad + nameW + btnW, y1 + rowH);
        barBtn[1].set(bar.right - pad - valW - btnW, y1, bar.right - pad - valW, y1 + rowH);
        drawButton(c, barBtn[0], BAR[0], 0, u);
        drawButton(c, barBtn[1], BAR[1], 0, u);
        slider.set(barBtn[0].right + 14 * u, y1 + rowH / 2 - 3 * u, barBtn[1].left - 14 * u, y1 + rowH / 2 + 3 * u);
        float t = (ctl.size - ControlsDoc.SIZE_MIN) / (ControlsDoc.SIZE_MAX - ControlsDoc.SIZE_MIN), tx0 = slider.left + t * slider.width();
        fill.setColor(Color.argb(120, 255, 255, 255)); c.drawRoundRect(slider, 3 * u, 3 * u, fill);
        fill.setColor(Color.rgb(255, 210, 60)); rect.set(slider.left, slider.top, tx0, slider.bottom); c.drawRoundRect(rect, 3 * u, 3 * u, fill);
        c.drawCircle(tx0, slider.centerY(), 10 * u, fill);
        float y2 = y1 + rowH + pad, bw4 = (bw - 2 * pad - 3 * gap) / 4;
        for (int b = 2; b < barBtn.length; b++) {
            float x = left + pad + (b - 2) * (bw4 + gap);
            barBtn[b].set(x, y2, x + bw4, y2 + rowH);
            drawButton(c, barBtn[b], BAR[b], b == barBtn.length - 1 ? 2 : 0, u);
        }
        return top > m ? m + 22 * u : bar.bottom + 22 * u;
    }

    private void drawStick(Canvas c, int i) {
        float sx = sticks[2 * stick[i]], sy = sticks[2 * stick[i] + 1];
        boolean held = sx != 0 || sy != 0;
        fill.setColor(Color.argb(alpha(0.25f), 0, 0, 0));
        c.drawCircle(cx[i], cy[i], r[i], fill);
        c.drawCircle(cx[i], cy[i], r[i], line);
        float k = r[i] * 0.55f, kx = cx[i] + sx * k, ky = cy[i] - sy * k;
        fill.setColor(held ? Color.argb(alpha(0.6f), 255, 255, 255) : Color.argb(alpha(0.4f), 90, 90, 90));
        c.drawCircle(kx, ky, r[i] * 0.45f, fill);
        c.drawCircle(kx, ky, r[i] * 0.45f, line);
    }

    private void drawDpad(Canvas c, int i) {
        float x = cx[i], y = cy[i], rr = r[i], w = rr * 0.36f;
        fill.setColor(Color.argb(alpha(0.25f), 0, 0, 0));
        c.drawCircle(x, y, rr, fill);
        c.drawCircle(x, y, rr, line);
        long[] dirs = {UP, RIGHT, DOWN, LEFT};
        for (int k = 0; k < 4; k++) {
            boolean held = (pressed[i] & dirs[k]) != 0;
            path.reset();
            // a triangle pointing away from the centre, rotated a quarter turn per direction
            float[] pts = {0, -rr * 0.82f, w, -rr * 0.38f, -w, -rr * 0.38f};
            for (int j = 0; j < 6; j += 2) {
                float px = pts[j], py = pts[j + 1];
                for (int t = 0; t < k; t++) { float q = px; px = -py; py = q; }
                if (j == 0) path.moveTo(x + px, y + py); else path.lineTo(x + px, y + py);
            }
            path.close();
            fill.setColor(held ? Color.argb(alpha(0.9f), 255, 255, 255) : Color.argb(alpha(0.35f), 255, 255, 255));
            c.drawPath(path, fill);
        }
    }

    // ---- Settings: opacity, size and the haptic tick, kept in the app's preferences ----
    /** What a long press on the show / hide button opens: GameActivity's in-game panel (SidePanel), which holds these rows (controlRows) */
    Runnable openSettings;
    private void settings() { if (openSettings != null) openSettings.run(); }

    /** The on-screen controls' rows of the in-game panel: Auto / On / Off, opacity, size, the haptic tick, the log over the game, Reset and the layout editor; each applies at once (kept for every game) */
    void controlRows(Context ctx, LinearLayout box) {
        RadioGroup mg = new RadioGroup(ctx);
        mg.setOrientation(RadioGroup.HORIZONTAL);
        for (int i = 0; i < MODE_NAMES.length; i++) { RadioButton b = new RadioButton(ctx); b.setId(4000 + i); b.setText(MODE_NAMES[i]); mg.addView(b); }
        mg.check(4000 + mode);
        mg.setOnCheckedChangeListener((g, id) -> { mode(ctx, id - 4000); setMode(id - 4000); });
        box.addView(mg);
        TextView ol = new TextView(ctx), sl = new TextView(ctx);
        SeekBar os = new SeekBar(ctx), ss = new SeekBar(ctx);
        CheckBox hb = new CheckBox(ctx), lb = new CheckBox(ctx), tb = new CheckBox(ctx);
        os.setMax(90); os.setProgress(Math.round(opacity * 100) - 10);   // 10..100 %
        ss.setMax(90); ss.setProgress(Math.round(scale * 100) - 60);     // 60..150 %
        os.setKeyProgressIncrement(5); ss.setKeyProgressIncrement(5);   // the D-pad's left / right: 5 % a press
        hb.setText("Vibrate on press"); hb.setChecked(haptics);
        lb.setText("Show the log over the game"); lb.setChecked(showLog(ctx));
        tb.setText("Show / hide button (top centre)"); tb.setChecked(button);
        tb.setOnCheckedChangeListener((b, v) -> setToggleButton(v));
        Runnable labels = () -> { ol.setText("Opacity " + (os.getProgress() + 10) + " %"); sl.setText("Size " + (ss.getProgress() + 60) + " %"); };
        labels.run();
        SeekBar.OnSeekBarChangeListener live = new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int v, boolean user) {
                labels.run();
                opacity = (os.getProgress() + 10) / 100f;
                float ns = (ss.getProgress() + 60) / 100f;
                if (ns != scale) { scale = ns; layout(getWidth(), getHeight()); }
                invalidate();
                save();
            }
            @Override public void onStartTrackingTouch(SeekBar b) {}
            @Override public void onStopTrackingTouch(SeekBar b) {}
        };
        os.setOnSeekBarChangeListener(live);
        ss.setOnSeekBarChangeListener(live);
        hb.setOnCheckedChangeListener((b, v) -> { haptics = v; save(); });
        lb.setOnCheckedChangeListener((b, v) -> prefs().edit().putBoolean("log", v).commit());
        android.widget.Button reset = new android.widget.Button(ctx);
        reset.setText("Reset the controls");
        reset.setOnClickListener(v -> { os.setProgress(50); ss.setProgress(40); hb.setChecked(true); });   // 60 % opacity, 100 % size, the tick on
        box.addView(ol); box.addView(os); box.addView(sl); box.addView(ss); box.addView(hb); box.addView(lb); box.addView(tb); box.addView(reset);
        android.widget.Button ed = new android.widget.Button(ctx);   // the layout editor (runs onEditStart); the picture's position is in the panel's Picture rows (positionRows)
        ed.setText("Edit the controls layout…");
        ed.setOnClickListener(v -> startEditLayout());
        box.addView(ed);
    }

    /** Whether GameActivity keeps the newest log lines over the picture once the game draws (off by default; the settings dialog's last box) */
    static boolean showLog(Context c) { return Prefs.open(c, "touch_controls").getBoolean("log", false); }

    private void save() { prefs().edit().putFloat("opacity", opacity).putFloat("scale", scale).putBoolean("haptics", haptics).commit(); }
}
