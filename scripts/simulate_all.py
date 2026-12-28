#!/usr/bin/env python3
"""Unified pre-change & pre-CI simulator for Peanuts Native.

Simulates what can go wrong BEFORE you commit, build an APK, or test on-device across
every part of the pipeline:
  1. PNK -> Build -> C Host First Boot (Java PnkDraftBuilder, pack_android.py, profile_rt.c)
  2. Shader Tools & Overlays (registry collisions, digest closure, isolated dm_pack.c RUNNER)
  3. Android UI & Wiring (cross-class & same-class Java symbols, request codes, import wiring)
  4. Engine & Runtime Profile (schema/regions, host defaults, Vulkan/NVN impact checks)
  5. Game Profiles (table/ID/manifest/address-space checks)

Usage:
  python3 scripts/simulate_all.py                # Auto-detects changed files (or runs core suite)
  python3 scripts/simulate_all.py --full         # Runs all 5 simulation layers
  python3 scripts/simulate_all.py --layer pnk    # Runs one layer (pnk|tools|ui|engine|profiles)
  python3 scripts/simulate_all.py --check-overlay /path/to/overlay.zip  # Preflight an overlay ZIP
"""
import argparse
import ast
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

LAYERS = {
    "pnk": {
        "title": "1. PNK -> Build -> C Host First Boot",
        "risk": "Broken .pnk kits, rtld/module boot crashes, Retry table loss, or profile.bin schema errors",
        "paths": ("app/src/main/java/dev/peanuts/build/", "app/src/ondevice/", "scripts/pack_android.py", "engine/peanuts/profile/", "tests/test_pnk"),
        "tests": [
            "tests/test_preflight_check.py",
            "tests/test_pnk_to_boot_sim.py",
            "tests/test_inapp_pnk_maker.py",
            "tests/test_pnk_importer.py",
            "tests/test_pnk_trust.py",
        ],
    },
    "tools": {
        "title": "2. Shader Tools, Formats & Overlays",
        "risk": "0-shader scans, magic/tag collisions, missing overlay imports, or broken split digests",
        "paths": ("packer/", "tests/test_shader", "tests/test_split", "tests/test_ondevice"),
        "tests": [
            "tests/test_shader_readers.py",
            "tests/test_split_digest_closure.py",
            "tests/test_ondevice_lz4.py",
            "tests/test_runtime_shader_map.py",
        ],
    },
    "ui": {
        "title": "3. Android UI, Symbols & Request Codes",
        "risk": "Gradle compile errors, missing Java methods/constants, or colliding Android picker codes",
        "paths": ("app/src/main/java/dev/peanuts/ui/", "tests/test_first_import.py", "tests/test_request_codes.py"),
        "tests": [
            "tests/test_first_import.py",
            "tests/test_request_codes.py",
        ],
    },
    "engine": {
        "title": "4. Game Engine & Runtime Profile",
        "risk": "Runtime profile drift, host default regressions, or Vulkan/NVN pipeline breakage",
        "paths": ("engine/", "tests/test_gen_runtime_profile", "tests/test_runtime_profile", "tests/test_host_defaults", "tests/test_vk_impact"),
        "tests": [
            "tests/test_gen_runtime_profile_mods.py",
            "tests/test_runtime_profile_regions.py",
            "tests/test_host_defaults_on.py",
            "tests/test_vk_impact.py",
        ],
    },
    "profiles": {
        "title": "5. Game Profiles & Tables",
        "risk": "Invalid game.tsv keys, bad Title IDs, or broken address-space/manifest metadata",
        "paths": ("games/", "tests/test_tables.py", "tests/test_game_ids.py", "tests/test_profile_manifest.py"),
        "tests": [
            "tests/test_profile_manifest.py",
        ],
    },
}


def changed_files() -> list[str]:
    files = set()
    for cmd in (
        ["git", "-C", str(ROOT), "diff", "--name-only", "HEAD"],
        ["git", "-C", str(ROOT), "diff", "--name-only", "--cached"],
        ["git", "-C", str(ROOT), "ls-files", "--others", "--exclude-standard"],
    ):
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode == 0:
            for line in r.stdout.splitlines():
                if line.strip():
                    files.add(line.strip())
    return sorted(files)


def select_layers(requested: list[str] | None, full: bool) -> list[str]:
    if full:
        return list(LAYERS.keys())
    if requested:
        return requested
    diff = changed_files()
    if not diff:
        return ["pnk", "tools", "ui"]
    picked = []
    for key, spec in LAYERS.items():
        if any(f.startswith(p) for f in diff for p in spec["paths"]):
            picked.append(key)
    # Always include pnk+ui when Java/packer changes to guard cross-layer regressions
    if not picked:
        return ["pnk", "tools", "ui"]
    return picked


