package dev.peanuts.build;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

import dev.peanuts.online.Ed25519;

/**
 * Isolated, rollback-safe, Ed25519-verifiable overlay for updated packer/shader extraction tools
 * (`files/peanuts/tools_overlay/`).
 *
 * Isolation guarantees:
 * - Never modifies the APK's bundled `assets/pack/tools.zip`.
 * - Only applies to games explicitly opted into the overlay (`enabled_games.tsv`).
 * - Built-in and verified games keep using the APK's own tools untouched.
 */
public final class ToolOverlay {
    public static final String DIR_NAME = "peanuts/tools_overlay";
    public static final String ACTIVE_DIR = "active";
    public static final String PREV_DIR = "prev";
    public static final String MANIFEST = "manifest.tsv";
    private static final String INSTALL_META = ".install_meta.tsv";
    private static final String ENABLED_GAMES = "enabled_games.tsv";
    public static final long MAX_ZIP_BYTES = 32L << 20;
    public static final long MAX_UNPACKED_BYTES = 64L << 20;
    public static final int MAX_FILES = 256;

    private ToolOverlay() {}

    public static final class Info {
        public final String version;
        public final String treeSha256;
        public final String archiveSha256;
        public final String note;
        public final boolean verified;
        public final String keyId;
        public final File dir;

        public Info(String version, String treeSha256, String archiveSha256, String note, boolean verified, String keyId, File dir) {
            this.version = version;
            this.treeSha256 = treeSha256;
            this.archiveSha256 = archiveSha256;
            this.note = note;
            this.verified = verified;
            this.keyId = keyId == null ? "" : keyId;
            this.dir = dir;
        }
    }

    public static final class OverlayException extends Exception {
        public final String code;

        public OverlayException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** Returns the active overlay metadata, or null when using built-in APK tools. */
    public static Info active(File root) {
        if (root == null) return null;
        File dir = new File(root, ACTIVE_DIR);
        File manifest = new File(dir, MANIFEST);
        if (!manifest.isFile()) return null;
        try {
            Map<String, String> kv = readTsv(manifest);
            if (!"1".equals(kv.get("format"))) return null;
            String version = kv.getOrDefault("version", "");
            if (version.isEmpty()) return null;
            File metaFile = new File(dir, INSTALL_META);
            Map<String, String> meta = metaFile.isFile() ? readTsv(metaFile) : Collections.emptyMap();
            return new Info(
                    version,
                    meta.getOrDefault("tree_sha256", kv.getOrDefault("tree_sha256", "")),
                    meta.getOrDefault("archive_sha256", ""),
                    kv.getOrDefault("note", ""),
                    "1".equals(meta.get("verified")),
                    meta.getOrDefault("key_id", kv.getOrDefault("key_id", "")),
                    dir);
        } catch (IOException e) {
            return null;
        }
    }

    /** Whether a previous overlay is kept for one-tap rollback. */
    public static boolean canRollback(File root) {
        return root != null && new File(root, PREV_DIR + "/" + MANIFEST).isFile();
    }

    /** Installs a tool overlay ZIP with no external archive digest or signature requirement (local testing). */
    public static Info install(File zipFile, File root) throws OverlayException, IOException {
        return install(zipFile, root, null, null, false);
    }

    /** Installs a tool overlay ZIP with an optional external archive SHA-256 check. */
    public static Info install(File zipFile, File root, String expectedZipSha256) throws OverlayException, IOException {
        return install(zipFile, root, expectedZipSha256, null, false);
    }

