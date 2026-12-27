#!/usr/bin/env python3
"""Canonical WLCS conformance runner and 3-state gate for Oronix libwlbridge.so.

Zero third-party dependencies (Python 3 stdlib only).
Discovers wlcs binary, applies [suites] / [known-xfail] / [flake-quarantine]
from app/test/wlcs/expectations.txt, redirects raw output to build/wlcs-raw.log,
parses GTest JSON output, enforces strict REGRESSED==0 & XPASS==0 gating, and
emits a <=15-line structured summary to stdout and $GITHUB_STEP_SUMMARY.
"""

from __future__ import annotations

import argparse
import dataclasses
import fnmatch
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Iterable, Sequence

DEFAULT_PLUGIN = Path("build/host/libwlcs_oronix.so")
DEFAULT_EXPECTATIONS = Path("app/test/wlcs/expectations.txt")
DEFAULT_REPORT = Path("build/wlcs-report.json")
DEFAULT_RAW_LOG = Path("build/wlcs-raw.log")
DEFAULT_TIMEOUT_SECS = 180
MAX_FAILURE_LINES = 12
MAX_SUMMARY_LINES = 15

VERSION_CONSTRAINT_RE = re.compile(r"^@wlcs(==|!=|>=|<=|>|<)([0-9]+(?:\.[0-9]+)*)$")
VERSION_NUM_RE = re.compile(r"([0-9]+(?:\.[0-9]+)+)")


@dataclasses.dataclass(frozen=True)
class ExpectationRule:
    pattern: str
    section: str
    line_no: int
    version_op: str | None = None
    version_val: tuple[int, ...] | None = None
    require_ndebug: bool = False

    def applies_to_version(self, wlcs_ver: tuple[int, ...] | None) -> bool:
        if self.version_op is None or self.version_val is None:
            return True
        if wlcs_ver is None:
            return True
        n = max(len(wlcs_ver), len(self.version_val))
        lhs = wlcs_ver + (0,) * (n - len(wlcs_ver))
        rhs = self.version_val + (0,) * (n - len(self.version_val))
        if self.version_op == "==":
            return lhs == rhs
        if self.version_op == "!=":
            return lhs != rhs
        if self.version_op == ">=":
            return lhs >= rhs
        if self.version_op == "<=":
            return lhs <= rhs
        if self.version_op == ">":
            return lhs > rhs
        if self.version_op == "<":
            return lhs < rhs
        return True

    def matches(
        self,
        full_name: str,
        wlcs_ver: tuple[int, ...] | None,
        wlcs_ndebug: bool = False,
    ) -> bool:
        if self.require_ndebug and not wlcs_ndebug:
            return False
        if not self.applies_to_version(wlcs_ver):
            return False
        if any(ch in self.pattern for ch in "*?["):
            return fnmatch.fnmatchcase(full_name, self.pattern)
        return full_name == self.pattern


@dataclasses.dataclass(frozen=True)
class Expectations:
    suites: tuple[str, ...]
    known_xfail: tuple[ExpectationRule, ...]
    flake_quarantine: tuple[ExpectationRule, ...]


@dataclasses.dataclass(frozen=True)
class TestFailureDetail:
    name: str
    lines: tuple[str, ...]
    truncated: bool


@dataclasses.dataclass(frozen=True)
class EvaluationResult:
    passed: int
    xfail: int
    skipped: int
    quarantined: tuple[str, ...]
    regressed: tuple[TestFailureDetail, ...]
    xpass: tuple[str, ...]
    elapsed_secs: float
    total_reported: int

    @property
    def ok(self) -> bool:
        return len(self.regressed) == 0 and len(self.xpass) == 0


def parse_version_tuple(raw: str | None) -> tuple[int, ...] | None:
    if not raw:
        return None
    m = VERSION_NUM_RE.search(raw)
    if not m:
        return None
    return tuple(int(part) for part in m.group(1).split("."))


def format_version(ver: tuple[int, ...] | None) -> str:
    if not ver:
        return "unknown"
    return ".".join(str(p) for p in ver)


