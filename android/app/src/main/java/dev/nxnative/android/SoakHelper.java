package dev.nxnative.android;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Debug;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Personal soak-test helper (fork-only):
 * - Auto-exports run logs, 2-min in-app PSS samples, and a PR summary to Download/PeanutsLogs/<TitleID>/
 * - Recovers crashed runs on next launcher open
 * - Provides manual Export vk_pipelines.keys, Export PR Bundle (.zip), and Clear temp/<TitleID> actions
 * - Exposes a compact soak timer + live PSS string for the HUD
 */
public final class SoakHelper {
    private SoakHelper() {}

    private static final long PSS_INTERVAL_MS = 120_000L; // 2 minutes
    private static final String SUBDIR = "PeanutsLogs";

    private static volatile String activeTitleId;
    private static volatile String activeDriver;
    private static volatile File activeLog;
    private static volatile File activePss;
    private static volatile long startElapsedMs;
    private static volatile int lastPssMb = -1;
    private static volatile int peakPssMb = 0;
    private static volatile boolean finished;

    private static Handler pssHandler;
    private static Runnable pssTick;

    private static final String PREF="peanuts", K_ON="soak_helper_enabled";
    public static boolean isEnabled(Context c){return c!=null&&c.getSharedPreferences(PREF,0).getBoolean(K_ON,true);}
    public static void setEnabled(Context c,boolean on){if(c==null)return;c.getSharedPreferences(PREF,0).edit().putBoolean(K_ON,on).apply();if(!on){stopSampler();
        activeLog=null;startElapsedMs=0L;lastPssMb=-1;peakPssMb=0;finished=true;}}
    public static synchronized void startRun(Context c, String titleId, File logFile, String driverLabel) {
        if (!isEnabled(c)) { stopSampler(); activeLog = null; startElapsedMs = 0L; lastPssMb = -1; peakPssMb = 0; finished = true; return; }
        stopSampler();
        activeTitleId = titleId != null ? titleId.toUpperCase(Locale.ROOT) : "UNKNOWN";
        activeDriver = sanitize(driverLabel != null && !driverLabel.isEmpty() ? driverLabel : "System");
        activeLog = logFile;
        activePss = logFile != null ? new File(logFile.getParentFile(), stripExt(logFile.getName()) + "-pss.txt") : null;
        startElapsedMs = SystemClock.elapsedRealtime();
        lastPssMb = -1;
        peakPssMb = 0;
        finished = false;

        // Write a tiny sidecar marker so even a hard crash / OOM gets exported on next launcher open
        if (logFile != null) {
            writeText(metaOf(logFile), activeTitleId + "\t" + activeDriver + "\n");
        }
        if (activePss != null) {
            writeText(activePss, "# Peanuts Soak PSS Log | " + activeTitleId + " | " + activeDriver + "\n"
                    + "# elapsed_s\ttotal_pss_mb\tgraphics_mb\tnative_pss_mb\tdalvik_pss_mb\n");
        }

        pssHandler = new Handler(Looper.getMainLooper());
        pssTick = new Runnable() {
            @Override public void run() {
                samplePss();
                if (pssHandler != null && !finished) {
                    pssHandler.postDelayed(this, PSS_INTERVAL_MS);
                }
            }
        };
        pssHandler.postDelayed(pssTick, 15_000L); // first sample at 15s, then every 2 min
    }

    public static synchronized void finishRun(Context c) {
        if(!isEnabled(c)||finished||activeLog==null)return;
        finished = true;
        samplePss();
        stopSampler();
        File log = activeLog;
        String tid = activeTitleId;
        String drv = activeDriver;
        exportOneRun(c.getApplicationContext(), tid, drv, log);
        startElapsedMs = 0L;
        lastPssMb = -1;
    }

