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
import java.util.Collections;
import java.util.Map;

import dev.peanuts.app.BuildConfig;
import dev.peanuts.app.GpuHere;
import dev.peanuts.build.PnkDraftBuilder;
import dev.peanuts.build.PnkNative;
import dev.peanuts.build.PnkStore;
import dev.peanuts.build.ToolOverlay;

/**
 * In-app UI for unsupported games, matching `Sheet` / `KitFile` / `KitReport` / `Toasts`:
 * - Builds a real unsigned draft `.pnk` on-device from an extracted dump's NSO0 build IDs
 *   using the existing Rust `PnkNative.pnkFromFolder()`
 * - Installs/rolls back isolated shader tool overlay ZIPs via Android's file picker (`REQ_TOOL_OVERLAY = 98`)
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

    /** Opens the Draft .pnk & Tools sheet for an unsupported game. */
    static void open(Activity a, LibraryScanner.Title title, Runnable onKitCreated) {
        if (title == null) return;
        File root = overlayRoot(a.getApplicationContext());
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

        String[] items = new String[] {
                "Create draft .pnk from dump",
                isolateLabel,
                "Install tool overlay (.zip)…",
                revertLabel,
                "Report missing shader support"
        };

        new Sheet(a)
                .setTitle("Draft .pnk & Tools")
                .setItems(items, (d, which) -> {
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
                                Toasts.makeText(a, "This game now uses built-in APK tools.", Toast.LENGTH_SHORT).show();
                            } else {
                                ToolOverlay.enableForGame(root, title.titleId);
                                Toasts.makeText(a, "Tool overlay enabled only for this game.", Toast.LENGTH_SHORT).show();
                            }
                        } catch (IOException e) {
                            Toasts.makeText(a, "Could not save overlay preference.", Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 2) {
                        pickToolOverlay(a, () -> open(a, title, onKitCreated));
                    } else if (which == 3) {
                        if (ToolOverlay.canRollback(root)) {
                            boolean ok = ToolOverlay.rollback(root);
                            Toasts.makeText(a, ok ? "Reverted to previous tool overlay." : "Reset to built-in tools.", Toast.LENGTH_SHORT).show();
                        } else {
                            ToolOverlay.resetToBuiltIn(root);
                            Toasts.makeText(a, "Using built-in APK tools.", Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 4) {
                        reportMissingShaders(a, title.titleId, title.name, "unknown", "not detected");
                    }
                })
                .setNegativeButton("Close", null)
                .show();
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
            } catch (ToolOverlay.OverlayException e) {
                msg = e.getMessage();
            } catch (IOException | SecurityException e) {
                msg = e.getMessage() == null ? "Could not read tool overlay." : e.getMessage();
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

    /** Reads NSO0 build IDs from the game's extracted dump and builds a real unsigned `.pnk` on-device. */
    private static void createDraft(Activity a, LibraryScanner.Title title, ToolOverlay.Info active, Runnable onKitCreated) {
        File dump = (title.launch != null && title.launch.isDirectory())
                ? title.launch
                : (title.base != null && title.base.file != null && title.base.file.isDirectory() ? title.base.file : null);
        if (dump == null) {
            new Sheet(a)
                    .setTitle("Extracted dump needed")
                    .setMessage("Draft .pnk creation reads the game's NSO build ID from an extracted dump folder (exefs/main). "
                            + "This entry is currently a single package file rather than an extracted folder.")
                    .setPositiveButton("Report missing support", (d, w) ->
                            reportMissingShaders(a, title.titleId, title.name, "unknown", "not detected"))
                    .setNegativeButton("Close", null)
                    .show();
            return;
        }
        Context app = a.getApplicationContext();
        String toolsVer = active == null ? "built-in" : "overlay-" + active.version;
        new Thread(() -> {
            File outPnk = null;
            String err = null;
            String mainId = null;
            try {
                Map<String, String> ids = PnkDraftBuilder.readBuildIds(dump);
                mainId = ids.get("main");
                if (mainId == null || mainId.isEmpty()) {
                    throw new PnkDraftBuilder.DraftException("build_id",
                            "Could not find a valid NSO0 exefs/main build ID inside this dump folder.");
                }
                String displayName = (title.name == null || title.name.trim().isEmpty()) ? title.titleId : title.name;
                PnkDraftBuilder.Spec spec = new PnkDraftBuilder.Spec(
                        title.titleId,
                        displayName,
                        "0.1.0",
                        String.valueOf(Math.max(0L, title.version())),
                        "1.0.0",
                        mainId,
                        ids.getOrDefault("sdk", ""),
                        "unknown",
                        "",
                        toolsVer,
                        Collections.emptyList(),
                        3);
                outPnk = PnkDraftBuilder.buildPnk(spec, draftWorkDir(app), null, PnkNative::pnkFromFolder);
            } catch (PnkDraftBuilder.DraftException | IOException e) {
                err = e.getMessage();
            }
            final File created = outPnk;
            final String failure = err;
            final String foundMain = mainId;
            a.runOnUiThread(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                if (failure != null) {
                    new Sheet(a)
                            .setTitle("Could not create draft .pnk")
                            .setMessage(failure)
                            .setPositiveButton("Report missing support", (d, w) ->
                                    reportMissingShaders(a, title.titleId, title.name, "unknown", "not detected"))
                            .setNegativeButton("Close", null)
                            .show();
                    return;
                }
                new Sheet(a)
                        .setTitle("Draft .pnk created")
                        .setMessage("Saved unsigned draft kit:\n" + created.getName()
                                + "\n\nMain build ID: " + foundMain
                                + "\nTools: " + toolsVer
                                + "\n\nYou can import it right away or report missing shader support.")
                        .setPositiveButton("Import draft .pnk", (d, w) ->
                                KitFile.take(a, Uri.fromFile(created), onKitCreated))
                        .setNeutralButton("Report missing shaders", (d, w) ->
                                reportMissingShaders(a, title.titleId, title.name, "unknown", "not detected"))
                        .setNegativeButton("Close", null)
                        .show();
            });
        }, "draft-pnk-build").start();
    }

    /** One-tap privacy-safe report pre-filled for `davdxpx/peanuts-kits`'s `5_core_fix_request.yml`. */
    public static void reportMissingShaders(
            Activity a,
            String titleId,
            String name,
            String engineHint,
            String shaderContainerHint) {
        File root = overlayRoot(a.getApplicationContext());
        ToolOverlay.Info active = ToolOverlay.active(root);
        String toolsVersion = active == null ? "built-in" : "overlay-" + active.version;
        String report = PnkDraftBuilder.missingSupportReport(
                titleId, name, engineHint, shaderContainerHint,
                BuildConfig.VERSION_NAME, toolsVersion, Collections.emptyList());
        Map<String, String> params = PnkDraftBuilder.coreFixQueryParams(
                titleId, name, engineHint, shaderContainerHint,
                GpuHere.device(), BuildConfig.VERSION_NAME, toolsVersion, Collections.emptyList());

        new Sheet(a)
                .icon("share")
                .setTitle("Report missing shader support")
                .setMessage("No game files, keys, or local paths are included.\n\n" + report)
                .setPositiveButton("Open GitHub form", (d, w) -> {
                    copy(a, report);
                    Uri.Builder ub = Uri.parse(PnkDraftBuilder.CORE_FIX_URL).buildUpon();
                    for (Map.Entry<String, String> e : params.entrySet()) {
                        ub.appendQueryParameter(e.getKey(), e.getValue());
                    }
                    try {
                        a.startActivity(new Intent(Intent.ACTION_VIEW, ub.build()));
                    } catch (android.content.ActivityNotFoundException e) {
                        Toasts.makeText(a, "No browser found. Report copied to clipboard.", Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton("Copy", (d, w) -> {
                    copy(a, report);
                    Toasts.makeText(a, "Copied", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static void copy(Context c, String text) {
        ClipboardManager cm = c.getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Missing shader report", text));
        }
    }
}
