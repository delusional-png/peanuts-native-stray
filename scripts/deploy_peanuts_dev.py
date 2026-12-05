#!/usr/bin/env python3
"""Deploy a game profile and optional Python tool overrides to /sdcard/PeanutsDev/ for hot-loading without rebuilding the APK.

Usage:
    python3 scripts/deploy_peanuts_dev.py <TITLE_ID> [--overlay-py <relpath> ...] [--out-dir /sdcard/PeanutsDev]
"""
import argparse
import os
import re
import shutil
import subprocess
import sys
from pathlib import Path

REPO = Path.cwd() if (Path.cwd() / "dm" / "games").is_dir() else Path(__file__).resolve().parents[1]
SKIP_DIRS = {'__pycache__', '.DS_Store', 'bin', 'obj'}
SKIP_GAME_FILES = {'vk_prewarm.bin', 'vk_programs.bin', '.DS_Store'}
VSYNC_KINDS = {'VSYNCS_I32', 'MIN_VSYNCS_I32', 'STEPS_I32', 'EXTRA_VSYNCS_U8', 'MODE_U32', 'TICKS_U32'}
LOCK_LINE_RE = re.compile(r'^\s*\{\s*"([0-9a-f]{32})",\s*"[^"]*",[^,]*,[^,]*,\s*([A-Z0-9_]+)')


def read_lines_stripped(path: Path) -> list[str]:
    return path.read_text(encoding='utf-8').splitlines()


def tsv_rows(game: str, key: str, repo: Path = REPO) -> list[list[str]]:
    t = repo / 'dm/games' / game / 'game.tsv'
    if not t.is_file():
        return []
    rows = []
    prefix = key + '\t'
    for line in read_lines_stripped(t):
        if line.startswith(prefix):
            cols = line.split('\t')
            while cols and cols[-1] == '':
                cols.pop()
            rows.append(cols)
    return rows


def clean_field(s: str) -> str:
    return re.sub(r'[;|]', ',', re.sub(r'[\t\n\\"]', ' ', s)).strip()


def clean_text(s: str) -> str:
    return re.sub(r'[\t\n\\"]', ' ', s)


def define_of(rel_path: str, name: str, repo: Path = REPO) -> str:
    f = repo / rel_path
    if not f.is_file():
        return 'unknown'
    m = re.search(rf'#define\s+{re.escape(name)}\s+"([^"]*)"', f.read_text(encoding='utf-8'))
    return m.group(1) if m else 'unknown'


def shader_keys_of(game: str, repo: Path = REPO) -> set[str]:
    f = repo / 'dm/games' / game / 'shader_map.tsv'
    if not f.is_file():
        return set()
    smap = set()
    for line in read_lines_stripped(f):
        if not line or line.startswith(('#', 'package\t')):
            continue
        cols = line.split('\t')
        if len(cols) > 3:
            smap.add(cols[3])
    seen = repo / 'dm/games' / game / 'shader_seen.tsv'
    if not seen.is_file():
        return smap
    sel = {line[:16] for line in read_lines_stripped(seen) if re.match(r'^[0-9a-f]{16}', line) and line[:16] in smap}
    keys = set(sel)
    for t in ('shader_pairs.tsv', 'pso_pairs.tsv'):
        pf = repo / 'dm/games' / game / t
        if pf.is_file():
            for line in read_lines_stripped(pf):
                s = line.strip()
                if s and not s.startswith('#'):
                    c = s.split()
                    if len(c) == 2 and c[0] in sel and c[1] in smap:
                        keys.add(c[1])
    return keys


def android_builds_of(game: str, repo: Path = REPO) -> list[str]:
    only = [tok for r in tsv_rows(game, 'android_builds', repo) for cell in r[1:] for tok in cell.strip().split() if tok]
    known = [r[1].strip() for r in tsv_rows(game, 'build', repo) if len(r) > 1]
    for v in only:
        if v not in known:
            raise ValueError(f'dm/games/{game}/game.tsv: android_builds names {v}, which no build row has')
    return only


