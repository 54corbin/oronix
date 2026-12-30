#!/usr/bin/env python3
"""Unit tests for janux/test/conformance/ltp_diff.py."""

from __future__ import annotations

import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
LTP_DIFF_PATH = REPO_ROOT / "janux" / "test" / "conformance" / "ltp_diff.py"
MANIFEST_PATH = REPO_ROOT / "janux" / "test" / "conformance" / "ltp.manifest"

_spec = importlib.util.spec_from_file_location("ltp_diff", LTP_DIFF_PATH)
assert _spec is not None and _spec.loader is not None
ltp_diff = importlib.util.module_from_spec(_spec)
sys.modules["ltp_diff"] = ltp_diff
_spec.loader.exec_module(ltp_diff)


class ManifestParsingTests(unittest.TestCase):
    def test_valid_manifest_parsing(self) -> None:
        raw = """
        # Comment line

        openat01   | nofakeroot | pass          |
        openat201  | nofakeroot | xfail:tconf   | janux seccomp fast-returns ENOSYS for openat2
        chmod01    | robind     | pass          | write denied with EROFS
        """
        entries = ltp_diff.parse_manifest(raw, source="test.manifest")
        self.assertEqual(len(entries), 3)
        self.assertEqual(entries[0].case, "openat01")
        self.assertEqual(entries[0].mode, "nofakeroot")
        self.assertEqual(entries[0].expect, "pass")
        self.assertEqual(entries[0].reason, "")
        self.assertEqual(entries[1].expect, "xfail:tconf")
        self.assertIn("ENOSYS", entries[1].reason)
        self.assertEqual(entries[2].mode, "robind")

    def test_rejects_wrong_column_count(self) -> None:
        with self.assertRaisesRegex(ValueError, "4 pipe-separated fields"):
            ltp_diff.parse_manifest("openat01 | nofakeroot | pass")

    def test_rejects_invalid_mode(self) -> None:
        with self.assertRaisesRegex(ValueError, "invalid mode"):
            ltp_diff.parse_manifest("openat01 | bogomode | pass |")

    def test_rejects_xfail_without_reason(self) -> None:
        with self.assertRaisesRegex(ValueError, "requires a non-empty 1-line root-cause"):
            ltp_diff.parse_manifest("openat01 | nofakeroot | xfail:tfail |   ")

    def test_rejects_xfail_sigsys(self) -> None:
        with self.assertRaisesRegex(ValueError, "xfail:sigsys is forbidden"):
            ltp_diff.parse_manifest("openat01 | nofakeroot | xfail:sigsys | never allowed")
        with self.assertRaisesRegex(ValueError, "xfail:sigsys is forbidden"):
            ltp_diff.parse_manifest("openat01 | nofakeroot | xfail:tfail,sigsys | never allowed")

    def test_multi_kind_xfail_parsing_and_validation(self) -> None:
        entries = ltp_diff.parse_manifest(
            "openat201 | nofakeroot | xfail:tfail,tconf | arch-dependent ENOSYS"
        )
        self.assertEqual(len(entries), 1)
        self.assertEqual(entries[0].expect, "xfail:tfail,tconf")
        with self.assertRaisesRegex(ValueError, "empty xfail kind"):
            ltp_diff.parse_manifest("openat201 | nofakeroot | xfail:tfail, | trailing comma")
        with self.assertRaisesRegex(ValueError, "duplicate xfail kind"):
            ltp_diff.parse_manifest("openat201 | nofakeroot | xfail:tfail,tfail | dup")
        with self.assertRaisesRegex(ValueError, "invalid xfail kind"):
            ltp_diff.parse_manifest("openat201 | nofakeroot | xfail:tfail,bogus | bad")

    def test_rejects_duplicate_case_mode(self) -> None:
        raw = (
            "openat01 | nofakeroot | pass |\n"
            "openat01 | nofakeroot | pass |\n"
        )
        with self.assertRaisesRegex(ValueError, "duplicate"):
            ltp_diff.parse_manifest(raw)

    def test_real_repo_manifest_is_valid_and_curated(self) -> None:
        text = MANIFEST_PATH.read_text(encoding="utf-8")
        entries = ltp_diff.parse_manifest(text, source=str(MANIFEST_PATH))
        unique_cases = {e.case for e in entries}
        modes = {e.mode for e in entries}
        self.assertGreaterEqual(len(unique_cases), 60)
        self.assertLessEqual(len(unique_cases), 96)
        self.assertGreaterEqual(len(entries), 90)
        self.assertLessEqual(len(entries), 130)
        self.assertEqual(modes, ltp_diff.VALID_MODES)


