package dev.peanuts.build;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BinaryOperator;

/**
 * Stages and builds an unsigned draft `.pnk` compatible with `OldKit` / Rust `oldkit::pnk_from_folder`,
 * reads NSO0 build IDs directly from a dump folder (`main`, `sdk`), keeps extended draft metadata
 * (`engineHint`, `requiredFeatures`, `toolsVersion`) in a sidecar `.meta.json` outside the `.pnk`,
 * and formats privacy-safe reports matching `davdxpx/peanuts-kits`'s `5_core_fix_request.yml`.
 *
 * Pure Java (`File` + standard library) so JVM unit tests run without Android framework stubs.
 */
public final class PnkDraftBuilder {
    public static final String CORE_FIX_URL =
            "https://github.com/davdxpx/peanuts-kits/issues/new?template=5_core_fix_request.yml";

    private PnkDraftBuilder() {}

    public static final long DEFAULT_MEM_USED_BYTES = 0x4C00000L; // 76 MiB floor for draft kits
    private static final long MAX_MEM_USED_BYTES = 0x20000000L;   // 512 MiB sanity cap
    private static final long MEM_USED_ALIGN_BYTES = 0x200000L;   // 2 MiB Switch heap granularity
    private static final long MEM_USED_CUSHION_BYTES = 0x800000L; // 8 MiB headroom for rewriter patch areas + stacks

    public static long resolveMemUsedBytes(long exefsTotalMemoryBytes) {
        if (exefsTotalMemoryBytes <= 0L) return DEFAULT_MEM_USED_BYTES;
        long aligned = ((exefsTotalMemoryBytes + MEM_USED_ALIGN_BYTES - 1L) & -MEM_USED_ALIGN_BYTES)
                + MEM_USED_CUSHION_BYTES;
        if (aligned < DEFAULT_MEM_USED_BYTES) return DEFAULT_MEM_USED_BYTES;
        return Math.min(aligned, MAX_MEM_USED_BYTES);
    }

