"""ModRuntime.home resolution for picked .nup stand-in paths (PickedNup/PickedPath) vs normal builds."""
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
JAVA = REPO / 'android/app/src/main/java/dev/peanuts'
SRCS = [
    JAVA / 'build/Compressed.java',
    JAVA / 'build/NspDirect.java',
    JAVA / 'mods/ModRuntime.java',
    JAVA / 'mods/ModStore.java',
    JAVA / 'mods/ModImporter.java',
    JAVA / 'mods/ModShaders.java',
    JAVA / 'mods/ModPort.java',
    JAVA / 'mods/PortInstall.java',
    JAVA / 'mods/Sarc.java',
    JAVA / 'mods/Msbt.java',
    JAVA / 'mods/Bntx.java',
    JAVA / 'mods/Bflan.java',
    JAVA / 'mods/Bflyt.java',
]

CTX_STUB = """package android.content;
import java.io.File;
public class Context { public File getFilesDir() { return null; } }
"""

PREFS_STUB = """package dev.peanuts;
import android.content.Context;
import java.io.File;
public final class PeanutsPrefs {
    public static File stubbedDir;
    public static File buildGameDir(Context c, String id) { return stubbedDir; }
}
"""

PICKED_NUP_STUB = """package dev.nxnative.android;
import android.content.Context;
import java.io.File;
public final class PickedNup {
    public static File stubbed;
    static boolean is(Context c, File f) { return c != null && stubbed != null && stubbed.equals(f); }
}
"""

IMPORTER_STUB = """package dev.peanuts.build;
public final class Importer {
    public static final String CLASS = "dev.peanuts.importer.Native";
}
"""

RUNNER = """package dev.peanuts.mods;
import android.content.Context;
import dev.nxnative.android.PickedNup;
import dev.peanuts.PeanutsPrefs;
import java.io.File;
public final class ModRuntimeHomeTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]);
        Context ctx = new Context();
        File buildDir = new File(root, "builds/0100ABF008968000");
        File planned = new File(root, "packs");
        PeanutsPrefs.stubbedDir = buildDir;

        // 1. Existing .nup on storage -> its parent folder
        File nupDir = new File(root, "games/Sword");
        nupDir.mkdirs();
        File nup = new File(nupDir, "Sword.nup");
        nup.createNewFile();
        check(nupDir.equals(ModRuntime.home(ctx, "0100ABF008968000", nup, planned)), "existing .nup uses parent");

        // 2. Existing folder dump -> the folder itself
        File dumpDir = new File(root, "games/SwordDump");
        dumpDir.mkdirs();
        check(dumpDir.equals(ModRuntime.home(ctx, "0100ABF008968000", dumpDir, planned)), "existing dump dir uses itself");

        // 3. Existing direct NSP folder -> its parent folder
        File directParent = new File(root, "builds/direct_game");
        File directDir = new File(directParent, "direct");
        directDir.mkdirs();
        new File(directDir, "nsp-direct.tsv").createNewFile();
        check(directParent.equals(ModRuntime.home(ctx, "0100ABF008968000", directDir, planned)), "direct NSP uses parent");

        // 4. Picked .nup stand-in (file does NOT exist on disk by design) -> ModRuntime.home goes through PickedNup.is reflection
        File pickedKeyDir = new File(root, "app/picked/0123456789abcdef");
        File pickedStandIn = new File(pickedKeyDir, "Sword.nup");
        check(!pickedStandIn.exists(), "stand-in must not exist on disk");
        PickedNup.stubbed = pickedStandIn;
        check(pickedKeyDir.equals(ModRuntime.home(ctx, "0100ABF008968000", pickedStandIn, planned)),
              "ModRuntime.home must resolve picked .nup stand-in to picked/<key>/ via PickedNup.is");

        // 5. Unbuilt or missing non-picked game -> buildDir if set, else plannedHome
        PickedNup.stubbed = null;
        File missing = new File(root, "gone/Sword.nup");
        check(buildDir.equals(ModRuntime.home(ctx, "0100ABF008968000", missing, planned)),
              "missing non-picked falls back to buildDir");
        PeanutsPrefs.stubbedDir = null;
        check(planned.equals(ModRuntime.home(ctx, "0100ABF008968000", missing, planned)),
              "missing non-picked with null buildDir falls back to plannedHome");
        check(planned.equals(ModRuntime.home(ctx, "0100ABF008968000", null, planned)),
              "null builtGame and buildDir falls back to plannedHome");
        System.out.println("ok");
    }
}
"""


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'no JDK')
class ModRuntimeHomeJvmTest(unittest.TestCase):
    def test_home_resolves_picked_nup_stand_in_through_picked_nup_reflection(self):
        with tempfile.TemporaryDirectory() as d:
            tmp = Path(d)
            stubs = tmp / 'stubs'
            (stubs / 'android/content').mkdir(parents=True)
            (stubs / 'dev/nxnative/android').mkdir(parents=True)
            (stubs / 'dev/peanuts/mods').mkdir(parents=True)
            (stubs / 'dev/peanuts/build').mkdir(parents=True)
            ctx = stubs / 'android/content/Context.java'
            prefs = stubs / 'dev/peanuts/PeanutsPrefs.java'
            picked = stubs / 'dev/nxnative/android/PickedNup.java'
            imp = stubs / 'dev/peanuts/build/Importer.java'
            runner = stubs / 'dev/peanuts/mods/ModRuntimeHomeTest.java'
            ctx.write_text(CTX_STUB, encoding='utf-8')
            prefs.write_text(PREFS_STUB, encoding='utf-8')
            picked.write_text(PICKED_NUP_STUB, encoding='utf-8')
            imp.write_text(IMPORTER_STUB, encoding='utf-8')
            runner.write_text(RUNNER, encoding='utf-8')
            classes = tmp / 'classes'
            classes.mkdir()
            cmd = ['javac', '-encoding', 'UTF-8', '-d', str(classes),
                   str(ctx), str(prefs), str(picked), str(imp), str(runner)] + [str(s) for s in SRCS]
            c = subprocess.run(cmd, capture_output=True, text=True)
            self.assertEqual(c.returncode, 0, c.stderr)
            work = tmp / 'work'
            work.mkdir()
            r = subprocess.run(['java', '-cp', str(classes), 'dev.peanuts.mods.ModRuntimeHomeTest', str(work)],
                               capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr)
            self.assertEqual(r.stdout.strip(), 'ok')


class ModRuntimeHomeWiringTest(unittest.TestCase):
    def test_picked_nup_reflection_matches_picked_nup_signature(self):
        picked = (REPO / 'android/app/src/main/java/dev/nxnative/android/PickedNup.java').read_text(encoding='utf-8')
        runtime = (JAVA / 'mods/ModRuntime.java').read_text(encoding='utf-8')
        self.assertIn('static boolean is(Context c, File f)', picked)
        self.assertIn('dev.nxnative.android.PickedNup', runtime)
        self.assertIn('getDeclaredMethod("is", Context.class, File.class)', runtime)


if __name__ == '__main__':
    unittest.main()