def builds_of(game: str, repo: Path = REPO) -> str:
    only = android_builds_of(game, repo)
    parts = []
    for c in tsv_rows(game, 'build', repo):
        if len(c) < 2:
            continue
        if only and c[1].strip() not in only:
            continue
        m = re.search(r'\d+', c[1])
        ver = m.group(0) if m else c[1]
        disp = f' @{c[2]}' if len(c) > 2 and re.fullmatch(r'\d+(?:\.\d+)+', c[2]) else ''
        rest = ' ' + ' '.join(c[3:])
        parts.append(ver + disp + rest)
    return ';'.join(parts)


def shader_inputs_of(game: str, repo: Path = REPO) -> str:
    banks = tsv_rows(game, 'guest_spirv', repo)
    if banks:
        return 'spirv:' + ':'.join(banks[0][1:5])
    vk = tsv_rows(game, 'guest_vulkan', repo)
    if vk:
        return 'vulkan:' + vk[0][1]
    env = dict(os.environ, DM_GAME=game)
    try:
        r = subprocess.run([sys.executable, str(repo / 'dm/gfx/tools/dmsh_chain.py'), '--inputs'],
                           cwd=repo, env=env, capture_output=True, text=True, check=False)
        out = r.stdout.strip()
        return out if re.fullmatch(r'[0-9a-f]{12}', out) else 'unknown'
    except OSError:
        return 'unknown'


def readiness_rows(game: str, repo: Path = REPO) -> list[list[str]]:
    t = repo / 'dm/games' / game / 'readiness.tsv'
    if not t.is_file():
        return []
    out = []
    for line in read_lines_stripped(t):
        if line.strip() and not line.startswith('#'):
            cols = line.split('\t')
            while cols and cols[-1] == '':
                cols.pop()
            out.append(cols)
    return out


def delta_lines_current(game: str, lines: list[str], repo: Path = REPO) -> bool:
    chain = define_of('dm/gfx/nvn/dmsh_chain_vk.h', 'DMSH_VK_CHAIN', repo)
    if f'version\t{chain}' not in lines:
        return False
    keys = {line[:16] for line in lines if re.match(r'^[0-9a-f]{16}\t', line)}
    return keys == shader_keys_of(game, repo)


def resolution_of(game: str, repo: Path = REPO) -> str:
    rc = tsv_rows(game, 'render_cfg', repo)
    if rc:
        kv = dict(tok.strip().split('=', 1) for tok in rc[0][8:] if '=' in tok)
        rp = [[x.strip() for x in r] for r in tsv_rows(game, 'rt_pool', repo)]
        if not rp:
            pool = '::'
        else:
            tiers = '/'.join(x for x in rp[0][6:] if re.fullmatch(r'\d+=\d+x\d+', x))
            out_h = next((x[6:] for x in rp[0] if x.startswith('out_h=')), '0')
            pool = f"{rp[0][5]}:{tiers}:{out_h}"
        return f"render:{kv.get('min') or '720'}:{kv.get('original') or ''}:{kv.get('max_render') or ''}:{pool}"
    if tsv_rows(game, 'window_fn', repo) or tsv_rows(game, 'res_levels', repo):
        return 'window'
    gs = tsv_rows(game, 'graphics_scale', repo)
    if gs:
        return 'scale:' + ','.join(f'{c[1].strip()}={c[2].strip()}/{c[3].strip()}' for c in gs)
    return ''


def options_of(game: str, repo: Path = REPO) -> str:
    out = []
    patches_all = tsv_rows(game, 'option_patch', repo)
    for c in tsv_rows(game, 'option', repo):
        env = c[1].strip() if len(c) > 1 else ''
        label = c[2].strip() if len(c) > 2 else ''
        desc = c[3].strip() if len(c) > 3 else ''
        mode, implies, needs, group = 'restart', '', '', ''
        patches = '~'.join(','.join([p[2], 'm' + p[3], p[4], p[5]]) for p in patches_all if len(p) > 5 and p[1] == env)
        if len(c) > 4:
            for cell in c[4:]:
                for tok in cell.strip().split():
                    if tok in ('restart', 'live'):
                        mode = tok
                    elif tok.startswith('implies='):
                        implies = tok[len('implies='):].strip()
                    elif tok.startswith('needs='):
                        needs = tok[len('needs='):].strip()
                    elif tok.startswith('group='):
                        group = tok[len('group='):].strip()
        fields = [env, label, desc, mode, implies, needs, patches] + (['group=' + group] if group else [])
        out.append('|'.join(clean_field(x) for x in fields))
    return ';'.join(out)


