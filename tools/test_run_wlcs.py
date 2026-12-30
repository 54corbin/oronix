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


class TestExpectationsAndFilter(unittest.TestCase):
    def test_parse_sections_and_gtest_filter(self):
        text = """
        # Header comment
        [suites]
        *
        -*LayerSurface* # unsupported
        -*WlShell*

        [known-xfail]
        # wl_pointer.c:208 - clamp off by 1/256
        PointerConstraints.confined_pointer_movement_is_constrained
        BadBufferTest.test_truncated_shm_file @wlcs>=1.8 # upstream 1.8 quirk

        [flake-quarantine]
        # temporarily empty in production, tested here
        FlakySuite.flaky_*
        """
        exp = run_wlcs.parse_expectations(text)
        self.assertEqual(exp.suites, ("*", "-*LayerSurface*", "-*WlShell*"))
        self.assertEqual(
            run_wlcs.build_gtest_filter(exp.suites),
            "*-*LayerSurface*:*WlShell*",
        )
        self.assertEqual(len(exp.known_xfail), 2)
        self.assertIsNone(exp.known_xfail[0].version_op)
        self.assertEqual(exp.known_xfail[1].version_op, ">=")
        self.assertEqual(exp.known_xfail[1].version_val, (1, 8))
        self.assertEqual(len(exp.flake_quarantine), 1)

    def test_invalid_section_raises(self):
        with self.assertRaises(ValueError):
            run_wlcs.parse_expectations("[unknown]\nFoo.bar\n")


