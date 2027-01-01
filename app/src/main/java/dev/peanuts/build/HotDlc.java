package dev.peanuts.build;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Hot-swappable sidecar DLC registry for already-built games (no base NSP or full .nup rebuild needed).
 * <p>
 * Stores per-title entries in {@code <appFilesDir>/hot_dlc/<TITLE_ID>/hot_dlc.tsv}:
 * <ul>
 *   <li>Uncompressed {@code .nsp}/{@code .xci} DLC files are linked directly as {@code <index>.nsp} in {@code DM_AOC_DIR}
 *       (mounted on the fly by {@code hle_fs.c}/{@code peanuts_nsp.c} using {@code DM_NX_KEYS}, zero bytes copied).</li>
 *   <li>Compressed {@code .nsz}/{@code .xcz} DLC files are unpacked into a standalone DLC-only sidecar {@code .nup}
 *       inside {@code <appFilesDir>/hot_dlc/<TITLE_ID>/} and linked as {@code <index>.nup}.</li>
 *   <li>Any DLC title ID in {@code skipDlcIds} is omitted from {@code DM_AOC_DIR} at launch, so built-in and hot-added
 *       DLCs can be toggled on or off without rebuilding the game.</li>
 * </ul>
 * Pure Java (no {@code android.*} imports) so JVM unit tests drive it directly.
 */
public final class HotDlc {
    public static final String ROOT_DIR = "hot_dlc";
    public static final String MANIFEST = "hot_dlc.tsv";
    public static final String KIND_NSP = "nsp";
    public static final String KIND_NUP = "nup";
    public static final int MAX_INDEX = 2000;   // matches engine/host/hle_misc.c aoc_load cap

    private static final long TITLE_BASE_MASK = 0x00FFFFFFFFFFF000L;

    private HotDlc() {}

    public static final class Entry {
        public final int index;
        public final String titleId;
        public final String kind;    // "nsp" or "nup"
        public final File target;    // file mounted in DM_AOC_DIR (original .nsp/.xci or sidecar .nup)
        public final File source;    // original user DLC file (.nsp/.xci/.nsz/.xcz)

        public Entry(int index, String titleId, String kind, File target, File source) {
            this.index = index;
            this.titleId = titleId == null ? "" : titleId.toUpperCase(Locale.ROOT);
            this.kind = KIND_NUP.equals(kind) ? KIND_NUP : KIND_NSP;
            this.target = target;
            this.source = source != null ? source : target;
        }
    }

    /** Per-title hot-DLC directory under app internal files ({@code <filesDir>/hot_dlc/<TITLE_ID>}). */
    public static File dir(File appFilesDir, String titleId) {
        return new File(new File(appFilesDir, ROOT_DIR), titleId == null ? "" : titleId.toUpperCase(Locale.ROOT));
    }

    /** Sidecar .nup path for an unpacked compressed (.nsz/.xcz) DLC inside {@code titleDir}. */
    public static File sidecarNup(File titleDir, int index, String dlcTitleId) {
        String id = dlcTitleId == null ? "" : dlcTitleId.toUpperCase(Locale.ROOT);
        return new File(titleDir, index + "_" + id + ".nup");
    }