def scene_of(game: str, repo: Path = REPO) -> str:
    def lbl(c: list[str], name: str) -> str:
        return (' '.join(c[4:]).strip() if len(c) > 4 else name) or name

    overlays = []
    if tsv_rows(game, 'scene_scale_palette', repo):
        for c in tsv_rows(game, 'scene_scale', repo):
            if len(c) >= 4:
                overlays.append('|'.join(clean_field(x) for x in [c[1].strip(), lbl(c, c[1].strip()), c[2].strip(), c[3].strip()]))
    args = []
    for c in tsv_rows(game, 'scene_arg', repo):
        if len(c) >= 5:
            scale = c[2].strip()
            cmd = ' '.join(t.replace('{s}', scale) for t in c[3].strip().split())
            args.append('|'.join(clean_field(x) for x in [c[1].strip(), lbl(c, c[1].strip()), scale, 'arg', cmd]))
    return ';'.join(overlays + args)


def presets_of(game: str, repo: Path = REPO) -> str:
    outs = {}
    for c in tsv_rows(game, 'scene_output', repo):
        if len(c) >= 4 and re.fullmatch(r'\d+x\d+', c[2].strip()):
            outs[c[1].strip()] = (c[2].strip().split('x'), c[3].strip())
    pal = bool(tsv_rows(game, 'scene_scale_palette', repo))
    rows = []
    for c in tsv_rows(game, 'res_preset', repo):
        if len(c) < 4:
            continue
        pid, win, t = c[1].strip(), c[2].strip(), c[3].strip()
        label = (' '.join(c[4:]).strip() if len(c) > 4 else pid) or pid
        if t == 'default':
            m = ('default', '0')
        else:
            mm = re.fullmatch(r'(floor|fixed):(\d+)', t)
            m = (mm.group(1), mm.group(2)) if mm else None
        o = outs.get(win)
        if m is None or (m[0] != 'default' and (not pal or o is None)):
            continue
        row = [pid, label or pid, win, m[0], m[1], o[0][0] if o else '0', o[0][1] if o else '0', o[1] if o else 'open']
        rows.append('|'.join(clean_field(x) for x in row))
    return ';'.join(rows)


def preset_from_of(game: str, repo: Path = REPO) -> str:
    ids = [r.split('|')[0] for r in presets_of(game, repo).split(';') if r]
    out = []
    for c in tsv_rows(game, 'res_preset_from', repo):
        if len(c) >= 3 and re.fullmatch(r'[A-Za-z0-9_-]+', c[1].strip()) and c[2].strip() in ids and c[1].strip() not in ids:
            out.append(f'{c[1].strip()}={c[2].strip()}')
    return ';'.join(out)


def fps_rates_of(game: str, repo: Path = REPO) -> str:
    lock_kinds: dict[str, list[str]] = {}
    fpslock_c = repo / 'dm/host/hle_fpslock.c'
    if fpslock_c.is_file():
        for line in read_lines_stripped(fpslock_c):
            m = LOCK_LINE_RE.match(line)
            if m:
                lock_kinds.setdefault(m.group(1), []).append(m.group(2))
    only = android_builds_of(game, repo)
    mains = []
    for c in tsv_rows(game, 'build', repo):
        if len(c) < 2:
            continue
        if only and c[1].strip() not in only:
            continue
        main = next((tok[5:] for tok in c[3:] if tok.startswith('main=')), None)
        if main:
            mains.append(main)
    if mains and all(any(k not in VSYNC_KINDS for k in lock_kinds.get(b, ())) for b in mains):
        return '40,45'
    return ''


