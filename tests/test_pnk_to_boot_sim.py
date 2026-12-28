#!/usr/bin/env python3
"""Full 6-stage deterministic simulation from in-app .pnk creation to C host first boot.

Stages verified end-to-end with real repo code (zero mocks for packer or C host loader):
  1. Java PnkDraftBuilder: auto-detects real ExeFS modules across 3 Switch layouts
     (main+sdk, main+subsdk0+sdk, main+subsdk0+subsdk1+sdk), strictly excludes rtld,
     sanitizes control/TSV injection, and redacts device paths in diagnoseLastFailure().
  2. Provisional split-table adoption & split_tables/ Retry survival.
  3. Real dmsh_chain input hashing & shader library cache stamp.
  4. Real scripts/pack_android.py --keep-code --in-process --own-profile on all 3 layouts.
  5. Real C host first-boot harness compiled against engine/peanuts/profile/profile_rt.c,
     engine/host/pack_modules.h, and engine/host/guest_layout.h:
       - Loads real profile.bin via profile_rt_load()
       - Parses real pack.tsv via pack_modules()
       - Verifies profile.bin <-> pack.tsv module parity, main first, sdk last, NEVER rtld
       - Verifies Android guest_alias() 39-bit layout & app_pool bounds
  6. Negative / security mutation checks: poisoned rtld pack.tsv and corrupt/truncated
     profile.bin are rejected by the C boot verifier.
"""
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java/dev/peanuts/build"