    /** Reads an existing `mem_used` value from built `game.tsv` / `pack.tsv`, or 0 if absent. */
    public static long readBuiltMemUsedBytes(File... dirs) throws IOException {
        if (dirs == null) return 0L;
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            for (String rel : new String[] {
                    "ondevice/profile/game.tsv",
                    "profile/game.tsv",
                    "game.tsv",
                    "pack.tsv"}) {
                File tsv = new File(dir, rel);
                if (!tsv.isFile()) continue;
                for (String line : Files.readAllLines(tsv.toPath(), StandardCharsets.UTF_8)) {
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    String[] cols = t.split("\t");
                    if (cols.length >= 2 && "mem_used".equals(cols[0])) {
                        try {
                            long v = Long.decode(cols[1].trim());
                            if (v > 0L) return Math.min(v, MAX_MEM_USED_BYTES);
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }
        }
        return 0L;
    }

    public static final class Spec {
        public final String titleId;
        public final String name;
        public final String version;
        public final String buildTag;
        public final String displayVersion;
        public final String mainBuildId;
        public final String sdkBuildId;
        public final String engineHint;
        public final String romfsMarker;
        public final String toolsVersion;
        public final List<String> requiredFeatures;
        public final int baseline;
        public final List<String> modules;
        public final long memUsedBytes;

        public Spec(
                String titleId,
                String name,
                String version,
                String buildTag,
                String displayVersion,
                String mainBuildId,
                String sdkBuildId,
                String engineHint,
                String romfsMarker,
                List<String> requiredFeatures,
                int baseline) {
            this(titleId, name, version, buildTag, displayVersion, mainBuildId, sdkBuildId,
                    engineHint, romfsMarker, "built-in", requiredFeatures, baseline, null, 0L);
        }

        public Spec(
                String titleId,
                String name,
                String version,
                String buildTag,
                String displayVersion,
                String mainBuildId,
                String sdkBuildId,
                String engineHint,
                String romfsMarker,
                String toolsVersion,
                List<String> requiredFeatures,
                int baseline) {
            this(titleId, name, version, buildTag, displayVersion, mainBuildId, sdkBuildId,
                    engineHint, romfsMarker, toolsVersion, requiredFeatures, baseline, null, 0L);
        }

        public Spec(
                String titleId,
                String name,
                String version,
                String buildTag,
                String displayVersion,
                String mainBuildId,
                String sdkBuildId,
                String engineHint,
                String romfsMarker,
                String toolsVersion,
                List<String> requiredFeatures,
                int baseline,
                List<String> modules) {
            this(titleId, name, version, buildTag, displayVersion, mainBuildId, sdkBuildId,
                    engineHint, romfsMarker, toolsVersion, requiredFeatures, baseline, modules, 0L);
        }

        public Spec(
                String titleId,
                String name,
                String version,
                String buildTag,
                String displayVersion,
                String mainBuildId,
                String sdkBuildId,
                String engineHint,
                String romfsMarker,
                String toolsVersion,
                List<String> requiredFeatures,
                int baseline,
                List<String> modules,
                long exefsTotalMemoryBytes) {
            this.titleId = titleId == null ? "" : titleId.trim().toUpperCase(Locale.ROOT);
            this.name = cleanText(name);
            this.version = (version == null || version.trim().isEmpty()) ? "0.1.0" : version.trim();
            String rawTag = (buildTag == null || buildTag.trim().isEmpty()) ? "0" : buildTag.trim();
            this.buildTag = rawTag.matches("[0-9]+") ? ("v" + rawTag) : rawTag;
            this.displayVersion = (displayVersion == null || displayVersion.trim().isEmpty()) ? "1.0.0" : displayVersion.trim();
            this.mainBuildId = mainBuildId == null ? "" : mainBuildId.trim().toLowerCase(Locale.ROOT);
            this.sdkBuildId = sdkBuildId == null ? "" : sdkBuildId.trim().toLowerCase(Locale.ROOT);
            this.engineHint = cleanText(engineHint);
            this.romfsMarker = cleanText(romfsMarker);
            this.toolsVersion = (toolsVersion == null || toolsVersion.trim().isEmpty()) ? "built-in" : cleanText(toolsVersion);
            this.requiredFeatures = requiredFeatures == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(requiredFeatures));
            this.baseline = Math.max(0, baseline);
            this.modules = Collections.unmodifiableList(sanitizeModules(modules));
            this.memUsedBytes = resolveMemUsedBytes(exefsTotalMemoryBytes);
        }
    }

    /**
     * Normalizes a module list to Switch console load order (`main`, `subsdk0..9`, other, `sdk`),
     * strictly excluding `rtld` (which `libnxhost.so` replaces) and rejecting unsafe tokens.
     */
    public static List<String> sanitizeModules(List<String> raw) {
        List<String> out = new ArrayList<>();
        boolean hasSdk = false;
        if (raw != null) {
            for (String m : raw) {
                if (m == null) continue;
                String t = m.trim();
                if (t.isEmpty() || "rtld".equals(t) || !t.matches("[A-Za-z0-9_]+")) continue;
                if ("sdk".equals(t)) { hasSdk = true; continue; }
                if (!out.contains(t)) out.add(t);
            }
        }
        if (out.isEmpty()) {
            out.add("main");
            out.add("subsdk0");
            hasSdk = true;
        }
        if (hasSdk) out.add("sdk");
        return out;
    }

    public static final class DraftException extends Exception {
        public final String code;

        public DraftException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /**
     * Reads a module's 16-byte build ID at offset 0x40 of an NSO0 (or NRO0) header,
     * matching `RewriteKey.buildId()` / `pack_android.py module_build_id`.
     */
    public static String readNsoBuildId(File file) throws IOException {
        if (file == null || !file.isFile() || file.length() < 0x50) return null;
        byte[] header = new byte[0x50];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < header.length) {
                int n = in.read(header, off, header.length - off);
                if (n <= 0) return null;
                off += n;
            }
        }
        boolean isNso = header[0] == 'N' && header[1] == 'S' && header[2] == 'O' && header[3] == '0';
        boolean isNro = header[0x10] == 'N' && header[0x11] == 'R' && header[0x12] == 'O' && header[0x13] == '0';
        if (!isNso && !isNro) return null;
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0x40; i < 0x50; i++) {
            sb.append(String.format(Locale.ROOT, "%02x", header[i] & 0xff));
        }
        return sb.toString();
    }

    /**
     * Finds the ExeFS folder of an extracted dump directory (supports flat `exefs/`,
     * console `base/program/0/exefs/`, and highest `updates/<ver>/program/0/exefs/`)
     * and returns any detected `main` / `sdk` NSO0 build IDs.
     */
    public static Map<String, String> readBuildIds(File dumpRoot) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (dumpRoot == null || !dumpRoot.isDirectory()) return out;
        File exefs = findExefsDir(dumpRoot);
        if (exefs == null) return out;
        String mainId = readNsoBuildId(new File(exefs, "main"));
        if (mainId != null) out.put("main", mainId);
        for (int i = 0; i < 10; i++) {
            String sub = "subsdk" + i;
            String subId = readNsoBuildId(new File(exefs, sub));
            if (subId != null) out.put(sub, subId);
        }
        String sdkId = readNsoBuildId(new File(exefs, "sdk"));
        if (sdkId != null) out.put("sdk", sdkId);
        return out;
    }

    private static long leU32(byte[] b, int off) {
        return (b[off] & 0xffL)
                | ((b[off + 1] & 0xffL) << 8)
                | ((b[off + 2] & 0xffL) << 16)
                | ((b[off + 3] & 0xffL) << 24);
    }

    /**
     * Reads the uncompressed mapped memory footprint (4 KiB-aligned text + ro + data + bss)
     * from an NSO0 header so large multi-module games get an accurate `mem_used` value.
     */
    public static long readNsoMemoryBytes(File file) throws IOException {
        if (file == null || !file.isFile() || file.length() < 0x40) return 0L;
        byte[] h = new byte[0x40];
        try (InputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < h.length) {
                int n = in.read(h, off, h.length - off);
                if (n <= 0) return 0L;
                off += n;
            }
        }
        if (h[0] != 'N' || h[1] != 'S' || h[2] != 'O' || h[3] != '0') return 0L;
        long textMem = leU32(h, 0x18);
        long roMem = leU32(h, 0x28);
        long dataMem = leU32(h, 0x38);
        long bssMem = leU32(h, 0x3C);
        long page = 0x1000L;
        long total = ((textMem + page - 1L) & -page)
                + ((roMem + page - 1L) & -page)
                + ((dataMem + bssMem + page - 1L) & -page);
        return total > 0L ? total : 0L;
    }

    /** Sums mapped NSO0 memory bytes for `main`, `subsdk0..9`, and `sdk` in {@code dumpRoot}'s ExeFS. */
    public static long readExefsTotalMemoryBytes(File dumpRoot) throws IOException {
        if (dumpRoot == null || !dumpRoot.isDirectory()) return 0L;
        File exefs = findExefsDir(dumpRoot);
        if (exefs == null) return 0L;
        long total = readNsoMemoryBytes(new File(exefs, "main"));
        for (int i = 0; i < 10; i++) {
            total += readNsoMemoryBytes(new File(exefs, "subsdk" + i));
        }
        total += readNsoMemoryBytes(new File(exefs, "sdk"));
        return total;
    }

    /**
     * Detects the real loadable NSO0 modules present in {@code dumpRoot}'s ExeFS in exact Switch
     * console order (`main`, `subsdk0..9`, `sdk`), strictly excluding `rtld`.
     */
    public static List<String> readModules(File dumpRoot) throws IOException {
        Map<String, String> ids = readBuildIds(dumpRoot);
        if (ids.isEmpty()) return Collections.emptyList();
        return sanitizeModules(new ArrayList<>(ids.keySet()));
    }

    /**
     * Reads `main` / `sdk` build IDs from an already-built game work directory
     * (`exefs/`, `ondevice/profile/game.tsv`, `profile/game.tsv`, or `game.tsv`),
     * so exporting a completed `.pnk` works even when the base game was converted to `.nup`.
     */
    /**
     * Reads NSO build IDs from one or more built/kit directories (checking `exefs/`, `ondevice/profile/game.tsv`,
     * `profile/game.tsv`, `game.tsv`, and `pack.tsv`) so exporting a completed `.pnk` never needs the raw NSP/XCI
     * after the base has been converted to `.nup`.
     */
    public static Map<String, String> readBuiltBuildIds(File... dirs) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        if (dirs == null) return out;
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            Map<String, String> fromExefs = readBuildIds(dir);
            if (fromExefs.containsKey("main")) return fromExefs;
            for (String rel : new String[] {
                    "ondevice/profile/game.tsv",
                    "profile/game.tsv",
                    "game.tsv",
                    "pack.tsv"}) {
                File tsv = new File(dir, rel);
                if (!tsv.isFile()) continue;
                for (String line : Files.readAllLines(tsv.toPath(), StandardCharsets.UTF_8)) {
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    String[] cols = t.split("\t");
                    if (cols.length >= 2 && "build".equals(cols[0])) {
                        for (int i = 1; i < cols.length; i++) {
                            int eq = cols[i].indexOf('=');
                            if (eq > 0 && eq < cols[i].length() - 1) {
                                String mod = cols[i].substring(0, eq).trim();
                                String bid = cols[i].substring(eq + 1).trim();
                                if (!mod.isEmpty() && bid.matches("[0-9a-fA-F]{8,64}")) {
                                    out.put(mod, bid.toLowerCase(Locale.ROOT));
                                }
                            }
                        }
                    }
                }
                if (out.containsKey("main")) return out;
            }
        }
        return out;
    }

    /** Reads the loadable module list from one or more built/kit directories (`game.tsv`, `pack.tsv`, or `exefs/`). */
    public static List<String> readBuiltModules(File... dirs) throws IOException {
        if (dirs == null) return Collections.emptyList();
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            for (String rel : new String[] {
                    "ondevice/profile/game.tsv",
                    "profile/game.tsv",
                    "game.tsv",
                    "pack.tsv"}) {
                File tsv = new File(dir, rel);
                if (!tsv.isFile()) continue;
                for (String line : Files.readAllLines(tsv.toPath(), StandardCharsets.UTF_8)) {
                    String t = line.trim();
                    if (t.isEmpty() || t.startsWith("#")) continue;
                    String[] cols = t.split("\t");
                    if (cols.length >= 2 && "modules".equals(cols[0])) {
                        List<String> raw = new ArrayList<>();
                        for (String tok : cols[1].trim().split("\\s+")) {
                            if (!tok.isEmpty()) raw.add(tok);
                        }
                        List<String> clean = sanitizeModules(raw);
                        if (!clean.isEmpty()) return clean;
                    }
                }
            }
        }
        Map<String, String> ids = readBuiltBuildIds(dirs);
        return ids.isEmpty() ? Collections.emptyList() : sanitizeModules(new ArrayList<>(ids.keySet()));
    }

    /** Returns true when {@code file} is an NSP/XCI package readable by `Native.extractExefs` (never `.nup`). */
    public static boolean isPackageFile(File file) {
        if (file == null || !file.isFile()) return false;
        String lower = file.getName().toLowerCase(Locale.ROOT);
        return lower.endsWith(".nsp") || lower.endsWith(".xci")
                || lower.endsWith(".nsz") || lower.endsWith(".xcz");
    }

    private static File findExefsDir(File root) {
        // Prefer highest numeric update's ExeFS if present
        File updates = new File(root, "updates");
        if (updates.isDirectory()) {
            File[] vers = updates.listFiles();
            File bestExefs = null;
            long bestVer = -1;
            if (vers != null) {
                for (File v : vers) {
                    if (!v.isDirectory()) continue;
                    long parsed = parseVersionDir(v.getName());
                    File cand = firstExistingExefs(v);
                    if (cand != null && parsed >= bestVer) {
                        bestVer = parsed;
                        bestExefs = cand;
                    }
                }
            }
            if (bestExefs != null) return bestExefs;
        }
        File base = firstExistingExefs(new File(root, "base"));
        if (base != null) return base;
        return firstExistingExefs(root);
    }

    private static File firstExistingExefs(File dir) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] candidates = new File[] {
                new File(dir, "program/0/exefs"),
                new File(dir, "exefs"),
        };
        for (File c : candidates) {
            if (new File(c, "main").isFile()) return c;
        }
        return null;
    }

    private static long parseVersionDir(String name) {
        if (name == null) return -1;
        String digits = name.startsWith("v") ? name.substring(1) : name;
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Validates inputs before staging a draft `.pnk` folder. */
    public static void validate(Spec spec) throws DraftException {
        if (spec == null || !spec.titleId.matches("[0-9A-F]{16}")) {
            throw new DraftException("title_id", "Title ID must be 16 uppercase hex characters.");
        }
        if (spec.name.isEmpty()) {
            throw new DraftException("name", "Game name is required.");
        }
        if (!spec.version.matches("[0-9]+\\.[0-9]+\\.[0-9]+([+-][A-Za-z0-9.-]+)?")) {
            throw new DraftException("version", "Kit version must be semver (for example 0.1.0).");
        }
        if (spec.mainBuildId.isEmpty() || !spec.mainBuildId.matches("[0-9a-f]{8,64}")) {
            throw new DraftException("build_id", "Main build ID must be hex (8-64 characters).");
        }
        if (!spec.sdkBuildId.isEmpty() && !spec.sdkBuildId.matches("[0-9a-f]{8,64}")) {
            throw new DraftException("sdk_id", "SDK build ID must be hex when provided.");
        }
        for (String feat : spec.requiredFeatures) {
            if (feat == null || !feat.matches("[a-z0-9][a-z0-9._-]{1,48}")) {
                throw new DraftException("feature", "Invalid capability name: " + feat);
            }
        }
    }

    /**
     * Writes an `oldkit.rs`-compatible folder tree into {@code outDir}:
     * `kit.tsv`, `dm/games/<titleId>/game.tsv`, and `dm/games/<titleId>/shader_map.tsv`.
     * Also writes a sibling sidecar `<outDir>.meta.json` (outside the `.pnk`) preserving
     * `engineHint`, `requiredFeatures`, and `toolsVersion`.
     */
    public static File stageFolder(Spec spec, File outDir, String shaderMapTsv) throws DraftException, IOException {
        return stageFolder(spec, outDir, shaderMapTsv, null);
    }

    /**
     * Stages a `.pnk` folder tree, optionally copying verified `shader_pairs.tsv`, `shader_facts.tsv`,
     * and `pso_pairs.tsv` from {@code splitDir} (used when exporting a completed build's `.pnk` kit).
     */
    public static File stageFolder(Spec spec, File outDir, String shaderMapTsv, File splitDir) throws DraftException, IOException {
        validate(spec);
        ToolOverlay.deleteTree(outDir);
        File gameDir = new File(outDir, "dm/games/" + spec.titleId);
        Files.createDirectories(gameDir.toPath());

        String kitTsv = "format\t1\n"
                + "title_id\t" + spec.titleId + "\n"
                + "version\t" + spec.version + "\n";
        Files.write(new File(outDir, "kit.tsv").toPath(), kitTsv.getBytes(StandardCharsets.UTF_8));

        StringBuilder game = new StringBuilder();
        game.append("title_id\t").append(spec.titleId).append('\n');
        game.append("program_id\t").append(spec.titleId).append('\n');
        game.append("name\t").append(spec.name).append('\n');
        game.append("package\t").append(spec.buildTag).append('\n');
        game.append("pad_layout\tfull\n");
        game.append("modules\t").append(String.join(" ", spec.modules)).append('\n');
        if (spec.baseline > 0) {
            game.append("baseline\t").append(spec.baseline).append('\n');
        }
        game.append("romfs_marker\t").append(spec.romfsMarker).append('\n');
        boolean isMk11 = "0100F2200C984000".equalsIgnoreCase(spec.titleId);
        game.append("mem_reserve\t0x100000000\n");
        game.append("mem_alias\t0x10000000\n");
        game.append("mem_stack\t0x10000000\n");
        game.append("app_pool\t0xCD500000\n");
        game.append("sys_resource\t").append(isMk11 ? "0x0" : "0x2000000").append('\n');
        game.append("address_space\t").append(isMk11 ? "36" : "39").append('\n');
        if (isMk11) {
            game.append("depth_mode\tzero\n");
            game.append("mem_map_limit\ttrue\n");
        }
        game.append("mem_used\t0x").append(Long.toHexString(spec.memUsedBytes).toUpperCase(Locale.ROOT)).append('\n');
        if (isMk11) {
            game.append("option\tDM_NET_CLOCK\tOffline network clock\tAnswers network clock queries from the device clock so offline startup does not stall. Restart the game to apply.\trestart\n");
            game.append("option\tDM_VK_IMG_UPGRADE_HELD\tHeld texture storage upgrade\tAllows compute shaders to write held display textures without flickering. Restart the game to apply.\trestart\n");
            game.append("recommend\tany\tpso_async=off\n");
            game.append("recommend\tany\toption.DM_NET_CLOCK=on\n");
            game.append("recommend\tany\toption.DM_VK_IMG_UPGRADE_HELD=on\n");
        }
        game.append("build\t").append(spec.buildTag)
                .append('\t').append(spec.displayVersion)
                .append("\tmain=").append(spec.mainBuildId);
        if (!spec.sdkBuildId.isEmpty()) {
            game.append("\tsdk=").append(spec.sdkBuildId);
        }
        game.append('\n');
        game.append("shader_versions\t").append(spec.buildTag).append('\n');
        game.append("shader_groups\t/=romfs\n");
        game.append("shader_note\t").append(spec.name).append(" shaders (on-device kit)\n");
        Files.write(new File(gameDir, "game.tsv").toPath(), game.toString().getBytes(StandardCharsets.UTF_8));

        String shaders = (shaderMapTsv == null || shaderMapTsv.trim().isEmpty())
                ? "# shader_key\tsource\n"
                : shaderMapTsv;
        Files.write(new File(gameDir, "shader_map.tsv").toPath(), shaders.getBytes(StandardCharsets.UTF_8));

        String[][] extraTables = new String[][] {
                {"shader_pairs.tsv", "# vertex\tpixel\n"},
                {"shader_facts.tsv", "# key\tfacts\n"},
                {"pso_pairs.tsv", "# vertex\tpixel\n"},
        };
        for (String[] t : extraTables) {
            File src = splitDir != null ? new File(splitDir, t[0]) : null;
            byte[] data = (src != null && src.isFile())
                    ? Files.readAllBytes(src.toPath())
                    : t[1].getBytes(StandardCharsets.UTF_8);
            Files.write(new File(gameDir, t[0]).toPath(), data);
        }

        File sidecar = new File(outDir.getParentFile(), outDir.getName() + ".meta.json");
        Files.write(sidecar.toPath(), metaJson(spec).getBytes(StandardCharsets.UTF_8));
        return outDir;
    }

    /** Returns true when {@code shaderMap} is missing or has zero non-comment shader rows (a provisional starter kit). */
    public static boolean isProvisionalShaderMap(File shaderMap) throws IOException {
        if (shaderMap == null || !shaderMap.isFile() || shaderMap.length() == 0) return true;
        for (String line : Files.readAllLines(shaderMap.toPath(), StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("package\t")) continue;
            return false;
        }
        return true;
    }

    /**
     * Adopts `shader_split.py`'s generated tables (`shader_map.tsv`, `shader_pairs.tsv`, `shader_facts.tsv`,
     * `pso_pairs.tsv`) into a provisional kit's `repo/games/<titleId>/` directory so `dmsh_build.py` and
     * `vk_android_build.py` compile all discovered shaders without double-scanning.
     */
    public static boolean adoptSplitTablesIfProvisional(File splitDir, File gameProfileDir) throws IOException {
        if (splitDir == null || gameProfileDir == null || !splitDir.isDirectory() || !gameProfileDir.isDirectory()) return false;
        File splitMap = new File(splitDir, "shader_map.tsv");
        if (isProvisionalShaderMap(splitMap)) return false;
        File profileMap = new File(gameProfileDir, "shader_map.tsv");
        if (!isProvisionalShaderMap(profileMap)) return false;
        String[] tables = new String[] {"shader_map.tsv", "shader_pairs.tsv", "shader_facts.tsv", "pso_pairs.tsv"};
        for (String name : tables) {
            File src = new File(splitDir, name);
            if (src.isFile()) {
                Files.write(new File(gameProfileDir, name).toPath(), Files.readAllBytes(src.toPath()));
            }
        }
        return true;
    }

    private static final java.util.Set<String> TRY_ANYWAY_SKIP_FILES = new java.util.HashSet<>(
            java.util.Arrays.asList(
                    "shader_map.tsv", "shader_pairs.tsv", "shader_facts.tsv", "pso_pairs.tsv",
                    "vk_delta.tsv", "shader_seen.tsv", "shader_optional.tsv"));

    /**
     * Builds a temporary profile overlay directory (`<overlayRoot>/<titleId>`) for a `Try anyway`
     * build on an untested game version whose split `shader_map.tsv` differs from the installed
     * profile's map. Copies the profile's non-shader files (`game.tsv`, `dual_want.tsv`, `cheats/`,
     * etc.) without mutating `gameProfileDir`, skips mismatched profile shader tables/manifests,
     * and overlays the freshly extracted `split/` shader tables (`shader_map.tsv`,
     * `shader_facts.tsv`, `shader_pairs.tsv`, `pso_pairs.tsv`).
     *
     * Returns the overlay directory (`<overlayRoot>/<titleId>`) when created, or `null` if
     * `splitDir` lacks a non-provisional `shader_map.tsv` or `gameProfileDir` lacks `game.tsv`.
     */
    public static File prepareTryAnywayProfile(File splitDir, File gameProfileDir, File overlayRoot, String titleId) throws IOException {
        if (splitDir == null || gameProfileDir == null || overlayRoot == null || titleId == null || titleId.isEmpty()) return null;
        File splitMap = new File(splitDir, "shader_map.tsv");
        File gameTsv = new File(gameProfileDir, "game.tsv");
        if (!splitMap.isFile() || isProvisionalShaderMap(splitMap) || !gameTsv.isFile()) return null;

        File dst = new File(overlayRoot, titleId);
        File tmp = new File(overlayRoot, titleId + ".tmp");
        deleteTreeQuietly(tmp);
        if (!tmp.mkdirs() && !tmp.isDirectory()) throw new IOException("mkdirs failed: " + tmp);

        copyProfileTree(gameProfileDir, tmp, true);

        String[] splitTables = new String[] {"shader_map.tsv", "shader_facts.tsv", "shader_pairs.tsv", "pso_pairs.tsv"};
        for (String name : splitTables) {
            File src = new File(splitDir, name);
            if (src.isFile()) {
                Files.copy(src.toPath(), new File(tmp, name).toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        File dstPairs = new File(tmp, "shader_pairs.tsv");
        if (!dstPairs.isFile()) {
            Files.write(dstPairs.toPath(), new byte[0]);
        }

        deleteTreeQuietly(dst);
        if (!tmp.renameTo(dst)) {
            if (!dst.mkdirs() && !dst.isDirectory()) throw new IOException("mkdirs failed: " + dst);
            copyProfileTree(tmp, dst, false);
            deleteTreeQuietly(tmp);
        }
        return dst;
    }

    private static void copyProfileTree(File srcDir, File dstDir, boolean skipTopShaderFiles) throws IOException {
        File[] children = srcDir.listFiles();
        if (children == null) return;
        for (File child : children) {
            String name = child.getName();
            if (skipTopShaderFiles && TRY_ANYWAY_SKIP_FILES.contains(name)) continue;
            File target = new File(dstDir, name);
            if (child.isDirectory()) {
                if (!target.mkdirs() && !target.isDirectory()) throw new IOException("mkdirs failed: " + target);
                copyProfileTree(child, target, false);
            } else if (child.isFile()) {
                Files.copy(child.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void deleteTreeQuietly(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteTreeQuietly(c);
            }
        }
        f.delete();
    }

    /**
     * Reads the `# graphics: <gl|vulkan> (no NVN shaders)` header written by `packer/shader_split.py`
     * when a pure-OpenGL or pure-Vulkan game has zero NVN shaders. Returns `"OpenGL"`, `"Vulkan"`, or `null`.
     */
    public static String splitNoNvnGraphics(File splitMap) {
        if (splitMap == null || !splitMap.isFile()) return null;
        try {
            List<String> lines = Files.readAllLines(splitMap.toPath(), StandardCharsets.UTF_8);
            int cap = Math.min(lines.size(), 16);
            for (int i = 0; i < cap; i++) {
                String t = lines.get(i).trim();
                if (!t.startsWith("#")) continue;
                String low = t.toLowerCase(Locale.ROOT);
                if (low.startsWith("# graphics:") && low.contains("no nvn shaders")) {
                    if (low.contains("vulkan")) return "Vulkan";
                    if (low.contains("gl")) return "OpenGL";
                }
            }
        } catch (IOException ignored) {}
        return null;
    }

    /**
     * When a provisional PNK Maker draft splits 0 NVN shaders and `shader_split.py` detected pure OpenGL or
     * Vulkan in the game's ExeFS (`# graphics: ... (no NVN shaders)`), updates `gameProfileDir/game.tsv`'s
     * `shader_note` to include `no NVN shaders` so the build continues without manual editing.
     * Never triggers for NVN games or non-provisional profiles.
     */
    public static boolean adoptNoNvnIfProvisional(File splitDir, File gameProfileDir) throws IOException {
        if (splitDir == null || gameProfileDir == null || !splitDir.isDirectory() || !gameProfileDir.isDirectory()) return false;
        File splitMap = new File(splitDir, "shader_map.tsv");
        if (!isProvisionalShaderMap(splitMap)) return false;
        String gfx = splitNoNvnGraphics(splitMap);
        if (gfx == null) return false;
        File profileMap = new File(gameProfileDir, "shader_map.tsv");
        if (!isProvisionalShaderMap(profileMap)) return false;
        File gameTsv = new File(gameProfileDir, "game.tsv");
        if (!gameTsv.isFile()) return false;
        String raw = new String(Files.readAllBytes(gameTsv.toPath()), StandardCharsets.UTF_8);
        String[] lines = raw.split("\n", -1);
        StringBuilder out = new StringBuilder(raw.length() + 48);
        boolean found = false;
        boolean changed = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#")) {
                int tab = t.indexOf('\t');
                String key = tab >= 0 ? t.substring(0, tab).trim() : t;
                if ("shader_note".equals(key)) {
                    found = true;
                    String val = tab >= 0 ? t.substring(tab + 1).trim() : "";
                    if (!val.toLowerCase(Locale.ROOT).contains("no nvn shaders")) {
                        String nextVal = val.isEmpty() ? ("no NVN shaders (" + gfx + ")") : (val + " - no NVN shaders (" + gfx + ")");
                        line = "shader_note\t" + nextVal;
                        changed = true;
                    }
                }
            }
            if (i > 0) out.append('\n');
            out.append(line);
        }
        if (!found) {
            if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
            out.append("shader_note\tno NVN shaders (").append(gfx).append(")\n");
            changed = true;
        }
        if (changed) {
            Files.write(gameTsv.toPath(), out.toString().getBytes(StandardCharsets.UTF_8));
        }
        return true;
    }

    /**
     * Copies the lightweight TSV split tables (without the large `pkg/` shader binaries) into
     * {@code destDir} so Export completed `.pnk` kit and later pack retries still have them after
     * `PackService` deletes `ondevice/split/`.
     */
    public static boolean preserveSplitTables(File splitDir, File destDir) throws IOException {
        if (splitDir == null || destDir == null || !splitDir.isDirectory()) return false;
        File splitMap = new File(splitDir, "shader_map.tsv");
        if (isProvisionalShaderMap(splitMap)) return false;
        Files.createDirectories(destDir.toPath());
        String[] tables = new String[] {"shader_map.tsv", "shader_pairs.tsv", "shader_facts.tsv", "pso_pairs.tsv"};
        for (String name : tables) {
            File src = new File(splitDir, name);
            if (src.isFile()) {
                Files.write(new File(destDir, name).toPath(), Files.readAllBytes(src.toPath()));
            }
        }
        return true;
    }

    /**
     * Ensures {@code gameTsv} contains every key required by `games/game.py:header()` /
     * `gen_runtime_profile.py profile-modules`, and strips `rtld` from any legacy `modules` row
     * (`libnxhost.so` replaces Horizon's `rtld`, so loading `rtld` as a game module crashes during
     * relocation with SEGV_ACCERR on `rtld`'s read-only segment).
     */
    public static boolean ensureRuntimeProfileKeys(File gameTsv, String titleId) throws IOException {
        if (gameTsv == null || !gameTsv.isFile()) return false;
        String id = titleId == null ? "" : titleId.trim().toUpperCase(Locale.ROOT);
        String raw = new String(Files.readAllBytes(gameTsv.toPath()), StandardCharsets.UTF_8);
        java.util.Set<String> present = new java.util.HashSet<>();
        String[] lines = raw.split("\n", -1);
        StringBuilder rewritten = new StringBuilder(raw.length());
        boolean modified = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#")) {
                int tab = t.indexOf('\t');
                String key = tab >= 0 ? t.substring(0, tab).trim() : t;
                present.add(key);
                if ("modules".equals(key) && tab >= 0) {
                    String val = t.substring(tab + 1).trim();
                    String[] toks = val.split("\\s+");
                    boolean hasRtld = false;
                    for (String tok : toks) {
                        if ("rtld".equals(tok)) { hasRtld = true; break; }
                    }
                    if (hasRtld) {
                        List<String> cleaned = new ArrayList<>();
                        boolean hasSdk = false;
                        for (String tok : toks) {
                            if (tok.isEmpty() || "rtld".equals(tok)) continue;
                            if ("sdk".equals(tok)) { hasSdk = true; continue; }
                            if (!cleaned.contains(tok)) cleaned.add(tok);
                        }
                        if (hasSdk) cleaned.add("sdk");
                        if (cleaned.isEmpty()) cleaned.add("main");
                        line = "modules\t" + String.join(" ", cleaned);
                        modified = true;
                    }
                }
            }
            if (i > 0) rewritten.append('\n');
            rewritten.append(line);
        }
        String[][] defaults = new String[][] {
                {"program_id", id},
                {"modules", "main subsdk0 sdk"},
                {"romfs_marker", ""},
                {"mem_reserve", "0x100000000"},
                {"mem_alias", "0x10000000"},
                {"mem_stack", "0x10000000"},
                {"app_pool", "0xCD500000"},
                {"sys_resource", "0x2000000"},
                {"address_space", "39"},
                {"mem_used", "0x4C00000"},
                {"pad_layout", "full"},
        };
        StringBuilder add = new StringBuilder();
        for (String[] kv : defaults) {
            if (!present.contains(kv[0])) {
                add.append(kv[0]).append('\t').append(kv[1]).append('\n');
            }
        }
        if (!modified && add.length() == 0) return false;
        String base = rewritten.toString();
        String out = add.length() == 0 ? base : ((base.isEmpty() || base.endsWith("\n") ? base : (base + "\n")) + add);
        Files.write(gameTsv.toPath(), out.getBytes(StandardCharsets.UTF_8));
        return true;
    }

    /**
     * Stages the draft kit and packs it via the provided converter (`PnkNative::pnkFromFolder`).
     * Cleans up the staging directory even on failure.
     */
    public static File buildPnk(
            Spec spec,
            File workDir,
            String shaderMapTsv,
            BinaryOperator<String> converter) throws DraftException, IOException {
        return buildPnk(spec, workDir, shaderMapTsv, null, converter);
    }

    /** Overload that also bundles verified split tables from {@code splitDir} into the packed `.pnk`. */
    public static File buildPnk(
            Spec spec,
            File workDir,
            String shaderMapTsv,
            File splitDir,
            BinaryOperator<String> converter) throws DraftException, IOException {
        validate(spec);
        Files.createDirectories(workDir.toPath());
        File stage = new File(workDir, "draft-" + spec.titleId);
        File out = new File(workDir, spec.titleId + "-" + spec.version + ".draft.pnk");
        try {
            stageFolder(spec, stage, shaderMapTsv, splitDir);
            String json = converter.apply(stage.getPath(), out.getPath());
            if (json == null || !json.contains("\"ok\":true")) {
                throw new DraftException("pack", json == null ? "Converter returned no output." : json);
            }
            return out;
        } finally {
            ToolOverlay.deleteTree(stage);
        }
    }

    /**
     * Exact query parameter map for `davdxpx/peanuts-kits`'s `5_core_fix_request.yml`
     * YAML issue form (`game`, `workaround`, `without`, `device`).
     */
    public static Map<String, String> coreFixQueryParams(
            String titleId,
            String name,
            String engineHint,
            String shaderContainerHint,
            String deviceLabel,
            String appVersion,
            String toolsVersion,
            List<String> requestedFeatures) {
        String id = titleId == null ? "unknown" : titleId.trim().toUpperCase(Locale.ROOT);
        String safeName = cleanText(name);
        String game = (safeName.isEmpty() ? id : safeName + " (" + id + ")");
        String featText = (requestedFeatures == null || requestedFeatures.isEmpty())
                ? "none requested yet"
                : String.join(", ", requestedFeatures);

        Map<String, String> params = new LinkedHashMap<>();
        params.put("title", "Core fix request: " + game);
        params.put("game", game);
        params.put("workaround", "Requested [abi].needs feature(s): " + featText);
        params.put("without", "Missing shader / tool support. Engine hint: "
                + (cleanText(engineHint).isEmpty() ? "unknown" : cleanText(engineHint))
                + "; shader container: "
                + (cleanText(shaderContainerHint).isEmpty() ? "not detected" : cleanText(shaderContainerHint))
                + "; tools: " + (cleanText(toolsVersion).isEmpty() ? "built-in" : cleanText(toolsVersion)) + ".");
        params.put("device", (cleanText(deviceLabel).isEmpty() ? "unknown device" : cleanText(deviceLabel))
                + " | app " + (cleanText(appVersion).isEmpty() ? "dev" : cleanText(appVersion)));
        return params;
    }

    /** Privacy-safe human-readable summary matching the form fields above. */
    public static String missingSupportReport(
            String titleId,
            String name,
            String engineHint,
            String shaderContainerHint,
            String appVersion,
            String toolsVersion,
            List<String> requestedFeatures) {
        Map<String, String> p = coreFixQueryParams(
                titleId, name, engineHint, shaderContainerHint, "", appVersion, toolsVersion, requestedFeatures);
        return "### Missing shader / tool support report\n\n"
                + "- **Game:** " + p.get("game") + "\n"
                + "- **Feature(s):** " + p.get("workaround") + "\n"
                + "- **Details:** " + p.get("without") + "\n"
                + "- **App:** `" + (cleanText(appVersion).isEmpty() ? "dev" : cleanText(appVersion)) + "`\n"
                + "- **Tools:** `" + (cleanText(toolsVersion).isEmpty() ? "built-in" : cleanText(toolsVersion)) + "`\n\n"
                + "No game files, keys, or local paths are included in this report.\n";
    }

    private static String metaJson(Spec spec) {
        StringBuilder feats = new StringBuilder("[");
        for (int i = 0; i < spec.requiredFeatures.size(); i++) {
            if (i > 0) feats.append(',');
            feats.append('"').append(jsonEscape(spec.requiredFeatures.get(i))).append('"');
        }
        feats.append(']');
        return "{\n"
                + "  \"title_id\": \"" + jsonEscape(spec.titleId) + "\",\n"
                + "  \"engine_hint\": \"" + jsonEscape(spec.engineHint) + "\",\n"
                + "  \"tools_version\": \"" + jsonEscape(spec.toolsVersion) + "\",\n"
                + "  \"required_features\": " + feats + "\n"
                + "}\n";
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** Structured, privacy-safe diagnosis of a game's latest build or launch failure. */
    public static final class Diagnosis {
        public final String stage;
        public final String category;
        public final String userAdvice;
        public final String errorSignature;
        public final String gpuDriver;

        public Diagnosis(String stage, String category, String userAdvice, String errorSignature, String gpuDriver) {
            this.stage = stage == null ? "none" : stage;
            this.category = category == null ? "UNKNOWN" : category;
            this.userAdvice = userAdvice == null ? "" : userAdvice;
            this.errorSignature = errorSignature == null ? "" : errorSignature;
            this.gpuDriver = gpuDriver == null ? "" : gpuDriver;
        }
    }

    /**
     * Automatically inspects both build logs (`workDir/ondevice/logs/*.log`) and launch crash
     * digests/logs (`runLogsDir/<titleId>-*.digest.txt|log`), picks the newest failure, classifies
     * it into a plain-English user hint + machine-readable signature, and scrubs all device paths.
     */
    public static Diagnosis diagnose(File workDir, File runLogsDir, String titleId) {
        String tid = titleId == null ? "" : titleId.trim().toUpperCase(Locale.ROOT);
        File bestFile = null;
        String bestStage = "none";
        long bestTime = -1;

        if (workDir != null && workDir.isDirectory()) {
            File logsDir = new File(workDir, "ondevice/logs");
            if (logsDir.isDirectory()) {
                for (String step : new String[] {"preflight", "pack", "shaders", "rewrite", "split"}) {
                    File f = new File(logsDir, step + ".log");
                    if (f.isFile() && f.length() > 0 && f.lastModified() >= bestTime) {
                        String hit = extractErrorLine(f);
                        if (!hit.isEmpty()) {
                            bestFile = f;
                            bestStage = step;
                            bestTime = f.lastModified();
                        }
                    }
                }
            }
        }

        if (runLogsDir != null && runLogsDir.isDirectory() && !tid.isEmpty()) {
            File[] kids = runLogsDir.listFiles();
            if (kids != null) {
                for (File f : kids) {
                    if (!f.isFile() || f.length() == 0) continue;
                    String n = f.getName();
                    if (!n.toUpperCase(Locale.ROOT).startsWith(tid + "-")) continue;
                    if (!n.endsWith(".digest.txt") && !n.endsWith(".log")) continue;
                    if (f.lastModified() >= bestTime) {
                        String hit = extractErrorLine(f);
                        if (!hit.isEmpty()) {
                            bestFile = f;
                            bestStage = "boot";
                            bestTime = f.lastModified();
                        }
                    }
                }
            }
        }

        if (bestFile == null) {
            return new Diagnosis("none", "NONE",
                    "No build or crash error detected yet. If a game fails to build or crashes, open this again right after and it will auto-fill the exact error.",
                    "", "");
        }

        String rawHit = extractErrorLine(bestFile);
        String sig = redactPaths(cleanText(rawHit));
        if (sig.length() > 200) sig = sig.substring(0, 200) + "…";
        String gpuDriver = extractGpuDriver(bestFile);
        return classifyDiagnosis(bestStage, sig, gpuDriver);
    }

    private static Diagnosis classifyDiagnosis(String stage, String sig, String gpuDriver) {
        String low = sig.toLowerCase(Locale.ROOT);
        String drvLow = gpuDriver.toLowerCase(Locale.ROOT);

        if (low.contains("modulenotfounderror") || low.contains("importerror")) {
            return new Diagnosis(stage, "OVERLAY_ERROR",
                    "The active tool overlay hit a Python import error. Try Reset to built-in or install an updated overlay.",
                    sig, gpuDriver);
        }
        if (low.contains("0 shaders") || low.contains("require_shaders") || low.contains("no shaders")
                || low.contains("empty shader_map")) {
            return new Diagnosis(stage, "NO_SHADERS_FORMAT",
                    "This game's shader format isn't supported yet. Tap Report so a tool overlay can be added for this engine.",
                    sig, gpuDriver);
        }
        if (low.contains("rtld+") || low.contains("gen_runtime_profile") || low.contains("profile.bin")
                || low.contains("profile-modules")) {
            return new Diagnosis(stage, "PROFILE_MODULES",
                    "Game profile or module list mismatch. Tap Rebuild — the app will auto-repair the profile.",
                    sig, gpuDriver);
        }
        if (low.contains("vk_error_") || low.contains("gpu hang") || low.contains("vkcreate")
                || ("boot".equals(stage) && drvLow.contains("system (default)"))) {
            return new Diagnosis(stage, "GPU_DRIVER",
                    "Graphics driver issue (or Qualcomm system default driver was active). Switch to a Turnip driver in Settings and try again.",
                    sig, gpuDriver);
        }
        if (low.contains("sigkill") || low.contains("out of memory") || low.contains("oom")
                || low.contains("trim_memory") || low.contains("ended by android")) {
            return new Diagnosis(stage, "OUT_OF_MEMORY",
                    "Android ran out of RAM during the build. Close background apps and tap Retry — completed steps are saved.",
                    sig, gpuDriver);
        }
        if ("boot".equals(stage) || low.contains("crash sig=") || low.contains("sigsegv") || low.contains("sigabrt")) {
            return new Diagnosis(stage, "RUNTIME_CRASH",
                    "The game crashed at launch. Tap Report to send the exact crash signature (no game files or personal paths).",
                    sig, gpuDriver);
        }
        return new Diagnosis(stage, "BUILD_ERROR",
                "Build stopped at " + stage + ". Tap Report to send the exact redacted error so it can be fixed quickly.",
                sig, gpuDriver);
    }

    private static String extractErrorLine(File f) {
        try {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String t = lines.get(i).trim();
                if (t.isEmpty()) continue;
                String low = t.toLowerCase(Locale.ROOT);
                if (low.contains("crash sig=") || low.contains("[red]") || low.contains("error:")
                        || low.contains("exception:") || low.contains("modulenotfounderror")
                        || low.contains("filenotfounderror") || low.contains("vk_error_")
                        || low.contains("gpu hang") || low.contains("0 shaders")
                        || low.contains("require_shaders") || low.contains("sigsegv")
                        || low.contains("sigkill") || low.contains("failed")) {
                    return t;
                }
            }
        } catch (IOException ignored) {}
        return "";
    }

    private static String extractGpuDriver(File f) {
        try {
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            int cap = Math.min(lines.size(), 80);
            for (int i = 0; i < cap; i++) {
                String t = lines.get(i).trim();
                String low = t.toLowerCase(Locale.ROOT);
                if (low.startsWith("driver:") || low.startsWith("gpu driver:") || low.contains("driver=")) {
                    String s = redactPaths(cleanText(t));
                    return s.length() > 80 ? s.substring(0, 80) : s;
                }
            }
        } catch (IOException ignored) {}
        return "";
    }

    /** Formats a compact, machine-readable, 100% privacy-safe diagnostic report for GitHub issues. */
    public static String formatStructuredReport(
            String titleId,
            String name,
            String appVersion,
            String toolsVersion,
            Diagnosis diag) {
        String id = titleId == null ? "unknown" : titleId.trim().toUpperCase(Locale.ROOT);
        String safeName = cleanText(name);
        String game = safeName.isEmpty() ? id : safeName + " (" + id + ")";
        Diagnosis d = diag == null ? new Diagnosis("none", "NONE", "", "", "") : diag;
        StringBuilder sb = new StringBuilder();
        sb.append("### Game diagnostic report\n\n");
        sb.append("- **Game:** ").append(game).append('\n');
        sb.append("- **Stage:** `").append(d.stage).append("` | **Category:** `").append(d.category).append("`\n");
        if (!d.errorSignature.isEmpty()) {
            sb.append("- **Error:** `").append(d.errorSignature).append("`\n");
        }
        if (!d.gpuDriver.isEmpty()) {
            sb.append("- **GPU driver:** `").append(d.gpuDriver).append("`\n");
        }
        sb.append("- **App:** `").append(cleanText(appVersion).isEmpty() ? "dev" : cleanText(appVersion)).append("`");
        sb.append(" | **Tools:** `").append(cleanText(toolsVersion).isEmpty() ? "built-in" : cleanText(toolsVersion)).append("`\n\n");
        sb.append("No game files, keys, or personal paths are included.\n");
        return sb.toString();
    }

    /**
     * Scans a game's `ondevice/logs/{pack,shaders,rewrite,split}.log` for the latest failure line,
     * redacting local filesystem paths so normal users can file a 1-tap privacy-safe report.
     */
    public static String diagnoseLastFailure(File workDir) {
        Diagnosis d = diagnose(workDir, null, "");
        if ("none".equals(d.stage) || d.errorSignature.isEmpty()) return "";
        return d.stage + ": " + d.errorSignature;
    }

    /** Replaces local filesystem paths with `<path>` so diagnostic reports never leak device paths. */
    public static String redactPaths(String text) {
        if (text == null || text.isEmpty()) return "";
        String s = text.replaceAll("(?:/(?:data|storage|sdcard|mnt|Users|home|tmp)/[^\\s'\"`<>|;,)]+)", "<path>");
        s = s.replaceAll("[A-Za-z]:\\\\[^\\s'\"`<>|;,)]+", "<path>");
        return s;
    }

    /**
     * Returns true if an already-built pack still lists Horizon's {@code rtld} in {@code pack.tsv}.
     * Peanuts Native's host replaces {@code rtld}; any pack that lists it crashes on boot with
     * {@code SEGV_ACCERR}, so Rebuild / "Build what needs building" must re-run code + pack to strip it.
     */
    public static boolean packHasRtld(File packDir) {
        if (packDir == null || !packDir.isDirectory()) return false;
        File packTsv = new File(packDir, "pack.tsv");
        if (!packTsv.isFile()) return false;
        try {
            for (String line : Files.readAllLines(packTsv.toPath(), StandardCharsets.UTF_8)) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                String k = line.substring(0, tab).trim();
                String v = line.substring(tab + 1).trim();
                if ("modules".equals(k)) {
                    for (String tok : v.split("\\s+")) {
                        if ("rtld".equalsIgnoreCase(tok)) return true;
                    }
                } else if (("build".equals(k) || "mod_build".equals(k)) && v.toLowerCase(Locale.ROOT).startsWith("rtld=")) {
                    return true;
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    /** Strips control characters so generated TSV/Markdown/JSON rows cannot be injected. */
    private static String cleanText(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) out.append(' ');
            else out.append(c);
        }
        return out.toString().trim();
    }
}