    /**
     * Add-on index (1..2000) for {@code dlcTitleId} relative to {@code baseTitleId} (ignoring platform byte and
     * program index, matching {@code scripts/pack_dump.py} and {@code engine/peanuts/peanuts_nsp.c}).
     * Returns {@code -1} if invalid or if {@code dlcTitleId} does not belong to {@code baseTitleId}.
     */
    public static int indexOf(String dlcTitleId, String baseTitleId) {
        if (dlcTitleId == null || dlcTitleId.length() != 16) return -1;
        long dlc;
        try {
            dlc = Long.parseUnsignedLong(dlcTitleId, 16);
        } catch (NumberFormatException e) {
            return -1;
        }
        int idx = (int) (dlc & 0xFFFL);
        if (idx < 1 || idx > MAX_INDEX) return -1;
        if (baseTitleId != null && baseTitleId.length() == 16) {
            try {
                long base = Long.parseUnsignedLong(baseTitleId, 16);
                if (((dlc & TITLE_BASE_MASK) - (base & TITLE_BASE_MASK)) != 0x1000L) return -1;
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return idx;
    }

    /** Reads {@code hot_dlc.tsv} in {@code titleDir}; returns an empty list if absent or unreadable. */
    public static List<Entry> read(File titleDir) {
        if (titleDir == null) return Collections.emptyList();
        File f = new File(titleDir, MANIFEST);
        if (!f.isFile()) return Collections.emptyList();
        List<Entry> out = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] parts = line.split("\t", -1);
                if (parts.length < 4) continue;
                int idx;
                try { idx = Integer.parseInt(parts[0].trim()); } catch (NumberFormatException e) { continue; }
                if (idx < 1 || idx > MAX_INDEX) continue;
                String tid = parts[1].trim().toUpperCase(Locale.ROOT);
                String kind = parts[2].trim().toLowerCase(Locale.ROOT);
                if (!KIND_NSP.equals(kind) && !KIND_NUP.equals(kind)) continue;
                File target = new File(parts[3]);
                File source = parts.length >= 5 && !parts[4].isEmpty() ? new File(parts[4]) : target;
                out.add(new Entry(idx, tid, kind, target, source));
            }
        } catch (IOException e) {
            return Collections.emptyList();
        }
        return out;
    }

    /** Atomically writes {@code entries} to {@code titleDir/hot_dlc.tsv} (deletes the manifest if empty). */
    public static void write(File titleDir, List<Entry> entries) throws IOException {
        if (titleDir == null) return;
        File f = new File(titleDir, MANIFEST);
        if (entries == null || entries.isEmpty()) {
            if (f.exists()) f.delete();
            return;
        }
        if (!titleDir.isDirectory() && !titleDir.mkdirs()) throw new IOException("cannot create " + titleDir);
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) {
            if (e == null || e.index < 1 || e.index > MAX_INDEX || e.target == null) continue;
            sb.append(e.index).append('\t')
                    .append(e.titleId).append('\t')
                    .append(e.kind).append('\t')
                    .append(e.target.getAbsolutePath()).append('\t')
                    .append(e.source != null ? e.source.getAbsolutePath() : e.target.getAbsolutePath())
                    .append('\n');
        }
        File tmp = new File(titleDir, MANIFEST + ".tmp");
        Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(f)) {
            Files.write(f.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            tmp.delete();
        }
    }

    /** Inserts or replaces entries by add-on index and persists the manifest. */
    public static void upsert(File titleDir, List<Entry> additions) throws IOException {
        if (titleDir == null || additions == null || additions.isEmpty()) return;
        Map<Integer, Entry> byIndex = new LinkedHashMap<>();
        for (Entry e : read(titleDir)) byIndex.put(e.index, e);
        List<File> maybeDelete = new ArrayList<>();
        for (Entry a : additions) {
            if (a == null || a.index < 1 || a.index > MAX_INDEX || a.target == null) continue;
            Entry prev = byIndex.put(a.index, a);
            if (prev != null && KIND_NUP.equals(prev.kind) && !prev.target.equals(a.target) && isInside(prev.target, titleDir)) {
                maybeDelete.add(prev.target);
            }
        }
        write(titleDir, new ArrayList<>(byIndex.values()));
        deleteUnreferenced(maybeDelete, byIndex.values());
    }

    /** Removes any hot-DLC entries backed by {@code sourceFile} and deletes owned sidecar .nup files no longer referenced. */
    public static void removeBySource(File titleDir, File sourceFile) {
        if (titleDir == null || sourceFile == null) return;
        List<Entry> cur = read(titleDir);
        if (cur.isEmpty()) return;
        String srcPath = sourceFile.getAbsolutePath();
        List<Entry> keep = new ArrayList<>();
        List<File> maybeDelete = new ArrayList<>();
        boolean changed = false;
        for (Entry e : cur) {
            if (e.source != null && srcPath.equals(e.source.getAbsolutePath())) {
                changed = true;
                if (KIND_NUP.equals(e.kind) && isInside(e.target, titleDir)) maybeDelete.add(e.target);
            } else {
                keep.add(e);
            }
        }
        if (changed) {
            try { write(titleDir, keep); } catch (IOException ignored) {}
            deleteUnreferenced(maybeDelete, keep);
        }
    }

    private static void deleteUnreferenced(List<File> candidates, Collection<Entry> active) {
        if (candidates.isEmpty()) return;
        Set<String> inUse = new HashSet<>();
        for (Entry e : active) if (e != null && e.target != null) inUse.add(e.target.getAbsolutePath());
        for (File f : candidates) if (f != null && !inUse.contains(f.getAbsolutePath())) f.delete();
    }

    /**
     * Merges hot-added DLC entries onto {@code baseLinks} (from {@code Pack.aocLinks}) and filters out any
     * disabled DLCs in {@code skipDlcIds}.
     * <ul>
     *   <li>Existing built-in links in {@code baseLinks} always win over hot-added entries for the same index,
     *       preventing any regression on games that already have DLC inside their .nup or direct manifest.</li>
     *   <li>Any index whose title ID is listed in {@code skipDlcIds} is removed regardless of source, making
     *       both built-in and hot-added DLCs instantly toggleable without rebuilding.</li>
     * </ul>
     */
    public static Map<String, String> apply(
            Map<String, String> baseLinks,
            List<Entry> hotEntries,
            Collection<String> skipDlcIds,
            String baseTitleId,
            List<String> notes) {
        Map<String, String> out = new LinkedHashMap<>();
        if (baseLinks != null) out.putAll(baseLinks);

        Set<Integer> baseIndices = new HashSet<>();
        for (String key : out.keySet()) {
            int idx = parseLinkIndex(key);
            if (idx > 0) baseIndices.add(idx);
        }

        if (hotEntries != null) {
            for (Entry e : hotEntries) {
                if (e == null || e.index < 1 || e.index > MAX_INDEX || e.target == null) continue;
                if (baseIndices.contains(e.index)) continue;   // built-in link already provides this DLC index
                if (e.target.isFile()) {
                    out.put(e.index + "." + e.kind, e.target.getAbsolutePath());
                } else if (notes != null) {
                    notes.add("hot add-on " + e.index + ": missing file " + e.target + ": the game runs without it");
                }
            }
        }

        if (skipDlcIds != null) {
            for (String skipId : skipDlcIds) {
                int idx = indexOf(skipId, baseTitleId);
                if (idx <= 0) continue;
                out.remove(String.valueOf(idx));
                out.remove(idx + ".nup");
                out.remove(idx + ".nsp");
                out.remove(idx + ".img");
            }
        }
        return out;
    }

    /** True if any active AOC link points to an {@code .nsp} entry (so the host may need {@code DM_NX_KEYS}). */
    public static boolean hasNspLink(Map<String, String> links) {
        if (links == null) return false;
        for (String k : links.keySet()) if (k != null && k.endsWith(".nsp")) return true;
        return false;
    }

    private static int parseLinkIndex(String key) {
        if (key == null || key.isEmpty()) return -1;
        int dot = key.indexOf('.');
        String num = dot >= 0 ? key.substring(0, dot) : key;
        try {
            int idx = Integer.parseInt(num);
            return idx >= 1 && idx <= MAX_INDEX ? idx : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean isInside(File f, File dir) {
        if (f == null || dir == null) return false;
        File parent = f.getAbsoluteFile().getParentFile();
        return parent != null && parent.equals(dir.getAbsoluteFile());
    }
}
