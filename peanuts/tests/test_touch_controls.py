"""Every on-screen button on its own: the layout is one document (dev.peanuts.touch.ControlsDoc, touch_controls pref "layout") with each control's centre,
size and whether it is shown, per screen shape; a shape nobody placed takes the default P1 / P2 (Defaults); a shape whose groups were moved before is moved
over pixel for pixel (LegacyLayout, checked against numbers from the code before it); the editor places each control (EditorModel). The JVM part is
skipped without a JDK."""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TOUCH = ROOT / 'android/app/src/main/java/dev/peanuts/touch'
JSON = ROOT / 'android/app/src/main/java/dev/peanuts/ctl/Json.java'
TESTS = ROOT / 'android/app/src/jvmtest/java/dev/peanuts/touch'
SNAPSHOTS = ROOT / 'android/app/src/jvmtest/touch-legacy-layout.txt'
VIEW = ROOT / 'android/app/src/main/java/dev/nxnative/android/TouchControls.java'


class Wiring(unittest.TestCase):
    def test_pure(self):
        for f in TOUCH.glob('*.java'):
            self.assertNotIn('import android.', f.read_text(encoding='utf-8'), f.name)

    def test_view_keeps_the_layout_in_its_pref(self):
        t = VIEW.read_text(encoding='utf-8')
        self.assertIn('prefs().getString("layout", null)', t)
        self.assertIn('prefs().edit().putString("layout", d.write()).commit()', t)   # commit: Stop ends the game's process
        # the old keys are read for the move-over and never written or removed
        self.assertIn('prefs().getString("group" + k + "@" + prof, null)', t)
        self.assertEqual(re.findall(r'put\w+\("group', t), [])
        self.assertNotIn('.remove(', t)
        self.assertIn('putString("picture@" + prof', t)
        # a layout that cannot be read is kept as layout.bak and the move-over does not write over it
        self.assertIn('putString("layout.bak", s)', t)
        self.assertIn('if (!s.equals(bak))', t)   # a later, different unreadable text is kept too
        self.assertIn('putString("layout.bak2", bak)', t)   # and the one before it rotates to bak2
        self.assertIn('pictureKnown && !unreadable', t)

    def test_view_marshals_six_floats_as_before(self):
        t = VIEW.read_text(encoding='utf-8')
        self.assertIn('f[6 * i] = kind[i]; f[6 * i + 1] = buttons[i]; f[6 * i + 2] = stick[i];', t)
        self.assertIn('f[6 * i + 3] = cx[i] / w; f[6 * i + 4] = cy[i] / h; f[6 * i + 5] = r[i] / h;', t)

    def test_snapshots_from_the_code_before(self):
        head = SNAPSHOTS.read_text(encoding='utf-8').splitlines()[0]
        self.assertIn('8f11b3190', head)
        names = [l.split()[1] for l in SNAPSHOTS.read_text(encoding='utf-8').splitlines() if l.startswith('case ')]
        for shape in ('phone-landscape', 'phone-portrait', 'tablet-4x3', 'fold-outer', 'fold-inner', 'short'):
            for groups in ('none', 'moved'):
                self.assertIn(f'{shape}/{groups}', names)


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'no JDK')
class TouchJvm(unittest.TestCase):
    def test_jvm(self):
        with tempfile.TemporaryDirectory() as d:
            src = [str(p) for p in sorted(TOUCH.glob('*.java'))] + [str(JSON)] + [str(p) for p in sorted(TESTS.glob('*.java'))]
            c = subprocess.run(['javac', '-Xlint:all', '-Werror', '-encoding', 'UTF-8', '-d', d, *src], capture_output=True, text=True)
            self.assertEqual(c.returncode, 0, c.stderr)
            for name, args in (('ControlsDocJvmTest', []), ('LegacyLayoutJvmTest', [str(SNAPSHOTS)]), ('EditorModelJvmTest', [])):
                with self.subTest(name):
                    r = subprocess.run(['java', '-cp', d, 'dev.peanuts.touch.' + name, *args], capture_output=True, text=True)
                    self.assertEqual(r.returncode, 0, r.stderr)
                    self.assertEqual(r.stdout.strip(), 'ok')


if __name__ == '__main__':
    unittest.main()