    /**
     * Validates and atomically installs a tool overlay ZIP into {@code root/active}.
     * Keeps the previous active overlay in {@code root/prev}.
     *
     * Integrity & signature checks:
     * - Optional {@code expectedZipSha256} checks the raw ZIP SHA-256.
     * - {@code manifest.tsv} {@code tree_sha256} (if present) checks the canonical SHA-256 over all
     *   extracted payload files (excluding `manifest.tsv`).
     * - Optional Ed25519 signature (`sig_ed25519` in `manifest.tsv`) over
     *   {@link #canonicalSignaturePayload(String, String)} verified with {@code trustedEd25519PubKey}.
     *   If {@code requireSignature} is true, unsigned overlays are rejected.
     */
    public static Info install(
            File zipFile,
            File root,
            String expectedZipSha256,
            byte[] trustedEd25519PubKey,
            boolean requireSignature) throws OverlayException, IOException {
        if (zipFile == null || !zipFile.isFile()) {
            throw new OverlayException("missing", "The tool update file could not be found.");
        }
        if (zipFile.length() == 0 || zipFile.length() > MAX_ZIP_BYTES) {
            throw new OverlayException("size", "This tool update file is empty or larger than 32 MB.");
        }
        String archiveSha = sha256File(zipFile);
        if (expectedZipSha256 != null && !expectedZipSha256.trim().isEmpty()) {
            String want = expectedZipSha256.trim().toLowerCase(Locale.ROOT);
            if (!want.equals(archiveSha)) {
                throw new OverlayException("digest", "Tool update archive SHA-256 does not match the expected digest.");
            }
        }

        Files.createDirectories(root.toPath());
        File staging = Files.createTempDirectory(root.toPath(), "stage-").toFile();
        try {
            long left = MAX_UNPACKED_BYTES;
            int count = 0;
            List<String> payloadPaths = new ArrayList<>();
            try (ZipInputStream z = new ZipInputStream(new FileInputStream(zipFile))) {
                for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                    if (++count > MAX_FILES) {
                        throw new OverlayException("size", "Too many files in this tool update.");
                    }
                    if (e.isDirectory()) continue;
                    String name = e.getName();
                    if (!isAllowedEntry(name)) {
                        throw new OverlayException("blocked", "Blocked unexpected file in tool update: " + name);
                    }
                    File target = new File(staging, name);
                    if (target.exists()) {
                        throw new OverlayException("duplicate", "Duplicate file in tool update: " + name);
                    }
                    Files.createDirectories(target.getParentFile().toPath());
                    try (OutputStream out = new FileOutputStream(target)) {
                        long n = copyBounded(z, out, left);
                        if (n < 0) {
                            throw new OverlayException("size", "Unpacked tool update exceeds 64 MB limit.");
                        }
                        left -= n;
                    }
                    if (!MANIFEST.equals(name)) {
                        payloadPaths.add(name);
                    }
                }
            } catch (IllegalArgumentException | ZipException | EOFException e) {
                throw new OverlayException("corrupt", "This tool update archive is damaged or incomplete.");
            }
            if (count == 0) {
                throw new OverlayException("corrupt", "This file is not a valid tool update archive.");
            }
            File manifest = new File(staging, MANIFEST);
            if (!manifest.isFile()) {
                throw new OverlayException("manifest", "Tool update is missing manifest.tsv.");
            }
            Map<String, String> kv = readTsv(manifest);
            if (!"1".equals(kv.get("format"))) {
                throw new OverlayException("manifest", "Unsupported tool update manifest format.");
            }
            String version = kv.getOrDefault("version", "").trim();
            if (version.isEmpty() || !version.matches("[A-Za-z0-9._+-]{1,40}")) {
                throw new OverlayException("manifest", "Tool update has an invalid version string.");
            }
            String treeSha = canonicalTreeSha256(staging, payloadPaths);
            String expectedTree = kv.getOrDefault("tree_sha256", "").trim().toLowerCase(Locale.ROOT);
            if (!expectedTree.isEmpty() && !expectedTree.equals(treeSha)) {
                throw new OverlayException("digest", "Tool update contents do not match manifest tree_sha256.");
            }

            String sigHex = kv.getOrDefault("sig_ed25519", "").trim().toLowerCase(Locale.ROOT);
            String keyId = kv.getOrDefault("key_id", "").trim();
            boolean verified = false;
            if (!sigHex.isEmpty()) {
                byte[] sig = parseHex(sigHex, 64);
                if (sig == null) {
                    throw new OverlayException("signature", "Tool update has a malformed Ed25519 signature.");
                }
                if (trustedEd25519PubKey != null) {
                    byte[] payload = canonicalSignaturePayload(version, treeSha);
                    if (!Ed25519.verify(trustedEd25519PubKey, payload, sig)) {
                        throw new OverlayException("signature", "Tool update Ed25519 signature verification failed.");
                    }
                    verified = true;
                } else if (requireSignature) {
                    throw new OverlayException("signature", "No trusted Ed25519 public key configured for tool updates.");
                }
            } else if (requireSignature) {
                throw new OverlayException("unsigned", "This tool update is not signed.");
            }

            // Persist verified install metadata inside staging before atomic swap.
            String metaBody = "tree_sha256\t" + treeSha + "\n"
                    + "archive_sha256\t" + archiveSha + "\n"
                    + "verified\t" + (verified ? "1" : "0") + "\n"
                    + "key_id\t" + keyId + "\n";
            Files.write(new File(staging, INSTALL_META).toPath(), metaBody.getBytes(StandardCharsets.UTF_8));

            File active = new File(root, ACTIVE_DIR);
            File prev = new File(root, PREV_DIR);
            deleteTree(prev);
            if (active.exists() && !active.renameTo(prev)) {
                throw new OverlayException("io", "Could not back up previous tool overlay.");
            }
            if (!staging.renameTo(active)) {
                if (prev.exists()) prev.renameTo(active);
                throw new OverlayException("io", "Could not activate the new tool overlay.");
            }
            return new Info(version, treeSha, archiveSha, kv.getOrDefault("note", ""), verified, keyId, active);
        } finally {
            if (staging.exists()) deleteTree(staging);
        }
    }