JAVA_STAGE1 = r"""
import dev.peanuts.build.PnkDraftBuilder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public class PnkToBootStage1 {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        File tmp = new File(args[0]);
        String[][] cases = new String[][] {
            {"case_a", "0100999988880001", "main subsdk0 sdk"},
            {"case_b", "0100999988880002", "main sdk"},
            {"case_c", "0100999988880003", "main subsdk0 subsdk1 sdk"},
        };
        for (String[] c : cases) {
            File dump = new File(tmp, c[0] + "/dump");
            List<String> mods = PnkDraftBuilder.readModules(dump);
            check(String.join(" ", mods).equals(c[2]), c[0] + " modules=" + mods + " expected=" + c[2]);
            Map<String, String> ids = PnkDraftBuilder.readBuildIds(dump);
            check(!ids.containsKey("rtld"), c[0] + " must not include rtld");
            // Inject control chars into game name to verify TSV-injection hardening
            PnkDraftBuilder.Spec spec = new PnkDraftBuilder.Spec(
                    c[1], "Sim\tGame\nmodules\trtld", "0.1.0", "65536", "1.0.1",
                    ids.get("main"), ids.getOrDefault("sdk", ""),
                    "ue3", "", "built-in", Collections.emptyList(), 3, mods);
            File stage = new File(tmp, c[0] + "/stage");
            PnkDraftBuilder.stageFolder(spec, stage, null, null);
            File profDir = new File(stage, "dm/games/" + c[1]);
            File gameTsv = new File(profDir, "game.tsv");
            String txt = new String(Files.readAllBytes(gameTsv.toPath()), StandardCharsets.UTF_8);
            check(txt.contains("modules\t" + c[2] + "\n"), c[0] + " game.tsv modules row");
            check(!txt.contains("\nmodules\trtld"), c[0] + " TSV injection blocked");

            // Simulate split -> preserve -> placeForPack wipe -> adopt from split_tables
            File splitDir = new File(tmp, c[0] + "/split");
            splitDir.mkdirs();
            Files.write(new File(splitDir, "shader_map.tsv").toPath(),
                    "# shader_key\tsource\n0000000000000001.bin\t0\t100\t1111222233334444\t/romfs/test.xxx#UE3LZ4@0\n"
                            .getBytes(StandardCharsets.UTF_8));
            Files.write(new File(splitDir, "shader_pairs.tsv").toPath(),
                    "# vertex\tpixel\n1111222233334444\t5555666677778888\n".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(splitDir, "shader_facts.tsv").toPath(),
                    "# key\tfacts\n".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(splitDir, "pso_pairs.tsv").toPath(),
                    "# vertex\tpixel\n".getBytes(StandardCharsets.UTF_8));
            File saved = new File(tmp, c[0] + "/split_tables");
            check(PnkDraftBuilder.preserveSplitTables(splitDir, saved), c[0] + " preserveSplitTables");
            check(PnkDraftBuilder.adoptSplitTablesIfProvisional(saved, profDir), c[0] + " adoptSplitTablesIfProvisional");
        }

        // Security: unsafe module tokens and rtld are stripped
        List<String> safe = PnkDraftBuilder.sanitizeModules(Arrays.asList("main", "rtld", "../evil", "sdk", "subsdk0", "bad token"));
        check(String.join(" ", safe).equals("main subsdk0 sdk"), "sanitizeModules hardened: " + safe);

        // Privacy + classification: diagnose() classifies build logs AND launch crash digests
        File work = new File(tmp, "diag_work");
        File logs = new File(work, "ondevice/logs");
        logs.mkdirs();
        Files.write(new File(logs, "pack.log").toPath(),
                "ok line\n[RED] failed reading /storage/emulated/0/Games/Secret/main from /data/user/0/dev.peanuts/files/x\n"
                        .getBytes(StandardCharsets.UTF_8));
        String diag = PnkDraftBuilder.diagnoseLastFailure(work);
        check(diag.startsWith("pack: "), "diagnoseLastFailure step prefix: " + diag);
        check(!diag.contains("/storage/") && !diag.contains("/data/"), "diagnoseLastFailure redacts paths: " + diag);
        check(diag.contains("<path>"), "diagnoseLastFailure marks redacted path: " + diag);

        // Crash digest classification (rtld relocation crash vs GPU driver vs 0 shaders vs OOM)
        File runLogs = new File(tmp, "run_logs");
        runLogs.mkdirs();
        File crashDigest = new File(runLogs, "01008D4007A1E000-20261228-171634.digest.txt");
        Files.write(crashDigest.toPath(),
                "driver: system (default)\n[dm] CRASH sig=11 addr=rtld+0x3198 pc=0x7152678908\n"
                        .getBytes(StandardCharsets.UTF_8));
        crashDigest.setLastModified(System.currentTimeMillis() + 5000);
        PnkDraftBuilder.Diagnosis dBoot = PnkDraftBuilder.diagnose(work, runLogs, "01008D4007A1E000");
        check("boot".equals(dBoot.stage), "picks newer boot crash digest: " + dBoot.stage);
        check("PROFILE_MODULES".equals(dBoot.category), "classifies rtld crash as PROFILE_MODULES: " + dBoot.category);
        String rep = PnkDraftBuilder.formatStructuredReport("01008D4007A1E000", "Outlast", "0.2.3-dev", "overlay-1.0.0", dBoot);
        check(rep.contains("PROFILE_MODULES") && rep.contains("system (default)"), "structured report includes category & driver");

        File workNoSh = new File(tmp, "diag_nosh");
        new File(workNoSh, "ondevice/logs").mkdirs();
        Files.write(new File(workNoSh, "ondevice/logs/split.log").toPath(),
                "[RED] require_shaders: 0 shaders found\n".getBytes(StandardCharsets.UTF_8));
        PnkDraftBuilder.Diagnosis dNoSh = PnkDraftBuilder.diagnose(workNoSh, null, "01008D4007A1E000");
        check("NO_SHADERS_FORMAT".equals(dNoSh.category), "classifies 0 shaders as NO_SHADERS_FORMAT: " + dNoSh.category);

        File workOom = new File(tmp, "diag_oom");
        new File(workOom, "ondevice/logs").mkdirs();
        Files.write(new File(workOom, "ondevice/logs/shaders.log").toPath(),
                "Error: worker killed by SIGKILL (out of memory)\n".getBytes(StandardCharsets.UTF_8));
        PnkDraftBuilder.Diagnosis dOom = PnkDraftBuilder.diagnose(workOom, null, "01008D4007A1E000");
        check("OUT_OF_MEMORY".equals(dOom.category), "classifies OOM: " + dOom.category);

        System.out.println("PASS_STAGE1");
    }
}
"""