def build_nx_profile_row(game: str, repo: Path = REPO) -> str:
    name_rows = tsv_rows(game, 'name', repo)
    name = clean_text(name_rows[0][1] if name_rows and len(name_rows[0]) > 1 else game)
    shader_total = str(len(shader_keys_of(game, repo)))
    shader_inputs = shader_inputs_of(game, repo)
    builds = builds_of(game, repo)
    rrows = readiness_rows(game, repo)
    reqs = ';'.join('|'.join(clean_field(x) for x in (c[:3] + [' '.join(c[3:])])) for c in rrows if len(c) >= 4 and c[0] in ('required', 'degraded'))
    status = next((c[1].strip() for c in rrows if len(c) >= 2 and c[0] == 'status'), '')

    delta_file = repo / 'dm/games' / game / 'vk_delta.tsv'
    delta, stamp = '', ''
    if delta_file.is_file():
        dlines = read_lines_stripped(delta_file)
        if delta_lines_current(game, dlines, repo):
            delta = ','.join(f'{c[1]}={c[2]}' for l in dlines if re.fullmatch(r'from\t[0-9a-f]{12}\t\d+', l) for c in [l.split('\t')])
            stamp = ';'.join(':'.join(l.split('\t')[1:]) for l in dlines if re.fullmatch(r'stamp\t[0-9a-f]{12}\t[0-9a-f]{64}\t[0-9a-f]{64}', l))

    resolution = resolution_of(game, repo)
    romfs_checks = ';'.join('|'.join([c[1].strip(), c[2].strip(), re.sub(r'[\\"]', ' ', c[3].strip())]) for c in tsv_rows(game, 'romfs_check', repo) if len(c) >= 4)
    gpu_rows = tsv_rows(game, 'gpu_timestamps', repo)
    gpu_ts = gpu_rows[0][1].strip() if gpu_rows and len(gpu_rows[0]) >= 2 else 'submission'
    win_rows = tsv_rows(game, 'android_window', repo)
    window = win_rows[0][1].strip() if win_rows and len(win_rows[0]) >= 2 else ''
    decouple = '1' if tsv_rows(game, 'fps_decouple', repo) else ''
    drs = '1' if tsv_rows(game, 'drs_ctl', repo) else ''
    fl_rows = tsv_rows(game, 'fps_limit', repo)
    fps_limit = '' if not fl_rows or len(fl_rows[0]) < 2 or fl_rows[0][1].strip() == '0' else fl_rows[0][1].strip()
    dlss = '1' if tsv_rows(game, 'dlss_standin', repo) else ''
    present_only = '1' if tsv_rows(game, 'fps_limit_present', repo) else ''

    pp = repo / 'dm/games' / game / 'patches.py'
    ft_rows = tsv_rows(game, 'fps_target', repo)
    steps = '1' if (tsv_rows(game, 'fps_steps', repo) or (ft_rows and len(ft_rows[0]) > 1 and ft_rows[0][1].strip() != '0' and pp.is_file() and re.search(r'(?m)^\s*FRAME_STEP\s*=', pp.read_text(encoding='utf-8')))) else ''
    veg = '1' if tsv_rows(game, 'mesh_vegetation_cut', repo) else ''
    options = options_of(game, repo)
    scenes = scene_of(game, repo)
    presets = presets_of(game, repo)
    sl_rows = tsv_rows(game, 'skip_layers', repo)
    skip_layers = re.sub(r'[^0-9a-fA-F,]', '', sl_rows[0][1].strip()) if sl_rows and len(sl_rows[0]) >= 2 else ''
    rec_rows = tsv_rows(game, 'recommend', repo)
    recommend = ';'.join(f"{words[0]}|{' '.join(words[1:])}" for c in rec_rows for words in [[t for cell in c[1:] for t in cell.strip().split() if t]] if len(words) >= 2)
    variants = ','.join(f"{c[1].strip()}={(c[3].strip() if len(c) > 3 and c[3].strip() else c[1].strip())}" for c in tsv_rows(game, 'variant', repo) if len(c) > 1 and c[1].strip())
    preset_from = preset_from_of(game, repo)
    link_play = '1' if any(len(c) > 1 and c[1].strip() == '1' for c in tsv_rows(game, 'link_play', repo)) else ''
    aspects = ','.join(c[1].strip() for c in tsv_rows(game, 'aspect', repo) if len(c) > 1 and c[1].strip())
    time_of_day = '1' if any(len(c) > 1 and c[1].strip() == '1' for c in tsv_rows(game, 'time_of_day', repo)) else ''
    cheats = '1' if tsv_rows(game, 'cheats', repo) else ''
    fmax_rows = tsv_rows(game, 'fps_limit_max', repo)
    fps_limit_max = fmax_rows[0][1].strip() if fmax_rows and len(fmax_rows[0]) > 1 else ''
    fps_locker = ';'.join(','.join(c[1:6]) for c in (tsv_rows(game, 'fpslocker', repo) + tsv_rows(game, 'fps_memory', repo)) if len(c) >= 6)
    fps_locker_plan = ';'.join(','.join(c[1:5]) for c in (tsv_rows(game, 'fpslocker_plan', repo) + tsv_rows(game, 'fps_plan', repo)) if len(c) >= 5)
    fmin_rows = tsv_rows(game, 'fps_limit_min', repo)
    fps_limit_min = fmin_rows[0][1].strip() if fmin_rows and len(fmin_rows[0]) > 1 else ''
    fm_rows = tsv_rows(game, 'fps_modes', repo)
    fps_modes = fm_rows[0][1].strip() if fm_rows and len(fm_rows[0]) == 2 else ''
    fps_plan_120 = ';'.join(','.join(c[1:5]) for c in tsv_rows(game, 'fps_plan_120', repo) if len(c) >= 5)
    elapsed_step = '1' if tsv_rows(game, 'fps_step_elapsed', repo) else ''
    owned_default = '1' if tsv_rows(game, 'fps_owned_default', repo) else ''
    aspect_plan = ';'.join(','.join(c[1:5]) for c in tsv_rows(game, 'aspect_plan', repo) if len(c) >= 5)
    aspect_untested = '1' if tsv_rows(game, 'aspect_plan_untested', repo) else ''
    fps_target = ft_rows[0][1].strip() if ft_rows and len(ft_rows[0]) > 1 and re.fullmatch(r'[1-9][0-9]*', ft_rows[0][1].strip()) else ''
    fps_rates = fps_rates_of(game, repo)
    thermal_cap = '1' if tsv_rows(game, 'thermal_cap', repo) else ''
    option_groups = ';'.join('|'.join(clean_field(x) for x in c[1:4]) for c in tsv_rows(game, 'option_group', repo) if len(c) > 3)
    lp_rows = tsv_rows(game, 'local_play', repo)
    local_play = clean_text(' '.join(x.strip() for x in lp_rows[0][1:] if x.strip())) if lp_rows and len(lp_rows[0]) >= 2 else ''
    thread_tuning = ';'.join(f'{c[1]}|{c[2]}' for c in tsv_rows(game, 'android_thread_tuning', repo) if len(c) == 3)

    cols = [
        game, name, shader_total, shader_inputs, builds, reqs, status, delta, stamp, resolution,
        romfs_checks, gpu_ts, window, decouple, drs, fps_limit, dlss, present_only, steps, veg,
        options, scenes, presets, skip_layers, recommend, variants, preset_from, link_play, aspects,
        time_of_day, cheats, fps_limit_max, fps_locker, fps_locker_plan, fps_limit_min, fps_modes,
        fps_plan_120, elapsed_step, owned_default, aspect_plan, aspect_untested, fps_target,
        fps_rates, thermal_cap, option_groups, local_play, thread_tuning,
    ]
    return '\t'.join(cols)