def check_overlay_zip(zip_path: Path) -> int:
    print(f"==> Preflight checking tool overlay: {zip_path}")
    if not zip_path.is_file():
        print(f"[FAIL] Overlay file not found: {zip_path}")
        return 1
    errors = []
    files = {}
    manifest = {}
    try:
        with zipfile.ZipFile(zip_path, "r") as z:
            for info in z.infolist():
                if info.is_dir():
                    continue
                name = info.filename
                if name.startswith("/") or ".." in Path(name).parts:
                    errors.append(f"Unsafe path traversal entry: {name}")
                    continue
                data = z.read(info)
                if name == "manifest.tsv":
                    for line in data.decode("utf-8", errors="replace").splitlines():
                        if "\t" in line and not line.startswith("#"):
                            k, v = line.split("\t", 1)
                            manifest[k.strip()] = v.strip()
                else:
                    if not (name.startswith("packer/") and (name.endswith(".py") or name.endswith(".tsv"))):
                        errors.append(f"Disallowed file outside packer/**/*.py|tsv: {name}")
                    files[name] = data
    except zipfile.BadZipFile as e:
        print(f"[FAIL] Corrupt ZIP: {e}")
        return 1

    if not manifest:
        errors.append("Missing manifest.tsv")
    else:
        h = hashlib.sha256()
        for rel in sorted(files):
            data = files[rel]
            h.update(rel.encode("utf-8") + b"\0" + str(len(data)).encode("ascii") + b"\0" + data + b"\n")
        calc = h.hexdigest()
        want = manifest.get("tree_sha256", "")
        if want and want != calc:
            errors.append(f"tree_sha256 mismatch: manifest={want} actual={calc}")
        print(f"    version={manifest.get('version', '?')} files={len(files)} tree_sha256={calc[:16]}…")

    # Syntax-check every .py file in the overlay
    for rel, data in sorted(files.items()):
        if rel.endswith(".py"):
            try:
                ast.parse(data.decode("utf-8"), filename=rel)
            except SyntaxError as e:
                errors.append(f"Python syntax error in {rel}:{e.lineno}: {e.msg}")

    if errors:
        for e in errors:
            print(f"[FAIL] {e}")
        return 1
    print("[PASS] Overlay manifest, allowlist, SHA-256 tree hash, and Python syntax all valid.")
    return 0


def run_engine_c_checks() -> tuple[bool, float, str]:
    """Compile & run fast native C engine invariants (NVN deferred pool bind + Vulkan buffer-texture copy wrap)."""
    t0 = time.monotonic()
    cc = shutil.which("cc") or shutil.which("clang") or shutil.which("gcc")
    # 1. Verify NVN SetTexturePool/SetSamplerPool guard against NULL command memory (UE3 first-frame crash).
    nvn_rec = (ROOT / "engine/gfx/nvn/nvn_record.c").read_text(encoding="utf-8")
    nvn_cmd = (ROOT / "engine/gfx/nvn/nvn_cmdmem.c").read_text(encoding="utf-8")
    for fn in ("nvnCommandBufferSetTexturePool", "nvnCommandBufferSetSamplerPool"):
        idx = nvn_rec.find(f"NVN({fn},")
        if idx < 0:
            return False, time.monotonic() - t0, f"Missing {fn} in engine/gfx/nvn/nvn_record.c"
        body = nvn_rec[idx : idx + 320]
        if "!o->cur" not in body:
            return False, time.monotonic() - t0, f"{fn} lacks !o->cur guard (crashes when called before AddCommandMemory)"
    if "pending_tex_pool" not in nvn_cmd or "pending_samp_pool" not in nvn_cmd:
        return False, time.monotonic() - t0, "cmd_alloc_keep missing pending_tex_pool/pending_samp_pool flush"

    # 2. Compile & run engine/host/tests/t_android_tbuf.c (1D -> 2D row-wrapped copy_bt + static buffer-texture logic).
    tbuf_test = ROOT / "engine/host/tests/t_android_tbuf.c"
    if cc and tbuf_test.is_file():
        with tempfile.TemporaryDirectory() as td:
            bin_path = Path(td) / "t_android_tbuf"
            comp = subprocess.run(
                [cc, "-O2", "-I", str(ROOT / "engine/gfx/vk_android"), str(tbuf_test), "-o", str(bin_path)],
                capture_output=True, text=True,
            )
            if comp.returncode != 0:
                return False, time.monotonic() - t0, f"t_android_tbuf.c compile failed:\n{comp.stderr[-400:]}"
            run = subprocess.run([str(bin_path)], capture_output=True, text=True)
            if run.returncode != 0:
                return False, time.monotonic() - t0, f"t_android_tbuf.c failed:\n{run.stdout}\n{run.stderr}"

    # 3. Verify movie::SetAllocator OOM fallback hook in hle_movie.c + compile & run t_movie_alloc.c.
    hle_movie = (ROOT / "engine/host/hle_movie.c").read_text(encoding="utf-8")
    if "_ZN5movie12SetAllocatorEPFPvmmS0_EPFvS0_S0_EPFS0_S0_mS0_ES0_" not in hle_movie:
        return False, time.monotonic() - t0, "hle_movie.c missing movie::SetAllocator host fallback hook"
    ma_test = ROOT / "engine/host/tests/t_movie_alloc.c"
    if cc and ma_test.is_file():
        with tempfile.TemporaryDirectory() as td:
            bin_path = Path(td) / "t_movie_alloc"
            comp = subprocess.run(
                [cc, "-O2", "-pthread", "-I", str(ROOT / "engine/host"), str(ma_test), "-o", str(bin_path)],
                capture_output=True, text=True,
            )
            if comp.returncode != 0:
                return False, time.monotonic() - t0, f"t_movie_alloc.c compile failed:\n{comp.stderr[-400:]}"
            run = subprocess.run([str(bin_path)], capture_output=True, text=True)
            if run.returncode != 0:
                return False, time.monotonic() - t0, f"t_movie_alloc.c failed:\n{run.stdout}\n{run.stderr}"
    return True, time.monotonic() - t0, "C engine checks passed"