class TestEvaluationThreeStateGate(unittest.TestCase):
    def test_pass_and_known_xfail_and_skip_and_version_compat(self):
        exp = run_wlcs.parse_expectations(
            """
            [suites]
            *
            [known-xfail]
            # real compositor gap
            SuiteA.known_gap
            # wildcard gap
            SuiteB.param_*
            # only present in wlcs 1.8+, absent in 1.6.1 -> must NOT XPASS on 1.6.1
            SuiteC.only_in_1_8_not_executed
            # version-scoped rule active only on >=1.8
            SuiteA.ver_gated @wlcs>=1.8
            [flake-quarantine]
            """
        )
        report = _make_report(
            {
                "SuiteA": [
                    _tc_pass("passes_cleanly"),
                    _tc_fail("known_gap", "assertion failed"),
                    _tc_pass("ver_gated"),  # PASSES on 1.6.1 -> must NOT XPASS!
                    _tc_wlcs_skip("missing_ext"),
                    {"name": "notrun_case", "status": "NOTRUN", "result": "SUPPRESSED"},
                    {"name": "DISABLED_old", "status": "RUN", "result": "COMPLETED"},
                ],
                "SuiteB": [
                    _tc_fail("param_0", "fail 0"),
                    _tc_fail("param_1", "fail 1"),
                ],
            }
        )
        res = run_wlcs.evaluate_report(report, exp, wlcs_ver=(1, 6, 1), elapsed_secs=2.5)
        self.assertTrue(res.ok)
        self.assertEqual(res.passed, 2)
        self.assertEqual(res.xfail, 3)
        self.assertEqual(res.skipped, 3)
        self.assertEqual(res.regressed, ())
        self.assertEqual(res.xpass, ())

        # Same ver_gated passing on 1.8.1 SHOULD trigger XPASS.
        res_18 = run_wlcs.evaluate_report(report, exp, wlcs_ver=(1, 8, 1), elapsed_secs=2.5)
        self.assertFalse(res_18.ok)
        self.assertEqual(res_18.xpass, ("SuiteA.ver_gated",))

    def test_ndebug_modifier_and_binary_detection(self):
        exp = run_wlcs.parse_expectations(
            """
            [suites]
            *
            [known-xfail]
            BadBufferTest.test_truncated_shm_file @wlcs-ndebug
            XdgSurfaceStableTest.gets_configure_event @wlcs<1.7
            [flake-quarantine]
            """
        )
        self.assertTrue(exp.known_xfail[0].require_ndebug)
        self.assertIsNone(exp.known_xfail[0].version_op)
        self.assertFalse(exp.known_xfail[1].require_ndebug)
        self.assertEqual(exp.known_xfail[1].version_op, "<")
        self.assertEqual(exp.known_xfail[1].version_val, (1, 7))

        # Ubuntu 24.04 wlcs 1.6.1 (non-NDEBUG): BadBuffer passes, gets_configure_event fails -> OK!
        ubuntu_rep = _make_report(
            {
                "BadBufferTest": [_tc_pass("test_truncated_shm_file")],
                "XdgSurfaceStableTest": [_tc_fail("gets_configure_event", "missing commit")],
            }
        )
        res_u = run_wlcs.evaluate_report(
            ubuntu_rep, exp, wlcs_ver=(1, 6, 1), elapsed_secs=0.5, wlcs_ndebug=False
        )
        self.assertTrue(res_u.ok)
        self.assertEqual(res_u.passed, 1)
        self.assertEqual(res_u.xfail, 1)

        # NixOS wlcs 1.8.1 (-DNDEBUG): BadBuffer fails, gets_configure_event passes -> OK!
        nix_rep = _make_report(
            {
                "BadBufferTest": [_tc_fail("test_truncated_shm_file", "no SIGBUS")],
                "XdgSurfaceStableTest": [_tc_pass("gets_configure_event")],
            }
        )
        res_n = run_wlcs.evaluate_report(
            nix_rep, exp, wlcs_ver=(1, 8, 1), elapsed_secs=0.5, wlcs_ndebug=True
        )
        self.assertTrue(res_n.ok)
        self.assertEqual(res_n.passed, 1)
        self.assertEqual(res_n.xfail, 1)

        # Non-NDEBUG build where BadBuffer regresses MUST fail gate.
        res_bad = run_wlcs.evaluate_report(
            nix_rep, exp, wlcs_ver=(1, 8, 1), elapsed_secs=0.5, wlcs_ndebug=False
        )
        self.assertFalse(res_bad.ok)
        self.assertEqual(len(res_bad.regressed), 1)
        self.assertEqual(res_bad.regressed[0].name, "BadBufferTest.test_truncated_shm_file")

        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            script = tmp / "fake.sh"
            script.write_bytes(b"#!/bin/sh\necho test_truncated_shm_file\n")
            self.assertFalse(run_wlcs.detect_wlcs_ndebug(script))

            elf_assert = tmp / "wlcs_ubuntu"
            elf_assert.write_bytes(b"\x7fELF...test_truncated_shm_file...ftruncate(fd, 12) == 0...")
            self.assertFalse(run_wlcs.detect_wlcs_ndebug(elf_assert))

            elf_ndebug = tmp / "wlcs_nixos"
            elf_ndebug.write_bytes(b"\x7fELF...test_truncated_shm_file...no assert here...")
            self.assertTrue(run_wlcs.detect_wlcs_ndebug(elf_ndebug))

    def test_regressed_truncates_assertion_to_12_lines(self):
        exp = run_wlcs.parse_expectations("[suites]\n*\n[known-xfail]\n[flake-quarantine]\n")
        long_msg = "\n".join(f"line-{i}" for i in range(1, 25))
        report = _make_report({"SuiteR": [_tc_fail("boom", long_msg)]})
        res = run_wlcs.evaluate_report(report, exp, elapsed_secs=0.5)
        self.assertFalse(res.ok)
        self.assertEqual(len(res.regressed), 1)
        detail = res.regressed[0]
        self.assertEqual(detail.name, "SuiteR.boom")
        self.assertEqual(len(detail.lines), 12)
        self.assertTrue(detail.truncated)
        self.assertEqual(detail.lines[0], "line-1")
        self.assertEqual(detail.lines[-1], "line-12")
        txt = run_wlcs.format_failure_report(res, Path("app/test/wlcs/expectations.txt"))
        self.assertIn("truncated to 12 lines", txt)
        self.assertNotIn("line-13", txt)

    def test_xpass_fails_gate_and_prompts_tightening(self):
        exp = run_wlcs.parse_expectations(
            "[suites]\n*\n[known-xfail]\nSuiteX.fixed_bug\n[flake-quarantine]\n"
        )
        report = _make_report({"SuiteX": [_tc_pass("fixed_bug")]})
        res = run_wlcs.evaluate_report(report, exp, elapsed_secs=0.2)
        self.assertFalse(res.ok)
        self.assertEqual(res.xpass, ("SuiteX.fixed_bug",))
        txt = run_wlcs.format_failure_report(res, Path("app/test/wlcs/expectations.txt"))
        self.assertIn("[XPASS] SuiteX.fixed_bug", txt)
        self.assertIn("remove fixed entries", txt)

    def test_flake_quarantine_does_not_fail_gate(self):
        exp = run_wlcs.parse_expectations(
            "[suites]\n*\n[known-xfail]\n[flake-quarantine]\nFlaky.timing_race\nFlaky.now_passes\n"
        )
        report = _make_report(
            {
                "Flaky": [
                    _tc_fail("timing_race", "timeout"),
                    _tc_pass("now_passes"),
                ]
            }
        )
        res = run_wlcs.evaluate_report(report, exp, elapsed_secs=0.4)
        self.assertTrue(res.ok)
        self.assertEqual(res.passed, 1)
        self.assertEqual(res.quarantined, ("Flaky.timing_race",))

    def test_summary_at_most_15_lines_and_step_summary(self):
        exp = run_wlcs.parse_expectations("[suites]\n*\n[known-xfail]\n[flake-quarantine]\n")
        report = _make_report({"S": [_tc_pass("ok")]})
        res = run_wlcs.evaluate_report(report, exp, wlcs_ver=(1, 6, 1), elapsed_secs=1.23)
        lines = run_wlcs.format_summary_lines(
            res, (1, 6, 1), Path("build/wlcs-report.json"), Path("build/wlcs-raw.log")
        )
        self.assertLessEqual(len(lines), 15)
        self.assertIn("PASS", lines[0])
        self.assertIn("1.6.1", lines[0])

        with tempfile.TemporaryDirectory() as td:
            summary_file = Path(td) / "summary.md"
            run_wlcs.write_step_summary(lines, env={"GITHUB_STEP_SUMMARY": str(summary_file)})
            written = summary_file.read_text(encoding="utf-8").splitlines()
            self.assertEqual(written, lines)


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

    def test_cli_end_to_end_fake_wlcs_and_raw_log_redirect(self):
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            plugin = tmp / "libwlcs_oronix.so"
            plugin.write_bytes(b"fake-so")
            exp_file = tmp / "expectations.txt"
            exp_file.write_text(
                "[suites]\n*\n-*Layer*\n[known-xfail]\n# expected gap\nS.known\n[flake-quarantine]\n",
                encoding="utf-8",
            )
            report_file = tmp / "report.json"
            raw_log = tmp / "raw.log"
            summary_file = tmp / "step_summary.md"

            fake_wlcs = self._make_exec(
                tmp / "fake_wlcs",
                f"""#!{sys.executable}
import json, sys
out_path = None
for a in sys.argv[1:]:
    if a.startswith("--gtest_output=json:"):
        out_path = a.split(":", 1)[1]
print("RAW_STDOUT_NOISE_SHOULD_GO_TO_LOG")
print("RAW_STDERR_NOISE_SHOULD_GO_TO_LOG", file=sys.stderr)
data = {{
    "time": "0.1s",
    "testsuites": [
        {{
            "name": "S",
            "testsuite": [
                {{"name": "ok", "status": "RUN", "result": "COMPLETED"}},
                {{"name": "known", "status": "RUN", "result": "COMPLETED", "failures": [{{"failure": "expected"}}]}},
                {{"name": "skip_me", "status": "RUN", "result": "COMPLETED", "wlcs-skip-test": "missing", "failures": [{{"failure": "missing"}}]}}
            ]
        }}
    ]
}}
with open(out_path, "w", encoding="utf-8") as fh:
    json.dump(data, fh)
sys.exit(1)
""",
            )

            old_bin = os.environ.get("WLCS_BIN")
            old_ver = os.environ.get("WLCS_VERSION")
            old_sum = os.environ.get("GITHUB_STEP_SUMMARY")
            try:
                os.environ["WLCS_BIN"] = str(fake_wlcs)
                os.environ["WLCS_VERSION"] = "1.6.1"
                os.environ["GITHUB_STEP_SUMMARY"] = str(summary_file)
                out, err = io.StringIO(), io.StringIO()
                with redirect_stdout(out), redirect_stderr(err):
                    rc = run_wlcs.main(
                        [
                            "--plugin",
                            str(plugin),
                            "--expectations",
                            str(exp_file),
                            "--report",
                            str(report_file),
                            "--raw-log",
                            str(raw_log),
                        ]
                    )
                self.assertEqual(rc, 0, msg=err.getvalue())
                stdout_lines = out.getvalue().splitlines()
                self.assertLessEqual(len(stdout_lines), 15)
                self.assertNotIn("RAW_STDOUT_NOISE", out.getvalue())
                self.assertNotIn("RAW_STDERR_NOISE", err.getvalue())
                raw_text = raw_log.read_text(encoding="utf-8")
                self.assertIn("RAW_STDOUT_NOISE_SHOULD_GO_TO_LOG", raw_text)
                self.assertIn("RAW_STDERR_NOISE_SHOULD_GO_TO_LOG", raw_text)
                self.assertIn("WLCS Conformance Gate: PASS (wlcs 1.6.1)", summary_file.read_text(encoding="utf-8"))
            finally:
                for k, v in (
                    ("WLCS_BIN", old_bin),
                    ("WLCS_VERSION", old_ver),
                    ("GITHUB_STEP_SUMMARY", old_sum),
                ):
                    if v is None:
                        os.environ.pop(k, None)
                    else:
                        os.environ[k] = v


if __name__ == "__main__":
    unittest.main()
