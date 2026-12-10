package dev.peanuts.touch;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * The layout editor's state for one screen, without any View: the controls being edited (centres as fractions of the view), Undo for the whole session,
 * and the control bar's session (Cancel puts back everything done since the bar opened, OK keeps it as one Undo step). Moving snaps the centre to the
 * grid when Grid is on. Pure Java: checked on the JVM (EditorModelJvmTest).
 */
public final class EditorModel {
    private List<ControlsDoc.Control> controls;
    private final Deque<List<ControlsDoc.Control>> undo = new ArrayDeque<>();
    private List<ControlsDoc.Control> barStart;   // the controls when the bar opened, null while it is closed
    private int selected = -1;
    private boolean changed;
    public boolean grid;
    /** The bottom band of a landscape view the default takes (Defaults.band), 1 = the whole view */
    public float defaultBand = 1f;

    public EditorModel(List<ControlsDoc.Control> start, boolean grid) {
        controls = ControlsDoc.copy(start);
        this.grid = grid;
    }

    public List<ControlsDoc.Control> controls() { return controls; }
    public ControlsDoc.Control get(int i) { return controls.get(i); }
    public int index(String id) { for (int i = 0; i < controls.size(); i++) if (controls.get(i).id.equals(id)) return i; return -1; }
    /** Whether anything was changed since the editor opened (Undo back to the start included: it was edited) */
    public boolean changed() { return changed; }
    public boolean canUndo() { return !undo.isEmpty() && barStart == null; }
    public int selected() { return selected; }
    public boolean barOpen() { return barStart != null; }

    /** Before a change outside the bar (a drag, a pinch, the Buttons list, Reset): one Undo step. Inside the bar its opening is the step */
    public void begin() {
        if (barStart == null) undo.push(ControlsDoc.copy(controls));
        changed = true;
    }

    public boolean undo() {
        if (!canUndo()) return false;
        controls = undo.pop();
        selected = -1;
        return true;
    }

    // ---- The control bar ----
    public void openBar(int i) {
        if (barStart != null) okBar();
        selected = i;
        barStart = ControlsDoc.copy(controls);
    }

    /** OK: the bar's changes stay, as one Undo step when there were any */
    public void okBar() {
        if (barStart == null) return;
        if (!barStart.equals(controls)) { undo.push(barStart); changed = true; }
        barStart = null;
        selected = -1;
    }

    /** Cancel: everything done since the bar opened is put back */
    public void cancelBar() {
        if (barStart == null) return;
        controls = barStart;
        barStart = null;
        selected = -1;
    }

    // ---- Changes ----
    /**
     * Puts control i's centre at (x, y), fractions of a w x h view, kept inside it; with Grid on the centre snaps to the nearest grid line, grid pixels apart
     */
    public void moveTo(int i, float x, float y, int w, int h, float gridPx) {
        ControlsDoc.Control c = controls.get(i);
        float px = x * w, py = y * h;
        if (grid && gridPx > 0) { px = Math.round(px / gridPx) * gridPx; py = Math.round(py / gridPx) * gridPx; }
        c.x = clamp01(px / w); c.y = clamp01(py / h);
    }

    /** Control i's size, 0.5 to 4.0 in steps of 0.1 */
    public void setSize(int i, float size) {
        controls.get(i).size = Math.max(ControlsDoc.SIZE_MIN, Math.min(ControlsDoc.SIZE_MAX, Math.round(size * 10) / 10f));
    }

    public void setShown(int i, boolean on) { controls.get(i).shown = on; }

    /** Every control the editor lists shown again (Home and Capture are not drawn yet, so they stay as they are) */
    public void showAll() { for (ControlsDoc.Control c : controls) if (c.host()) c.shown = true; }

    /** Control i as the default has it (its place, size, presses and mode, shown); an added button keeps its place at size 1 */
    public void reset(int i, boolean landscape) {
        ControlsDoc.Control c = controls.get(i), d = Defaults.control(c.id, landscape, defaultBand);
        if (d == null) { c.size = 1; c.shown = true; return; }
        controls.set(i, d);
    }

    /** Every control as the default has it */
    public void resetAll(boolean landscape) {
        controls = Defaults.controls(landscape, defaultBand);
        selected = -1;
    }

    private static float clamp01(float v) { return Math.max(0, Math.min(1, v)); }

    /**
     * Which drawn control a touch at (x, y) is on: within its radius plus pad pixels, the nearest relative to its size, as the host picks (input_map.c
     * hit); -1 for none. Looks at the first n; r = 0 is not drawn
     */
    public static int hit(float[] cx, float[] cy, float[] r, int n, float x, float y, float pad) {
        int best = -1;
        float bestQ = Float.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            if (r[i] <= 0) continue;
            float dx = x - cx[i], dy = y - cy[i], reach = r[i] + pad, dd = dx * dx + dy * dy;
            if (dd > reach * reach) continue;
            float q = (float) Math.sqrt(dd) / r[i];
            if (q < bestQ) { bestQ = q; best = i; }
        }
        return best;
    }
}
