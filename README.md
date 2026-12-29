<p align="center">
  <img src="app/images/logo.svg" alt="Peanuts Native" width="128">
</p>

<h1 align="center">Peanuts Native — PNK Maker (Experimental Fork)</h1>

<p align="center">
  Experimental Android fork of <a href="https://github.com/igawa6/peanuts-native">Peanuts Native</a> (<code>0.2.3-dev</code>) adding on-device <code>.pnk</code> build-kit creation, per-game isolated Tool Overlays, Two-Gate Preflight, and experimental game runtime fixes.
</p>

<p align="center">
  <img alt="status" src="https://img.shields.io/badge/status-experimental%20preview-orange">
  <img alt="base" src="https://img.shields.io/badge/base-Peanuts%20Native%200.2.3--dev-brightgreen">
  <img alt="license" src="https://img.shields.io/badge/license-GPL--3.0--or--later-blue">
  <img alt="platform" src="https://img.shields.io/badge/platform-Android%2013%2B-green">
  <a href="https://discord.gg/pd3ETevFWq"><img alt="Discord" src="https://img.shields.io/badge/Discord-PNK%20Maker%20%26%20ShellKit-5865F2?logo=discord&logoColor=white"></a>
</p>

> [!WARNING]
> **Experimental Preview Fork:** This is an unofficial, experimental fork of [igawa6/peanuts-native](https://github.com/igawa6/peanuts-native) actively developed on the [`feat/inapp-pnk-maker`](https://github.com/delusional-png/peanuts-native-stray/tree/feat/inapp-pnk-maker) branch. Expect rough edges, breaking changes, and preview-only features. Pre-release APKs are published on the [Releases page](https://github.com/delusional-png/peanuts-native-stray/releases). For the official stable releases, see [igawa6/peanuts-native](https://github.com/igawa6/peanuts-native/releases). Not affiliated with Nintendo.


> **Community & Bug Reports:** Join the **[PNK Maker & ShellKit Discord](https://discord.gg/pd3ETevFWq)** for fork game compatibility reports, bug reports, and clean `.pnk` profiles *(strictly no ROMs, game dumps, or keys; official upstream Peanuts Native Discord is linked further below)*.

> **Prefer to stay on the official Peanuts Native APK?**
> If you only want to keep using the **official Peanuts Native** release with your existing APK and games, check out **[ShellKit](https://github.com/delusional-png/shellkit)** for standalone `.pnk` profile and shader extraction. Keep in mind that ShellKit alone can't fix games that need upstream engine or shader-tool changes—when a game needs those runtime fixes or deeper bug diagnosis to actually become playable, use this fork (`peanuts-native-stray`) so those changes can be added and tested directly.

## Experimental Vision & Fork Changes

The goal of this fork is to let you bring up, test, and package **unsupported Switch 1 games directly on Android**—without waiting for a repo-wide APK rebuild for every new shader format or game profile—while keeping each game's experimental build tools strictly isolated from everything else.

### On-Device `.pnk` Maker & Isolated Tooling
- **1-Tap "Create .pnk & start"**: Generate and import a draft `.pnk` kit for an unsupported game directly inside the app, with automatic ExeFS module detection (excluding `rtld`, keeping `sdk` last) and automatic invalidation of stale `rtld` packs.
- **`.nup`-Safe "Export completed .pnk"**: After a game finishes building and extracting shaders, export a shareable completed `.pnk` kit (including `shader_map.tsv` and companion shader tables)—even if the original base dump was already converted to `.nup`, by reading build IDs and modules from `pack.tsv`, `game.tsv`, and the installed kit store.
- **Per-Game Isolated Tool Overlays (`.zip`)**: Load custom shader extractors or format fixes via `PNK_TOOL_FALLBACK_PATH` strictly for the specific Title IDs you enable them on, without affecting any other game or recompiling the APK.
- **Two-Gate All-At-Once Preflight (`packer/preflight_check.py`)**: Checks and auto-repairs `.pnk` / `game.tsv` / ExeFS / `pack.tsv` gaps and fingerprints RomFS/ExeFS containers & codecs against live readers before starting a long build, paired with 6-category auto-classified build and boot diagnostics.

### Currently Added Games

| Game | Title ID | Version / Update | Status |
| :--- | :--- | :--- | :--- |
| **Outlast: Bundle of Terror** | `01008D4007A1E000` | Update `1.0.1` (`v65536`) | **Playable** |
| **Outlast 2** | `0100DE70085E8000` | `1.0.0` (`v0`) | **Playable** |
| **Grounded** | `01006F301AE9C000` | Update `1.0.0` (`v11`) | **Playable** |
| **Atelier Ryza 3: Alchemist of the End & the Secret Key DX** | `0100A4C023B34000` | Update `1.0.0` (`v65536`) | **Playable** |

---

## Base Peanuts Native (`0.2.3-dev`) Support

This fork inherits upstream [Peanuts Native](https://github.com/igawa6/peanuts-native) (`0.2.3-dev`) capabilities:
- **Direct ARM64 static rewriting & Vulkan replay** on Android (not an emulator), including all upstream supported games from [peanuts-kits](https://github.com/davdxpx/peanuts-kits#supported-games).
- **Requirements:** Android 13+ (`arm64-v8a`), Snapdragon GPU with Vulkan 1.3 (Turnip driver recommended) or supported Mali/PanVK setup, 12 GB RAM recommended, plus your own `prod.keys`, firmware dump, and legally dumped Switch 1 games (`.nsp`, `.xci`, `.nsz`, `.xcz`, or dump folder).
- **Your keys and games:** This fork ships no Nintendo code, firmware, keys, or game files and never links to them.
- **Quick Start:** Install the preview APK, grant All files access, add your `prod.keys`, firmware, and game folder, then build and play—or use **Create .pnk & start** for unsupported titles.

## Credits & License

Based on [Peanuts Native](https://github.com/igawa6/peanuts-native) by [igawa6](https://github.com/igawa6) and contributors (built on [Banana Native](https://git.eden-emu.dev/moceure/BananaNative), [nxnative](https://github.com/seedds/nxnative), [Eden Duo](https://github.com/igawa6/eden-duo), and [pnk-crates](https://github.com/davdxpx/pnk-crates) / [peanuts-kits](https://github.com/davdxpx/peanuts-kits) by [davdxpx](https://github.com/davdxpx)). Full upstream credits are in [CONTRIBUTORS.md](peanuts-docs/project/CONTRIBUTORS.md).

Licensed under **GPL-3.0-or-later** (distributed APKs are **GPL-3.0-only** due to linking GPL-3.0-only `pnk` crates). Bundled components retain their respective licenses (`app/NOTICE.md`, `third_party/README.md`).
