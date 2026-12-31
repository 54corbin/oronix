#!/usr/bin/env python3
"""Unit tests for tools/run-wlcs.py (zero third-party dependencies)."""

from __future__ import annotations

import importlib.machinery
import importlib.util
import io
import json
import os
import stat
import sys
import tempfile
import unittest
from unittest import mock
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RUNNER_PATH = ROOT / "tools" / "run-wlcs.py"


def _load_runner():
    loader = importlib.machinery.SourceFileLoader("run_wlcs", str(RUNNER_PATH))
    spec = importlib.util.spec_from_loader("run_wlcs", loader)
    assert spec is not None
    mod = importlib.util.module_from_spec(spec)
    sys.modules["run_wlcs"] = mod
    loader.exec_module(mod)
    return mod


run_wlcs = _load_runner()


def _make_report(suites: dict[str, list[dict]], elapsed: str = "1.25s") -> dict:
    return {
        "tests": sum(len(cases) for cases in suites.values()),
        "failures": sum(bool(c.get("failures")) for cases in suites.values() for c in cases),
        "time": elapsed,
        "testsuites": [
            {"name": sname, "testsuite": cases} for sname, cases in suites.items()
        ],
    }


def _tc_pass(name: str) -> dict:
    return {"name": name, "status": "RUN", "result": "COMPLETED", "time": "0.001s"}


def _tc_fail(name: str, msg: str) -> dict:
    return {
        "name": name,
        "status": "RUN",
        "result": "COMPLETED",
        "time": "0.001s",
        "failures": [{"failure": msg, "type": ""}],
    }


def _tc_wlcs_skip(name: str, reason: str = "Missing extension: wl_shell>= 1") -> dict:
    return {
        "name": name,
        "status": "RUN",
        "result": "COMPLETED",
        "time": "0s",
        "wlcs-skip-test": reason,
        "failures": [{"failure": reason, "type": ""}],
    }


SAMPLE = """[wlcs]
version = 1.8.1
suites =
    S.*
    -S.excluded
[failures]
XDG = test.cpp:33 expected <ptr> got error 3
[cases]
S.visible = PASS
S.region/ = SKIP XDG PASS
"""


class TestReviewedBaseline(unittest.TestCase):
    def setUp(self):
        self.baseline = run_wlcs.parse_expectations(SAMPLE)
        self.cases = [
            _tc_pass("visible"),
            _tc_wlcs_skip("region/0"),
            _tc_fail("region/1", "/tmp/src/test.cpp:33\n expected 0x12345678   got error 3"),
            _tc_pass("region/2"),
        ]

    def compare(self):
        report = _make_report({"S": self.cases})
        return run_wlcs.compare_results(run_wlcs.parse_report(report), self.baseline)

    def test_production_inventory(self):
        text = (ROOT / "app/test/wlcs/expectations.txt").read_text(encoding="utf-8")
        baseline = run_wlcs.parse_expectations(text)
        self.assertEqual(baseline.version, "1.8.1")
        self.assertEqual(len(baseline.cases), 737)
        self.assertEqual(baseline.cases["BadBufferTest.test_truncated_shm_file"], "PASS")
        self.assertEqual(set(baseline.signatures), set(baseline.cases.values()) - {"PASS", "SKIP"})
        self.assertEqual({name.split(".")[0] + ".*" for name in baseline.cases},
                         set(baseline.suites))

    def test_exact_names_and_signatures_independent_of_order(self):
        self.assertEqual(run_wlcs.build_gtest_filter(self.baseline.suites), "S.*-S.excluded")
        self.cases.reverse()
        diff = self.compare()
        self.assertEqual((diff.passed, diff.failed, diff.skipped), (2, 1, 1))
        self.assertEqual(diff.regressions, [])
        self.assertEqual(diff.improvements, [])

    def test_malformed_expectations(self):
        for extra in ("S.region/1 = PASS", "S.extra = TYPO", "S.extra = PASS SKIP", "[other]"):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                run_wlcs.parse_expectations(SAMPLE + extra)

    def test_unchanged_counts_do_not_mask_new_failure(self):
        self.cases[0] = _tc_fail("visible", self.cases[2]["failures"][0]["failure"])
        self.cases[2] = _tc_pass("region/1")
        diff = self.compare()
        self.assertEqual(len(diff.regressions), 1)
        self.assertIn("S.visible: PASS -> FAIL", diff.regressions[0])
        self.assertEqual(diff.improvements, ["S.region/1: XDG -> PASS"])

    def test_changed_reason_or_additional_assertion_fails(self):
        self.cases[2] = _tc_fail("region/1", "test.cpp:33 expected <ptr> got error 4")
        self.assertIn("got error 4", self.compare().regressions[0])
        self.cases[2]["failures"] = [{"failure": "test.cpp:33 expected <ptr> got error 3"},
                                      {"failure": "another failure"}]
        self.assertIn("another failure", self.compare().regressions[0])

    def test_recovered_cases_are_improvements(self):
        self.cases[1:3] = [_tc_pass("region/0"), _tc_pass("region/1")]
        diff = self.compare()
        self.assertEqual(diff.regressions, [])
        self.assertEqual(len(diff.improvements), 2)

    def test_lost_coverage_and_replacement_are_visible(self):
        self.cases[0] = _tc_wlcs_skip("visible")
        self.cases[2] = {"name": "region/1", "status": "NOTRUN", "result": "SUPPRESSED"}
        self.cases[3] = _tc_pass("renamed")
        self.assertEqual(self.compare().regressions, [
            "S.visible: PASS -> SKIP", "S.region/1: XDG -> SKIP",
            "S.region/2: PASS -> MISSING", "S.renamed: unreviewed case -> PASS",
        ])

    def test_invalid_reports(self):
        valid = _make_report({"S": self.cases})
        for report in (
            _make_report({}), _make_report({"S": self.cases * 2}),
            dict(valid, tests=5), dict(valid, failures=1), dict(valid, errors=1),
            _make_report({"S": [dict(_tc_pass("bad"), result="INCOMPLETE")]}),
        ):
            with self.subTest(report=report), self.assertRaises(ValueError):
                run_wlcs.parse_report(report)