C_BOOT_HARNESS = r"""
#include "profile_rt.h"
#include "pack_modules.h"
#include "guest_layout.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int main(int argc, char **argv) {
    if (argc < 4) {
        fprintf(stderr, "usage: boot_sim <pack_dir> <expected_tid> <expected_mods_csv>\n");
        return 2;
    }
    const char *pack_dir = argv[1];
    const char *exp_tid = argv[2];
    const char *exp_csv = argv[3];

    char prof_path[1024];
    snprintf(prof_path, sizeof prof_path, "%s/profile.bin", pack_dir);
    const char *err = profile_rt_load(prof_path);
    if (err) {
        fprintf(stderr, "profile_rt_load failed: %s\n", err);
        return 10;
    }
    if (strcmp(g_profile.id, exp_tid) != 0) {
        fprintf(stderr, "profile id mismatch: got %s expected %s\n", g_profile.id, exp_tid);
        return 11;
    }
    if (g_profile.program_id == 0) {
        fprintf(stderr, "profile program_id is 0\n");
        return 12;
    }

    char pm[512];
    const char *names[DM_PROFILE_MODULES_CAP];
    int n = pack_modules(pack_dir, pm, sizeof pm, names, DM_PROFILE_MODULES_CAP);
    if (n <= 0) {
        fprintf(stderr, "pack_modules returned %d\n", n);
        return 13;
    }
    if ((unsigned)n != g_profile.nmod) {
        fprintf(stderr, "nmod mismatch: pack.tsv=%d profile.bin=%u\n", n, g_profile.nmod);
        return 14;
    }
    if (strcmp(names[0], "main") != 0) {
        fprintf(stderr, "first module must be main, got %s\n", names[0]);
        return 15;
    }
    if (strcmp(names[n - 1], "sdk") != 0) {
        fprintf(stderr, "last module must be sdk, got %s\n", names[n - 1]);
        return 16;
    }

    char joined[512] = {0};
    for (int i = 0; i < n; i++) {
        if (strcmp(names[i], "rtld") == 0 || strcmp(g_profile.modules[i], "rtld") == 0) {
            fprintf(stderr, "FATAL: rtld must NEVER be in loaded modules\n");
            return 17;
        }
        if (strcmp(names[i], g_profile.modules[i]) != 0) {
            fprintf(stderr, "module[%d] mismatch: pack=%s profile=%s\n", i, names[i], g_profile.modules[i]);
            return 18;
        }
        if (i > 0) strcat(joined, ",");
        strcat(joined, names[i]);
    }
    if (strcmp(joined, exp_csv) != 0) {
        fprintf(stderr, "modules csv mismatch: got %s expected %s\n", joined, exp_csv);
        return 19;
    }

    guest_alias_t gl = guest_alias(
        g_profile.mem_reserve, g_profile.mem_alias, g_profile.address_space, 0, NULL, 4096);
    if (gl.from != GL_SWITCH || gl.alias != GL_SWITCH_ALIAS_39) {
        fprintf(stderr, "unexpected guest_alias layout: from=%d alias=%llu\n",
                gl.from, (unsigned long long)gl.alias);
        return 20;
    }
    if (gl.reserve <= gl.alias + g_profile.mem_stack) {
        fprintf(stderr, "reserve too small for alias + stack\n");
        return 21;
    }
    if (g_profile.app_pool < 0xCD500000ULL) {
        fprintf(stderr, "app_pool below Switch 1 floor: %#llx\n",
                (unsigned long long)g_profile.app_pool);
        return 22;
    }
    printf("BOOT_SIM_OK tid=%s mods=%s alias=%lluMB\n",
           g_profile.id, joined, (unsigned long long)(gl.alias >> 20));
    return 0;
}
"""


def fake_nso(bid_hex: str) -> bytes:
    return b"NSO0" + (b"\x00" * (0x40 - 4)) + bytes.fromhex(bid_hex) + (b"\x00" * 0x40)


def fake_npdm(tid_hex: str) -> bytes:
    npdm = bytearray(0xA0)
    npdm[0:4] = b"META"
    npdm[0x0C] = 0x01  # 64-bit AArch64
    struct.pack_into("<II", npdm, 0x70, 0x80, 0x20)
    npdm[0x80:0x84] = b"ACI0"
    struct.pack_into("<Q", npdm, 0x90, int(tid_hex, 16))
    return bytes(npdm)


