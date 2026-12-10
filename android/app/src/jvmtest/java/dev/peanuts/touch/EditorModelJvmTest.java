package dev.peanuts.touch;

/** EditorModel on the JVM (no argument; prints "ok" or throws): moving with and without the grid, sizes, hiding, Buttons' Show all, Reset, Undo for the
 *  session, the control bar's Cancel and OK, and which control a touch is on. */
public final class EditorModelJvmTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }
    private static boolean near(float a, float b) { return Math.abs(a - b) < 1e-5f; }

    public static void main(String[] args) {
        EditorModel m = new EditorModel(Defaults.controls(true), false);
        int a = m.index("a"), b = m.index("b");
        check(a == 9 && m.get(a).id.equals("a") && m.index("nothing") == -1, "index by id");
        check(!m.changed() && !m.canUndo(), "nothing changed yet");

        // ---- moving: free, then onto the grid; kept inside the view
        m.begin();
        m.moveTo(a, 0.5013f, 0.25f, 2000, 1000, 48);
        check(near(m.get(a).x, 0.5013f) && near(m.get(a).y, 0.25f), "free: where the finger is");
        m.grid = true;
        m.begin();
        m.moveTo(a, 0.5013f, 0.2620f, 2000, 1000, 48);   // 1002.6 px, 262 px
        check(near(m.get(a).x * 2000, 1008) && near(m.get(a).y * 1000, 240), "grid: the centre on the nearest 48 px line");
        m.begin();
        m.moveTo(a, 1.4f, -0.2f, 2000, 1000, 48);
        check(m.get(a).x <= 1 && m.get(a).y >= 0, "never off the view");
        check(m.changed() && m.canUndo(), "changed, and Undo can go back");

        // ---- sizes: 0.5 to 4.0 in steps of 0.1
        m.begin();
        m.setSize(b, 1.26f);
        check(near(m.get(b).size, 1.3f), "a tenth step");
        m.setSize(b, 9);
        check(m.get(b).size == 4f, "at most 4.0");
        m.setSize(b, 0.1f);
        check(m.get(b).size == 0.5f, "at least 0.5");

        // ---- Undo: one step per begin, back to the start
        check(m.undo() && near(m.get(b).size, 1f), "the size step undone");
        check(m.undo() && near(m.get(a).x * 2000, 1008), "the third move undone");
        check(m.undo() && near(m.get(a).x, 0.5013f), "the grid move undone");
        check(m.undo() && m.get(a).equals(Defaults.control("a", true)), "back to the start");
        check(!m.undo() && !m.canUndo(), "nothing more to undo");
        check(m.changed(), "an editor that changed something stays changed");

        // ---- the control bar: Cancel puts back all of it, OK keeps it as one step
        m.openBar(b);
        check(m.barOpen() && m.selected() == b && !m.canUndo(), "the bar is open on B; Undo waits for it");
        m.setSize(b, 2.5f);
        m.begin();   // a drag while the bar is open belongs to the bar
        m.moveTo(b, 0.1f, 0.1f, 2000, 1000, 48);
        m.cancelBar();
        check(!m.barOpen() && m.selected() == -1 && m.get(b).equals(Defaults.control("b", true)), "Cancel: B as before the bar");
        check(!m.canUndo(), "Cancel leaves no step");
        m.openBar(b);
        m.setSize(b, 2.5f);
        m.setShown(b, false);
        m.okBar();
        check(m.get(b).size == 2.5f && !m.get(b).shown, "OK keeps it");
        check(m.undo() && m.get(b).equals(Defaults.control("b", true)), "and one Undo takes the whole bar back");
        m.openBar(b);
        m.okBar();
        check(!m.canUndo(), "OK with nothing changed leaves no step");
        m.openBar(a);
        m.setSize(a, 3);
        m.openBar(b);   // tapping another control keeps the first's bar
        check(m.get(a).size == 3f && m.selected() == b && m.barOpen(), "the next control's bar, the first kept");
        m.cancelBar();
        check(m.get(a).size == 3f, "Cancel on the second leaves the first");

        // ---- Reset: one control, then all of them; Hide and Show all
        m.begin();
        m.reset(a, true);
        check(m.get(a).equals(Defaults.control("a", true)), "A as the default has it");
        m.begin();
        m.setShown(m.index("x"), false); m.setShown(m.index("stick_r"), false);
        m.showAll();
        check(m.get(m.index("x")).shown && m.get(m.index("stick_r")).shown, "Show all");
        check(!m.get(m.index("home")).shown && !m.get(m.index("capture")).shown, "Home and Capture stay as they are (not drawn yet)");
        m.grid = false;
        m.begin();
        m.moveTo(b, 0.2f, 0.2f, 2000, 1000, 48);
        m.begin();
        m.resetAll(false);
        check(m.controls().equals(Defaults.controls(false)), "Reset: every control as the default for this screen");
        check(m.undo() && near(m.get(b).x, 0.2f), "and Undo takes Reset back");
        EditorModel e = new EditorModel(java.util.List.of(ControlsDoc.control("extra1", 0.3f, 0.3f)), false);
        e.setSize(0, 2); e.setShown(0, false);
        e.reset(0, true);
        check(e.get(0).size == 1 && e.get(0).shown && e.get(0).x == 0.3f, "an added button: size 1, shown, where it is");

        // ---- which control a touch is on: within reach, the nearest for its size, a hidden one never
        float[] cx = {100, 160, 400}, cy = {100, 100, 400}, r = {50, 20, 0};
        check(EditorModel.hit(cx, cy, r, 3, 100, 100, 0) == 0, "on the first");
        check(EditorModel.hit(cx, cy, r, 3, 145, 100, 0) == 1, "both in reach: the nearer for its size (0.9 r against 0.75 r)");
        check(EditorModel.hit(cx, cy, r, 3, 400, 400, 30) == -1, "not drawn: never");
        check(EditorModel.hit(cx, cy, r, 3, 100, 160, 0) == -1 && EditorModel.hit(cx, cy, r, 3, 100, 160, 10) == 0, "the pad widens the reach");
        check(EditorModel.hit(cx, cy, r, 1, 160, 100, 0) == -1, "only the first n");
        System.out.println("ok");
    }
}