class TestDiscoveryAndEndToEndCLI(unittest.TestCase):
    def _make_exec(self, path: Path, content: str = "#!/bin/sh\nexit 0\n") -> Path:
        path.write_text(content, encoding="utf-8")
        path.chmod(path.stat().st_mode | stat.S_IXUSR)
        return path

    def test_discovery_precedence_and_missing_binary(self):
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            b_env = self._make_exec(tmp / "env_wlcs")
            b_path = self._make_exec(tmp / "path_wlcs")
            b_pkg = self._make_exec(tmp / "pkg_wlcs")
            b_fb = self._make_exec(tmp / "fb_wlcs")

            # 1. WLCS_BIN wins
            self.assertEqual(
                run_wlcs.discover_wlcs_binary(
                    env={"WLCS_BIN": str(b_env)},
                    which_fn=lambda _: str(b_path),
                    pkg_config_fn=lambda *_: str(b_pkg),
                    fallback_paths=(b_fb,),
                ),
                b_env,
            )
            # 2. PATH wins over pkg-config & fallback
            self.assertEqual(
                run_wlcs.discover_wlcs_binary(
                    env={},
                    which_fn=lambda _: str(b_path),
                    pkg_config_fn=lambda *_: str(b_pkg),
                    fallback_paths=(b_fb,),
                ),
                b_path,
            )
            # 3. pkg-config wins over fallback
            self.assertEqual(
                run_wlcs.discover_wlcs_binary(
                    env={},
                    which_fn=lambda _: None,
                    pkg_config_fn=lambda *_: str(b_pkg),
                    fallback_paths=(b_fb,),
                ),
                b_pkg,
            )
            # 4. fallback used when others missing
            self.assertEqual(
                run_wlcs.discover_wlcs_binary(
                    env={},
                    which_fn=lambda _: None,
                    pkg_config_fn=lambda *_: None,
                    fallback_paths=(b_fb,),
                ),
                b_fb,
            )
            # 5. missing everywhere -> None
            self.assertIsNone(
                run_wlcs.discover_wlcs_binary(
                    env={},
                    which_fn=lambda _: None,
                    pkg_config_fn=lambda *_: None,
                    fallback_paths=(tmp / "nope",),
                )
            )

    def test_cli_missing_wlcs_binary_returns_error(self):
        old_env = os.environ.get("WLCS_BIN")
        try:
            os.environ["WLCS_BIN"] = "/nonexistent/path/to/wlcs"
            err = io.StringIO()
            with redirect_stderr(err):
                rc = run_wlcs.main(["--plugin", "p.so", "--expectations", "e.txt"])
            self.assertEqual(rc, 2)
            self.assertIn("WLCS_BIN", err.getvalue())
        finally:
            if old_env is None:
                os.environ.pop("WLCS_BIN", None)
            else:
                os.environ["WLCS_BIN"] = old_env

    def test_unrelated_install_does_not_supply_version(self):
        with mock.patch.object(run_wlcs, "_query_pkg_config_variable", return_value="/usr/wlcs"), \
                mock.patch.dict(os.environ, WLCS_VERSION=""):
            self.assertEqual(run_wlcs.detect_wlcs_version(Path("/tmp/other/wlcs")), "unknown")

    def invoke(self, tmp, report, rc, version="1.8.1", timeout=5):
        plugin = tmp / "plugin.so"
        plugin.touch()
        baseline = tmp / "expectations.txt"
        baseline.write_text(SAMPLE)
        path = tmp / "report.json"
        path.write_text(json.dumps(_make_report({"S": [_tc_pass("visible")]})))
        fake = self._make_exec(tmp / "wlcs", f"""#!{sys.executable}
import pathlib, sys
assert '--gtest_filter=S.*-S.excluded' in sys.argv
print("raw output", file=sys.stderr)
path = pathlib.Path(sys.argv[-1].split(":", 1)[1])
report = {report!r}
if report is not None:
    path.write_text(report)
sys.exit({rc})
""")
        out, err = io.StringIO(), io.StringIO()
        with mock.patch.dict(os.environ, WLCS_BIN=str(fake), WLCS_VERSION=version,
                             GITHUB_STEP_SUMMARY=str(tmp / "summary.md")), \
                redirect_stdout(out), redirect_stderr(err):
            code = run_wlcs.main([
                "--plugin", str(plugin), "--expectations", str(baseline),
                "--report", str(path), "--raw-log", str(tmp / "raw.log"),
                "--timeout", str(timeout),
            ])
        return code, out.getvalue(), err.getvalue()

    def test_cli_compares_real_exit_status_and_preserves_raw_results(self):
        cases = [_tc_pass("visible"), _tc_wlcs_skip("region/0"),
                 _tc_fail("region/1", "test.cpp:33 expected 0xabcdef got error 3"),
                 _tc_pass("region/2")]
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            report = json.dumps(_make_report({"S": cases}))
            code, out, err = self.invoke(tmp, report, 1)
            self.assertEqual(code, 0, err)
            self.assertIn("regression check: PASS", out)
            self.assertIn("Failed | 1", out)
            self.assertNotIn("raw output", out)
            self.assertIn("raw output", (tmp / "raw.log").read_text())
            self.assertEqual((tmp / "report.json").read_text(), report)
            self.assertEqual((tmp / "summary.md").read_text(), out)
            self.assertEqual(self.invoke(tmp, report, 0)[0], 2)
            cases[2] = _tc_pass("region/1")
            recovered = json.dumps(_make_report({"S": cases}))
            code, out, err = self.invoke(tmp, recovered, 0)
            self.assertEqual(code, 0, err)
            self.assertIn("[IMPROVED]", out)
            cases[0] = _tc_wlcs_skip("visible")
            code, out, err = self.invoke(tmp, json.dumps(_make_report({"S": cases})), 0)
            self.assertEqual(code, 1)
            self.assertIn("regression check: FAIL", out)
            self.assertIn("S.visible: PASS -> SKIP", err)

    def test_cli_rejects_bad_version_timeout_missing_invalid_or_inconsistent_results(self):
        report = json.dumps(_make_report({"S": [_tc_pass("visible")]}))
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            for args in ((report, 0, "1.6.1"), (report, 0, "1.8.1", 0),
                         (None, 1), ("invalid", 1), (report, 2), (report, 1)):
                with self.subTest(args=args):
                    code, out, err = self.invoke(tmp, *args)
                    self.assertEqual(code, 2)
                    self.assertNotIn("regression check: PASS", out)
                    self.assertIn("WLCS error", err)


if __name__ == "__main__":
    unittest.main()