class TestPnkToFirstBootSimulation(unittest.TestCase):
    def test_full_pnk_to_first_boot_pipeline(self):
        cc = shutil.which("cc") or shutil.which("clang") or shutil.which("gcc")
        self.assertIsNotNone(cc, "A C compiler (cc/clang/gcc) is required for Stage 6 C host boot simulation")

        for p in (str(ROOT / "games"), str(ROOT / "packer"), str(ROOT / "scripts")):
            if p not in sys.path:
                sys.path.insert(0, p)
        import game as gamepy
        import dmsh_chain
        import pack_android

        cases = [
            ("case_a", "0100999988880001", ["main", "subsdk0", "sdk"]),
            ("case_b", "0100999988880002", ["main", "sdk"]),
            ("case_c", "0100999988880003", ["main", "subsdk0", "subsdk1", "sdk"]),
        ]

        with tempfile.TemporaryDirectory() as td:
            d = Path(td)

            # Prepare 3 realistic Switch game dumps (all include rtld in ExeFS, as real Switch dumps do!)
            for cname, tid, expected_mods in cases:
                exefs = d / cname / "dump/updates/65536/exefs"
                romfs = d / cname / "dump/updates/65536/romfs"
                exefs.mkdir(parents=True)
                romfs.mkdir(parents=True)
                (exefs / "main.npdm").write_bytes(fake_npdm(tid))
                (exefs / "rtld").write_bytes(fake_nso("aa" * 16))
                for idx, m in enumerate(expected_mods):
                    (exefs / m).write_bytes(fake_nso(f"{idx + 1:02x}" * 16))

            # Stage 1-3: Compile and run real Java PnkDraftBuilder
            stage1_java = d / "PnkToBootStage1.java"
            stage1_java.write_text(JAVA_STAGE1, encoding="utf-8")
            classes = d / "classes"
            classes.mkdir()
            rc_c = subprocess.run(
                [
                    "javac", "-d", str(classes),
                    str(ROOT / "app/src/main/java/dev/peanuts/online/Ed25519.java"),
                    str(SRC / "ToolOverlay.java"),
                    str(SRC / "PnkDraftBuilder.java"),
                    str(stage1_java),
                ],
                capture_output=True, text=True,
            )
            self.assertEqual(rc_c.returncode, 0, f"javac failed:\n{rc_c.stderr}")
            rc_r = subprocess.run(
                ["java", "-cp", str(classes), "PnkToBootStage1", str(d)],
                capture_output=True, text=True,
            )
            self.assertEqual(rc_r.returncode, 0, f"Stage 1 Java failed:\n{rc_r.stdout}\n{rc_r.stderr}")
            self.assertIn("PASS_STAGE1", rc_r.stdout)

            # Build real C host first-boot simulator binary once (profile_rt.c + pack_modules.h + guest_layout.h)
            c_dir = d / "c_boot"
            c_dir.mkdir()
            rc_stamp = subprocess.run(
                [
                    sys.executable,
                    str(ROOT / "engine/peanuts/profile/gen_runtime_profile.py"),
                    "schema-stamp", str(c_dir / "schema_stamp.h"),
                ],
                capture_output=True, text=True,
            )
            self.assertEqual(rc_stamp.returncode, 0, f"schema-stamp failed:\n{rc_stamp.stderr}")
            boot_c = c_dir / "boot_sim.c"
            boot_c.write_text(C_BOOT_HARNESS, encoding="utf-8")
            boot_bin = c_dir / "boot_sim"
            rc_cc = subprocess.run(
                [
                    cc, "-O2", "-Wall", "-Wextra",
                    f"-I{c_dir}",
                    f"-I{ROOT / 'engine/peanuts/profile'}",
                    f"-I{ROOT / 'engine/host'}",
                    str(boot_c),
                    str(ROOT / "engine/peanuts/profile/profile_rt.c"),
                    "-o", str(boot_bin),
                ],
                capture_output=True, text=True,
            )
            self.assertEqual(rc_cc.returncode, 0, f"C boot harness compile failed:\n{rc_cc.stderr}")

            # Stage 4-6: Run real pack_android.py + real C host boot verifier for all 3 game layouts
            vk_v = pack_android.vk_chain()
            for cname, tid, expected_mods in cases:
                games_dir = d / cname / "stage/dm/games"
                prof_dir = games_dir / tid
                out = d / cname / "pack_out"
                out.mkdir()
                for m in expected_mods:
                    (out / f"{m}.patched.bin").write_bytes(b"\x00" * 64)
                    (out / f"{m}.fixups.tsv").write_text("", encoding="utf-8")
                    (out / f"{m}.android.key").write_text("dummykey\n", encoding="utf-8")

                g = gamepy.Game(prof_dir)
                lib = d / cname / "lib" / f"v-{vk_v}"
                lib.mkdir(parents=True)
                (lib / "dmsh_vk.lib").write_bytes(b"DMSH" + b"\x00" * 128)
                dmsh_chain.write_stamp(str(lib), tid, dmsh_chain.inputs(g))

                env = dict(os.environ, DM_GAME=tid, DM_GAMES_DIR=str(games_dir))
                res_pack = subprocess.run(
                    [
                        sys.executable, str(ROOT / "scripts/pack_android.py"),
                        str(d / cname / "dump"), "--version", "65536",
                        "--out", str(out),
                        "--shader-cache", str(d / cname / "lib"),
                        "--keep-code", "-j", "1", "--in-process",
                        "--made-by", "app 0.1-bringup", "--own-profile",
                    ],
                    env=env, capture_output=True, text=True,
                )
                self.assertEqual(
                    res_pack.returncode, 0,
                    f"{cname} pack_android.py failed:\nSTDOUT:\n{res_pack.stdout}\nSTDERR:\n{res_pack.stderr}",
                )

                res_boot = subprocess.run(
                    [str(boot_bin), str(out), tid, ",".join(expected_mods)],
                    capture_output=True, text=True,
                )
                self.assertEqual(
                    res_boot.returncode, 0,
                    f"{cname} C boot sim failed:\nSTDOUT:\n{res_boot.stdout}\nSTDERR:\n{res_boot.stderr}",
                )
                self.assertIn(f"BOOT_SIM_OK tid={tid}", res_boot.stdout)

            # Negative / security mutation checks: C boot verifier MUST reject poisoned rtld & corrupt profile.bin
            bad_pack = d / "bad_rtld_pack"
            shutil.copytree(d / "case_a/pack_out", bad_pack)
            pack_tsv = (bad_pack / "pack.tsv").read_text(encoding="utf-8")
            (bad_pack / "pack.tsv").write_text(
                pack_tsv.replace("modules\tmain subsdk0 sdk\n", "modules\tmain rtld sdk subsdk0\n"),
                encoding="utf-8",
            )
            res_bad_rtld = subprocess.run(
                [str(boot_bin), str(bad_pack), "0100999988880001", "main,subsdk0,sdk"],
                capture_output=True, text=True,
            )
            self.assertNotEqual(res_bad_rtld.returncode, 0, "C boot sim failed to reject rtld in pack.tsv")

            corrupt_pack = d / "corrupt_profile_pack"
            shutil.copytree(d / "case_a/pack_out", corrupt_pack)
            (corrupt_pack / "profile.bin").write_bytes(b"BAD!" + b"\x00" * 32)
            res_corrupt = subprocess.run(
                [str(boot_bin), str(corrupt_pack), "0100999988880001", "main,subsdk0,sdk"],
                capture_output=True, text=True,
            )
            self.assertNotEqual(res_corrupt.returncode, 0, "C boot sim failed to reject corrupt profile.bin")

            # Verify Prepare.java invalidates stale packs containing rtld so Rebuild / "Build what needs building" never skips them
            prep_src = (ROOT / "app/src/main/java/dev/peanuts/build/Prepare.java").read_text(encoding="utf-8")
            self.assertGreaterEqual(
                prep_src.count("PnkDraftBuilder.packHasRtld(packDir)"), 2,
                "Prepare.java must check PnkDraftBuilder.packHasRtld(packDir) in both run0() and current()",
            )


if __name__ == "__main__":
    unittest.main()
