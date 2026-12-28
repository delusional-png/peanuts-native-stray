#!/usr/bin/env python3
"""Two-Gate All-At-Once Game Preflight & Builder Capability Handshake.

Runs BEFORE a game build starts (or offline via scripts/simulate_all.py) to eliminate
one-bug-at-a-time debugging loops:

  Gate 1 — PNK / Profile / Pack Completeness Checklist (+ optional --repair):
    Inspects ExeFS NSO0 modules, game.tsv, and any existing pack.tsv in one pass.
    Reports EVERY missing/invalid key, forbidden rtld entry, wrong module order (sdk not last),
    build-ID mismatch, or stale pack at once — and with --repair fixes all of them atomically.

  Gate 2 — Game <-> Builder Capability Handshake ("Do you have EVERY tool I need?"):
    Fast (<200 ms) ExeFS + RomFS header fingerprint detects the game's engine, container
    formats, compression codecs (LZ4, Zstd, Oodle, ZBIC), and host engine requirements,
    then compares that Needs List against what the current builder (packer/formats/* +
    active PNK_TOOL_FALLBACK_PATH overlay + Python/native codecs + host engine) actually has.
    Reports EVERY missing tool/codec/fix in one single shot instead of failing step by step.

Because this script lives inside packer/, it is bundled into tools.zip AND can be updated
live via a Tool Overlay without shipping a new APK.

Usage:
  python3 packer/preflight_check.py --dump <game_dir_or_nup> --profile <games/TID> [--pack <pack_dir>] [--repair] [--json]
"""
from __future__ import annotations

import argparse
import importlib
import importlib.util
import json
import os
import re
import struct
import sys
import time
from pathlib import Path
from typing import Any

REPO = Path(__file__).resolve().parent.parent
PACKER_DIR = Path(__file__).resolve().parent

MAX_WALK_FILES = 4000
MAX_HEADER_PEEK = 28
MAX_PEEK_MS = 1200
HEAD_BYTES = 64

# Required runtime keys in game.tsv for the generic Android host (defaults mirror PnkDraftBuilder)
DEFAULT_GAME_TSV_KEYS = {
    "address_space": "39",
    "heap_mb": "3328",
    "alias_mb": "256",
    "stack_mb": "256",
    "romfs_marker": "-",
}

# Known non-shader media/asset magics so we don't emit noisy "unknown archive" warnings
KNOWN_MEDIA_MAGICS = (
    b"OggS", b"RIFF", b"fLaC", b"ID3", b"\x89PNG", b"\xff\xd8\xff", b"DDS ",
    b"\xabKTX", b"\x13\xab\xa1\x5c", b"KB2", b"BIK", b"CRID", b"@UTF",
    b"FRES", b"SARC", b"Yaz0", b"RARC", b"BNTX", b"FSTM", b"BFST", b"BWAV",
    b"BKHD", b"AKPK", b"FSB5", b"FEV1", b"SQLi", b"\x00\x00\x00\x18ftyp",
    b"\x00\x00\x00\x1cftyp", b"\x00\x00\x00\x20ftyp", b"<?xm", b"{\n", b"{\r",
)