    /** Canonical UTF-8 payload signed by Ed25519 (`sig_ed25519` in `manifest.tsv`). */
    public static byte[] canonicalSignaturePayload(String version, String treeSha256) {
        String s = "pnk-tool-overlay-v1\nversion=" + version + "\ntree_sha256=" + treeSha256 + "\n";
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ---- Per-game isolation (opt-in so built-in games never regress) ----

    /** Opts a specific game Title ID into using the active tool overlay. */
    public static void enableForGame(File root, String titleId) throws IOException {
        String tid = normTitleId(titleId);
        if (root == null || tid == null) return;
        Set<String> set = readEnabledGames(root);
        if (set.add(tid)) writeEnabledGames(root, set);
    }

    /** Removes a game Title ID from the overlay so it strictly uses built-in APK tools. */
    public static void disableForGame(File root, String titleId) throws IOException {
        String tid = normTitleId(titleId);
        if (root == null || tid == null) return;
        Set<String> set = readEnabledGames(root);
        if (set.remove(tid)) writeEnabledGames(root, set);
    }

    /** Whether the given game Title ID is opted into using the active tool overlay. */
    public static boolean isEnabledForGame(File root, String titleId) {
        String tid = normTitleId(titleId);
        if (root == null || tid == null) return false;
        return readEnabledGames(root).contains(tid);
    }

    /** Returns the active overlay directory ONLY if an active overlay exists and is enabled for {@code titleId}. */
    public static File activeDirForGame(File root, String titleId) {
        if (root == null || !isEnabledForGame(root, titleId)) return null;
        Info info = active(root);
        return info == null ? null : info.dir;
    }

    /**
     * Returns `PNK_TOOL_OVERLAY_PATH` entries (`<active>` and `<active>/packer`) for {@code titleId},
     * or empty string when this game uses built-in APK tools.
     */
    public static String pythonOverlayPaths(File root, String titleId) {
        File dir = activeDirForGame(root, titleId);
        if (dir == null || !dir.isDirectory()) return "";
        File packer = new File(dir, "packer");
        if (packer.isDirectory()) {
            return dir.getPath() + File.pathSeparator + packer.getPath();
        }
        return dir.getPath();
    }

    /**
     * Resolves a packer tool path (`e.g. packer/shader_split.py`): returns the overlay's file ONLY when
     * an active overlay is enabled for {@code titleId}, the relative path passes {@link #isAllowedEntry},
     * and the file exists inside `active/`. Otherwise returns the built-in APK tool untouched.
     */
    public static File resolveTool(File root, File builtInRepo, String toolRelPath, String titleId) {
        File fallback = new File(builtInRepo, toolRelPath);
        File activeDir = activeDirForGame(root, titleId);
        if (activeDir == null || !isAllowedEntry(toolRelPath)) return fallback;
        File candidate = new File(activeDir, toolRelPath);
        if (!candidate.isFile()) return fallback;
        try {
            String top = activeDir.getCanonicalPath() + File.separator;
            if (!candidate.getCanonicalPath().startsWith(top)) return fallback;
            return candidate;
        } catch (IOException e) {
            return fallback;
        }
    }

    /** Restores the previous overlay if present, otherwise clears back to built-in APK tools. */
    public static boolean rollback(File root) {
        File active = new File(root, ACTIVE_DIR);
        File prev = new File(root, PREV_DIR);
        deleteTree(active);
        if (prev.exists()) {
            return prev.renameTo(active);
        }
        return true;
    }

    /** Clears all overlays so the app strictly uses its built-in APK `tools.zip`. */
    public static void resetToBuiltIn(File root) {
        deleteTree(new File(root, ACTIVE_DIR));
        deleteTree(new File(root, PREV_DIR));
    }

    /**
     * Strict allowlist for tool overlay entries:
     * only `manifest.tsv` and Python sources/tables under `packer/`.
     */
    public static boolean isAllowedEntry(String name) {
        if (name == null || name.isEmpty()) return false;
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (ch < 0x20 || ch == '\\') return false;
        }
        String[] parts = name.split("/", -1);
        for (String p : parts) {
            if (p.isEmpty() || p.equals(".") || p.equals("..") || p.startsWith(".")) return false;
        }
        if (name.equals(MANIFEST)) return true;
        if (!name.startsWith("packer/")) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".py") || lower.endsWith(".tsv");
    }

    /**
     * Computes a deterministic SHA-256 over sorted payload files (`path\0size\0bytes\n`).
     * Excludes `manifest.tsv` so manifests can carry `tree_sha256` cleanly without self-reference.
     */
    public static String canonicalTreeSha256(File rootDir, List<String> relativePaths) throws IOException {
        List<String> sorted = new ArrayList<>(relativePaths);
        Collections.sort(sorted);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            for (String rel : sorted) {
                File f = new File(rootDir, rel);
                md.update(rel.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(Long.toString(f.length()).getBytes(StandardCharsets.US_ASCII));
                md.update((byte) 0);
                try (InputStream in = new FileInputStream(f)) {
                    int n;
                    while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
                }
                md.update((byte) '\n');
            }
            return toHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String normTitleId(String titleId) {
        if (titleId == null) return null;
        String u = titleId.trim().toUpperCase(Locale.ROOT);
        return u.matches("[0-9A-F]{16}") ? u : null;
    }

    private static Set<String> readEnabledGames(File root) {
        Set<String> out = new LinkedHashSet<>();
        File f = new File(root, ENABLED_GAMES);
        if (!f.isFile()) return out;
        try {
            for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                String tid = normTitleId(line);
                if (tid != null) out.add(tid);
            }
        } catch (IOException ignored) {}
        return out;
    }

    private static void writeEnabledGames(File root, Set<String> set) throws IOException {
        Files.createDirectories(root.toPath());
        StringBuilder sb = new StringBuilder();
        for (String tid : set) sb.append(tid).append('\n');
        File tmp = new File(root, ENABLED_GAMES + ".tmp");
        File dst = new File(root, ENABLED_GAMES);
        Files.write(tmp.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(dst)) {
            Files.write(dst.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            tmp.delete();
        }
    }

    private static Map<String, String> readTsv(File f) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(f)) {
            if (copyBounded(in, buf, 16 << 10) < 0) {
                throw new IOException("tsv file too large");
            }
        }
        String text = new String(buf.toByteArray(), StandardCharsets.UTF_8);
        for (String line : text.split("\r?\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            int tab = trimmed.indexOf('\t');
            if (tab <= 0) continue;
            out.put(trimmed.substring(0, tab).trim(), trimmed.substring(tab + 1).trim());
        }
        return out;
    }

    private static byte[] parseHex(String hex, int expectedBytes) {
        if (hex == null || hex.length() != expectedBytes * 2) return null;
        byte[] out = new byte[expectedBytes];
        for (int i = 0; i < expectedBytes; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static long copyBounded(InputStream in, OutputStream out, long max) throws IOException {
        byte[] buf = new byte[16384];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > max) return -1;
            out.write(buf, 0, n);
        }
        return total;
    }

    private static String sha256File(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            try (InputStream in = new FileInputStream(f)) {
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return toHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }
}