def parse_expectations(text: str) -> Expectations:
    suites: list[str] = []
    known_xfail: list[ExpectationRule] = []
    flake_quarantine: list[ExpectationRule] = []
    section: str | None = None

    for line_no, raw_line in enumerate(text.splitlines(), 1):
        code = raw_line.split("#", 1)[0].strip()
        if not code:
            continue
        if code.startswith("[") and code.endswith("]"):
            sec = code[1:-1].strip().lower()
            if sec not in ("suites", "known-xfail", "flake-quarantine"):
                raise ValueError(
                    f"expectations.txt:{line_no}: unknown section [{sec}]"
                )
            section = sec
            continue
        if section is None:
            raise ValueError(
                f"expectations.txt:{line_no}: entry outside section header: {code}"
            )
        if section == "suites":
            suites.append(code)
            continue

        tokens = code.split()
        pattern = tokens[0]
        ver_op: str | None = None
        ver_val: tuple[int, ...] | None = None
        require_ndebug = False
        for mod in tokens[1:]:
            if mod == "@wlcs-ndebug":
                require_ndebug = True
                continue
            m = VERSION_CONSTRAINT_RE.match(mod)
            if m and ver_op is None:
                ver_op = m.group(1)
                ver_val = tuple(int(p) for p in m.group(2).split("."))
                continue
            raise ValueError(
                f"expectations.txt:{line_no}: invalid modifier '{mod}' "
                "(expected @wlcs<op><ver> or @wlcs-ndebug)"
            )

        rule = ExpectationRule(
            pattern=pattern,
            section=section,
            line_no=line_no,
            version_op=ver_op,
            version_val=ver_val,
            require_ndebug=require_ndebug,
        )
        if section == "known-xfail":
            known_xfail.append(rule)
        else:
            flake_quarantine.append(rule)

    return Expectations(
        suites=tuple(suites),
        known_xfail=tuple(known_xfail),
        flake_quarantine=tuple(flake_quarantine),
    )


def build_gtest_filter(suite_entries: Sequence[str]) -> str:
    positives: list[str] = []
    negatives: list[str] = []
    for raw in suite_entries:
        entry = raw.strip()
        if not entry:
            continue
        if entry.startswith("-"):
            pat = entry[1:].strip()
            if pat:
                negatives.append(pat)
        else:
            positives.append(entry)
    pos_part = ":".join(positives) if positives else "*"
    if negatives:
        return f"{pos_part}-{':'.join(negatives)}"
    return pos_part


def _is_executable_file(path: Path) -> bool:
    return path.is_file() and os.access(path, os.X_OK)


def discover_wlcs_binary(
    env: dict[str, str] | None = None,
    which_fn=shutil.which,
    pkg_config_fn=None,
    fallback_paths: Sequence[Path] = (Path("/usr/libexec/wlcs/wlcs"),),
) -> Path | None:
    env_map = os.environ if env is None else env
    env_bin = env_map.get("WLCS_BIN", "").strip()
    if env_bin:
        cand = Path(env_bin)
        return cand if _is_executable_file(cand) else None

    found = which_fn("wlcs")
    if found:
        cand = Path(found)
        if _is_executable_file(cand):
            return cand

    if pkg_config_fn is None:
        pkg_config_fn = _query_pkg_config_variable
    runner = pkg_config_fn("wlcs", "test_runner")
    if runner:
        cand = Path(runner)
        if _is_executable_file(cand):
            return cand

    for fb in fallback_paths:
        if _is_executable_file(fb):
            return fb

    return None