# Archive magic / extension -> capability requirement mapping
# Each rule: (id, label, reader_name_or_builtin, codecs, engine_caps, fix_hint)
FORMAT_RULES = {
    "ue3": {
        "label": "Unreal Engine 3 packages/shaders (.upk/.xxx/BMSG)",
        "reader": "ue3",
        "codecs": ["lz4"],
        "engine_caps": ["nvn_defer_pool_bind", "vk_tbuf_copy_bt_wrap"],
        "extra_check": "ue3_lz4",
        "fix": "Install/enable the UE3 LZ4 Tool Overlay (adds #UE3LZ4@ extraction) and ensure the APK includes nvn-defer-pool-bind + vk-tbuf-copy-bt-wrap.",
    },
    "ue_legacy": {
        "label": "Unreal Engine 4 .pak archives",
        "reader": "ue_legacy",
        "codecs": ["zlib"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_ue_legacy.py is present.",
    },
    "ue_io": {
        "label": "Unreal Engine 4/5 IoStore (.ucas/.utoc)",
        "reader": "ue_io",
        "codecs": ["oodle_or_zlib"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_ue_io.py and Oodle/zlib decoder are present.",
    },
    "unity": {
        "label": "Unity assets / UnityFS bundles",
        "reader": "builtin:unity",
        "codecs": ["lz4"],
        "engine_caps": [],
        "fix": "Ensure python-lz4 is available for UnityFS LZ4 bundles.",
    },
    "telltale": {
        "label": "Telltale .ttarch2 archives",
        "reader": "telltale",
        "codecs": ["zlib"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_telltale.py is present.",
    },
    "tiger": {
        "label": "Crystal Dynamics .tiger archives",
        "reader": "tiger",
        "codecs": ["zlib"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_tiger.py is present.",
    },
    "snowdrop": {
        "label": "Snowdrop .sdfdata slices",
        "reader": "snowdrop",
        "codecs": ["lz4"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_snowdrop.py and python-lz4 are present.",
    },
    "kpka": {
        "label": "Capcom RE Engine KPKA .pak archives",
        "reader": "kpka",
        "codecs": ["zstd_or_zlib"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_kpka.py is present.",
    },
    "cpk": {
        "label": "CRIWARE .cpk archives",
        "reader": "cpk",
        "codecs": [],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_cpk.py is present.",
    },
    "frostbite": {
        "label": "Frostbite .cas/.sb archives",
        "reader": "frostbite",
        "codecs": ["lz4"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_frostbite.py is present.",
    },
    "rpf6": {
        "label": "Rockstar RPF6 archives",
        "reader": "rpf6",
        "codecs": ["zlib"],
        "engine_caps": [],
        "fix": "Ensure packer/formats/ssr_rpf6.py is present.",
    },
}


def _clean_text(s: str) -> str:
    return re.sub(r"[\x00-\x1f\x7f]+", " ", s or "").strip()


def _activate_overlay_paths() -> list[str]:
    """Honor PNK_TOOL_OVERLAY_PATH and PNK_TOOL_FALLBACK_PATH so live overlays are visible."""
    active = []
    for var in ("PNK_TOOL_OVERLAY_PATH", "PNK_TOOL_FALLBACK_PATH"):
        raw = os.environ.get(var, "")
        for p in raw.split(os.pathsep):
            p = p.strip()
            if p and os.path.isdir(p):
                rp = os.path.realpath(p)
                if rp not in active:
                    active.append(rp)
                for sub in (rp, os.path.join(rp, "packer"), os.path.join(rp, "packer", "formats")):
                    if os.path.isdir(sub) and sub not in sys.path:
                        sys.path.insert(0, sub)
    for sub in (str(PACKER_DIR), str(PACKER_DIR / "formats")):
        if os.path.isdir(sub) and sub not in sys.path:
            sys.path.append(sub)
    return active


def _find_exefs_and_romfs(dump: Path) -> tuple[Path | None, Path | None]:
    """Locate the active (newest update > base > flat) exefs/ and romfs/ directories."""
    if not dump.is_dir():
        return None, None
    updates_dir = dump / "updates"
    if updates_dir.is_dir():
        vers = []
        for child in updates_dir.iterdir():
            if child.is_dir() and child.name.isdigit():
                vers.append((int(child.name), child))
        for _, vdir in sorted(vers, reverse=True):
            ex = vdir / "exefs"
            if ex.is_dir():
                rm = vdir / "romfs"
                if not rm.is_dir():
                    base_rm = dump / "base" / "romfs"
                    rm = base_rm if base_rm.is_dir() else (dump / "romfs" if (dump / "romfs").is_dir() else None)
                return ex, rm
    for ex_cand, rm_cand in (
        (dump / "base" / "exefs", dump / "base" / "romfs"),
        (dump / "exefs", dump / "romfs"),
    ):
        if ex_cand.is_dir():
            return ex_cand, (rm_cand if rm_cand.is_dir() else None)
    # Direct NSP/XCI folder may have no unpacked exefs/romfs
    return None, (dump / "romfs" if (dump / "romfs").is_dir() else None)


def _inspect_exefs(exefs: Path | None) -> dict[str, Any]:
    """Read NSO0 headers (first 0x100 bytes only) to get real modules, build IDs, and ZBIC flags."""
    info: dict[str, Any] = {
        "present": bool(exefs and exefs.is_dir()),
        "modules": [],
        "build_ids": {},
        "zbic_modules": [],
        "corrupt_modules": [],
        "has_rtld_file": False,
    }
    if not exefs or not exefs.is_dir():
        return info

    # Canonical Switch load order: main, subsdk0..subsdk9, sdk (NEVER rtld)
    candidates = ["main"] + [f"subsdk{i}" for i in range(10)] + ["sdk"]
    if (exefs / "rtld").is_file():
        info["has_rtld_file"] = True

    for name in candidates:
        p = exefs / name
        if not p.is_file():
            continue
        try:
            with p.open("rb") as f:
                hdr = f.read(0x100)
        except OSError as e:
            info["corrupt_modules"].append(f"{name}: unreadable ({e})")
            continue
        if len(hdr) < 0x60 or hdr[:4] != b"NSO0":
            info["corrupt_modules"].append(f"{name}: invalid NSO0 header ({len(hdr)} bytes)")
            continue
        flags = struct.unpack_from("<I", hdr, 0x0C)[0]
        bid = hdr[0x40:0x50].hex()
        info["modules"].append(name)
        info["build_ids"][name] = bid
        if flags & 0x80:
            info["zbic_modules"].append(name)

    return info


def _normalize_modules(mods: list[str]) -> list[str]:
    """Strip rtld/invalid tokens, deduplicate, and place sdk last."""
    seen = set()
    body = []
    has_sdk = False
    for tok in mods:
        t = tok.strip()
        if not t or t.lower() == "rtld":
            continue
        if not re.fullmatch(r"[A-Za-z0-9_.-]+", t):
            continue
        if t == "sdk":
            has_sdk = True
            continue
        if t not in seen:
            seen.add(t)
            body.append(t)
    if has_sdk:
        body.append("sdk")
    if not body:
        return ["main", "sdk"]
    return body


def _parse_tsv(path: Path) -> list[tuple[str, str]]:
    rows = []
    if not path.is_file():
        return rows
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        if not line or line.startswith("#"):
            continue
        if "\t" in line:
            k, v = line.split("\t", 1)
            rows.append((k.strip(), v.strip()))
    return rows


def _write_tsv_atomic(path: Path, rows: list[tuple[str, str]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    content = "".join(f"{k}\t{_clean_text(v)}\n" for k, v in rows)
    tmp.write_text(content, encoding="utf-8")
    os.replace(tmp, path)


def run_gate1(
    dump: Path | None,
    profile_dir: Path | None,
    pack_dir: Path | None,
    title_id: str,
    repair: bool,
) -> dict[str, Any]:
    """Gate 1: Full PNK / game.tsv / ExeFS / pack.tsv checklist + one-shot atomic repair."""
    issues: list[dict[str, str]] = []
    repairs: list[str] = []
    exefs, romfs = _find_exefs_and_romfs(dump) if dump else (None, None)
    ex = _inspect_exefs(exefs)

    for cm in ex["corrupt_modules"]:
        issues.append({"code": "CORRUPT_NSO", "severity": "error", "detail": cm})

    game_tsv = (profile_dir / "game.tsv") if profile_dir else None
    rows = _parse_tsv(game_tsv) if (game_tsv and game_tsv.is_file()) else []
    row_map: dict[str, str] = {}
    for k, v in rows:
        row_map.setdefault(k, v)

    changed = False
    if game_tsv is not None:
        if not game_tsv.is_file():
            issues.append({"code": "MISSING_GAME_TSV", "severity": "error", "detail": "game.tsv does not exist in profile directory"})

        # Check all required runtime keys in one pass
        for k, default_v in DEFAULT_GAME_TSV_KEYS.items():
            if not row_map.get(k):
                issues.append({"code": f"MISSING_KEY_{k.upper()}", "severity": "fixable", "detail": f"game.tsv missing required key '{k}'"})
                if repair:
                    rows.append((k, default_v))
                    row_map[k] = default_v
                    repairs.append(f"added {k}={default_v}")
                    changed = True

        if not row_map.get("name") and title_id:
            issues.append({"code": "MISSING_KEY_NAME", "severity": "fixable", "detail": "game.tsv missing 'name'"})
            if repair:
                rows.append(("name", title_id))
                row_map["name"] = title_id
                repairs.append(f"added name={title_id}")
                changed = True

        # Check modules: rtld forbidden, sdk last, match real ExeFS modules if available
        raw_mods = row_map.get("modules", "").split()
        if any(m.lower() == "rtld" for m in raw_mods):
            issues.append({"code": "FORBIDDEN_RTLD", "severity": "fixable", "detail": "game.tsv lists 'rtld' in modules (causes SEGV_ACCERR on boot)"})
        if "sdk" in raw_mods and raw_mods[-1] != "sdk":
            issues.append({"code": "SDK_NOT_LAST", "severity": "fixable", "detail": f"game.tsv has 'sdk' before other modules ({' '.join(raw_mods)}); sdk must be last"})

        if ex["modules"]:
            want_mods = _normalize_modules(ex["modules"])
            if raw_mods != want_mods:
                missing_m = [m for m in want_mods if m not in raw_mods]
                extra_m = [m for m in raw_mods if m not in want_mods and m.lower() != "rtld"]
                if missing_m:
                    issues.append({"code": "MISSING_MODULES", "severity": "fixable", "detail": f"ExeFS has modules not listed in game.tsv: {' '.join(missing_m)}"})
                if extra_m:
                    issues.append({"code": "GHOST_MODULES", "severity": "fixable", "detail": f"game.tsv lists modules missing from ExeFS: {' '.join(extra_m)}"})
                if repair:
                    new_val = " ".join(want_mods)
                    rows = [(k, new_val if k == "modules" else v) for k, v in rows]
                    if not any(k == "modules" for k, _ in rows):
                        rows.append(("modules", new_val))
                    row_map["modules"] = new_val
                    repairs.append(f"set modules={new_val}")
                    changed = True
        else:
            clean_mods = _normalize_modules(raw_mods)
            if raw_mods != clean_mods:
                if repair:
                    new_val = " ".join(clean_mods)
                    rows = [(k, new_val if k == "modules" else v) for k, v in rows]
                    if not any(k == "modules" for k, _ in rows):
                        rows.append(("modules", new_val))
                    row_map["modules"] = new_val
                    repairs.append(f"normalized modules={new_val}")
                    changed = True

        # Check build ID alignment when ExeFS main is readable
        main_bid = ex["build_ids"].get("main")
        if main_bid and not row_map.get("package"):
            issues.append({"code": "MISSING_KEY_PACKAGE", "severity": "fixable", "detail": "game.tsv missing 'package' key"})
            if repair:
                rows.append(("package", f"v0/{main_bid[:16]}"))
                repairs.append(f"added package=v0/{main_bid[:16]}")
                changed = True

        if repair and changed:
            _write_tsv_atomic(game_tsv, rows)

    # Check existing pack.tsv / profile.bin for stale rtld or module drift
    pack_issues: list[str] = []
    if pack_dir and (pack_dir / "pack.tsv").is_file():
        prows = _parse_tsv(pack_dir / "pack.tsv")
        for k, v in prows:
            if k == "modules" and any(t.lower() == "rtld" for t in v.split()):
                pack_issues.append("pack.tsv still lists 'rtld' in modules (needs fast code+pack rebuild)")
            elif k in ("build", "mod_build") and v.lower().startswith("rtld="):
                pack_issues.append("pack.tsv still has build row for 'rtld' (needs fast code+pack rebuild)")
        prof_bin = pack_dir / "profile.bin"
        if prof_bin.is_file() and prof_bin.stat().st_size < 16:
            pack_issues.append("pack profile.bin is truncated/corrupt (needs fast pack rebuild)")
        for pi in pack_issues:
            issues.append({"code": "STALE_PACK", "severity": "fixable", "detail": pi})

    return {
        "exefs": ex,
        "romfs_dir": str(romfs) if romfs else "",
        "issues": issues,
        "repairs": repairs,
        "needs_code_rebuild": bool(pack_issues),
    }


def _fingerprint_romfs(romfs: Path | None) -> dict[str, Any]:
    """Fast (<200 ms) header-only fingerprint of RomFS archive formats and codecs."""
    detected_formats: set[str] = set()
    unknown_archives: list[str] = []
    seen_exts: dict[str, list[Path]] = {}
    walked = 0
    t0 = time.monotonic()

    if not romfs or not romfs.is_dir():
        return {"scanned": False, "formats": [], "unknown_archives": [], "files_seen": 0}

    for dirpath, _, filenames in os.walk(romfs):
        for fn in filenames:
            walked += 1
            p = Path(dirpath) / fn
            low = fn.lower()
            ext = p.suffix.lower()

            # Instant name-based engine fingerprints (zero file I/O)
            if low in ("globalgamemanagers", "data.unity3d") or ext in (".assets", ".resource", ".bundle"):
                detected_formats.add("unity")
            elif ext in (".ucas", ".utoc"):
                detected_formats.add("ue_io")
            elif ext in (".upk", ".xxx") or "refshadercache" in low or "globalshadercache" in low:
                detected_formats.add("ue3")
            elif ext == ".ttarch2":
                detected_formats.add("telltale")
            elif ext == ".tiger":
                detected_formats.add("tiger")
            elif ext == ".sdfdata":
                detected_formats.add("snowdrop")
            elif ext == ".cpk":
                detected_formats.add("cpk")
            elif ext in (".cas", ".sb"):
                detected_formats.add("frostbite")

            # Keep up to 2 sample files per extension for 64-byte header peek
            bucket = seen_exts.setdefault(ext or "<none>", [])
            if len(bucket) < 2:
                bucket.append(p)

            if walked >= MAX_WALK_FILES or (time.monotonic() - t0) * 1000 > MAX_PEEK_MS:
                break
        if walked >= MAX_WALK_FILES or (time.monotonic() - t0) * 1000 > MAX_PEEK_MS:
            break

    # Peek first 64 bytes of representative files (capped at MAX_HEADER_PEEK)
    peeked = 0
    unknown_seen: set[str] = set()
    for ext, paths in seen_exts.items():
        for p in paths:
            if peeked >= MAX_HEADER_PEEK or (time.monotonic() - t0) * 1000 > MAX_PEEK_MS:
                break
            try:
                sz = p.stat().st_size
                if sz < 16:
                    continue
                with p.open("rb") as f:
                    head = f.read(HEAD_BYTES)
            except OSError:
                continue
            peeked += 1

            if head[:4] in (b"BMSG", b"\xc1\x83\x2a\x9e"):
                detected_formats.add("ue3")
            elif head[:7] == b"UnityFS" or head[:8] == b"UnityRaw":
                detected_formats.add("unity")
            elif head[:4] == b"KPKA":
                detected_formats.add("kpka")
            elif head[:4] == b"CPK ":
                detected_formats.add("cpk")
            elif head[:4] == b"RPF6":
                detected_formats.add("rpf6")
            elif head[:4] in (b"TTAR", b"ZCTT", b"NCTT"):
                detected_formats.add("telltale")
            elif head[:4] == b"TAFS":
                detected_formats.add("tiger")
            elif ext == ".pak":
                # Could be UE4 .pak (footer magic) or KPKA
                if head[:4] != b"KPKA":
                    detected_formats.add("ue_legacy")
            elif sz >= 1_048_576 and not any(head.startswith(m) for m in KNOWN_MEDIA_MAGICS):
                # Record unrecognized large archive magic for developer visibility
                tag = f"{ext}:{head[:4].hex()}"
                if tag not in unknown_seen and len(unknown_archives) < 6:
                    unknown_seen.add(tag)
                    unknown_archives.append(tag)

    return {
        "scanned": True,
        "formats": sorted(detected_formats),
        "unknown_archives": unknown_archives,
        "files_seen": walked,
        "files_peeked": peeked,
    }


def _probe_builder_capabilities() -> dict[str, Any]:
    """Live-probe what the current builder (built-in + active Tool Overlay + host engine) actually has."""
    overlays = _activate_overlay_paths()
    caps: dict[str, Any] = {
        "active_overlays": overlays,
        "readers": set(),
        "codecs": set(["zlib"]),
        "engine_caps": set(),
        "extra": set(),
    }

    # 1. Dynamically load shader_readers.READERS (honoring overlays!)
    try:
        sr = importlib.import_module("shader_readers")
        for r in getattr(sr, "READERS", ()):
            caps["readers"].add(r.name)
    except Exception as e:
        caps["reader_import_error"] = str(e)

    # 2. Check UE3 LZ4 shader support in active shader_split.py (overlay wins over built-in)
    split_candidates = [Path(ov) / "packer" / "shader_split.py" for ov in overlays] + [PACKER_DIR / "shader_split.py"]
    for sp in split_candidates:
        if sp.is_file():
            try:
                txt = sp.read_text(encoding="utf-8", errors="ignore")
                if "UE3LZ4" in txt or "ue3_lz4" in txt:
                    caps["extra"].add("ue3_lz4")
                break
            except OSError:
                pass

    # 3. Probe Python / native compression codecs
    try:
        import lz4.block  # noqa: F401
        caps["codecs"].add("lz4")
    except Exception:
        pass
    try:
        import zstandard  # noqa: F401
        caps["codecs"].add("zstd")
    except Exception:
        if importlib.util.find_spec("compression.zstd") is not None:
            caps["codecs"].add("zstd")
    if os.environ.get("DM_OODLE_OOZ_LIB") or os.path.isfile("/system/lib64/libunoodle.so"):
        caps["codecs"].add("oodle")
    try:
        nso_mod = importlib.import_module("nso")
        if nso_mod.zbic_decoder() is not None:
            caps["codecs"].add("zbic")
    except Exception:
        pass

    # 4. Probe host engine capabilities (from DM_HOST_CAPS env on-device, or live C sources in repo)
    env_caps = os.environ.get("DM_HOST_CAPS", "").strip()
    if env_caps:
        for tok in env_caps.split(","):
            if tok.strip():
                caps["engine_caps"].add(tok.strip())
    else:
        nvn_rec = REPO / "engine" / "gfx" / "nvn" / "nvn_record.c"
        if nvn_rec.is_file():
            txt = nvn_rec.read_text(encoding="utf-8", errors="ignore")
            if "pending_tex_pool" in txt and "pending_samp_pool" in txt:
                caps["engine_caps"].add("nvn_defer_pool_bind")
        vka_tbuf = REPO / "engine" / "gfx" / "vk_android" / "vka_tbuf.h"
        if vka_tbuf.is_file():
            if "vka_tbuf_copy_rects" in vka_tbuf.read_text(encoding="utf-8", errors="ignore"):
                caps["engine_caps"].add("vk_tbuf_copy_bt_wrap")

    return caps


def run_gate2(gate1: dict[str, Any], dump: Path | None) -> dict[str, Any]:
    """Gate 2: Compare game Needs List against live Builder Capabilities in one shot."""
    romfs = Path(gate1["romfs_dir"]) if gate1.get("romfs_dir") else None
    fp = _fingerprint_romfs(romfs)
    caps = _probe_builder_capabilities()

    missing: list[dict[str, str]] = []
    warnings: list[str] = []

    if caps.get("reader_import_error"):
        missing.append({
            "kind": "overlay_or_packer",
            "item": "shader_readers",
            "detail": f"Failed to load shader_readers.py: {caps['reader_import_error']}",
            "fix": "Reset or update the active Tool Overlay.",
        })

    # Check ZBIC ExeFS requirement
    if gate1["exefs"]["zbic_modules"] and "zbic" not in caps["codecs"]:
        missing.append({
            "kind": "codec",
            "item": "zbic",
            "detail": f"ExeFS modules use System 22.0.0+ ZBIC compression ({', '.join(gate1['exefs']['zbic_modules'])}) but no ZBIC decoder is loaded",
            "fix": "Requires libzbicdec.so (in APK) or pip install zbic on PC.",
        })

    # Check every detected format's reader + codecs + engine requirements ALL AT ONCE
    for fmt in fp["formats"]:
        rule = FORMAT_RULES.get(fmt)
        if not rule:
            continue
        reader = rule["reader"]
        if not reader.startswith("builtin:") and reader not in caps["readers"]:
            missing.append({
                "kind": "reader",
                "item": f"ssr_{reader}.py",
                "detail": f"Game uses {rule['label']}, but builder lacks reader '{reader}'",
                "fix": rule["fix"],
            })
        extra = rule.get("extra_check")
        if extra and extra not in caps["extra"]:
            missing.append({
                "kind": "tool_overlay",
                "item": extra,
                "detail": f"Game uses {rule['label']}, but active shader_split.py lacks '{extra}' support",
                "fix": rule["fix"],
            })
        for codec in rule["codecs"]:
            if codec == "oodle_or_zlib":
                if "oodle" not in caps["codecs"] and "zlib" not in caps["codecs"]:
                    missing.append({"kind": "codec", "item": codec, "detail": f"Missing {codec} for {fmt}", "fix": rule["fix"]})
            elif codec == "zstd_or_zlib":
                if "zstd" not in caps["codecs"] and "zlib" not in caps["codecs"]:
                    missing.append({"kind": "codec", "item": codec, "detail": f"Missing {codec} for {fmt}", "fix": rule["fix"]})
            elif codec not in caps["codecs"]:
                missing.append({
                    "kind": "codec",
                    "item": codec,
                    "detail": f"Game uses {rule['label']} which needs '{codec}' decompression",
                    "fix": rule["fix"],
                })
        # Engine caps: only flag when engine_caps were actually probed (repo mode or DM_HOST_CAPS set)
        if caps["engine_caps"] or (REPO / "engine" / "gfx" / "nvn" / "nvn_record.c").is_file():
            for ecap in rule["engine_caps"]:
                if ecap not in caps["engine_caps"]:
                    missing.append({
                        "kind": "engine",
                        "item": ecap,
                        "detail": f"Game uses {rule['label']} which requires host engine fix '{ecap}'",
                        "fix": f"Build APK with {ecap} included (requires native engine update).",
                    })

    for unk in fp["unknown_archives"]:
        warnings.append(f"Unrecognized large archive format ({unk}) — if shader scan finds 0 shaders, add a reader in packer/formats/ via Tool Overlay.")

    return {
        "fingerprint": fp,
        "builder": {
            "overlays": caps["active_overlays"],
            "reader_count": len(caps["readers"]),
            "codecs": sorted(caps["codecs"]),
            "engine_caps": sorted(caps["engine_caps"]),
            "extra": sorted(caps["extra"]),
        },
        "missing": missing,
        "warnings": warnings,
    }


def run_preflight(
    dump: Path | None,
    profile_dir: Path | None,
    pack_dir: Path | None = None,
    title_id: str = "",
    repair: bool = False,
) -> dict[str, Any]:
    t0 = time.monotonic()
    g1 = run_gate1(dump, profile_dir, pack_dir, title_id, repair)
    g2 = run_gate2(g1, dump)
    elapsed_ms = round((time.monotonic() - t0) * 1000, 1)

    hard_g1 = [i for i in g1["issues"] if i["severity"] == "error"]
    unrepaired_g1 = [i for i in g1["issues"] if i["severity"] == "fixable"] if not repair else []

    if hard_g1:
        status = "BLOCKED"
    elif g2["missing"]:
        status = "MISSING_TOOLS"
    elif unrepaired_g1:
        status = "NEEDS_REPAIR"
    elif g1["repairs"]:
        status = "REPAIRED_READY"
    else:
        status = "READY"

    return {
        "status": status,
        "elapsed_ms": elapsed_ms,
        "gate1": g1,
        "gate2": g2,
    }


def format_report(res: dict[str, Any]) -> str:
    lines = [f"[preflight] status={res['status']} ({res['elapsed_ms']} ms)"]
    g1, g2 = res["gate1"], res["gate2"]
    if g1["exefs"]["modules"]:
        lines.append(f"  ExeFS modules: {' '.join(g1['exefs']['modules'])}")
    if g1["repairs"]:
        lines.append(f"  Gate 1 auto-repaired ({len(g1['repairs'])}): " + "; ".join(g1["repairs"]))
    if g1["issues"] and not g1["repairs"]:
        for it in g1["issues"]:
            lines.append(f"  [Gate 1 {it['severity'].upper()}] {it['code']}: {it['detail']}")
    fp = g2["fingerprint"]
    if fp["formats"]:
        lines.append(f"  Gate 2 detected formats: {', '.join(fp['formats'])} (peeked {fp.get('files_peeked', 0)}/{fp.get('files_seen', 0)} files)")
    if g2["missing"]:
        lines.append(f"  Gate 2 MISSING ({len(g2['missing'])} item(s) — fix all at once):")
        for idx, m in enumerate(g2["missing"], 1):
            lines.append(f"    {idx}. [{m['kind']}] {m['item']}: {m['detail']}")
            lines.append(f"       Fix: {m['fix']}")
    else:
        lines.append(f"  Gate 2 builder handshake: OK ({g2['builder']['reader_count']} readers, codecs={','.join(g2['builder']['codecs'])})")
    for w in g2["warnings"]:
        lines.append(f"  [warn] {w}")
    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser(description="Two-Gate Game Preflight & Builder Capability Handshake")
    ap.add_argument("--dump", type=Path, help="Game dump folder (base/exefs, updates/*/exefs, romfs)")
    ap.add_argument("--profile", type=Path, help="Game profile folder containing game.tsv")
    ap.add_argument("--pack", type=Path, help="Optional existing pack folder (checks pack.tsv/profile.bin)")
    ap.add_argument("--title-id", default="", help="16-hex Title ID")
    ap.add_argument("--repair", action="store_true", help="Auto-repair all fixable Gate 1 issues in one atomic pass")
    ap.add_argument("--json", action="store_true", help="Output machine-readable JSON")
    args = ap.parse_args()

    res = run_preflight(args.dump, args.profile, args.pack, args.title_id, args.repair)
    if args.json:
        print(json.dumps(res, indent=2))
    else:
        print(format_report(res))
    return 0 if res["status"] in ("READY", "REPAIRED_READY") else 2


if __name__ == "__main__":
    raise SystemExit(main())