class ExitCodeBitmapTests(unittest.TestCase):
    def test_standard_ltp_bitmap(self) -> None:
        self.assertEqual(ltp_diff.classify_exit_code(0), "tpass")
        self.assertEqual(ltp_diff.classify_exit_code(1), "tfail")
        self.assertEqual(ltp_diff.classify_exit_code(2), "tbrok")
        self.assertEqual(ltp_diff.classify_exit_code(32), "tconf")
        # Combined flags: TFAIL beats TBROK & TCONF; TBROK beats TCONF
        self.assertEqual(ltp_diff.classify_exit_code(1 | 32), "tfail")
        self.assertEqual(ltp_diff.classify_exit_code(1 | 2), "tfail")
        self.assertEqual(ltp_diff.classify_exit_code(2 | 32), "tbrok")
        # TCONF + TWARN still classifies as tconf
        self.assertEqual(ltp_diff.classify_exit_code(32 | 4), "tconf")
        # Pure TWARN/TINFO without fail/brok/conf
        self.assertEqual(ltp_diff.classify_exit_code(4), "tpass")
        self.assertEqual(ltp_diff.classify_exit_code(16), "tpass")

    def test_signals_and_harness_errors(self) -> None:
        self.assertEqual(ltp_diff.classify_exit_code(139), "sigsegv")
        self.assertEqual(ltp_diff.classify_exit_code(-11), "sigsegv")
        self.assertEqual(ltp_diff.classify_exit_code(159), "sigsys")
        self.assertEqual(ltp_diff.classify_exit_code(-31), "sigsys")
        self.assertEqual(ltp_diff.classify_exit_code(134), "signal")
        self.assertEqual(ltp_diff.classify_exit_code(-6), "signal")
        self.assertEqual(ltp_diff.classify_exit_code(124), "timeout")
        self.assertEqual(ltp_diff.classify_exit_code(0, timed_out=True), "timeout")
        # Non-LTP exec/shim failure codes 126/127 must NOT decode as LTP TCONF/TPASS
        self.assertEqual(ltp_diff.classify_exit_code(126), "tbrok")
        self.assertEqual(ltp_diff.classify_exit_code(127), "tbrok")


class VerdictMatrixTests(unittest.TestCase):
    def test_standard_pass_and_regression(self) -> None:
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "pass", "tpass", "tpass")
        self.assertEqual(v, "PASS")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "pass", "tpass", "tfail")
        self.assertEqual(v, "REGRESSION")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "pass", "tpass", "tbrok")
        self.assertEqual(v, "REGRESSION")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "pass", "tpass", "tconf")
        self.assertEqual(v, "REGRESSION")

    def test_tconf_auto_skip_env(self) -> None:
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "pass", "tconf", "tconf")
        self.assertEqual(v, "SKIP_ENV")
        v, _ = ltp_diff.evaluate_verdict("overlay", "pass", "tconf", "tconf")
        self.assertEqual(v, "SKIP_ENV")
        # In fakeroot mode, native non-root TCONF + janux TPASS is PASS (unlocked root test)
        v, _ = ltp_diff.evaluate_verdict("fakeroot", "pass", "tconf", "tpass")
        self.assertEqual(v, "PASS")
        # In fakeroot mode, both TCONF -> SKIP_ENV
        v, _ = ltp_diff.evaluate_verdict("fakeroot", "pass", "tconf", "tconf")
        self.assertEqual(v, "SKIP_ENV")
        # Even if native returned TCONF, janux dying with SIGSYS is STILL REGRESSION!
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "pass", "tconf", "sigsys")
        self.assertEqual(v, "REGRESSION")

    def test_sigsegv_vs_sigsys_degradation_guard(self) -> None:
        # Expected SIGSEGV matches EXPECTED_XFAIL
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:sigsegv", "tpass", "sigsegv")
        self.assertEqual(v, "EXPECTED_XFAIL")
        # Degrading from expected SIGSEGV (or any xfail) to SIGSYS MUST be REGRESSION
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:sigsegv", "tpass", "sigsys")
        self.assertEqual(v, "REGRESSION")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail", "tpass", "sigsys")
        self.assertEqual(v, "REGRESSION")
        # Degrading from expected tfail to sigsegv is also REGRESSION
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail", "tpass", "sigsegv")
        self.assertEqual(v, "REGRESSION")
        # Multi-kind xfail matches any listed kind, still rejects unlisted or SIGSYS
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail,tconf", "tpass", "tfail")
        self.assertEqual(v, "EXPECTED_XFAIL")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail,tconf", "tpass", "tconf")
        self.assertEqual(v, "EXPECTED_XFAIL")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail,tconf", "tpass", "tpass")
        self.assertEqual(v, "NEW_PASS")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail,tconf", "tpass", "sigsegv")
        self.assertEqual(v, "REGRESSION")
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail,tconf", "tpass", "sigsys")
        self.assertEqual(v, "REGRESSION")

    def test_new_pass_prompt(self) -> None:
        v, _ = ltp_diff.evaluate_verdict("nofakeroot", "xfail:tfail", "tpass", "tpass")
        self.assertEqual(v, "NEW_PASS")
        v, _ = ltp_diff.evaluate_verdict("fakeroot", "xfail:tbrok", "tconf", "tpass")
        self.assertEqual(v, "NEW_PASS")

    def test_robind_and_roroot_negative_verdicts(self) -> None:
        # Blocked with EROFS and zero host tree mutation -> PASS
        v, _ = ltp_diff.evaluate_verdict(
            "robind", "pass", "tpass", "tbrok", ro_mutated=False, ro_erofs=True
        )
        self.assertEqual(v, "PASS")
        v, _ = ltp_diff.evaluate_verdict(
            "ro-root", "pass", "tpass", "tfail", ro_mutated=False, ro_erofs=True
        )
        self.assertEqual(v, "PASS")
        # Any host RO mutation -> REGRESSION even if EROFS also printed
        v, _ = ltp_diff.evaluate_verdict(
            "robind", "pass", "tpass", "tbrok", ro_mutated=True, ro_erofs=True
        )
        self.assertEqual(v, "REGRESSION")
        # Mutating test returning TPASS on RO mount -> REGRESSION
        v, _ = ltp_diff.evaluate_verdict(
            "ro-root", "pass", "tpass", "tpass", ro_mutated=False, ro_erofs=False
        )
        self.assertEqual(v, "REGRESSION")
        # SIGSYS on RO mount -> REGRESSION
        v, _ = ltp_diff.evaluate_verdict(
            "robind", "pass", "tpass", "sigsys", ro_mutated=False, ro_erofs=False
        )
        self.assertEqual(v, "REGRESSION")


