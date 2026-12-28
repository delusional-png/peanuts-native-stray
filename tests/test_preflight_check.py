"""Unit & edge-case tests for packer/preflight_check.py (Two-Gate All-At-Once Handshake)."""
import os
import struct
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "packer"))
import preflight_check as pf


def _make_nso(build_id_hex: str, flags: int = 0) -> bytes:
    buf = bytearray(0x100)
    buf[0:4] = b"NSO0"
    struct.pack_into("<I", buf, 0x0C, flags)
    buf[0x40:0x50] = bytes.fromhex(build_id_hex)
    return bytes(buf)


class PreflightCheckTest(unittest.TestCase):
    def test_gate1_repairs_all_missing_and_bad_keys_in_one_pass(self):
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            dump = d / "dump"
            ex = dump / "updates/65536/exefs"
            rm = dump / "updates/65536/romfs"
            ex.mkdir(parents=True)
            rm.mkdir(parents=True)
            (ex / "main").write_bytes(_make_nso("11" * 16))
            (ex / "subsdk0").write_bytes(_make_nso("22" * 16))
            (ex / "sdk").write_bytes(_make_nso("33" * 16))
            (ex / "rtld").write_bytes(_make_nso("44" * 16))
            (rm / "data.bin").write_bytes(b"BNSH" + b"\x00" * 64)

            prof = d / "games/0100999988880001"
            prof.mkdir(parents=True)
            # Broken game.tsv: rtld present, sdk before subsdk0, missing subsdk1 + runtime keys
            (ex / "subsdk1").write_bytes(_make_nso("55" * 16))
            (prof / "game.tsv").write_text("name\tTestGame\nmodules\tmain rtld sdk subsdk0\n", encoding="utf-8")

            # Also stale pack.tsv with rtld
            pack = d / "pack"
            pack.mkdir()
            (pack / "pack.tsv").write_text(
                "format\t1\nmodules\tmain rtld sdk subsdk0\nbuild\trtld=44444444444444444444444444444444\n",
                encoding="utf-8",
            )

            # Dry run detects ALL issues at once
            dry = pf.run_preflight(dump, prof, pack, "0100999988880001", repair=False)
            self.assertEqual(dry["status"], "NEEDS_REPAIR")
            codes = {i["code"] for i in dry["gate1"]["issues"]}
            self.assertIn("FORBIDDEN_RTLD", codes)
            self.assertIn("SDK_NOT_LAST", codes)
            self.assertIn("MISSING_MODULES", codes)
            self.assertIn("MISSING_KEY_HEAP_MB", codes)
            self.assertIn("MISSING_KEY_ADDRESS_SPACE", codes)
            self.assertIn("STALE_PACK", codes)
            self.assertTrue(dry["gate1"]["needs_code_rebuild"])

            # Repair mode fixes EVERYTHING in game.tsv in one atomic write
            fixed = pf.run_preflight(dump, prof, pack, "0100999988880001", repair=True)
            self.assertEqual(fixed["status"], "REPAIRED_READY")
            repaired_tsv = (prof / "game.tsv").read_text(encoding="utf-8")
            self.assertIn("modules\tmain subsdk0 subsdk1 sdk\n", repaired_tsv)
            self.assertNotIn("rtld", repaired_tsv)
            self.assertIn("address_space\t39\n", repaired_tsv)
            self.assertIn("heap_mb\t3328\n", repaired_tsv)
            self.assertIn("package\tv0/" + "11" * 8 + "\n", repaired_tsv)

    def test_gate2_detects_missing_ue3_overlay_and_passes_when_overlay_present(self):
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            dump = d / "dump"
            ex = dump / "base/exefs"
            rm = dump / "base/romfs"
            ex.mkdir(parents=True)
            rm.mkdir(parents=True)
            (ex / "main").write_bytes(_make_nso("aa" * 16))
            (ex / "sdk").write_bytes(_make_nso("bb" * 16))
            # UE3 package magic (0x9e2a83c1 little-endian)
            (rm / "RefShaderCache-Switch.upk").write_bytes(b"\xc1\x83\x2a\x9e" + b"\x00" * 64)

            prof = d / "games/01008D4007A1E000"
            prof.mkdir(parents=True)
            (prof / "game.tsv").write_text(
                "name\tOutlast\npackage\tv0/aaaaaaaaaaaaaaaa\nmodules\tmain sdk\n"
                "address_space\t39\nheap_mb\t3328\nalias_mb\t256\nstack_mb\t256\nromfs_marker\t-\n",
                encoding="utf-8",
            )

            # Without UE3 LZ4 overlay: Gate 2 flags missing ue3_lz4 tool overlay (and NOT engine caps since repo has them!)
            old_ov = os.environ.pop("PNK_TOOL_FALLBACK_PATH", None)
            try:
                res_no_ov = pf.run_preflight(dump, prof, None, "01008D4007A1E000", repair=False)
                self.assertEqual(res_no_ov["status"], "MISSING_TOOLS")
                missing_items = {m["item"] for m in res_no_ov["gate2"]["missing"]}
                self.assertIn("ue3_lz4", missing_items)
                self.assertNotIn("nvn_defer_pool_bind", missing_items)
                self.assertNotIn("vk_tbuf_copy_bt_wrap", missing_items)

                # With simulated UE3 LZ4 overlay: Gate 2 passes READY!
                ov = d / "overlay"
                (ov / "packer").mkdir(parents=True)
                (ov / "packer/shader_split.py").write_text("# UE3LZ4 support\n", encoding="utf-8")
                os.environ["PNK_TOOL_FALLBACK_PATH"] = str(ov)
                res_with_ov = pf.run_preflight(dump, prof, None, "01008D4007A1E000", repair=False)
                self.assertEqual(res_with_ov["status"], "READY", pf.format_report(res_with_ov))
                self.assertEqual(res_with_ov["gate2"]["missing"], [])
            finally:
                if old_ov is not None:
                    os.environ["PNK_TOOL_FALLBACK_PATH"] = old_ov
                else:
                    os.environ.pop("PNK_TOOL_FALLBACK_PATH", None)

    def test_edge_cases_corrupt_nso_zbic_and_performance(self):
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            dump = d / "dump"
            ex = dump / "exefs"
            rm = dump / "romfs"
            ex.mkdir(parents=True)
            rm.mkdir(parents=True)
            # Corrupt main + ZBIC-flagged subsdk0
            (ex / "main").write_bytes(b"BAD!")
            (ex / "subsdk0").write_bytes(_make_nso("cc" * 16, flags=0x80))
            # Large unknown archive (>1MB) triggers warning, not hard crash
            (rm / "mystery.arc").write_bytes(b"MYST" + b"\x00" * (1_048_600))

            prof = d / "games/0100111122223333"
            prof.mkdir(parents=True)
            (prof / "game.tsv").write_text("name\tEdgeGame\nmodules\tmain\n", encoding="utf-8")

            res = pf.run_preflight(dump, prof, None, "0100111122223333", repair=False)
            self.assertEqual(res["status"], "BLOCKED")
            self.assertTrue(any(i["code"] == "CORRUPT_NSO" for i in res["gate1"]["issues"]))
            self.assertIn("subsdk0", res["gate1"]["exefs"]["zbic_modules"])
            self.assertTrue(any(".arc:4d595354" in w for w in res["gate2"]["warnings"]))
            # Must stay fast (<500 ms even with a 1MB file)
            self.assertLess(res["elapsed_ms"], 500.0)


if __name__ == "__main__":
    unittest.main()
