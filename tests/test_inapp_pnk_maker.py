#!/usr/bin/env python3
"""JVM unit tests for ToolOverlay and PnkDraftBuilder (no Android SDK needed)."""
import hashlib
import subprocess
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "app/src/main/java/dev/peanuts/build"

JAVA_TEST = r"""
import dev.peanuts.build.PnkDraftBuilder;
import dev.peanuts.build.ToolOverlay;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public class InAppPnkMakerJvmTest {
    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x & 0xff));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        File tmp = new File(args[0]);
        String v1ZipSha = args[1];
        File overlayRoot = new File(tmp, "overlay");

        // 1. Default state
        check(ToolOverlay.active(overlayRoot) == null, "active should be null initially");
        check(!ToolOverlay.canRollback(overlayRoot), "no rollback initially");

        // 2. Allowlist security checks
        check(ToolOverlay.isAllowedEntry("manifest.tsv"), "manifest allowed");
        check(ToolOverlay.isAllowedEntry("packer/formats/ssr_ue3.py"), "packer py allowed");
        check(!ToolOverlay.isAllowedEntry("../evil.py"), "traversal blocked");
        check(!ToolOverlay.isAllowedEntry("packer/../evil.py"), "nested traversal blocked");
        check(!ToolOverlay.isAllowedEntry("packer/libfoo.so"), "native .so blocked");
        check(!ToolOverlay.isAllowedEntry("packer/.hidden.py"), "hidden file blocked");
        check(!ToolOverlay.isAllowedEntry("other/script.py"), "outside packer/ blocked");

        // 3. Install valid overlay v1 with BOTH tree_sha256 and external archive SHA-256
        ToolOverlay.Info v1 = ToolOverlay.install(new File(tmp, "v1.zip"), overlayRoot, v1ZipSha);
        check("1.0.0".equals(v1.version), "v1 version");
        check(!v1.treeSha256.isEmpty(), "v1 treeSha256 recorded");
        check(v1ZipSha.equals(v1.archiveSha256), "v1 archiveSha256 recorded");
        check(!ToolOverlay.canRollback(overlayRoot), "no prev after first install");

        // 4. Install valid overlay v2 -> v1 becomes prev
        ToolOverlay.Info v2 = ToolOverlay.install(new File(tmp, "v2.zip"), overlayRoot);
        check("1.1.0".equals(v2.version), "v2 version");
        check(ToolOverlay.canRollback(overlayRoot), "prev exists after v2");

        // 5. Rollback restores v1
        check(ToolOverlay.rollback(overlayRoot), "rollback succeeded");
        check("1.0.0".equals(ToolOverlay.active(overlayRoot).version), "rolled back to v1");

        // 6. Reset clears everything
        ToolOverlay.resetToBuiltIn(overlayRoot);
        check(ToolOverlay.active(overlayRoot) == null, "reset back to built-in");

        // 7. Bad overlays are rejected (including corrupt bytes and tampered tree_sha256)
        for (String bad : new String[]{"bad_so.zip", "bad_manifest.zip", "bad_tree_sha.zip", "corrupt.zip"}) {
            boolean threw = false;
            try { ToolOverlay.install(new File(tmp, bad), overlayRoot); }
            catch (ToolOverlay.OverlayException e) { threw = true; }
            check(threw, "expected OverlayException for " + bad);
        }

        // 8. Wrong external archive SHA-256 is rejected
        boolean badExtSha = false;
        try { ToolOverlay.install(new File(tmp, "v1.zip"), overlayRoot, "0".repeat(64)); }
        catch (ToolOverlay.OverlayException e) { badExtSha = "digest".equals(e.code); }
        check(badExtSha, "expected digest OverlayException for wrong external sha");

        // 9. PnkDraftBuilder staging writes sidecar outside outDir (no dropped metadata)
        File stage = new File(tmp, "draft_stage");
        PnkDraftBuilder.Spec spec = new PnkDraftBuilder.Spec(
                "0100de70085e8000", "Outlast 2", "0.1.0", "0", "1.0.0",
                "abcdef1234567890", "0011223344556677", "ue3", "Engine/a.bin",
                "overlay-1.0.0", Arrays.asList("packer.ue3_lz4"), 3);
        PnkDraftBuilder.stageFolder(spec, stage, "# shader_key\tsource\n");
        String kitTsv = new String(Files.readAllBytes(new File(stage, "kit.tsv").toPath()), StandardCharsets.UTF_8);
        String gameTsv = new String(Files.readAllBytes(new File(stage, "dm/games/0100DE70085E8000/game.tsv").toPath()), StandardCharsets.UTF_8);
        File sidecar = new File(tmp, "draft_stage.meta.json");
        String meta = new String(Files.readAllBytes(sidecar.toPath()), StandardCharsets.UTF_8);
        check(kitTsv.contains("format\t1\n"), "kit.tsv format");
        check(gameTsv.contains("main=abcdef1234567890"), "game.tsv main build id");
        check(gameTsv.contains("shader_note\tOutlast 2 shaders (on-device kit)\n"), "game.tsv shader_note required by shader_split.py");
        check(gameTsv.contains("shader_versions\tv0\n"), "game.tsv shader_versions");
        check(gameTsv.contains("shader_groups\t/=romfs\n"), "game.tsv shader_groups");
        check(meta.contains("\"engine_hint\": \"ue3\""), "sidecar keeps engine_hint");
        check(meta.contains("\"packer.ue3_lz4\""), "sidecar keeps required_features");
        check(meta.contains("\"tools_version\": \"overlay-1.0.0\""), "sidecar keeps tools_version");
        check(!new File(stage, "meta.json").exists(), "sidecar must NOT be inside staged .pnk tree");

        // 10. buildPnk round-trip cleans staging directory
        File work = new File(tmp, "work");
        File outPnk = PnkDraftBuilder.buildPnk(spec, work, "# shader_key\tsource\n", (dir, out) -> {
            try { Files.write(new File(out).toPath(), "fake-pnk".getBytes(StandardCharsets.UTF_8)); }
            catch (Exception e) { return "{\"ok\":false,\"error\":\"io\"}"; }
            return "{\"ok\":true,\"title_id\":\"0100DE70085E8000\"}";
        });
        check(outPnk.isFile(), "buildPnk created output file");
        check(!new File(work, "draft-0100DE70085E8000").exists(), "buildPnk cleaned staging dir");

        // 11. Exact 5_core_fix_request.yml URL & field IDs
        check(PnkDraftBuilder.CORE_FIX_URL.contains("template=5_core_fix_request.yml"), "correct issue template filename");
        Map<String, String> params = PnkDraftBuilder.coreFixQueryParams(
                "0100de70085e8000", "Outlast\n2", "ue3", ".tfc/.upk", "OnePlus Pad 2",
                "0.2.3-dev", "overlay-1.0.0", Collections.singletonList("packer.ue3_lz4"));
        check(params.containsKey("game") && params.get("game").contains("Outlast 2"), "game param sanitized");
        check(params.containsKey("workaround") && params.get("workaround").contains("packer.ue3_lz4"), "workaround param");
        check(params.containsKey("without") && params.get("without").contains("ue3"), "without param");
        check(params.containsKey("device") && params.get("device").contains("OnePlus Pad 2"), "device param");

        // 12. Validation rejects bad inputs
        for (PnkDraftBuilder.Spec badSpec : new PnkDraftBuilder.Spec[]{
                new PnkDraftBuilder.Spec("NOTHEX", "X", "0.1.0", "0", "1.0.0", "abcdef12", "", "", "", null, 0),
                new PnkDraftBuilder.Spec("0100DE70085E8000", "", "0.1.0", "0", "1.0.0", "abcdef12", "", "", "", null, 0),
                new PnkDraftBuilder.Spec("0100DE70085E8000", "X", "0.1.0", "0", "1.0.0", "xyz", "", "", "", null, 0),
                new PnkDraftBuilder.Spec("0100DE70085E8000", "X", "0.1.0", "0", "1.0.0", "abcdef12", "", "", "", Collections.singletonList("BAD KEY!"), 0),
        }) {
            boolean threw = false;
            try { PnkDraftBuilder.validate(badSpec); }
            catch (PnkDraftBuilder.DraftException e) { threw = true; }
            check(threw, "expected DraftException");
        }

        String report = PnkDraftBuilder.missingSupportReport(
                "0100de70085e8000", "Outlast\n2", "ue3", ".tfc/.upk", "0.2.3-dev", "overlay-1.0.0",
                Collections.singletonList("packer.ue3_lz4"));
        check(report.contains("No game files, keys, or local paths"), "report privacy line");

        // 13. Real NSO0/NRO0 build ID extraction (flat, base, updates precedence, invalid header)
        check(PnkDraftBuilder.readNsoBuildId(new File(tmp, "not_nso")) == null, "reject non-NSO header");
        Map<String, String> flatIds = PnkDraftBuilder.readBuildIds(new File(tmp, "dump_flat"));
        check("0102030405060708090a0b0c0d0e0f10".equals(flatIds.get("main")), "flat exefs/main build id");
        check("1112131415161718191a1b1c1d1e1f20".equals(flatIds.get("sdk")), "flat exefs/sdk build id");
        Map<String, String> updIds = PnkDraftBuilder.readBuildIds(new File(tmp, "dump_updates"));
        check("aabbccddeeff00112233445566778899".equals(updIds.get("main")), "highest update overrides base");

        // 14. Real Ed25519 signature verification (valid, wrong key, unsigned rejected when required)
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
        KeyPair kp = kpg.generateKeyPair();
        KeyPair otherKp = kpg.generateKeyPair();
        byte[] encodedPub = kp.getPublic().getEncoded();
        byte[] rawPub = Arrays.copyOfRange(encodedPub, encodedPub.length - 32, encodedPub.length);
        byte[] otherEncodedPub = otherKp.getPublic().getEncoded();
        byte[] otherRawPub = Arrays.copyOfRange(otherEncodedPub, otherEncodedPub.length - 32, otherEncodedPub.length);

        File stageTmp = new File(tmp, "sig_payload");
        new File(stageTmp, "packer/formats").mkdirs();
        Files.write(new File(stageTmp, "packer/formats/ssr_ue3.py").toPath(), "# signed v3\n".getBytes(StandardCharsets.UTF_8));
        String v3Tree = ToolOverlay.canonicalTreeSha256(stageTmp, Collections.singletonList("packer/formats/ssr_ue3.py"));
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(kp.getPrivate());
        signer.update(ToolOverlay.canonicalSignaturePayload("2.0.0", v3Tree));
        String sigHex = hex(signer.sign());

        File signedZip = new File(tmp, "v3_signed.zip");
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(signedZip))) {
            z.putNextEntry(new ZipEntry("manifest.tsv"));
            z.write(("format\t1\nversion\t2.0.0\ntree_sha256\t" + v3Tree + "\nsig_ed25519\t" + sigHex + "\nkey_id\tdev-key-1\n").getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            z.putNextEntry(new ZipEntry("packer/formats/ssr_ue3.py"));
            z.write("# signed v3\n".getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
        }
        ToolOverlay.Info v3 = ToolOverlay.install(signedZip, overlayRoot, null, rawPub, true);
        check(v3.verified && "dev-key-1".equals(v3.keyId), "signed overlay verified");
        check(ToolOverlay.active(overlayRoot).verified, "verified flag persisted in active()");

        boolean wrongKey = false;
        try { ToolOverlay.install(signedZip, overlayRoot, null, otherRawPub, true); }
        catch (ToolOverlay.OverlayException e) { wrongKey = "signature".equals(e.code); }
        check(wrongKey, "wrong Ed25519 key rejected");

        boolean unsignedBlocked = false;
        try { ToolOverlay.install(new File(tmp, "v1.zip"), overlayRoot, null, rawPub, true); }
        catch (ToolOverlay.OverlayException e) { unsignedBlocked = "unsigned".equals(e.code); }
        check(unsignedBlocked, "unsigned overlay blocked when requireSignature=true");

        // 15. Per-game isolation: opted-in game uses overlay, other game strictly uses built-in repo
        File builtInRepo = new File(tmp, "builtin_repo");
        new File(builtInRepo, "packer/formats").mkdirs();
        File builtInScript = new File(builtInRepo, "packer/formats/ssr_ue3.py");
        Files.write(builtInScript.toPath(), "# builtin\n".getBytes(StandardCharsets.UTF_8));

        String gameA = "0100DE70085E8000";
        String gameB = "0100000000010000";
        check(!ToolOverlay.isEnabledForGame(overlayRoot, gameA), "gameA disabled initially");
        check(ToolOverlay.pythonOverlayPaths(overlayRoot, gameA).isEmpty(), "gameA gets empty overlay path initially");
        ToolOverlay.enableForGame(overlayRoot, gameA);
        check(ToolOverlay.isEnabledForGame(overlayRoot, gameA), "gameA enabled");
        check(!ToolOverlay.isEnabledForGame(overlayRoot, gameB), "gameB stays disabled");
        check(!ToolOverlay.pythonOverlayPaths(overlayRoot, gameA).isEmpty(), "gameA gets overlay python path");
        check(ToolOverlay.pythonOverlayPaths(overlayRoot, gameB).isEmpty(), "gameB gets empty python path");
        File resolvedA = ToolOverlay.resolveTool(overlayRoot, builtInRepo, "packer/formats/ssr_ue3.py", gameA);
        File resolvedB = ToolOverlay.resolveTool(overlayRoot, builtInRepo, "packer/formats/ssr_ue3.py", gameB);
        File resolvedBad = ToolOverlay.resolveTool(overlayRoot, builtInRepo, "../evil.py", gameA);
        check(resolvedA.getCanonicalPath().startsWith(new File(overlayRoot, "active").getCanonicalPath()), "gameA resolves to overlay");
        check(resolvedB.getCanonicalPath().equals(builtInScript.getCanonicalPath()), "gameB stays on built-in");
        check(!resolvedBad.getCanonicalPath().startsWith(new File(overlayRoot, "active").getCanonicalPath()), "traversal blocked in resolveTool");

        // 16. stageFolder writes shader_pairs.tsv / shader_facts.tsv / pso_pairs.tsv required by dmsh_build.py
        check(new File(stage, "dm/games/0100DE70085E8000/shader_pairs.tsv").isFile(), "stageFolder writes shader_pairs.tsv");
        check(new File(stage, "dm/games/0100DE70085E8000/shader_facts.tsv").isFile(), "stageFolder writes shader_facts.tsv");
        check(new File(stage, "dm/games/0100DE70085E8000/pso_pairs.tsv").isFile(), "stageFolder writes pso_pairs.tsv");

        // 17. adoptSplitTablesIfProvisional adopts split tables for empty starter kits without touching populated profiles
        File splitDir = new File(tmp, "split_out");
        splitDir.mkdirs();
        Files.write(new File(splitDir, "shader_map.tsv").toPath(), "# k\tsrc\nabcd1234\t/romfs/a#UE3LZ4@0\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(splitDir, "shader_pairs.tsv").toPath(), "vs1\tps1\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(splitDir, "shader_facts.tsv").toPath(), "abcd1234\t{}\n".getBytes(StandardCharsets.UTF_8));
        File provProf = new File(stage, "dm/games/0100DE70085E8000");
        check(PnkDraftBuilder.adoptSplitTablesIfProvisional(splitDir, provProf), "adopts split tables into provisional profile");
        String adoptedPairs = new String(Files.readAllBytes(new File(provProf, "shader_pairs.tsv").toPath()), StandardCharsets.UTF_8);
        check(adoptedPairs.contains("vs1\tps1"), "adopted shader_pairs.tsv content");
        check(!PnkDraftBuilder.adoptSplitTablesIfProvisional(splitDir, provProf), "does NOT overwrite already-populated profile");

        // 18. ensureRuntimeProfileKeys fills missing required keys on legacy draft game.tsv and strips rtld from modules
        File legacyDir = new File(tmp, "legacy_profile/01008D4007A1E000");
        legacyDir.mkdirs();
        File legacyGameTsv = new File(legacyDir, "game.tsv");
        Files.write(legacyGameTsv.toPath(), (
                "title_id\t01008D4007A1E000\n"
                + "name\tOutlast\n"
                + "package\tv65536\n"
                + "modules\tmain rtld sdk subsdk0\n"
                + "build\tv65536\t1.0.1\tmain=c3d46bb3c7059db1b2127371f6603ddd\n"
                + "shader_versions\tv65536\n"
                + "shader_groups\t/=romfs\n"
                + "shader_note\tOutlast shaders\n").getBytes(StandardCharsets.UTF_8));
        check(PnkDraftBuilder.ensureRuntimeProfileKeys(legacyGameTsv, "01008D4007A1E000"), "fills missing keys and strips rtld on legacy draft");
        String fixedLegacy = new String(Files.readAllBytes(legacyGameTsv.toPath()), StandardCharsets.UTF_8);
        check(fixedLegacy.contains("modules\tmain subsdk0 sdk\n"), "reordered modules without rtld: " + fixedLegacy);
        check(!fixedLegacy.contains("rtld"), "rtld must never remain in game.tsv");
        check(!PnkDraftBuilder.ensureRuntimeProfileKeys(legacyGameTsv, "01008D4007A1E000"), "idempotent once keys are present and rtld stripped");

        // 19. preserveSplitTables keeps the 4 tiny TSVs after split/ cleanup so Export & Retry-at-pack still work
        File savedTables = new File(tmp, "split_tables");
        check(PnkDraftBuilder.preserveSplitTables(splitDir, savedTables), "preserves split TSVs");
        check(new File(savedTables, "shader_map.tsv").isFile(), "preserved shader_map.tsv");
        check(new File(savedTables, "shader_pairs.tsv").isFile(), "preserved shader_pairs.tsv");
        Files.write(new File(provProf, "shader_map.tsv").toPath(), "# shader_key\tsource\n".getBytes(StandardCharsets.UTF_8));
        check(PnkDraftBuilder.adoptSplitTablesIfProvisional(savedTables, provProf), "re-adopts from split_tables after placeForPack");

        // 20. prepareTryAnywayProfile creates a non-mutating overlay with split/ tables & omits mismatched manifests
        File taProf = new File(tmp, "ta_prof/0100F2200C984000");
        File taCheats = new File(taProf, "cheats");
        taCheats.mkdirs();
        Files.write(new File(taProf, "game.tsv").toPath(), "title_id\t0100F2200C984000\nname\tMK11\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(taProf, "dual_want.tsv").toPath(), "deadbeef\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(taCheats, "0123456789ABCDEF.txt").toPath(), "[60FPS]\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(taProf, "shader_map.tsv").toPath(), "vs.bin\t0\t10\taaaa1111aaaa1111\t/v1026\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(taProf, "vk_delta.tsv").toPath(), "# stale manifest\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(taProf, "shader_seen.tsv").toPath(), "aaaa1111aaaa1111\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(taProf, "shader_optional.tsv").toPath(), "aaaa1111aaaa1111\n".getBytes(StandardCharsets.UTF_8));
        File taSplit = new File(tmp, "ta_split");
        taSplit.mkdirs();
        Files.write(new File(taSplit, "shader_map.tsv").toPath(), "vs.bin\t0\t10\tbbbb2222bbbb2222\t/v100\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(taSplit, "shader_facts.tsv").toPath(), "bbbb2222bbbb2222\t{}\n".getBytes(StandardCharsets.UTF_8));
        File taRoot = new File(tmp, "try_anyway_profile");
        File taOut = PnkDraftBuilder.prepareTryAnywayProfile(taSplit, taProf, taRoot, "0100F2200C984000");
        check(taOut != null && taOut.getName().equals("0100F2200C984000"), "overlay folder named after titleId");
        check(new File(taOut, "game.tsv").isFile(), "overlay copies game.tsv");
        check(new File(taOut, "dual_want.tsv").isFile(), "overlay copies dual_want.tsv");
        check(new File(taOut, "cheats/0123456789ABCDEF.txt").isFile(), "overlay copies subdirectories");
        check(!new File(taOut, "vk_delta.tsv").exists(), "overlay omits mismatched vk_delta.tsv");
        check(!new File(taOut, "shader_seen.tsv").exists(), "overlay omits mismatched shader_seen.tsv");
        check(!new File(taOut, "shader_optional.tsv").exists(), "overlay omits mismatched shader_optional.tsv");
        check(new String(Files.readAllBytes(new File(taOut, "shader_map.tsv").toPath()), StandardCharsets.UTF_8).contains("bbbb2222bbbb2222"), "overlay uses split shader_map.tsv");
        check(new File(taOut, "shader_pairs.tsv").isFile(), "overlay guarantees shader_pairs.tsv exists");
        check(new String(Files.readAllBytes(new File(taProf, "shader_map.tsv").toPath()), StandardCharsets.UTF_8).contains("aaaa1111aaaa1111"), "installed profile shader_map.tsv untouched");

        System.out.println("PASS: all 20 InAppPnkMakerJvmTest checks succeeded");
    }
}
"""


