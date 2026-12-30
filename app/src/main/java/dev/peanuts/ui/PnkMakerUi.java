package dev.peanuts.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import dev.peanuts.app.AppStorage;
import dev.peanuts.app.BuildConfig;
import dev.peanuts.build.PnkDraftBuilder;
import dev.peanuts.build.PnkNative;
import dev.peanuts.build.PnkStore;
import dev.peanuts.build.ToolOverlay;
import dev.peanuts.importer.Native;

/**
 * In-app UI for unsupported games, matching `Sheet` / `KitFile` / `KitReport` / `Toasts`:
 * - Builds a real unsigned draft `.pnk` on-device from an extracted dump OR directly from an
 *   NSP/XCI/NSZ/XCZ package (via `Native.extractExefs`, zero RomFS copy) using `PnkNative.pnkFromFolder()`
 * - Installs/rolls back Ed25519-verifiable, per-game isolated shader tool overlay ZIPs (`REQ_TOOL_OVERLAY = 98`)
 * - Logs draft/overlay activity to `files/peanuts/draft_pnk/maker.log` with one-tap copy
 * - One-tap privacy-safe report pre-filled to `davdxpx/peanuts-kits`'s `5_core_fix_request.yml`
 */
public final class PnkMakerUi {
    public static final int REQ_TOOL_OVERLAY = 98;
    public static final int REQ_SAVE_MAKER_LOG = 99;
    public static final int REQ_EXPORT_PNK = 109;
    private static Runnable afterOverlay;
    private static File pendingExportPnk;

    private PnkMakerUi() {}

    public static File overlayRoot(Context c) {
        return new File(c.getFilesDir(), ToolOverlay.DIR_NAME);
    }

    public static File draftWorkDir(Context c) {
        return new File(c.getFilesDir(), "peanuts/draft_pnk");
    }

    public static File logFile(Context c) {
        return new File(draftWorkDir(c), "maker.log");
    }

    private static File runLogsDir(Context c) {
        File ext = c.getExternalFilesDir(null);
        File cand = ext != null ? new File(ext, "logs") : null;
        if (cand != null && cand.isDirectory()) return cand;
        return new File(c.getFilesDir(), "logs");
    }

    /**
     * One-tap setup for normal users on an unsupported game: auto-detects ExeFS build IDs & real
     * modules, enables any installed tool overlay for this game, builds the `.pnk`, and hands it
     * straight to `KitFile.take()` without an extra intermediate popup.
     */
    static void quickCreateAndImport(Activity a, LibraryScanner.Title title, Runnable onKitCreated) {
        if (title == null) return;
        Context app = a.getApplicationContext();
        File root = overlayRoot(app);
        ToolOverlay.Info active = ToolOverlay.active(root);
        if (active != null) {
            try { ToolOverlay.enableForGame(root, title.titleId); } catch (IOException ignored) {}
        }
        createDraft(a, title, active, onKitCreated, true);
    }

