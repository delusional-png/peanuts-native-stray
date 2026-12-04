"""Tests for the personal PeanutsDev hot-loader hooks (Kits, Profile, GenericProfile, PackEngine, deploy_peanuts_dev.py)."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]
APP = REPO / 'android/app'
ANDROID_JAR = Path.home() / '.android/android-35.jar'


@unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'no JDK')
class HotLoaderJvmTests(unittest.TestCase):
    def test_kits_profile_generic_profile_and_pack_overlay(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            stubs = {
                'android/content/pm/PackageManager.java': '''package android.content.pm;
public class PackageManager {
    public static class NameNotFoundException extends Exception {}
    public long lastUpdateTime = 1700000000123L;
    public PackageManager getPackageInfo(String pkg, int flags) throws NameNotFoundException { return this; }
}''',
                'android/content/res/AssetFileDescriptor.java': '''package android.content.res;
import java.io.*;
public class AssetFileDescriptor implements Closeable {
    private final File file; private final long start, length;
    public AssetFileDescriptor(File file, long start, long length) { this.file = file; this.start = start; this.length = length; }
    public long getStartOffset() { return start; }
    public long getLength() { return length; }
    public FileInputStream createInputStream() throws IOException { return new FileInputStream(file); }
    public void close() {}
}''',
                'android/content/Context.java': '''package android.content;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import java.io.*;
public class Context {
    public File files;
    public final PackageManager pm = new PackageManager();
    public PackageManager getPackageManager() { return pm; }
    public String getPackageName() { return "test"; }
    public File getFilesDir() { return files; }
    public Context getAssets() { return this; }
    public Context getApplicationContext() { return this; }
    public InputStream open(String path) throws IOException { throw new FileNotFoundException(path); }
    public AssetFileDescriptor openFd(String path) throws IOException { throw new FileNotFoundException(path); }
}''',
                'android/os/Process.java': '''package android.os;
public class Process { public static int myPid() { return 1; } }''',
                'android/os/SystemClock.java': '''package android.os;
public class SystemClock { public static void sleep(long ms) {} }''',
                'android/system/ErrnoException.java': '''package android.system;
public class ErrnoException extends Exception {}''',
                'android/system/Os.java': '''package android.system;
public class Os { public static void setenv(String k, String v, boolean o) throws ErrnoException {} }''',
                'android/util/Log.java': '''package android.util;
public class Log {
    public static int i(String t, String m) { return 0; }
    public static int w(String t, String m) { return 0; }
    public static int e(String t, String m, Throwable e) { return 0; }
}''',
                'dev/nxnative/android/BuildConfig.java': '''package dev.nxnative.android;
public final class BuildConfig {
    public static String NX_PROFILES = "0100000000010000\\tSuper Mario Odyssey\\t100\\tabcdef012345\\t0 main=aa";
    public static String NX_KITS = "bundled", VERSION_NAME = "0.1.10", NX_KITS_KEY = "", NX_PACK_ENGINE = "native";
    public static boolean NX_GENERIC_HOST = true, NX_MOD_KITS = true;
}''',
                'dev/nxnative/android/Job.java': '''package dev.nxnative.android;
import java.io.File;
class Job { static void deleteTree(File f) {} }''',
                'dev/nxnative/android/FakeEngine.java': '''package dev.nxnative.android;
class FakeEngine implements PackEngine {
    public int run(String t, String[] a, String l) { return 0; }
    public void interrupt() {}
    public boolean simulated() { return true; }
}''',
                'dev/nxnative/android/HotLoaderTest.java': '''package dev.nxnative.android;
import android.content.Context;
import java.io.*;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public final class HotLoaderTest {
    static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    public static void main(String[] args) throws Exception {
        File tmp = Files.createTempDirectory("hotload").toFile();

        // 1. Kits.devOverlay replaces existing, appends new, skips malformed & comments
        String base = BuildConfig.NX_PROFILES;
        File tsv = new File(tmp, "profiles.tsv");
        String replacement = "0100000000010000\\tSMO Hotloaded\\t200\\t112233445566\\t0 main=bb";
        String brandNew = "010015100B514000\\tSuper Mario Wonder\\t300\\t665544332211\\t0 main=cc";
        String badId = "NOT_HEX\\tBad\\t1\\tx\\t0 main=aa";
        String tooFewCols = "0100999999999000\\tShort";
        String content = "# comment\\n\\n" + badId + "\\n" + tooFewCols + "\\n" + replacement + "\\n" + brandNew + "\\n";
        Files.write(tsv.toPath(), content.getBytes(StandardCharsets.UTF_8));

        Method devOverlay = Class.forName("dev.peanuts.build.Kits").getDeclaredMethod("devOverlay", String.class, File.class);
        devOverlay.setAccessible(true);
        String merged = (String) devOverlay.invoke(null, base, tsv);
        List<Profile> parsed = Profile.parse(merged);
        check(parsed.size() == 2, "expected 2 profiles, got " + parsed.size());
        check(parsed.get(0).name.equals("SMO Hotloaded") && parsed.get(0).shaderTotal == 200, "replacement failed");
        check(parsed.get(1).titleId.equals("010015100B514000") && parsed.get(1).name.equals("Super Mario Wonder"), "append failed");
        check(devOverlay.invoke(null, base, new File(tmp, "missing.tsv")).equals(base), "missing tsv must fall back");

        // 2. Profile.reload() clears cached Profile.all
        List<Profile> first = Profile.all();
        check(!first.isEmpty(), "initial Profile.all");
        Profile.reload();
        check(Profile.all() != first, "Profile.reload must rebuild list");
        check(!Profile.reloadIfChanged(), "unchanged stamp must return false");

        // 3. GenericProfile dev profile.bin + optional seed/pairs/programs + mod override precedence
        Context ctx = new Context();
        ctx.files = new File(tmp, "appfiles");
        File devRoot = new File(tmp, "PeanutsDev");
        File devProf = new File(devRoot, "profiles/010015100B514000");
        devProf.mkdirs();
        Files.write(new File(devProf, "profile.bin").toPath(), new byte[]{9, 8, 7});
        Files.write(new File(devProf, "seed").toPath(), new byte[]{1, 2});
        Files.write(new File(devProf, "pairs").toPath(), new byte[]{3, 4});
        Files.write(new File(devProf, "programs").toPath(), new byte[]{5, 6});

        Class<?> gp = Class.forName("dev.peanuts.build.GenericProfile");
        Method envLines = gp.getDeclaredMethod("envLines", Context.class, String.class, File.class, File.class);
        envLines.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> env = (List<String>) envLines.invoke(null, ctx, "010015100B514000", null, devRoot);
        check(env.get(0).endsWith("/010015100B514000.dev.profile.bin"), "dev profile path: " + env.get(0));
        check(Arrays.equals(Files.readAllBytes(Path.of(env.get(0).split("=", 2)[1])), new byte[]{9, 8, 7}), "dev profile bytes");
        check(Arrays.equals(Files.readAllBytes(Path.of(env.get(1).split("=", 2)[1])), new byte[]{1, 2}), "dev seed bytes");
        check(Arrays.equals(Files.readAllBytes(Path.of(env.get(2).split("=", 2)[1])), new byte[]{3, 4}), "dev pairs bytes");
        check(Arrays.equals(Files.readAllBytes(Path.of(env.get(3).split("=", 2)[1])), new byte[]{5, 6}), "dev programs bytes");

        File modPack = new File(tmp, "modpack");
        modPack.mkdirs();
        Files.write(new File(modPack, "profile.bin").toPath(), new byte[]{4, 4});
        @SuppressWarnings("unchecked")
        List<String> modEnv = (List<String>) envLines.invoke(null, ctx, "010015100B514000", modPack, devRoot);
        check(modEnv.get(0).endsWith("/010015100B514000.mod.profile.bin"), "mod pack profile.bin must win: " + modEnv.get(0));

        // 4. PackNative.applyDevOverlay recursive copy, update, and fail-safe on missing dir
        File repoDir = new File(tmp, "repo");
        File origPy = new File(repoDir, "dm/gfx/tools/shader_split.py");
        origPy.getParentFile().mkdirs();
        Files.write(origPy.toPath(), "orig".getBytes(StandardCharsets.UTF_8));
        File overlayDir = new File(devRoot, "overlay");
        File newGame = new File(overlayDir, "dm/games/010015100B514000/game.tsv");
        newGame.getParentFile().mkdirs();
        Files.write(newGame.toPath(), "name\\tWonder\\n".getBytes(StandardCharsets.UTF_8));
        File ovPy = new File(overlayDir, "dm/gfx/tools/shader_split.py");
        ovPy.getParentFile().mkdirs();
        Files.write(ovPy.toPath(), "patched".getBytes(StandardCharsets.UTF_8));

        PackNative.applyDevOverlay(repoDir, new File(tmp, "nonexistent"));
        check(Files.readString(origPy.toPath()).equals("orig"), "missing overlay must not alter repo");

        PackNative.applyDevOverlay(repoDir, overlayDir);
        check(Files.readString(origPy.toPath()).equals("patched"), "overlay must overwrite .py");
        check(Files.readString(new File(repoDir, "dm/games/010015100B514000/game.tsv").toPath()).equals("name\\tWonder\\n"), "overlay must add game files");

        Files.write(ovPy.toPath(), "patched-v2".getBytes(StandardCharsets.UTF_8));
        ovPy.setLastModified(System.currentTimeMillis() + 5000);
        PackNative.applyDevOverlay(repoDir, overlayDir);
        check(Files.readString(origPy.toPath()).equals("patched-v2"), "updated overlay file must refresh");

        System.out.println("ok");
    }
}''',
            }
            for rel, code in stubs.items():
                p = d / 'src' / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(code, encoding='utf-8')
            build = APP / 'src/main/java/dev/peanuts/build'
            mods = APP / 'src/main/java/dev/peanuts/mods'
            srcs = [
                *(d / 'src' / rel for rel in stubs),
                APP / 'src/main/java/dev/nxnative/android/Profile.java',
                APP / 'src/ondevice/java/dev/nxnative/android/PackEngine.java',
                *(build / n for n in ('Kits.java', 'GenericProfile.java', 'ProfilePairs.java', 'ProfileManifest.java', 'ModKits.java',
                                      'KitNotes.java', 'BuildListener.java', 'BuildLogBundle.java', 'BuildLog.java')),
                *(mods / n for n in ('ModPort.java', 'PortInstall.java', 'ModStore.java', 'Bflan.java',
                                     'Bflyt.java', 'Bntx.java', 'Msbt.java', 'Sarc.java')),
            ]
            c = subprocess.run(['javac', '-encoding', 'UTF-8', '-d', str(d / 'classes'), *map(str, srcs)],
                               capture_output=True, text=True)
            self.assertEqual(c.returncode, 0, c.stderr)
            r = subprocess.run(['java', '-cp', str(d / 'classes'), 'dev.nxnative.android.HotLoaderTest'],
                               capture_output=True, text=True, timeout=60)
            self.assertEqual(r.returncode, 0, r.stderr + r.stdout)
            self.assertEqual(r.stdout.strip(), 'ok')

    def test_deploy_script_and_profile_parse(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / 'PeanutsDev'
            subprocess.run([
                'python3', str(REPO / 'scripts/deploy_peanuts_dev.py'),
                '0100000000010000', '--overlay-py', 'dm/gfx/tools/shader_split.py', '--out-dir', str(out)
            ], cwd=REPO, check=True, capture_output=True, text=True)
            subprocess.run([
                'python3', str(REPO / 'scripts/deploy_peanuts_dev.py'),
                '010015100B514000', '--out-dir', str(out)
            ], cwd=REPO, check=True, capture_output=True, text=True)
            # Upsert first title again: row count stays 2
            subprocess.run([
                'python3', str(REPO / 'scripts/deploy_peanuts_dev.py'),
                '0100000000010000', '--out-dir', str(out)
            ], cwd=REPO, check=True, capture_output=True, text=True)

            rows = (out / 'profiles.tsv').read_text(encoding='utf-8').splitlines()
            self.assertEqual(len(rows), 2)
            self.assertEqual(len(rows[0].split('\t')), 47)
            self.assertEqual(len(rows[1].split('\t')), 47)
            self.assertTrue((out / 'profiles/0100000000010000/profile.bin').is_file())
            self.assertTrue((out / 'overlay/dm/games/0100000000010000/game.tsv').is_file())
            self.assertTrue((out / 'overlay/dm/gfx/tools/shader_split.py').is_file())

            # Verify Profile.parse parses both generated rows without dropping anything
            d = Path(tmp) / 'javatest'
            (d / 'dev/nxnative/android').mkdir(parents=True)
            (d / 'dev/nxnative/android/BuildConfig.java').write_text(
                'package dev.nxnative.android; public final class BuildConfig { public static final String NX_PROFILES = ""; }'
            )
            (d / 'CheckRows.java').write_text('''import java.nio.file.*; import java.util.*;
public class CheckRows {
    public static void main(String[] args) throws Exception {
        String t = Files.readString(Path.of(args[0]));
        var m = Class.forName("dev.nxnative.android.Profile").getDeclaredMethod("parse", String.class);
        m.setAccessible(true);
        List<?> l = (List<?>) m.invoke(null, t);
        if (l.size() != 2) throw new AssertionError("expected 2, got " + l.size());
        System.out.println("parsed=" + l.size());
    }
}''')
            subprocess.run(['javac', '-d', str(d / 'cls'), str(d / 'dev/nxnative/android/BuildConfig.java'),
                            str(APP / 'src/main/java/dev/nxnative/android/Profile.java'), str(d / 'CheckRows.java')], check=True)
            r = subprocess.run(['java', '-cp', str(d / 'cls'), 'CheckRows', str(out / 'profiles.tsv')],
                               capture_output=True, text=True, check=True)
            self.assertEqual(r.stdout.strip(), 'parsed=2')


if __name__ == '__main__':
    unittest.main()