def upsert_profiles_tsv(tsv_path: Path, title_id: str, row: str) -> None:
    tsv_path.parent.mkdir(parents=True, exist_ok=True)
    lines = tsv_path.read_text(encoding='utf-8').splitlines() if tsv_path.is_file() else []
    out = []
    replaced = False
    for line in lines:
        if line and not line.lstrip().startswith('#') and line.split('\t', 1)[0] == title_id:
            if not replaced:
                out.append(row)
                replaced = True
        else:
            out.append(line)
    if not replaced:
        out.append(row)
    tsv_path.write_text('\n'.join(out) + '\n', encoding='utf-8')


def build_pairs_bytes(game_dir: Path) -> bytes:
    seen: set[str] = set()
    buf = bytearray()
    for name in ('shader_pairs.tsv', 'pso_pairs.tsv'):
        f = game_dir / name
        if not f.is_file():
            continue
        for line in read_lines_stripped(f):
            if line.startswith('#'):
                continue
            c = line.strip().split()
            if len(c) >= 2 and re.fullmatch(r'[0-9a-fA-F]{16}', c[0]) and re.fullmatch(r'[0-9a-fA-F]{16}', c[1]):
                key = c[0] + c[1]
                if key not in seen:
                    seen.add(key)
                    buf.extend(bytes.fromhex(c[0]))
                    buf.extend(bytes.fromhex(c[1]))
    return bytes(buf)