def run_layer(key: str, verbose: bool) -> tuple[bool, float, str]:
    spec = LAYERS[key]
    existing = [t for t in spec["tests"] if (ROOT / t).is_file()]
    if not existing:
        return True, 0.0, "no test files found"
    t0 = time.monotonic()
    cmd = [sys.executable, "-m", "unittest", *existing]
    if verbose:
        cmd.append("-v")
    res = subprocess.run(cmd, cwd=str(ROOT), capture_output=True, text=True)
    if res.returncode != 0:
        dt = time.monotonic() - t0
        tail = "\n".join((res.stdout + "\n" + res.stderr).strip().splitlines()[-25:])
        return False, dt, tail
    if key == "engine":
        c_ok, _, c_info = run_engine_c_checks()
        if not c_ok:
            return False, time.monotonic() - t0, c_info
    dt = time.monotonic() - t0
    return True, dt, f"{len(existing)} suites passed"


def main() -> int:
    ap = argparse.ArgumentParser(description="Peanuts Native pre-change & pre-CI simulator")
    ap.add_argument("--full", action="store_true", help="Run all 5 simulation layers")
    ap.add_argument("--layer", action="append", choices=list(LAYERS.keys()), help="Run specific layer(s)")
    ap.add_argument("--check-overlay", type=Path, help="Preflight-check a tool overlay .zip before deploying")
    ap.add_argument("--check-game", type=Path, help="Run Two-Gate preflight handshake on a game dump folder")
    ap.add_argument("--profile", type=Path, help="Profile folder (with game.tsv) for --check-game")
    ap.add_argument("--repair", action="store_true", help="Auto-repair all Gate 1 issues during --check-game")
    ap.add_argument("-v", "--verbose", action="store_true", help="Verbose unittest output")
    args = ap.parse_args()

    if args.check_overlay:
        return check_overlay_zip(args.check_overlay)
    if args.check_game:
        cmd = [sys.executable, str(ROOT / "packer/preflight_check.py"), "--dump", str(args.check_game)]
        if args.profile:
            cmd += ["--profile", str(args.profile)]
        if args.repair:
            cmd.append("--repair")
        return subprocess.call(cmd, cwd=str(ROOT))

    layers = select_layers(args.layer, args.full)
    print(f"==> Peanuts Native Preflight Simulator ({len(layers)} layer(s): {', '.join(layers)})")
    any_fail = False
    for key in layers:
        spec = LAYERS[key]
        ok, dt, info = run_layer(key, args.verbose)
        tag = "PASS" if ok else "FAIL"
        print(f"[{tag}] {spec['title']} ({dt:.1f}s)")
        if not ok:
            any_fail = True
            print(f"       What this prevents: {spec['risk']}")
            for line in info.splitlines():
                print(f"       | {line}")
    if any_fail:
        print("\nRESULT: FAILED — fix the issues above before pushing or building an APK.")
        return 1
    print("\nRESULT: ALL SIMULATIONS PASSED — safe to push & build APK.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