    /** Called from MainActivity to export any crashed run whose .soak.meta marker is still on disk. */
    public static void flushPending(Context c){
        if(!isEnabled(c))return;
        final Context app = c.getApplicationContext();
        new Thread(() -> {
            File dir = LogProvider.dir(app);
            File[] metas = dir.listFiles((d, name) -> name.endsWith(".soak.meta"));
            if (metas == null || metas.length == 0) return;
            for (File meta : metas) {
                try {
                    String logName = meta.getName().substring(0, meta.getName().length() - ".soak.meta".length());
                    File log = new File(dir, logName);
                    String raw = readText(meta).trim();
                    String[] parts = raw.split("\t");
                    String tid = parts.length > 0 && !parts[0].isEmpty() ? parts[0] : "UNKNOWN";
                    String drv = parts.length > 1 && !parts[1].isEmpty() ? parts[1] : "System";
                    if (log.isFile() && log.length() > 0) {
                        exportOneRun(app, tid, drv, log);
                    } else {
                        meta.delete();
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "soak-flush").start();
    }

    /** Compact HUD readout: e.g. "12:34 | 1840M" (null when no run is active). */
    public static String hudLine() {
        long t0 = startElapsedMs;
        if (t0 <= 0L || finished) return null;
        long sec = Math.max(0L, (SystemClock.elapsedRealtime() - t0) / 1000L);
        long mm = sec / 60L;
        long ss = sec % 60L;
        int pss = lastPssMb;
        if (pss > 0) {
            return String.format(Locale.ROOT, "%02d:%02d | %dM", mm, ss, pss);
        }
        return String.format(Locale.ROOT, "%02d:%02d", mm, ss);
    }

    private static void stopSampler() {
        if (pssHandler != null && pssTick != null) {
            pssHandler.removeCallbacks(pssTick);
        }
        pssHandler = null;
        pssTick = null;
    }

    private static void samplePss() {
        try {
            Debug.MemoryInfo mi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(mi);
            int totalMb = mi.getTotalPss() / 1024;
            int nativeMb = mi.nativePss / 1024;
            int dalvikMb = mi.dalvikPss / 1024;
            int gfxMb = -1;
            if (Build.VERSION.SDK_INT >= 23) {
                String g = mi.getMemoryStat("summary.graphics");
                if (g != null && !g.isEmpty()) {
                    try { gfxMb = Integer.parseInt(g) / 1024; } catch (NumberFormatException ignored) {}
                }
            }
            lastPssMb = totalMb;
            if (totalMb > peakPssMb) peakPssMb = totalMb;
            long sec = startElapsedMs > 0L ? Math.max(0L, (SystemClock.elapsedRealtime() - startElapsedMs) / 1000L) : 0L;
            if (activePss != null) {
                String row = String.format(Locale.ROOT, "%d\t%d\t%d\t%d\t%d\n", sec, totalMb, gfxMb, nativeMb, dalvikMb);
                appendText(activePss, row);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void exportOneRun(Context c, String tid, String drv, File log) {
        if (log == null || !log.isFile()) return;
        String ts = extractTimestamp(log.getName());
        String base = tid + "-" + sanitize(drv) + "-" + ts;
        File pss = new File(log.getParentFile(), stripExt(log.getName()) + "-pss.txt");

        boolean ok = saveToDownloads(c, tid, base + ".log", "text/plain", log);
        if (pss.isFile() && pss.length() > 0) {
            saveToDownloads(c, tid, base + "-pss.txt", "text/plain", pss);
        }
        String summary = buildSummary(tid, drv, log, pss);
        saveBytesToDownloads(c, tid, base + "-summary.txt", "text/plain", summary.getBytes(StandardCharsets.UTF_8));
        if (ok) {
            metaOf(log).delete();
        }
    }

    // ---- Manual per-game buttons (GameSettings -> Advanced) ----

    public static File tempDirOf(Context c, String titleId) {
        return new File(c.getExternalFilesDir(null), "temp/" + titleId.toUpperCase(Locale.ROOT));
    }

    public static File keysFileOf(Context c, String titleId) {
        return new File(tempDirOf(c, titleId), "vk_pipelines.keys");
    }

    public static String keysStatus(Context c, String titleId) {
        File k = keysFileOf(c, titleId);
        if (!k.isFile() || k.length() == 0) return "No vk_pipelines.keys captured yet";
        return formatSize(k.length()) + " ready in temp/" + titleId.toUpperCase(Locale.ROOT);
    }

    public static String tempStatus(Context c, String titleId) {
        File d = tempDirOf(c, titleId);
        if (!d.isDirectory()) return "Empty (0 B)";
        long sz = dirSize(d);
        boolean hasKeys = keysFileOf(c, titleId).isFile();
        return formatSize(sz) + (hasKeys ? " (includes vk_pipelines.keys)" : " (cache only)");
    }

    public static void exportKeys(Context c, String titleId) {
        String tid = titleId.toUpperCase(Locale.ROOT);
        File k = keysFileOf(c, tid);
        if (!k.isFile() || k.length() == 0) {
            toast(c, "No vk_pipelines.keys found for " + tid);
            return;
        }
        String drv = currentDriverTag(c, tid);
        String ts = nowStamp();
        String base = tid + "-" + drv + "-" + ts;
        boolean okRaw = saveToDownloads(c, tid, base + ".keys", "application/octet-stream", k);
        byte[] zipped = zipSingleFile(base + ".keys", k);
        boolean okZip = zipped != null && saveBytesToDownloads(c, tid, base + ".keys.zip", "application/zip", zipped);
        if (okRaw || okZip) {
            toast(c, "Exported .keys + .keys.zip to Download/" + SUBDIR + "/" + tid + "/ (" + formatSize(k.length()) + ")");
        } else {
            toast(c, "Failed to export vk_pipelines.keys");
        }
    }

    public static void exportPrBundle(Context c, String titleId) {
        String tid = titleId.toUpperCase(Locale.ROOT);
        File logDir = LogProvider.dir(c);
        File[] logs = logDir.listFiles((d, name) -> name.startsWith(tid + "-") && name.endsWith(".log"));
        File latestLog = null;
        if (logs != null && logs.length > 0) {
            Arrays.sort(logs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            latestLog = logs[0];
        }
        File keys = keysFileOf(c, tid);
        if (latestLog == null && (!keys.isFile() || keys.length() == 0)) {
            toast(c, "No log or vk_pipelines.keys found yet for " + tid);
            return;
        }
        String drv = currentDriverTag(c, tid);
        String ts = latestLog != null ? extractTimestamp(latestLog.getName()) : nowStamp();
        String base = tid + "-" + drv + "-" + ts;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                if (latestLog != null && latestLog.isFile()) {
                    addZipFile(zos, base + ".log", latestLog);
                    File pss = new File(latestLog.getParentFile(), stripExt(latestLog.getName()) + "-pss.txt");
                    if (pss.isFile() && pss.length() > 0) {
                        addZipFile(zos, base + "-pss.txt", pss);
                    }
                    String sum = buildSummary(tid, drv, latestLog, pss);
                    addZipBytes(zos, base + "-summary.txt", sum.getBytes(StandardCharsets.UTF_8));
                }
                if (keys.isFile() && keys.length() > 0) {
                    addZipFile(zos, base + ".keys", keys);
                }
            }
            byte[] zipBytes = baos.toByteArray();
            if (saveBytesToDownloads(c, tid, base + "-pr-bundle.zip", "application/zip", zipBytes)) {
                toast(c, "Saved PR Bundle to Download/" + SUBDIR + "/" + tid + "/" + base + "-pr-bundle.zip");
            } else {
                toast(c, "Failed to save PR Bundle zip");
            }
        } catch (IOException e) {
            toast(c, "PR Bundle error: " + e.getMessage());
        }
    }

    public static void clearTempCache(Context c, String titleId) {
        String tid = titleId.toUpperCase(Locale.ROOT);
        File d = tempDirOf(c, tid);
        long freed = dirSize(d);
        deleteRecursive(d);
        toast(c, "Cleared temp/" + tid + " (freed " + formatSize(freed) + ")");
    }

    // ---- Helpers ----

    private static String currentDriverTag(Context c, String tid) {
        GpuDriver.Info info = GpuDriver.selected(c, tid);
        if (info != null && info.label() != null && !info.label().isEmpty()) {
            return sanitize(info.label());
        }
        String sys = Readiness.driverWord(Prefs.facts(c, Recommend.SYSTEM));
        return sanitize(sys != null && !sys.isEmpty() ? "System_" + sys : "System");
    }

    private static String buildSummary(String tid, String drv, File log, File pss) {
        List<Double> fps = new ArrayList<>();
        int maxFrame = 0, totFrames = 0, dropped = 0, peakMib = 0, underruns = 0, callbacks = 0, saves = 0;
        double totalSec = 0.0, slowestMs = 0.0;
        Pattern pPace = Pattern.compile("pace up to frame (\\d+) \\(([\\d.]+) s\\).*?([\\d.]+) fps");
        Pattern pOn = Pattern.compile("on-screen up to frame (\\d+): (\\d+) frames, dropped (\\d+).*?footprint (\\d+) MiB");
        Pattern pSlow = Pattern.compile("slowest\\s+([\\d.]+)\\s*ms");
        Pattern pAud = Pattern.compile("in these (\\d+), (\\d+) underruns");
        Pattern pSave = Pattern.compile("save commit #(\\d+)");

        try (BufferedReader br = new BufferedReader(new FileReader(log))) {
            String line;
            while ((line = br.readLine()) != null) {
                Matcher m = pPace.matcher(line);
                if (m.find()) {
                    maxFrame = Math.max(maxFrame, Integer.parseInt(m.group(1)));
                    totalSec += Double.parseDouble(m.group(2));
                    fps.add(Double.parseDouble(m.group(3)));
                }
                m = pOn.matcher(line);
                if (m.find()) {
                    maxFrame = Math.max(maxFrame, Integer.parseInt(m.group(1)));
                    totFrames += Integer.parseInt(m.group(2));
                    dropped += Integer.parseInt(m.group(3));
                    peakMib = Math.max(peakMib, Integer.parseInt(m.group(4)));
                }
                m = pSlow.matcher(line);
                if (m.find()) slowestMs = Math.max(slowestMs, Double.parseDouble(m.group(1)));
                m = pAud.matcher(line);
                if (m.find()) {
                    callbacks += Integer.parseInt(m.group(1));
                    underruns += Integer.parseInt(m.group(2));
                }
                m = pSave.matcher(line);
                if (m.find()) saves = Math.max(saves, Integer.parseInt(m.group(1)));
            }
        } catch (Throwable ignored) {}

        int pssPeak = 0;
        if (pss != null && pss.isFile()) {
            try (BufferedReader br = new BufferedReader(new FileReader(pss))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("#") || line.trim().isEmpty()) continue;
                    String[] cols = line.split("\t");
                    if (cols.length >= 2) {
                        try { pssPeak = Math.max(pssPeak, Integer.parseInt(cols[1].trim())); } catch (NumberFormatException ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }

        double med = 0, lo = 0, hi = 0;
        if (!fps.isEmpty()) {
            Collections.sort(fps);
            lo = fps.get(0);
            hi = fps.get(fps.size() - 1);
            med = fps.get(fps.size() / 2);
        }
        int frames = Math.max(totFrames, maxFrame);
        double mins = totalSec > 0 ? totalSec / 60.0 : frames / 1800.0;
        return String.format(Locale.ROOT,
                "Title ID: %s\nDriver: %s\nLog: %s\nDuration: %.1f min (%d frames)\n"
                        + "FPS: %.1f median (min %.1f / max %.1f)\nSlowest frame: %.1f ms\n"
                        + "Dropped frames: %d\nPeak guest footprint: %d MiB\nPeak Android PSS: %d MB\n"
                        + "Audio underruns: %d / %d callbacks\nSave commits: %d\n",
                tid, drv, log.getName(), mins, frames, med, lo, hi, slowestMs, dropped, peakMib, pssPeak, underruns, callbacks, saves);
    }

    private static boolean saveToDownloads(Context c, String tid, String displayName, String mime, File src) {
        try {
            byte[] buf = new byte[65536];
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR + "/" + tid);
                Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return false;
                try (FileInputStream in = new FileInputStream(src); OutputStream out = c.getContentResolver().openOutputStream(uri)) {
                    if (out == null) return false;
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                return true;
            }
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBDIR + "/" + tid);
            dir.mkdirs();
            try (FileInputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(new File(dir, displayName))) {
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean saveBytesToDownloads(Context c, String tid, String displayName, String mime, byte[] data) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, displayName);
                cv.put(MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SUBDIR + "/" + tid);
                Uri uri = c.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return false;
                try (OutputStream out = c.getContentResolver().openOutputStream(uri)) {
                    if (out == null) return false;
                    out.write(data);
                }
                return true;
            }
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), SUBDIR + "/" + tid);
            dir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(new File(dir, displayName))) {
                out.write(data);
            }
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private static byte[] zipSingleFile(String entryName, File src) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos)) {
                addZipFile(zos, entryName, src);
            }
            return baos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private static void addZipFile(ZipOutputStream zos, String name, File f) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        byte[] buf = new byte[65536];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) zos.write(buf, 0, n);
        }
        zos.closeEntry();
    }

    private static void addZipBytes(ZipOutputStream zos, String name, byte[] data) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(data);
        zos.closeEntry();
    }

    private static File metaOf(File log) { return new File(log.getParentFile(), log.getName() + ".soak.meta"); }
    private static String stripExt(String n) { int i = n.lastIndexOf('.'); return i > 0 ? n.substring(0, i) : n; }
    private static String nowStamp() { return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date()); }

    private static String extractTimestamp(String name) {
        Matcher m = Pattern.compile("(\\d{8}-\\d{6})").matcher(name);
        return m.find() ? m.group(1) : nowStamp();
    }

    private static String sanitize(String s) {
        String clean = s.replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^_+|_+$", "");
        if (clean.length() > 40) clean = clean.substring(0, 40);
        return clean.isEmpty() ? "System" : clean;
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        long sum = 0L;
        File[] list = f.listFiles();
        if (list != null) for (File ch : list) sum += dirSize(ch);
        return sum;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] list = f.listFiles();
        if (list != null) for (File ch : list) deleteRecursive(ch);
        f.delete();
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static void writeText(File f, String s) {
        try (FileOutputStream out = new FileOutputStream(f, false)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    private static void appendText(File f, String s) {
        try (FileOutputStream out = new FileOutputStream(f, true)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {}
    }

    private static String readText(File f) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
        }
        return baos.toString(StandardCharsets.UTF_8.name());
    }

    private static void toast(Context c, String msg) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(c.getApplicationContext(), msg, Toast.LENGTH_LONG).show());
    }
}