    /**
     * One-tap automatic diagnosis & privacy-safe report for any build or launch failure.
     * Inspects build logs + crash digests, shows a plain-English self-fix hint if applicable,
     * and pre-fills the GitHub issue form with zero manual typing.
     */
    static void reportGameIssue(Activity a, LibraryScanner.Title title) {
        if (title == null) return;
        Context app = a.getApplicationContext();
        File root = overlayRoot(app);
        ToolOverlay.Info active = ToolOverlay.active(root);
        String toolsVer = active == null ? "built-in" : "overlay-" + active.version;
        String appVer = BuildConfig.VERSION_NAME;
        String device = (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim();

        PnkDraftBuilder.Diagnosis diag = PnkDraftBuilder.diagnose(title.workDir(), runLogsDir(app), title.titleId);
        String report = PnkDraftBuilder.formatStructuredReport(title.titleId, title.name, appVer, toolsVer, diag);
        String hint = diag.stage + "/" + diag.category + (diag.errorSignature.isEmpty() ? "" : ": " + diag.errorSignature);

        String message = (diag.userAdvice.isEmpty() ? "" : diag.userAdvice + "\n\n") + report;
        new Sheet(a)
                .setTitle("Diagnose & report")
                .setMessage(message)
                .setPositiveButton("Copy & open GitHub form", (d, w) ->
                        copyAndOpenIssue(a, title.titleId, title.name, diag.category, hint, device, appVer, toolsVer, report))
                .setNeutralButton("Copy only", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Peanuts game report", report));
                    Toasts.makeText(a, "Copied diagnostic report.", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static synchronized void appendLog(Context c, String line) {
        try {
            File f = logFile(c);
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
            String entry = "[" + ts + "] " + line + "\n";
            if (f.isFile() && f.length() > (256 << 10)) {
                f.delete();
            }
            Files.write(f.toPath(), entry.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    /** Opens the .pnk kit & Tools sheet for any game (unsupported, imported, or built). */
    static void open(Activity a, LibraryScanner.Title title, Runnable onKitCreated) {
        if (title == null) return;
        Context app = a.getApplicationContext();
        File root = overlayRoot(app);
        ToolOverlay.Info active = ToolOverlay.active(root);
        boolean enabledHere = active != null && ToolOverlay.isEnabledForGame(root, title.titleId);
        String toolsLabel = active == null
                ? "Built-in APK tools"
                : "Tool overlay " + active.version + (active.verified ? " (signed)" : " (unsigned)");
        String isolateLabel = active == null
                ? "Use tool overlay for this game: None installed"
                : "Use tool overlay for this game: " + (enabledHere ? "On (isolated)" : "Off (built-in)");
        String revertLabel = ToolOverlay.canRollback(root)
                ? "Revert tools (" + toolsLabel + ")"
                : "Reset tools to built-in (" + toolsLabel + ")";

        File existingPnk = new File(draftWorkDir(app), title.titleId + "-0.1.0.draft.pnk");
        boolean hasCreatedPnk = existingPnk.isFile() && existingPnk.length() > 0;
        File completedMap = findCompletedShaderMap(title);
        List<String> itemList = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();

        if (hasCreatedPnk) {
            itemList.add("Import created .pnk kit");
            actions.add(() -> {
                appendLog(app, "import existing .pnk kit started title=" + title.titleId + " file=" + existingPnk.getName());
                KitFile.take(a, Uri.fromFile(existingPnk), () -> {
                    appendLog(app, "import existing .pnk kit completed title=" + title.titleId);
                    if (onKitCreated != null) onKitCreated.run();
                });
            });
        }

        itemList.add(hasCreatedPnk ? "Recreate .pnk kit" : "Create .pnk kit");
        actions.add(() -> {
            if (active != null) {
                try { ToolOverlay.enableForGame(root, title.titleId); } catch (IOException ignored) {}
            }
            createDraft(a, title, active, onKitCreated);
        });

        if (completedMap != null) {
            itemList.add("Export completed .pnk kit…");
            actions.add(() -> exportCompletedKit(a, title, active, completedMap));
        }

        itemList.add(isolateLabel);
        actions.add(() -> {
            if (active == null) {
                Toasts.makeText(a, "Install a tool overlay .zip first.", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                if (enabledHere) {
                    ToolOverlay.disableForGame(root, title.titleId);
                    appendLog(app, "overlay disabled for " + title.titleId);
                    Toasts.makeText(a, "This game now uses built-in APK tools.", Toast.LENGTH_SHORT).show();
                } else {
                    ToolOverlay.enableForGame(root, title.titleId);
                    appendLog(app, "overlay enabled for " + title.titleId + " (" + active.version + ")");
                    Toasts.makeText(a, "Tool overlay enabled only for this game.", Toast.LENGTH_SHORT).show();
                }
            } catch (IOException e) {
                appendLog(app, "overlay toggle error for " + title.titleId + ": " + e.getMessage());
                Toasts.makeText(a, "Could not save overlay preference.", Toast.LENGTH_SHORT).show();
            }
        });

        itemList.add("Install tool overlay (.zip)…");
        actions.add(() -> pickToolOverlay(a, () -> open(a, title, onKitCreated)));

        itemList.add(revertLabel);
        actions.add(() -> {
            if (ToolOverlay.canRollback(root)) {
                boolean ok = ToolOverlay.rollback(root);
                appendLog(app, "overlay rollback ok=" + ok);
                Toasts.makeText(a, ok ? "Reverted to previous tool overlay." : "Reset to built-in tools.", Toast.LENGTH_SHORT).show();
            } else {
                ToolOverlay.resetToBuiltIn(root);
                appendLog(app, "overlay reset to built-in");
                Toasts.makeText(a, "Using built-in APK tools.", Toast.LENGTH_SHORT).show();
            }
        });

        itemList.add("Diagnose & report game issue");
        actions.add(() -> reportGameIssue(a, title));

        if (logFile(app).isFile()) {
            itemList.add("View / save maker log");
            actions.add(() -> showLog(a));
        }

        new Sheet(a)
                .setTitle(".pnk kit & Tools")
                .setItems(itemList.toArray(new String[0]), (d, which) -> {
                    if (which >= 0 && which < actions.size()) actions.get(which).run();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    /** Returns this game's verified `shader_map.tsv` from `ondevice/split/` or `ondevice/split_tables/`. */
    private static File findCompletedShaderMap(LibraryScanner.Title title) {
        if (title == null) return null;
        File work = title.workDir();
        if (work == null || !work.isDirectory()) return null;
        for (String rel : new String[] {"ondevice/split/shader_map.tsv", "ondevice/split_tables/shader_map.tsv"}) {
            File map = new File(work, rel);
            if (!map.isFile() || map.length() == 0) continue;
            try {
                List<String> lines = Files.readAllLines(map.toPath(), StandardCharsets.UTF_8);
                for (String line : lines) {
                    String t = line.trim();
                    if (!t.isEmpty() && !t.startsWith("#")) return map;
                }
            } catch (IOException ignored) {}
        }
        return null;
    }

    private static boolean isNupFile(File file) {
        return file != null && !file.isDirectory() && file.getName().toLowerCase(Locale.ROOT).endsWith(".nup");
    }

    /** Packs a shareable `.pnk` kit containing the verified `shader_map.tsv` from a completed build and opens Android's file saver. */
    private static void exportCompletedKit(Activity a, LibraryScanner.Title title, ToolOverlay.Info active, File shaderMapFile) {
        Context app = a.getApplicationContext();
        File workDir = title.workDir();
        File dumpDir = (title.launch != null && title.launch.isDirectory())
                ? title.launch
                : (title.base != null && title.base.file != null && title.base.file.isDirectory() ? title.base.file : null);
        File pkgFile = (dumpDir == null && title.base != null && (PnkDraftBuilder.isPackageFile(title.base.file) || isNupFile(title.base.file)))
                ? title.base.file
                : null;
        if ((workDir == null || !workDir.isDirectory()) && dumpDir == null && pkgFile == null) {
            Toasts.makeText(a, "Could not locate game files to read NSO build ID.", Toast.LENGTH_LONG).show();
            return;
        }
        Toasts.makeText(a, "Packing completed .pnk kit…", Toast.LENGTH_SHORT).show();
        String toolsVer = active == null ? "built-in" : "overlay-" + active.version;
        appendLog(app, "export completed .pnk start title=" + title.titleId + " shader_map=" + shaderMapFile.length() + "B");
        new Thread(() -> {
            File outPnk = null;
            String err = null;
            File tempExefs = null;
            try {
                String shaderMap = new String(Files.readAllBytes(shaderMapFile.toPath()), StandardCharsets.UTF_8);
                File packDir = null;
                try { packDir = AppStorage.pack(app, title.titleId); } catch (RuntimeException ignored) {}
                File kitDir = null;
                try { kitDir = PnkStore.kitDir(app, title.titleId); } catch (RuntimeException ignored) {}
                File[] metaDirs = new File[] {
                        packDir,
                        kitDir,
                        workDir,
                        shaderMapFile.getParentFile(),
                        shaderMapFile.getParentFile() != null ? shaderMapFile.getParentFile().getParentFile() : null
                };
                Map<String, String> ids = PnkDraftBuilder.readBuiltBuildIds(metaDirs);
                List<String> detectedMods = ids.containsKey("main")
                        ? PnkDraftBuilder.readBuiltModules(metaDirs)
                        : Collections.emptyList();
                long exefsMemBytes = ids.containsKey("main")
                        ? Math.max(0L, PnkDraftBuilder.readBuiltMemUsedBytes(metaDirs) - 0x800000L)
                        : 0L;
                if (!ids.containsKey("main")) {
                    File inspectRoot = dumpDir;
                    if (inspectRoot == null) {
                        boolean baseIsNup = pkgFile != null && pkgFile.getName().toLowerCase(Locale.ROOT).endsWith(".nup");
                        List<String> inputs = new ArrayList<>();
                        if (pkgFile != null && !baseIsNup && PnkDraftBuilder.isPackageFile(pkgFile)) inputs.add(pkgFile.getPath());
                        if (!title.updates.isEmpty() && PnkDraftBuilder.isPackageFile(title.updates.get(0).file)) {
                            String upPath = title.updates.get(0).file.getPath();
                            if (!inputs.contains(upPath)) inputs.add(upPath);
                        }
                        tempExefs = new File(draftWorkDir(app), "export-exefs-" + title.titleId + "-" + System.nanoTime());
                        tempExefs.mkdirs();
                        if (!inputs.isEmpty()) {
                            if (!ImporterPort.get().available() || !ImporterPort.ensureKeys(app)) {
                                throw new PnkDraftBuilder.DraftException("keys", "prod.keys and NSP/XCI importer are required.");
                            }
                            int rc = Native.extractExefs(tempExefs.getPath(), inputs.toArray(new String[0]), title.titleId, (step, done, total) -> {});
                            if (rc != 0 && !(baseIsNup && dev.peanuts.app.Nup.extractExefsHeaders(pkgFile, tempExefs))) {
                                throw new PnkDraftBuilder.DraftException("exefs", "Could not read ExeFS from package (rc=" + rc + ").");
                            }
                        } else if (baseIsNup) {
                            if (!dev.peanuts.app.Nup.extractExefsHeaders(pkgFile, tempExefs)) {
                                throw new PnkDraftBuilder.DraftException("exefs", "Could not read ExeFS from .nup file.");
                            }
                        } else {
                            throw new PnkDraftBuilder.DraftException("exefs", "Could not find built game.tsv or NSP/XCI/.nup package to read NSO build ID.");
                        }
                        inspectRoot = tempExefs;
                    }
                    ids = PnkDraftBuilder.readBuildIds(inspectRoot);
                    detectedMods = PnkDraftBuilder.readModules(inspectRoot);
                    exefsMemBytes = PnkDraftBuilder.readExefsTotalMemoryBytes(inspectRoot);
                }
                String mainId = ids.get("main");
                if (mainId == null || mainId.isEmpty()) {
                    throw new PnkDraftBuilder.DraftException("build_id", "Could not find a valid NSO0 exefs/main build ID.");
                }
                String displayName = (title.name == null || title.name.trim().isEmpty()) ? title.titleId : title.name;
                PnkDraftBuilder.Spec spec = new PnkDraftBuilder.Spec(
                        title.titleId, displayName, "0.1.0",
                        String.valueOf(Math.max(0L, title.version())), "1.0.0",
                        mainId, ids.getOrDefault("sdk", ""),
                        "unknown", "", toolsVer, Collections.emptyList(), 3, detectedMods, exefsMemBytes);
                outPnk = PnkDraftBuilder.buildPnk(spec, draftWorkDir(app), shaderMap, shaderMapFile.getParentFile(), PnkNative::pnkFromFolder);
                appendLog(app, "export completed .pnk built title=" + title.titleId + " bytes=" + outPnk.length());
            } catch (PnkDraftBuilder.DraftException | IOException | RuntimeException e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
                appendLog(app, "export completed .pnk failed title=" + title.titleId + ": " + err);
            } finally {
                if (tempExefs != null) deleteQuietly(tempExefs);
            }
            final File ready = outPnk;
            final String failure = err;
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                if (failure != null || ready == null) {
                    Toasts.makeText(a, "Could not pack completed .pnk: " + (failure == null ? "Unknown error" : failure), Toast.LENGTH_LONG).show();
                    return;
                }
                pendingExportPnk = ready;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/octet-stream")
                        .putExtra(Intent.EXTRA_TITLE, title.titleId + "-completed.pnk");
                try {
                    a.startActivityForResult(i, REQ_EXPORT_PNK);
                } catch (android.content.ActivityNotFoundException e) {
                    pendingExportPnk = null;
                    Toasts.makeText(a, "This device has no file saver.", Toast.LENGTH_LONG).show();
                }
            });
        }, "export-pnk-kit").start();
    }

    private static void showLog(Activity a) {
        try {
            File f = logFile(a.getApplicationContext());
            if (!f.isFile()) {
                Toasts.makeText(a, "No maker log yet.", Toast.LENGTH_SHORT).show();
                return;
            }
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            String preview = text.length() > 4000 ? "…\n" + text.substring(text.length() - 4000) : text;
            new Sheet(a)
                    .setTitle("Maker log")
                    .setMessage(preview)
                    .setPositiveButton("Save log…", (d, w) -> saveLog(a))
                    .setNegativeButton("Close", null)
                    .show();
        } catch (IOException e) {
            Toasts.makeText(a, "Could not read maker log.", Toast.LENGTH_SHORT).show();
        }
    }

    private static void saveLog(Activity a) {
        File f = logFile(a.getApplicationContext());
        if (!f.isFile()) {
            Toasts.makeText(a, "No maker log yet.", Toast.LENGTH_SHORT).show();
            return;
        }
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_TITLE, "peanuts-maker-log-" + ts + ".txt");
        try {
            a.startActivityForResult(i, REQ_SAVE_MAKER_LOG);
        } catch (android.content.ActivityNotFoundException e) {
            Toasts.makeText(a, "This device has no file saver.", Toast.LENGTH_LONG).show();
        }
    }

    /** Opens Android's file picker for a tool overlay `.zip` (`LibrarySettings.result` routes `REQ_TOOL_OVERLAY`). */
    public static void pickToolOverlay(Activity a, Runnable then) {
        afterOverlay = then;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        try {
            a.startActivityForResult(i, REQ_TOOL_OVERLAY);
        } catch (android.content.ActivityNotFoundException e) {
            afterOverlay = null;
            Toasts.makeText(a, "This device has no file picker.", Toast.LENGTH_LONG).show();
        }
    }

    /** Handles `REQ_TOOL_OVERLAY`, `REQ_SAVE_MAKER_LOG`, and `REQ_EXPORT_PNK` from `LibrarySettings.result`. */
    public static boolean result(Activity a, int request, int result, Intent data) {
        if (request == REQ_EXPORT_PNK) {
            File src = pendingExportPnk;
            pendingExportPnk = null;
            if (result != Activity.RESULT_OK || data == null || data.getData() == null || src == null || !src.isFile()) return true;
            Uri uri = data.getData();
            Context app = a.getApplicationContext();
            new Thread(() -> {
                String msg;
                try {
                    byte[] bytes = Files.readAllBytes(src.toPath());
                    try (OutputStream out = app.getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new IOException("Could not open destination file.");
                        out.write(bytes);
                    }
                    appendLog(app, "export completed .pnk saved bytes=" + bytes.length);
                    msg = "Saved completed .pnk kit.";
                } catch (IOException | SecurityException e) {
                    appendLog(app, "export completed .pnk save error: " + e.getMessage());
                    msg = "Could not save .pnk kit: " + (e.getMessage() == null ? e.toString() : e.getMessage());
                }
                final String text = msg;
                a.runOnUiThread(() -> {
                    if (a.isFinishing() || a.isDestroyed()) return;
                    Toasts.makeText(a, text, Toast.LENGTH_LONG).show();
                });
            }, "export-pnk-save").start();
            return true;
        }
        if (request == REQ_SAVE_MAKER_LOG) {
            if (result != Activity.RESULT_OK || data == null || data.getData() == null) return true;
            Uri uri = data.getData();
            Context app = a.getApplicationContext();
            new Thread(() -> {
                String msg;
                try {
                    File f = logFile(app);
                    if (!f.isFile()) throw new IOException("No maker log yet.");
                    byte[] bytes = Files.readAllBytes(f.toPath());
                    try (OutputStream out = app.getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new IOException("Could not open destination file.");
                        out.write(bytes);
                    }
                    msg = "Saved maker log.";
                } catch (IOException | SecurityException e) {
                    msg = "Could not save maker log: " + (e.getMessage() == null ? e.toString() : e.getMessage());
                }
                final String text = msg;
                a.runOnUiThread(() -> {
                    if (a.isFinishing() || a.isDestroyed()) return;
                    Toasts.makeText(a, text, Toast.LENGTH_LONG).show();
                });
            }, "maker-log-save").start();
            return true;
        }
        if (request != REQ_TOOL_OVERLAY) return false;
        Runnable then = afterOverlay;
        afterOverlay = null;
        if (result != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        Uri uri = data.getData();
        Context app = a.getApplicationContext();
        new Thread(() -> {
            File staged = new File(PnkStore.stagingDir(app), "tool-overlay-" + System.nanoTime() + ".zip");
            String msg;
            boolean ok = false;
            try {
                File parent = staged.getParentFile();
                if (parent != null) parent.mkdirs();
                try (InputStream in = app.getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(staged)) {
                    if (in == null) throw new IOException("Could not open the selected file.");
                    byte[] buf = new byte[16384];
                    long total = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > ToolOverlay.MAX_ZIP_BYTES) {
                            throw new ToolOverlay.OverlayException("size", "Tool overlay exceeds 32 MB limit.");
                        }
                        out.write(buf, 0, n);
                    }
                }
                ToolOverlay.Info info = ToolOverlay.install(staged, overlayRoot(app));
                ok = true;
                msg = "Installed tool overlay " + info.version + ". Built-in APK tools are unchanged.";
                appendLog(app, "overlay installed version=" + info.version + " verified=" + info.verified + " tree=" + info.treeSha256);
            } catch (ToolOverlay.OverlayException e) {
                msg = e.getMessage();
                appendLog(app, "overlay install rejected [" + e.code + "]: " + msg);
            } catch (IOException | SecurityException e) {
                msg = e.getMessage() == null ? "Could not read tool overlay." : e.getMessage();
                appendLog(app, "overlay install io error: " + msg);
            } finally {
                staged.delete();
            }
            final boolean success = ok;
            final String text = msg;
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                Toasts.makeText(a, text, Toast.LENGTH_LONG).show();
                if (success && then != null) then.run();
            });
        }, "tool-overlay-install").start();
        return true;
    }

    /**
     * Reads real NSO0 build IDs from either an extracted dump folder OR a single NSP/XCI/NSZ/XCZ package
     * (via `Native.extractExefs`, zero RomFS copy) and builds an unsigned `.pnk` on-device.
     */
    private static void createDraft(Activity a, LibraryScanner.Title title, ToolOverlay.Info active, Runnable onKitCreated) {
        createDraft(a, title, active, onKitCreated, false);
    }

    private static void createDraft(Activity a, LibraryScanner.Title title, ToolOverlay.Info active, Runnable onKitCreated, boolean autoImport) {
        Context app = a.getApplicationContext();
        File dumpDir = (title.launch != null && title.launch.isDirectory())
                ? title.launch
                : (title.base != null && title.base.file != null && title.base.file.isDirectory() ? title.base.file : null);
        File pkgFile = (dumpDir == null && title.base != null && title.base.file != null
                && (title.base.file.isFile() || isNupFile(title.base.file)))
                ? title.base.file
                : null;

        if (dumpDir == null && pkgFile == null) {
            appendLog(app, "create .pnk kit aborted title=" + title.titleId + ": no dump folder or package file");
            new Sheet(a)
                    .setTitle("Game files not found")
                    .setMessage("Could not locate this game's dump folder or package file on disk.")
                    .setNegativeButton("Close", null)
                    .show();
            return;
        }

        Toasts.makeText(a, "Reading NSO build ID and creating .pnk kit…", Toast.LENGTH_SHORT).show();
        String toolsVer = active == null ? "built-in" : "overlay-" + active.version;
        String mode = dumpDir != null ? "folder" : "package";
        appendLog(app, "create .pnk kit start title=" + title.titleId + " name=" + title.name
                + " mode=" + mode + " updates=" + title.updates.size() + " tools=" + toolsVer);
        new Thread(() -> {
            File outPnk = null;
            String err = null;
            String mainId = null;
            String modSummary = null;
            File tempExefs = null;
            long t0 = System.currentTimeMillis();
            try {
                File inspectRoot = dumpDir;
                if (inspectRoot == null) {
                    boolean baseIsNup = pkgFile != null && pkgFile.getName().toLowerCase(Locale.ROOT).endsWith(".nup");
                    List<String> inputs = new ArrayList<>();
                    if (pkgFile != null && !baseIsNup && PnkDraftBuilder.isPackageFile(pkgFile)) {
                        inputs.add(pkgFile.getPath());
                    }
                    if (!title.updates.isEmpty() && title.updates.get(0).file != null && PnkDraftBuilder.isPackageFile(title.updates.get(0).file)) {
                        String upPath = title.updates.get(0).file.getPath();
                        if (!inputs.contains(upPath)) inputs.add(upPath);
                    }
                    tempExefs = new File(draftWorkDir(app), "exefs-" + title.titleId + "-" + System.nanoTime());
                    tempExefs.mkdirs();
                    long tExefs = System.currentTimeMillis();
                    if (!inputs.isEmpty()) {
                        if (!ImporterPort.get().available()) {
                            throw new PnkDraftBuilder.DraftException("importer",
                                    "This build does not include the NSP/XCI importer. Extract exefs/main to a folder or use a build with the importer.");
                        }
                        if (!ImporterPort.ensureKeys(app)) {
                            throw new PnkDraftBuilder.DraftException("keys",
                                    "prod.keys is required to read NSO build IDs from an NSP/XCI package. Add prod.keys in Settings › Library.");
                        }
                        appendLog(app, "extractExefs start title=" + title.titleId + " inputs=" + inputs.size());
                        int rc = Native.extractExefs(tempExefs.getPath(), inputs.toArray(new String[0]), title.titleId, (step, done, total) -> {});
                        if (rc != 0) {
                            if (baseIsNup && dev.peanuts.app.Nup.extractExefsHeaders(pkgFile, tempExefs)) {
                                appendLog(app, "extractExefs fell back to .nup headers title=" + title.titleId + " elapsed=" + (System.currentTimeMillis() - tExefs) + "ms");
                            } else {
                                String detail = Native.lastError();
                                throw new PnkDraftBuilder.DraftException("exefs",
                                        "Could not read ExeFS from package (rc=" + rc + (detail != null && !detail.isEmpty() ? ": " + detail : "") + ").");
                            }
                        } else {
                            appendLog(app, "extractExefs ok title=" + title.titleId + " elapsed=" + (System.currentTimeMillis() - tExefs) + "ms");
                        }
                    } else if (baseIsNup) {
                        appendLog(app, "extractExefs .nup start title=" + title.titleId);
                        if (!dev.peanuts.app.Nup.extractExefsHeaders(pkgFile, tempExefs)) {
                            throw new PnkDraftBuilder.DraftException("exefs", "Could not read ExeFS from .nup file.");
                        }
                        appendLog(app, "extractExefs .nup ok title=" + title.titleId + " elapsed=" + (System.currentTimeMillis() - tExefs) + "ms");
                    } else {
                        throw new PnkDraftBuilder.DraftException("exefs", "Unsupported game file format for .pnk creation.");
                    }
                    inspectRoot = tempExefs;
                } else {
                    appendLog(app, "inspect extracted dump folder title=" + title.titleId);
                }

                Map<String, String> ids = PnkDraftBuilder.readBuildIds(inspectRoot);
                List<String> detectedMods = PnkDraftBuilder.readModules(inspectRoot);
                long exefsMemBytes = PnkDraftBuilder.readExefsTotalMemoryBytes(inspectRoot);
                mainId = ids.get("main");
                String sdkId = ids.getOrDefault("sdk", "");
                modSummary = String.join(" ", detectedMods.isEmpty() ? PnkDraftBuilder.sanitizeModules(null) : detectedMods);
                appendLog(app, "readBuildIds title=" + title.titleId + " modules=[" + modSummary + "]"
                        + " exefsMem=0x" + Long.toHexString(exefsMemBytes)
                        + " main=" + (mainId == null ? "missing" : mainId)
                        + (sdkId.isEmpty() ? "" : " sdk=" + sdkId));
                if (mainId == null || mainId.isEmpty()) {
                    throw new PnkDraftBuilder.DraftException("build_id",
                            "Could not find a valid NSO0 exefs/main build ID for this game.");
                }
                String displayName = (title.name == null || title.name.trim().isEmpty()) ? title.titleId : title.name;
                PnkDraftBuilder.Spec spec = new PnkDraftBuilder.Spec(
                        title.titleId,
                        displayName,
                        "0.1.0",
                        String.valueOf(Math.max(0L, title.version())),
                        "1.0.0",
                        mainId,
                        sdkId,
                        "unknown",
                        "",
                        toolsVer,
                        Collections.emptyList(),
                        3,
                        detectedMods,
                        exefsMemBytes);
                outPnk = PnkDraftBuilder.buildPnk(spec, draftWorkDir(app), null, PnkNative::pnkFromFolder);
                appendLog(app, "pnk kit built title=" + title.titleId + " main=" + mainId
                        + " bytes=" + outPnk.length() + " elapsed=" + (System.currentTimeMillis() - t0) + "ms");
            } catch (PnkDraftBuilder.DraftException | IOException | RuntimeException e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
                appendLog(app, "create .pnk kit failed title=" + title.titleId + ": " + err);
            } finally {
                if (tempExefs != null) deleteQuietly(tempExefs);
            }
            final File created = outPnk;
            final String failure = err;
            final String foundMain = mainId;
            final String foundMods = modSummary;
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                if (failure != null || created == null) {
                    new Sheet(a)
                            .setTitle("Could not create .pnk kit")
                            .setMessage(failure == null ? "Unknown error." : failure)
                            .setPositiveButton("Report game issue", (d, w) ->
                                    reportMissingShaders(a, title.titleId, title.name, "unknown", failure == null ? "pnk kit build failed" : failure))
                            .setNeutralButton("Save log…", (d, w) -> saveLog(a))
                            .setNegativeButton("Close", null)
                            .show();
                    return;
                }
                if (autoImport) {
                    appendLog(app, "auto-import .pnk kit started title=" + title.titleId + " file=" + created.getName());
                    KitFile.take(a, Uri.fromFile(created), () -> {
                        appendLog(app, "auto-import .pnk kit completed title=" + title.titleId);
                        if (onKitCreated != null) onKitCreated.run();
                    });
                    return;
                }
                new Sheet(a)
                        .setTitle(".pnk kit ready")
                        .setMessage("Built unsigned .pnk kit for " + title.name + " (" + title.titleId + ").\n"
                                + "Modules: " + (foundMods == null ? "main subsdk0 sdk" : foundMods) + "\n"
                                + "Main NSO build ID: " + foundMain + "\n\n"
                                + "Tap Import & continue, then start Build — shaders are extracted and compiled automatically.")
                        .setPositiveButton("Import & continue", (d, w) -> {
                            appendLog(app, "import .pnk kit started title=" + title.titleId + " file=" + created.getName());
                            KitFile.take(a, Uri.fromFile(created), () -> {
                                appendLog(app, "import .pnk kit completed title=" + title.titleId);
                                if (onKitCreated != null) onKitCreated.run();
                            });
                        })
                        .setNeutralButton("Save log…", (d, w) -> saveLog(a))
                        .setNegativeButton("Close", null)
                        .show();
            });
        }, "create-pnk-kit").start();
    }

    private static void deleteQuietly(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteQuietly(k);
        f.delete();
    }

    /** Copies a privacy-safe report and opens the exact `5_core_fix_request.yml` form with pre-filled fields. */
    public static void reportMissingShaders(
            Activity a,
            String titleId,
            String gameName,
            String engineHint,
            String shaderHint) {
        File root = overlayRoot(a.getApplicationContext());
        ToolOverlay.Info active = ToolOverlay.active(root);
        String toolsVer = active == null ? "built-in" : "overlay-" + active.version;
        String appVer = BuildConfig.VERSION_NAME;
        String device = (android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).trim();

        String report = PnkDraftBuilder.missingSupportReport(
                titleId, gameName, engineHint, shaderHint, appVer, toolsVer, Collections.emptyList());

        new Sheet(a)
                .setTitle("Report missing shader support")
                .setMessage("This prepares a privacy-safe report (no game files, keys, or personal paths):\n\n" + report)
                .setPositiveButton("Copy & open GitHub form", (d, w) -> {
                    copyAndOpenIssue(a, titleId, gameName, engineHint, shaderHint, device, appVer, toolsVer, report);
                })
                .setNeutralButton("Copy only", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Peanuts shader report", report));
                    Toasts.makeText(a, "Copied report to clipboard.", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void copyAndOpenIssue(
            Activity a,
            String titleId,
            String gameName,
            String engineHint,
            String shaderHint,
            String device,
            String appVer,
            String toolsVer,
            String report) {
        ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Peanuts shader report", report));
        }
        Map<String, String> params = PnkDraftBuilder.coreFixQueryParams(
                titleId, gameName, engineHint, shaderHint, device, appVer, toolsVer, Collections.emptyList());
        Uri.Builder uri = Uri.parse(PnkDraftBuilder.CORE_FIX_URL).buildUpon();
        for (Map.Entry<String, String> e : params.entrySet()) {
            uri.appendQueryParameter(e.getKey(), e.getValue());
        }
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, uri.build()));
        } catch (android.content.ActivityNotFoundException e) {
            Toasts.makeText(a, "Report copied. No browser app found to open GitHub.", Toast.LENGTH_LONG).show();
        }
    }
}
