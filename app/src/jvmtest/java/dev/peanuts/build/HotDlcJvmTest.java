package dev.peanuts.build;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Pure-JVM unit test for HotDlc (batch-add & hot-swap DLC registry). Prints "ok" or throws. */
public final class HotDlcJvmTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        // 1. indexOf: Switch 1, Switch 2 program 1, wrong title, out-of-range
        check(HotDlc.indexOf("0100ABF008969001", "0100ABF008968000") == 1, "Switch 1 DLC 1");
        check(HotDlc.indexOf("0100ABF008969002", "0100ABF008968000") == 2, "Switch 1 DLC 2");
        check(HotDlc.indexOf("010015100B515001", "040015100B514001") == 1, "Switch 2 Edition program 1 DLC 1");
        check(HotDlc.indexOf("010065301A2E1005", "010065301A2E0000") == 5, "Star Ocean DLC 5");
        check(HotDlc.indexOf("0100DE70085E9001", "0100ABF008968000") == -1, "wrong game rejected");
        check(HotDlc.indexOf("0100ABF008969000", "0100ABF008968000") == -1, "index 0 rejected");
        check(HotDlc.indexOf("0100ABF008969FFF", "0100ABF008968000") == -1, "index > 2000 rejected");
        check(HotDlc.indexOf("bad", "0100ABF008968000") == -1, "malformed rejected");

        File tmp = Files.createTempDirectory("hotdlc-test").toFile();
        try {
            File hotDir = HotDlc.dir(tmp, "0100ABF008968000");
            File nsp1 = new File(tmp, "dlc1.nsp");
            File nsp2 = new File(tmp, "dlc2.nsp");
            File nsz3 = new File(tmp, "dlc3.nsz");
            File sidecar3 = HotDlc.sidecarNup(hotDir, 3, "0100ABF008969003");
            Files.write(nsp1.toPath(), new byte[] {1});
            Files.write(nsp2.toPath(), new byte[] {2});
            Files.write(nsz3.toPath(), new byte[] {3});
            hotDir.mkdirs();
            Files.write(sidecar3.toPath(), new byte[] {4});

            // 2. upsert & read round-trip
            HotDlc.upsert(hotDir, Arrays.asList(
                    new HotDlc.Entry(1, "0100ABF008969001", HotDlc.KIND_NSP, nsp1, nsp1),
                    new HotDlc.Entry(2, "0100ABF008969002", HotDlc.KIND_NSP, nsp2, nsp2),
                    new HotDlc.Entry(3, "0100ABF008969003", HotDlc.KIND_NUP, sidecar3, nsz3)
            ));
            List<HotDlc.Entry> loaded = HotDlc.read(hotDir);
            check(loaded.size() == 3, "3 entries persisted: " + loaded.size());

            // 3. apply: built-in base link for index 1 wins; hot 2 (.nsp) and 3 (.nup) added; skip 2 removes hot 2
            Map<String, String> base = new LinkedHashMap<>();
            base.put("1.nup", "/built/in/game.nup");
            List<String> notes = new ArrayList<>();
            Map<String, String> merged = HotDlc.apply(base, loaded, Collections.singletonList("0100ABF008969002"), "0100ABF008968000", notes);
            check("/built/in/game.nup".equals(merged.get("1.nup")), "built-in index 1 preserved");
            check(!merged.containsKey("1.nsp"), "hot index 1 does not clobber built-in");
            check(!merged.containsKey("2.nsp"), "skipped hot index 2 removed");
            check(sidecar3.getAbsolutePath().equals(merged.get("3.nup")), "sidecar index 3 mounted");
            check(!HotDlc.hasNspLink(merged), "no .nsp link when index 2 skipped");

            // 4. apply without skipping index 2: .nsp link active and built-in index 1 can be toggled off
            Map<String, String> toggled = HotDlc.apply(base, loaded, Collections.singletonList("0100ABF008969001"), "0100ABF008968000", notes);
            check(!toggled.containsKey("1.nup"), "built-in index 1 toggled off via skipDlc");
            check(nsp2.getAbsolutePath().equals(toggled.get("2.nsp")), "hot index 2 active");
            check(HotDlc.hasNspLink(toggled), "hasNspLink detects 2.nsp");

            // 5. shared sidecar .nup (multi-DLC .nsz): replacing one index keeps sidecar alive for sibling index
            File nszMulti = new File(tmp, "multi.nsz");
            File sharedSidecar = HotDlc.sidecarNup(hotDir, 4, "0100ABF008969004");
            Files.write(nszMulti.toPath(), new byte[] {5});
            Files.write(sharedSidecar.toPath(), new byte[] {6});
            HotDlc.upsert(hotDir, Arrays.asList(
                    new HotDlc.Entry(4, "0100ABF008969004", HotDlc.KIND_NUP, sharedSidecar, nszMulti),
                    new HotDlc.Entry(5, "0100ABF008969005", HotDlc.KIND_NUP, sharedSidecar, nszMulti)
            ));
            HotDlc.upsert(hotDir, Collections.singletonList(
                    new HotDlc.Entry(4, "0100ABF008969004", HotDlc.KIND_NSP, nsp1, nsp1)
            ));
            check(sharedSidecar.exists(), "shared sidecar .nup kept while index 5 still references it");
            HotDlc.removeBySource(hotDir, nszMulti);
            check(!sharedSidecar.exists(), "shared sidecar .nup deleted once no entry references it");

            // 6. removeBySource deletes owned sidecar .nup for nsz3, but never deletes user's nsp2
            HotDlc.removeBySource(hotDir, nsz3);
            check(!sidecar3.exists(), "owned sidecar .nup deleted on remove");
            check(nsz3.exists(), "user source .nsz untouched");
            HotDlc.removeBySource(hotDir, nsp2);
            check(nsp2.exists(), "user source .nsp untouched");
            check(HotDlc.read(hotDir).size() == 2, "2 entries remain (index 1 + replaced index 4)");

            System.out.println("ok");
        } finally {
            deleteRec(tmp);
        }
    }

    private static void deleteRec(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRec(k);
        }
        f.delete();
    }
}
