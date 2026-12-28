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
    private static Runnable afterOverlay;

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

    /** Opens the Draft .pnk & Tools sheet for an unsupported game. */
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

        List<String> itemList = new ArrayList<>();
        itemList.add("Create .pnk kit");
        itemList.add(isolateLabel);
        itemList.add("Install tool overlay (.zip)…");
        itemList.add(revertLabel);
        itemList.add("Report missing shader support");
        boolean hasLog = logFile(app).isFile();
        if (hasLog) itemList.add("View / copy maker log");

        new Sheet(a)
                .setTitle("Create .pnk kit & Tools")
                .setItems(itemList.toArray(new String[0]), (d, which) -> {
                    if (which == 0) {
                        if (active != null) {
                            try { ToolOverlay.enableForGame(root, title.titleId); } catch (IOException ignored) {}
                        }
                        createDraft(a, title, active, onKitCreated);
                    } else if (which == 1) {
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
                    } else if (which == 2) {
                        pickToolOverlay(a, () -> open(a, title, onKitCreated));
                    } else if (which == 3) {
                        if (ToolOverlay.canRollback(root)) {
                            boolean ok = ToolOverlay.rollback(root);
                            appendLog(app, "overlay rollback ok=" + ok);
                            Toasts.makeText(a, ok ? "Reverted to previous tool overlay." : "Reset to built-in tools.", Toast.LENGTH_SHORT).show();
                        } else {
                            ToolOverlay.resetToBuiltIn(root);
                            appendLog(app, "overlay reset to built-in");
                            Toasts.makeText(a, "Using built-in APK tools.", Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 4) {
                        reportMissingShaders(a, title.titleId, title.name, "unknown", "not detected");
                    } else if (which == 5 && hasLog) {
                        showLog(a);
                    }
                })
                .setNegativeButton("Close", null)
                .show();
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
                    .setPositiveButton("Copy full log", (d, w) -> copyLog(a))
                    .setNegativeButton("Close", null)
                    .show();
        } catch (IOException e) {
            Toasts.makeText(a, "Could not read maker log.", Toast.LENGTH_SHORT).show();
        }
    }

    private static void copyLog(Activity a) {
        try {
            File f = logFile(a.getApplicationContext());
            if (!f.isFile()) {
                Toasts.makeText(a, "No maker log yet.", Toast.LENGTH_SHORT).show();
                return;
            }
            String text = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Peanuts maker log", text));
            Toasts.makeText(a, "Copied maker log to clipboard.", Toast.LENGTH_SHORT).show();
        } catch (IOException e) {
            Toasts.makeText(a, "Could not read maker log.", Toast.LENGTH_SHORT).show();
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

    /** Handles `REQ_TOOL_OVERLAY` from `LibrarySettings.result`. */
    public static boolean result(Activity a, int request, int result, Intent data) {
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
        Context app = a.getApplicationContext();
        File dumpDir = (title.launch != null && title.launch.isDirectory())
                ? title.launch
                : (title.base != null && title.base.file != null && title.base.file.isDirectory() ? title.base.file : null);
        File pkgFile = (dumpDir == null && title.base != null && title.base.file != null && title.base.file.isFile())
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
            File tempExefs = null;
            long t0 = System.currentTimeMillis();
            try {
                File inspectRoot = dumpDir;
                if (inspectRoot == null) {
                    if (!ImporterPort.get().available()) {
                        throw new PnkDraftBuilder.DraftException("importer",
                                "This build does not include the NSP/XCI importer. Extract exefs/main to a folder or use a build with the importer.");
                    }
                    if (!ImporterPort.ensureKeys(app)) {
                        throw new PnkDraftBuilder.DraftException("keys",
                                "prod.keys is required to read NSO build IDs from an NSP/XCI package. Add prod.keys in Settings › Library.");
                    }
                    List<String> inputs = new ArrayList<>();
                    inputs.add(pkgFile.getPath());
                    if (!title.updates.isEmpty() && title.updates.get(0).file != null && title.updates.get(0).file.isFile()) {
                        String upPath = title.updates.get(0).file.getPath();
                        if (!upPath.equals(pkgFile.getPath())) inputs.add(upPath);
                    }
                    tempExefs = new File(draftWorkDir(app), "exefs-" + title.titleId + "-" + System.nanoTime());
                    tempExefs.mkdirs();
                    long tExefs = System.currentTimeMillis();
                    appendLog(app, "extractExefs start title=" + title.titleId + " inputs=" + inputs.size());
                    int rc = Native.extractExefs(tempExefs.getPath(), inputs.toArray(new String[0]), title.titleId, (step, done, total) -> {});
                    if (rc != 0) {
                        String detail = Native.lastError();
                        throw new PnkDraftBuilder.DraftException("exefs",
                                "Could not read ExeFS from package (rc=" + rc + (detail != null && !detail.isEmpty() ? ": " + detail : "") + ").");
                    }
                    appendLog(app, "extractExefs ok title=" + title.titleId + " elapsed=" + (System.currentTimeMillis() - tExefs) + "ms");
                    inspectRoot = tempExefs;
                } else {
                    appendLog(app, "inspect extracted dump folder title=" + title.titleId);
                }

                Map<String, String> ids = PnkDraftBuilder.readBuildIds(inspectRoot);
                mainId = ids.get("main");
                String sdkId = ids.getOrDefault("sdk", "");
                appendLog(app, "readBuildIds title=" + title.titleId + " modules=" + ids.size()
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
                        3);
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
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                if (failure != null || created == null) {
                    new Sheet(a)
                            .setTitle("Could not create .pnk kit")
                            .setMessage(failure == null ? "Unknown error." : failure)
                            .setPositiveButton("Report missing support", (d, w) ->
                                    reportMissingShaders(a, title.titleId, title.name, "unknown", failure == null ? "pnk kit build failed" : failure))
                            .setNeutralButton("Copy log", (d, w) -> copyLog(a))
                            .setNegativeButton("Close", null)
                            .show();
                    return;
                }
                new Sheet(a)
                        .setTitle(".pnk kit ready")
                        .setMessage("Built unsigned .pnk kit for " + title.name + " (" + title.titleId + ").\n"
                                + "Main NSO build ID: " + foundMain + "\n\n"
                                + "Import it now, then start Build — shaders are extracted and compiled during the Build step.")
                        .setPositiveButton("Import .pnk kit", (d, w) -> {
                            appendLog(app, "import .pnk kit started title=" + title.titleId + " file=" + created.getName());
                            KitFile.take(a, Uri.fromFile(created), () -> {
                                appendLog(app, "import .pnk kit completed title=" + title.titleId);
                                if (onKitCreated != null) onKitCreated.run();
                            });
                        })
                        .setNeutralButton("Copy log", (d, w) -> copyLog(a))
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