def canonical_tree_sha256(files: dict[str, bytes]) -> str:
    h = hashlib.sha256()
    for rel in sorted(files):
        data = files[rel]
        h.update(rel.encode("utf-8"))
        h.update(b"\0")
        h.update(str(len(data)).encode("ascii"))
        h.update(b"\0")
        h.update(data)
        h.update(b"\n")
    return h.hexdigest()


def make_zip(path: Path, files: dict[str, bytes]):
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as z:
        for name, data in files.items():
            z.writestr(name, data)


class TestInAppPnkMaker(unittest.TestCase):
    def test_jvm_suite(self):
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            v1_payload = {"packer/formats/ssr_ue3.py": b"# stub v1\n"}
            v1_tree = canonical_tree_sha256(v1_payload)
            v1_zip = d / "v1.zip"
            make_zip(v1_zip, {
                "manifest.tsv": f"format\t1\nversion\t1.0.0\ntree_sha256\t{v1_tree}\nnote\tinitial\n".encode("utf-8"),
                **v1_payload,
            })
            v1_zip_sha = hashlib.sha256(v1_zip.read_bytes()).hexdigest()

            v2_payload = {"packer/formats/ssr_ue3.py": b"# stub v2\n"}
            v2_tree = canonical_tree_sha256(v2_payload)
            make_zip(d / "v2.zip", {
                "manifest.tsv": f"format\t1\nversion\t1.1.0\ntree_sha256\t{v2_tree}\nnote\tupdated\n".encode("utf-8"),
                **v2_payload,
            })
            make_zip(d / "bad_so.zip", {
                "manifest.tsv": b"format\t1\nversion\t1.0.0\n",
                "packer/evil.so": b"ELF",
            })
            make_zip(d / "bad_manifest.zip", {
                "packer/formats/ssr_ue3.py": b"# missing manifest\n",
            })
            make_zip(d / "bad_tree_sha.zip", {
                "manifest.tsv": f"format\t1\nversion\t1.0.0\ntree_sha256\t{'0'*64}\n".encode("utf-8"),
                "packer/formats/ssr_ue3.py": b"# tampered\n",
            })
            (d / "corrupt.zip").write_bytes(b"PK\x03\x04truncated-junk")

            def fake_nso(bid_hex: str) -> bytes:
                return b"NSO0" + (b"\x00" * (0x40 - 4)) + bytes.fromhex(bid_hex) + (b"\x00" * 16)

            (d / "not_nso").write_bytes(b"NOPE" + b"\x00" * 0x50)
            (d / "dump_flat/exefs").mkdir(parents=True)
            (d / "dump_flat/exefs/main").write_bytes(fake_nso("0102030405060708090a0b0c0d0e0f10"))
            (d / "dump_flat/exefs/sdk").write_bytes(fake_nso("1112131415161718191a1b1c1d1e1f20"))

            (d / "dump_updates/base/program/0/exefs").mkdir(parents=True)
            (d / "dump_updates/base/program/0/exefs/main").write_bytes(fake_nso("00000000000000000000000000000001"))
            (d / "dump_updates/updates/65536/program/0/exefs").mkdir(parents=True)
            (d / "dump_updates/updates/65536/program/0/exefs/main").write_bytes(fake_nso("11111111111111111111111111111111"))
            (d / "dump_updates/updates/131072/program/0/exefs").mkdir(parents=True)
            (d / "dump_updates/updates/131072/program/0/exefs/main").write_bytes(fake_nso("aabbccddeeff00112233445566778899"))

            test_java = d / "InAppPnkMakerJvmTest.java"
            test_java.write_text(JAVA_TEST, encoding="utf-8")
            classes = d / "classes"
            classes.mkdir()

            cmd_c = [
                "javac", "-d", str(classes),
                str(ROOT / "app/src/main/java/dev/peanuts/online/Ed25519.java"),
                str(SRC / "ToolOverlay.java"),
                str(SRC / "PnkDraftBuilder.java"),
                str(test_java),
            ]
            res_c = subprocess.run(cmd_c, capture_output=True, text=True)
            self.assertEqual(res_c.returncode, 0, f"javac failed:\n{res_c.stderr}")

            res_r = subprocess.run(
                ["java", "-cp", str(classes), "InAppPnkMakerJvmTest", str(d), v1_zip_sha],
                capture_output=True, text=True
            )
            self.assertEqual(res_r.returncode, 0, f"java failed:\n{res_r.stdout}\n{res_r.stderr}")
            self.assertIn("PASS:", res_r.stdout)

            # End-to-end contract: BOTH newly staged draft kits AND repaired legacy drafts must compile
            # cleanly through real games/game.py + engine/peanuts/profile/gen_runtime_profile.py!
            import sys
            for p in (str(ROOT / "games"), str(ROOT / "engine/peanuts/profile")):
                if p not in sys.path:
                    sys.path.insert(0, p)
            import game as gamepy
            import gen_runtime_profile as grp
            for rel_dir in ("draft_stage/dm/games/0100DE70085E8000", "legacy_profile/01008D4007A1E000"):
                g = gamepy.Game(d / rel_dir)
                mods = g.words("modules")
                self.assertNotIn("rtld", mods, f"rtld must never appear in modules for {rel_dir}: {mods}")
                self.assertEqual(mods[-1], "sdk", f"sdk must be last in modules for {rel_dir}: {mods}")
                prof_bytes = grp.build_profile_bytes(g, mods)
                self.assertGreater(len(prof_bytes), 1000, f"profile.bin too small for {rel_dir}")

    def test_dm_pack_overlay_isolation(self):
        """Extracts RUNNER from packer/android/dm_pack.c and verifies PNK_TOOL_OVERLAY_PATH is isolated per run."""
        import ast, re
        c_src = (ROOT / "packer/android/dm_pack.c").read_text(encoding="utf-8")
        m = re.search(r'static const char RUNNER\[\] =\s*((?:"(?:[^"\\]|\\.)*"\s*)+);', c_src)
        self.assertIsNotNone(m, "RUNNER string not found in dm_pack.c")
        parts = re.findall(r'"(?:[^"\\]|\\.)*"', m.group(1))
        runner_py = "".join(ast.literal_eval(p) for p in parts)
        ns = {}
        exec(runner_py, ns)

        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            built = d / "builtin"
            ov = d / "overlay"
            built.mkdir()
            ov.mkdir()
            (built / "demo_mod.py").write_text("VALUE = 'builtin'\n", encoding="utf-8")
            (built / "romfs_stub.py").write_text("ROMFS = 'builtin_romfs'\n", encoding="utf-8")
            (ov / "demo_mod.py").write_text("VALUE = 'overlay'\n", encoding="utf-8")
            tool = built / "tool.py"
            tool.write_text("import demo_mod, romfs_stub; print(demo_mod.VALUE, romfs_stub.ROMFS)\n", encoding="utf-8")
            ov_tool = ov / "tool.py"
            ov_tool.write_text("import demo_mod, romfs_stub; print('ov_script', demo_mod.VALUE, romfs_stub.ROMFS)\n", encoding="utf-8")

            log1 = d / "run1.log"
            rc1 = ns["run"](str(ov_tool), [], [f"PNK_TOOL_OVERLAY_PATH={ov}", f"PNK_TOOL_FALLBACK_PATH={built}"], str(log1))
            self.assertEqual(rc1, 0, log1.read_text(encoding="utf-8"))
            self.assertEqual(log1.read_text(encoding="utf-8").strip(), "ov_script overlay builtin_romfs")

            log2 = d / "run2.log"
            rc2 = ns["run"](str(tool), [], [], str(log2))
            self.assertEqual(rc2, 0, log2.read_text(encoding="utf-8"))
            self.assertEqual(log2.read_text(encoding="utf-8").strip(), "builtin builtin_romfs")

    def test_java_symbol_references_exist(self):
        """Statically verifies cross-class calls/constants in our touched Java files against real declarations."""
        import re

        def strip_comments_and_strings(src: str) -> str:
            pattern = re.compile(
                r'//[^\n]*|/\*[\s\S]*?\*/|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
            )
            return pattern.sub(lambda m: " " if m.group(0)[0] in ('/',) else '""', src)

        def find_java_source(fqcn: str):
            rel = fqcn.replace(".", "/") + ".java"
            for base in (ROOT / "app/src/main/java", ROOT / "app/src/ondevice/java"):
                cand = base / rel
                if cand.is_file():
                    return cand
            return None

        def has_declaration(target_clean: str, sym: str, is_method: bool) -> bool:
            if is_method:
                # Matches a real method/constructor signature (modifiers/return type + name + '(')
                return re.search(rf"(?<!\.)\b{re.escape(sym)}\s*\([^;{{}}]*\)\s*(?:throws\b[^{{;]*)?[{{;]", target_clean) is not None
            return re.search(rf"\b{re.escape(sym)}\b\s*(?:=|;|,|\))", target_clean) is not None

        def missing_symbols(caller_clean: str, imports: dict[str, str]) -> list[str]:
            missing = []
            for cls, fqcn in sorted(imports.items()):
                if fqcn.endswith(".BuildConfig"):
                    continue
                target_path = find_java_source(fqcn)
                if target_path is None:
                    missing.append(f"missing source for import {fqcn}")
                    continue
                target_clean = strip_comments_and_strings(target_path.read_text(encoding="utf-8"))
                for sym in sorted(set(re.findall(rf"\b{re.escape(cls)}\.([A-Za-z_][A-Za-z0-9_]*)\s*\(", caller_clean))):
                    if not has_declaration(target_clean, sym, True):
                        missing.append(f"{cls}.{sym}() not declared in {target_path.name}")
                for sym in sorted(set(re.findall(rf"\b{re.escape(cls)}\.([A-Z][A-Z0-9_]+)\b", caller_clean))):
                    if not has_declaration(target_clean, sym, False):
                        missing.append(f"{cls}.{sym} not declared in {target_path.name}")
            return missing

        # 1. Verify every dev.peanuts.* import used statically by PnkMakerUi.java
        ui_raw = (ROOT / "app/src/main/java/dev/peanuts/ui/PnkMakerUi.java").read_text(encoding="utf-8")
        ui_clean = strip_comments_and_strings(ui_raw)
        ui_imports = {
            m.group(2): m.group(1) + "." + m.group(2)
            for m in re.finditer(r"^\s*import\s+(dev\.peanuts\.[A-Za-z0-9_.]+)\.([A-Za-z0-9_]+)\s*;", ui_clean, re.M)
        }
        # Same-package siblings referenced without an explicit import
        ui_imports.setdefault("KitFile", "dev.peanuts.ui.KitFile")
        ui_imports.setdefault("Toasts", "dev.peanuts.ui.Toasts")
        ui_imports.setdefault("Sheet", "dev.peanuts.ui.Sheet")
        ui_imports.setdefault("LibraryScanner", "dev.peanuts.ui.LibraryScanner")
        errors = missing_symbols(ui_clean, ui_imports)
        self.assertEqual(errors, [], "Unresolved references in PnkMakerUi.java:\n" + "\n".join(errors))

        # 2. Verify all PnkMakerUi.* / ToolOverlay.* calls in every other file we modified
        touched = [
            ROOT / "app/src/main/java/dev/peanuts/ui/GameSheet.java",
            ROOT / "app/src/main/java/dev/peanuts/ui/KitFile.java",
            ROOT / "app/src/main/java/dev/peanuts/ui/LibrarySettings.java",
            ROOT / "app/src/ondevice/java/dev/peanuts/app/PackEngine.java",
            ROOT / "app/src/ondevice/java/dev/peanuts/app/PackService.java",
        ]
        own_targets = {
            "PnkMakerUi": "dev.peanuts.ui.PnkMakerUi",
            "ToolOverlay": "dev.peanuts.build.ToolOverlay",
        }
        for path in touched:
            clean = strip_comments_and_strings(path.read_text(encoding="utf-8"))
            errs = missing_symbols(clean, own_targets)
            self.assertEqual(errs, [], f"Unresolved references in {path.name}:\n" + "\n".join(errs))

        # 3. Same-class bare method calls in PnkMakerUi.java (catches leftover removed helpers like copyLog(a))
        JAVA_KEYWORDS = {
            "if", "for", "while", "switch", "catch", "synchronized", "return",
            "throw", "super", "this", "assert", "new", "try", "else", "do",
            "case", "sizeof", "instanceof", "record", "yield",
        }
        OBJECT_METHODS = {"toString", "hashCode", "equals", "getClass", "notify", "notifyAll", "wait", "clone"}

        def missing_same_class_calls(src_clean: str) -> list[str]:
            # Strip method declarations themselves (return-type + name + '(' + ... + '{')
            # and check remaining bare lowercase calls foo(...) not preceded by '.' or 'new '
            declared = set(re.findall(
                r"(?:(?:public|private|protected|static|final|synchronized|abstract|native|default)\s+)*"
                r"(?:<[^>]+>\s+)?(?:[A-Za-z_][A-Za-z0-9_<>,.\[\]\s?]*?)\s+([a-z][A-Za-z0-9_]*)\s*\(",
                src_clean,
            ))
            static_imports = set(re.findall(r"^\s*import\s+static\s+[A-Za-z0-9_.]+\.([A-Za-z0-9_]+)\s*;", src_clean, re.M))
            missing = []
            for m in re.finditer(r"(?<![.\w])([a-z][A-Za-z0-9_]*)\s*\(", src_clean):
                sym = m.group(1)
                if sym in JAVA_KEYWORDS or sym in OBJECT_METHODS or sym in declared or sym in static_imports:
                    continue
                # Ignore method declarations that happened to miss the regex above (followed by ){ or ) throws)
                pos = m.start()
                before = src_clean[max(0, pos - 40):pos]
                if re.search(r"\bnew\s+$", before):
                    continue
                missing.append(f"undeclared same-class call {sym}()")
            return sorted(set(missing))

        same_cls_errs = missing_same_class_calls(ui_clean)
        self.assertEqual(same_cls_errs, [], "Unresolved same-class calls in PnkMakerUi.java:\n" + "\n".join(same_cls_errs))

        # 4. Mutation checks: prove the verifier catches BOTH cross-class and same-class mistakes
        bogus = missing_symbols("String d = GpuHere.deviceModel();", {"GpuHere": "dev.peanuts.app.GpuHere"})
        self.assertTrue(any("GpuHere.deviceModel()" in e for e in bogus), "verifier failed to catch bogus GpuHere.deviceModel()")
        bogus_same = missing_same_class_calls(ui_clean + "\nvoid _mut() { copyLog(null); }\n")
        self.assertTrue(any("copyLog()" in e for e in bogus_same), "verifier failed to catch removed same-class copyLog()")

    def test_end_to_end_pack_simulation(self):
        """Runs REAL scripts/pack_android.py --keep-code --in-process --own-profile against a PnkDraftBuilder profile."""
        import os, sys
        for p in (str(ROOT / "games"), str(ROOT / "packer"), str(ROOT / "scripts")):
            if p not in sys.path:
                sys.path.insert(0, p)
        import game as gamepy
        import dmsh_chain
        import pack_android

        tid = "0100999988880000"
        main_bid = "c3d46bb3c7059db1b2127371f6603ddd"
        sdk_bid = "9f834fc45b7849a9472b28f7167698f1"

        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            dump = d / "dump"
            exefs = dump / "updates/65536/exefs"
            romfs = dump / "updates/65536/romfs"
            exefs.mkdir(parents=True)
            romfs.mkdir(parents=True)

            def fake_nso(bid_hex: str) -> bytes:
                return b"NSO0" + (b"\x00" * (0x40 - 4)) + bytes.fromhex(bid_hex) + (b"\x00" * 0x40)

            import struct
            npdm = bytearray(0xA0)
            npdm[0:4] = b"META"
            npdm[0x0C] = 0x01  # 64-bit AArch64 flag
            struct.pack_into("<II", npdm, 0x70, 0x80, 0x20)
            npdm[0x80:0x84] = b"ACI0"
            struct.pack_into("<Q", npdm, 0x90, int(tid, 16))
            (exefs / "main.npdm").write_bytes(bytes(npdm))

            for m, bid in (("main", main_bid), ("rtld", "11" * 16), ("sdk", sdk_bid), ("subsdk0", "22" * 16)):
                (exefs / m).write_bytes(fake_nso(bid))

            games_dir = d / "sim_games"
            prof_dir = games_dir / tid
            prof_dir.mkdir(parents=True)
            (prof_dir / "game.tsv").write_text(
                f"title_id\t{tid}\n"
                f"program_id\t{tid}\n"
                f"name\tSimGame\n"
                f"package\tv65536\n"
                f"pad_layout\tfull\n"
                f"modules\tmain subsdk0 sdk\n"
                f"romfs_marker\t\n"
                f"mem_reserve\t0x100000000\n"
                f"mem_alias\t0x10000000\n"
                f"mem_stack\t0x10000000\n"
                f"app_pool\t0xCD500000\n"
                f"sys_resource\t0x2000000\n"
                f"address_space\t39\n"
                f"mem_used\t0x4C00000\n"
                f"build\tv65536\t1.0.1\tmain={main_bid}\tsdk={sdk_bid}\n"
                f"shader_versions\tv65536\n"
                f"shader_groups\t/=romfs\n"
                f"shader_note\tSimGame shaders (on-device kit)\n",
                encoding="utf-8",
            )
            (prof_dir / "shader_map.tsv").write_text(
                "# shader_key\tsource\n0000000000000001.bin\t0\t100\t1111222233334444\t/romfs/test.xxx#UE3LZ4@0\n",
                encoding="utf-8",
            )
            (prof_dir / "shader_pairs.tsv").write_text("# vertex\tpixel\n1111222233334444\t5555666677778888\n", encoding="utf-8")
            (prof_dir / "shader_facts.tsv").write_text("# key\tfacts\n", encoding="utf-8")
            (prof_dir / "pso_pairs.tsv").write_text("# vertex\tpixel\n", encoding="utf-8")

            out = d / "pack_out"
            out.mkdir()
            for m in ("main", "subsdk0", "sdk"):
                (out / f"{m}.patched.bin").write_bytes(b"\x00" * 64)
                (out / f"{m}.fixups.tsv").write_text("", encoding="utf-8")
                (out / f"{m}.android.key").write_text("dummykey\n", encoding="utf-8")

            g = gamepy.Game(prof_dir)
            vk_v = pack_android.vk_chain()
            lib = d / "lib" / f"v-{vk_v}"
            lib.mkdir(parents=True)
            (lib / "dmsh_vk.lib").write_bytes(b"DMSH" + b"\x00" * 128)
            dmsh_chain.write_stamp(str(lib), tid, dmsh_chain.inputs(g))

            env = dict(os.environ, DM_GAME=tid, DM_GAMES_DIR=str(games_dir))
            res = subprocess.run(
                [
                    sys.executable, str(ROOT / "scripts/pack_android.py"),
                    str(dump), "--version", "65536",
                    "--out", str(out),
                    "--shader-cache", str(d / "lib"),
                    "--keep-code", "-j", "1", "--in-process",
                    "--made-by", "app 0.1-bringup", "--own-profile",
                ],
                env=env, capture_output=True, text=True,
            )
            self.assertEqual(res.returncode, 0, f"pack_android.py failed:\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}")
            self.assertTrue((out / "profile.bin").is_file(), "pack_android.py did not write profile.bin")
            self.assertTrue((out / "pack.tsv").is_file(), "pack_android.py did not write pack.tsv")
            self.assertTrue((out / "shaders" / f"v-{vk_v}" / "dmsh_vk.lib").is_file(), "pack_android.py did not copy dmsh_vk.lib")
            pack_tsv = (out / "pack.tsv").read_text(encoding="utf-8")
            self.assertIn(f"title_id\t{tid}\n", pack_tsv)
            self.assertIn("shaders\t", pack_tsv)
            self.assertIn("modules\tmain subsdk0 sdk\n", pack_tsv)
            self.assertNotIn("rtld", pack_tsv)


if __name__ == "__main__":
    unittest.main()