class MarkdownSummaryAndExitTests(unittest.TestCase):
    def _mk_run(self, rc: int, cls: str, out: str = "", err: str = "") -> object:
        return ltp_diff.RunOutput(
            exit_code=rc,
            classification=cls,
            stdout=out,
            stderr=err,
            duration_ms=12,
        )

    def test_tail_lines_truncation(self) -> None:
        text = "\n".join(f"line-{i}" for i in range(1, 51))
        tail = ltp_diff.tail_lines(text, max_lines=20)
        self.assertIn("30 earlier line(s) omitted", tail)
        self.assertNotIn("line-30\n", tail)
        self.assertIn("line-31", tail)
        self.assertIn("line-50", tail)

    def test_summary_expands_only_regression_with_20_line_tail(self) -> None:
        long_nat = "\n".join(f"nat-{i}" for i in range(1, 35))
        long_jx = "\n".join(f"jx-{i}" for i in range(1, 35))
        results = [
            ltp_diff.CaseResult(
                entry=ltp_diff.ManifestEntry("openat01", "nofakeroot", "pass", ""),
                native=self._mk_run(0, "tpass", out="PASS_MARKER_SHOULD_NOT_APPEAR"),
                janux=self._mk_run(0, "tpass", out="PASS_JX_SHOULD_NOT_APPEAR"),
                verdict="PASS",
                detail="janux=tpass",
            ),
            ltp_diff.CaseResult(
                entry=ltp_diff.ManifestEntry("openat201", "nofakeroot", "xfail:tconf", "fast ENOSYS"),
                native=self._mk_run(0, "tpass", out="XFAIL_MARKER_SHOULD_NOT_APPEAR"),
                janux=self._mk_run(32, "tconf", out="XFAIL_JX_SHOULD_NOT_APPEAR"),
                verdict="EXPECTED_XFAIL",
                detail="matched xfail:tconf",
            ),
            ltp_diff.CaseResult(
                entry=ltp_diff.ManifestEntry("renameat201", "overlay", "xfail:tfail", "old bug"),
                native=self._mk_run(0, "tpass"),
                janux=self._mk_run(0, "tpass"),
                verdict="NEW_PASS",
                detail="now passes",
            ),
            ltp_diff.CaseResult(
                entry=ltp_diff.ManifestEntry("linkat01", "nofakeroot", "pass", ""),
                native=self._mk_run(0, "tpass", out=long_nat),
                janux=self._mk_run(159, "sigsys", err=long_jx),
                verdict="REGRESSION",
                detail="janux died with SIGSYS (159)",
            ),
        ]
        md = ltp_diff.format_markdown_summary(
            results, ltp_tag="20260930", arch="x86_64", elapsed_sec=4.2, build_sec=1.0
        )
        self.assertIn("Janux Upstream LTP Conformance (FAIL)", md)
        self.assertIn("PASS=`1`", md)
        self.assertIn("EXPECTED_XFAIL=`1`", md)
        self.assertIn("NEW_PASS=`1`", md)
        self.assertIn("REGRESSION=`1`", md)
        # Non-regression logs MUST NOT be expanded
        self.assertNotIn("PASS_MARKER_SHOULD_NOT_APPEAR", md)
        self.assertNotIn("XFAIL_MARKER_SHOULD_NOT_APPEAR", md)
        # NEW_PASS gets a concise promote bullet
        self.assertIn("NEW_PASS (promote to `pass` in `ltp.manifest`)", md)
        self.assertIn("`renameat201` (`overlay`)", md)
        # REGRESSION expands truncated last 20 lines of native and janux logs
        self.assertIn("### REGRESSION Details", md)
        self.assertIn("14 earlier line(s) omitted", md)
        self.assertNotIn("nat-14\n", md)
        self.assertIn("nat-15", md)
        self.assertIn("nat-34", md)
        self.assertNotIn("jx-14\n", md)
        self.assertIn("jx-15", md)
        self.assertIn("jx-34", md)

    def test_snapshot_tree_detects_mutation(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            ltp_diff.seed_ro_fixture(root)
            s1 = ltp_diff.snapshot_tree(root)
            s2 = ltp_diff.snapshot_tree(root)
            self.assertEqual(s1, s2)
            (root / "intruder.txt").write_text("oops", encoding="utf-8")
            s3 = ltp_diff.snapshot_tree(root)
            self.assertNotEqual(s1, s3)

    def test_main_returns_nonzero_on_regression_and_zero_on_new_pass(self) -> None:
        import contextlib
        import io
        from unittest import mock

        with tempfile.TemporaryDirectory() as td:
            tdp = Path(td)
            fake_janux = tdp / "janux"
            fake_janux.write_text("#!/bin/sh\n", encoding="utf-8")
            fake_janux.chmod(0o755)
            fake_manifest = tdp / "ltp.manifest"
            fake_manifest.write_text(
                "openat01 | nofakeroot | pass |\n"
                "openat201 | nofakeroot | xfail:tconf | fast ENOSYS\n",
                encoding="utf-8",
            )
            fake_shim = tdp / "ovl_shim.c"
            fake_shim.write_text("int main(void){return 0;}\n", encoding="utf-8")
            summary_file = tdp / "summary.md"

            def run_with_verdicts(verdicts: list[str], extra_args: list[str] | None = None) -> tuple[int, str]:
                it = iter(verdicts)

                def fake_exec(entry, **_kw):
                    v = next(it)
                    rc = 159 if v == "REGRESSION" else 0
                    cls = "sigsys" if v == "REGRESSION" else "tpass"
                    return ltp_diff.CaseResult(
                        entry=entry,
                        native=self._mk_run(0, "tpass"),
                        janux=self._mk_run(rc, cls),
                        verdict=v,
                        detail=v,
                    )

                argv = [
                    "--repo-root", str(tdp),
                    "--janux-bin", str(fake_janux),
                    "--manifest", str(fake_manifest),
                    "--ovl-shim-src", str(fake_shim),
                ] + (extra_args or [])
                buf = io.StringIO()
                with mock.patch.object(
                    ltp_diff, "ensure_ltp_binaries", return_value=(tdp, 0.1)
                ), mock.patch.object(
                    ltp_diff, "execute_case", side_effect=fake_exec
                ), mock.patch.dict(
                    "os.environ", {"GITHUB_STEP_SUMMARY": str(summary_file)}
                ), contextlib.redirect_stdout(buf):
                    rc = ltp_diff.main(argv)
                return rc, buf.getvalue()

            rc, out = run_with_verdicts(["PASS", "EXPECTED_XFAIL"])
            self.assertEqual(rc, 0)
            self.assertIn("Janux Upstream LTP Conformance (PASS)", out)

            rc, out = run_with_verdicts(["PASS", "NEW_PASS"])
            self.assertEqual(rc, 0)
            self.assertIn("NEW_PASS (promote to `pass` in `ltp.manifest`)", out)

            rc, _ = run_with_verdicts(["PASS", "NEW_PASS"], ["--strict-new-pass"])
            self.assertEqual(rc, 1)

            rc, _ = run_with_verdicts(["PASS", "REGRESSION"])
            self.assertEqual(rc, 1)
            self.assertIn("REGRESSION Details", summary_file.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