def copy_game_overlay(game_dir: Path, dest_dir: Path) -> int:
    if dest_dir.exists():
        shutil.rmtree(dest_dir)
    count = 0
    for root, dirs, files in os.walk(game_dir):
        dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
        rel_root = Path(root).relative_to(game_dir)
        if rel_root.parts and rel_root.parts[0] == 'mod_ports':
            continue
        for fname in files:
            if fname in SKIP_GAME_FILES:
                continue
            src = Path(root) / fname
            dst = dest_dir / rel_root / fname
            dst.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(src, dst)
            count += 1
    return count


def deploy(title_id: str, overlay_py: list[str], out_dir: Path, repo: Path = REPO) -> None:
    tid = title_id.upper()
    if not re.fullmatch(r'[0-9A-F]{16}', tid):
        raise ValueError(f'Invalid Title ID (expected 16 hex chars): {title_id}')
    game_dir = repo / 'dm/games' / tid
    if not (game_dir / 'game.tsv').is_file():
        raise FileNotFoundError(f'Missing profile: {game_dir / "game.tsv"}')

    prof_dir = out_dir / 'profiles' / tid
    prof_dir.mkdir(parents=True, exist_ok=True)
    profile_bin = prof_dir / 'profile.bin'

    gen_script = repo / 'dm/peanuts/profile/gen_runtime_profile.py'
    subprocess.run([sys.executable, str(gen_script), 'profile', tid, str(profile_bin)], cwd=repo, check=True)
    print(f'[profile.bin] {profile_bin} ({profile_bin.stat().st_size} bytes)')

    seed_out = prof_dir / 'seed'
    if (game_dir / 'vk_prewarm.bin').is_file():
        subprocess.run([sys.executable, str(gen_script), 'seed', tid, str(seed_out)], cwd=repo, check=True)
        print(f'[seed]        {seed_out} ({seed_out.stat().st_size} bytes)')
    elif seed_out.exists():
        seed_out.unlink()

    progs_in = game_dir / 'vk_programs.bin'
    progs_out = prof_dir / 'programs'
    if progs_in.is_file():
        shutil.copy2(progs_in, progs_out)
        print(f'[programs]    {progs_out} ({progs_out.stat().st_size} bytes)')
    elif progs_out.exists():
        progs_out.unlink()

    pairs_bytes = build_pairs_bytes(game_dir)
    pairs_out = prof_dir / 'pairs'
    if pairs_bytes:
        pairs_out.write_bytes(pairs_bytes)
        print(f'[pairs]       {pairs_out} ({len(pairs_bytes)} bytes)')
    elif pairs_out.exists():
        pairs_out.unlink()

    row = build_nx_profile_row(tid, repo)
    tsv_path = out_dir / 'profiles.tsv'
    upsert_profiles_tsv(tsv_path, tid, row)
    print(f'[profiles.tsv] upserted {tid} into {tsv_path}')

    overlay_root = out_dir / 'overlay'
    n_game = copy_game_overlay(game_dir, overlay_root / 'dm/games' / tid)
    print(f'[overlay]     copied {n_game} file(s) to {overlay_root / "dm/games" / tid}')

    for rel in overlay_py:
        rel_clean = rel.lstrip('/')
        src = (repo / rel_clean).resolve()
        repo_resolved = repo.resolve()
        if repo_resolved not in src.parents:
            raise ValueError(f'--overlay-py path escapes repo: {rel}')
        if not src.is_file():
            raise FileNotFoundError(f'--overlay-py file not found: {src}')
        dst = overlay_root / rel_clean
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)
        print(f'[overlay-py]  {src.relative_to(repo_resolved)} -> {dst}')


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description='Deploy a game profile and optional Python tool overrides to /sdcard/PeanutsDev/.')
    ap.add_argument('title_id', help='16-hex-character Switch Title ID (e.g. 040074A01BF12000)')
    ap.add_argument('--overlay-py', nargs='*', default=[], metavar='RELPATH',
                    help='Repo-relative Python/tool files to copy into /sdcard/PeanutsDev/overlay/ (e.g. dm/gfx/tools/shader_split.py)')
    ap.add_argument('--out-dir', default='/sdcard/PeanutsDev', help='Target dev hot-loader root (default: /sdcard/PeanutsDev)')
    args = ap.parse_args(argv)
    deploy(args.title_id, args.overlay_py, Path(args.out_dir))
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
