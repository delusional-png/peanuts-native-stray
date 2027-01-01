package dev.peanuts.build;

import java.io.File;
import java.util.Collections;
import java.util.List;

/**
 * Unpacks a single compressed DLC file ({@code .nsz}/{@code .xcz}) into a standalone DLC-only sidecar {@code .nup}
 * without requiring the base game NSP/XCI or rebuilding the game's main {@code .nup}.
 */
public final class HotDlcImporter {
    private HotDlcImporter() {}

    /**
     * Converts {@code compressedDlc} into {@code outNup} using {@code prodKeys}.
     * Returns {@code null} on success, or a user-readable error message on failure.
     */
    public static String unpackToSidecarNup(File prodKeys, File compressedDlc, File outNup, String baseTitleId) {
        if (!Importer.available()) return "The importer is not available in this build.";
        if (prodKeys == null || !prodKeys.isFile() || prodKeys.length() == 0) {
            return "prod.keys is missing: add your keys in Settings › Console first.";
        }
        File dir = outNup.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            return "Cannot create hot DLC folder: " + dir;
        }
        File tmp = new File(outNup.getPath() + ".tmp");
        if (tmp.exists()) tmp.delete();
        try {
            if (Importer.keys(prodKeys) != 0) {
                return "Could not load prod.keys: " + Importer.lastError();
            }
            Importer.cancel(false);
            List<File> in = Collections.singletonList(compressedDlc);
            // FileChoice.NONE (0) tells nximport not to require an update; nximport writes only the add-on packages.
            FileChoice dlcOnly = new FileChoice(FileChoice.NONE, Collections.<String>emptyList());
            int rc = Importer.writeNup(tmp, in, baseTitleId, dlcOnly, (step, done, total) -> {});
            if (rc != 0) {
                tmp.delete();
                String err = Importer.lastError();
                return err.isEmpty() ? "Failed to unpack " + compressedDlc.getName() : err;
            }
            if (outNup.exists()) outNup.delete();
            if (!tmp.renameTo(outNup)) {
                tmp.delete();
                return "Could not save sidecar DLC file " + outNup.getName();
            }
            return null;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            tmp.delete();
            return "Could not unpack " + compressedDlc.getName() + ": " + e.getMessage();
        }
    }
}