def _query_pkg_config_variable(pkg: str, var: str) -> str | None:
    try:
        proc = subprocess.run(
            ["pkg-config", f"--variable={var}", pkg],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
    except OSError:
        return None
    if proc.returncode != 0:
        return None
    val = proc.stdout.strip()
    return val or None


def detect_wlcs_version(
    wlcs_bin: Path,
    env: dict[str, str] | None = None,
) -> tuple[int, ...] | None:
    env_map = os.environ if env is None else env
    override = env_map.get("WLCS_VERSION", "").strip()
    if override:
        return parse_version_tuple(override)

    try:
        proc = subprocess.run(
            ["pkg-config", "--modversion", "wlcs"],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
        if proc.returncode == 0:
            ver = parse_version_tuple(proc.stdout.strip())
            if ver:
                return ver
    except OSError:
        pass

    # Fallback: Nix store paths embed version, e.g. /nix/store/...-wlcs-1.8.1/libexec/wlcs/wlcs
    m = re.search(r"wlcs-([0-9]+(?:\.[0-9]+)+)", str(wlcs_bin))
    if m:
        return parse_version_tuple(m.group(1))
    return None


def detect_wlcs_ndebug(wlcs_bin: Path) -> bool:
    """Return True if the wlcs ELF binary was built with -DNDEBUG (stripping assert(ftruncate))."""
    try:
        data = wlcs_bin.read_bytes()
    except OSError:
        return False
    if not data.startswith(b"\x7fELF"):
        return False
    if b"test_truncated_shm_file" not in data:
        return False
    return b"ftruncate(fd, 12)" not in data


def _truncate_failure_lines(
    failures: Sequence[dict], max_lines: int = MAX_FAILURE_LINES
) -> tuple[tuple[str, ...], bool]:
    raw_lines: list[str] = []
    for item in failures:
        text = str(item.get("failure", "")).rstrip("\n")
        if text:
            raw_lines.extend(text.splitlines())
    if not raw_lines:
        return ("(no failure message in GTest JSON)",), False
    if len(raw_lines) > max_lines:
        return tuple(raw_lines[:max_lines]), True
    return tuple(raw_lines), False


def _is_skipped_testcase(tc: dict) -> bool:
    if "wlcs-skip-test" in tc:
        return True
    if tc.get("result") == "SKIPPED":
        return True
    if tc.get("status") == "NOTRUN":
        return True
    name = str(tc.get("name", ""))
    if name.startswith("DISABLED_"):
        return True
    return False


def _matches_any(
    rules: Iterable[ExpectationRule],
    full_name: str,
    wlcs_ver: tuple[int, ...] | None,
    wlcs_ndebug: bool = False,
) -> bool:
    return any(rule.matches(full_name, wlcs_ver, wlcs_ndebug) for rule in rules)


def evaluate_report(
    report: dict,
    expectations: Expectations,
    wlcs_ver: tuple[int, ...] | None = None,
    elapsed_secs: float | None = None,
    wlcs_ndebug: bool = False,
) -> EvaluationResult:
    passed = 0
    xfail = 0
    skipped = 0
    quarantined: list[str] = []
    regressed: list[TestFailureDetail] = []
    xpass: list[str] = []
    total_reported = 0

    for suite in report.get("testsuites", []):
        suite_name = str(suite.get("name", ""))
        for tc in suite.get("testsuite", []):
            total_reported += 1
            tc_name = str(tc.get("name", ""))
            full_name = f"{suite_name}.{tc_name}" if suite_name else tc_name

            if _is_skipped_testcase(tc):
                skipped += 1
                continue

            failures = tc.get("failures") or []
            is_xfail_rule = _matches_any(
                expectations.known_xfail, full_name, wlcs_ver, wlcs_ndebug
            )
            is_quar_rule = _matches_any(
                expectations.flake_quarantine, full_name, wlcs_ver, wlcs_ndebug
            )

            if failures:
                if is_xfail_rule:
                    xfail += 1
                elif is_quar_rule:
                    quarantined.append(full_name)
                else:
                    lines, trunc = _truncate_failure_lines(failures)
                    regressed.append(
                        TestFailureDetail(name=full_name, lines=lines, truncated=trunc)
                    )
            else:
                if is_xfail_rule:
                    xpass.append(full_name)
                else:
                    passed += 1

    if elapsed_secs is None:
        raw_time = str(report.get("time", "0s")).rstrip("s")
        try:
            elapsed_secs = float(raw_time)
        except ValueError:
            elapsed_secs = 0.0

    return EvaluationResult(
        passed=passed,
        xfail=xfail,
        skipped=skipped,
        quarantined=tuple(quarantined),
        regressed=tuple(regressed),
        xpass=tuple(xpass),
        elapsed_secs=elapsed_secs,
        total_reported=total_reported,
    )


def format_summary_lines(
    result: EvaluationResult,
    wlcs_ver: tuple[int, ...] | None,
    report_path: Path,
    raw_log_path: Path,
) -> list[str]:
    status = "PASS" if result.ok else "FAIL"
    ver_str = format_version(wlcs_ver)
    lines = [
        f"### WLCS Conformance Gate: {status} (wlcs {ver_str})",
        "",
        "| Metric | Count |",
        "| :--- | ---: |",
        f"| PASS | {result.passed} |",
        f"| XFAIL (known) | {result.xfail} |",
        f"| SKIP | {result.skipped} |",
        f"| QUARANTINED | {len(result.quarantined)} |",
        f"| REGRESSED | {len(result.regressed)} |",
        f"| XPASS (stale xfail) | {len(result.xpass)} |",
        f"| Elapsed | {result.elapsed_secs:.2f}s |",
        "",
        f"Artifacts: `{report_path}` | `{raw_log_path}`",
    ]
    assert len(lines) <= MAX_SUMMARY_LINES, f"summary exceeded {MAX_SUMMARY_LINES} lines"
    return lines


def format_failure_report(result: EvaluationResult, expectations_path: Path) -> str:
    out: list[str] = []
    if result.regressed:
        out.append(f"\nREGRESSED ({len(result.regressed)}):")
        for detail in result.regressed:
            out.append(f"  [REGRESSED] {detail.name}")
            for ln in detail.lines:
                out.append(f"    | {ln}")
            if detail.truncated:
                out.append(f"    | ... (truncated to {MAX_FAILURE_LINES} lines)")
    if result.xpass:
        out.append(
            f"\nXPASS ({len(result.xpass)}) -- remove fixed entries from {expectations_path}:"
        )
        for name in result.xpass:
            out.append(f"  [XPASS] {name}")
    return "\n".join(out)


def write_step_summary(summary_lines: Sequence[str], env: dict[str, str] | None = None) -> None:
    env_map = os.environ if env is None else env
    summary_file = env_map.get("GITHUB_STEP_SUMMARY", "").strip()
    if not summary_file:
        return
    with open(summary_file, "a", encoding="utf-8") as fh:
        fh.write("\n".join(summary_lines) + "\n")


def run_wlcs(args: argparse.Namespace) -> int:
    wlcs_bin = discover_wlcs_binary()
    if wlcs_bin is None:
        env_hint = os.environ.get("WLCS_BIN", "").strip()
        if env_hint:
            print(
                f"ERROR: WLCS_BIN='{env_hint}' does not exist or is not executable.",
                file=sys.stderr,
            )
        else:
            print(
                "ERROR: wlcs binary not found (checked WLCS_BIN, PATH, pkg-config, "
                "/usr/libexec/wlcs/wlcs).\n"
                "  Ubuntu 24.04: sudo apt-get install -y wlcs libwayland-dev pkg-config\n"
                "  NixOS:        nix-shell -p wlcs wayland pkg-config --run 'make test-wlcs'",
                file=sys.stderr,
            )
        return 2

    plugin_path = Path(args.plugin)
    if not plugin_path.is_file():
        print(
            f"ERROR: WLCS plugin not found: {plugin_path} (build it with `make {plugin_path}`)",
            file=sys.stderr,
        )
        return 2

    exp_path = Path(args.expectations)
    if not exp_path.is_file():
        print(f"ERROR: expectations file not found: {exp_path}", file=sys.stderr)
        return 2

    try:
        expectations = parse_expectations(exp_path.read_text(encoding="utf-8"))
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    wlcs_ver = detect_wlcs_version(wlcs_bin)
    wlcs_ndebug = detect_wlcs_ndebug(wlcs_bin)
    gtest_filter = build_gtest_filter(expectations.suites)

    report_path = Path(args.report)
    raw_log_path = Path(args.raw_log)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    raw_log_path.parent.mkdir(parents=True, exist_ok=True)
    if report_path.exists():
        report_path.unlink()

    cmd = [
        str(wlcs_bin),
        str(plugin_path),
        f"--gtest_filter={gtest_filter}",
        f"--gtest_output=json:{report_path}",
    ]

    t0 = time.monotonic()
    timed_out = False
    returncode = 0
    with open(raw_log_path, "wb") as log_fh:
        try:
            proc = subprocess.run(
                cmd,
                stdout=log_fh,
                stderr=subprocess.STDOUT,
                timeout=args.timeout,
                check=False,
            )
            returncode = proc.returncode
        except subprocess.TimeoutExpired:
            timed_out = True
            log_fh.write(
                f"\n[run-wlcs] TIMEOUT after {args.timeout}s executing: {' '.join(cmd)}\n".encode(
                    "utf-8"
                )
            )
    elapsed = time.monotonic() - t0

    if timed_out:
        print(
            f"ERROR: wlcs timed out after {args.timeout}s (see {raw_log_path}).",
            file=sys.stderr,
        )
        return 1

    if not report_path.is_file():
        print(
            f"ERROR: wlcs exited with code {returncode} without writing {report_path} "
            f"(see {raw_log_path}).",
            file=sys.stderr,
        )
        tail = raw_log_path.read_text(encoding="utf-8", errors="replace").splitlines()[
            -MAX_FAILURE_LINES:
        ]
        for ln in tail:
            print(f"  | {ln}", file=sys.stderr)
        return 1

    try:
        report = json.loads(report_path.read_text(encoding="utf-8"))
    except json.JSONDecodeError as exc:
        print(f"ERROR: invalid JSON in {report_path}: {exc}", file=sys.stderr)
        return 1

    result = evaluate_report(
        report=report,
        expectations=expectations,
        wlcs_ver=wlcs_ver,
        elapsed_secs=elapsed,
        wlcs_ndebug=wlcs_ndebug,
    )
    summary_lines = format_summary_lines(result, wlcs_ver, report_path, raw_log_path)
    write_step_summary(summary_lines)
    print("\n".join(summary_lines))

    if not result.ok:
        print(format_failure_report(result, exp_path), file=sys.stderr)
        return 1
    return 0


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Run Canonical WLCS against Oronix libwlcs_oronix.so with 3-state gating."
    )
    p.add_argument("--plugin", "--module", dest="plugin", default=str(DEFAULT_PLUGIN))
    p.add_argument("--expectations", default=str(DEFAULT_EXPECTATIONS))
    p.add_argument("--report", default=str(DEFAULT_REPORT))
    p.add_argument("--raw-log", default=str(DEFAULT_RAW_LOG))
    p.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT_SECS)
    return p


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_arg_parser()
    args = parser.parse_args(argv)
    return run_wlcs(args)


if __name__ == "__main__":
    raise SystemExit(main())
