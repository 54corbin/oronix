#!/usr/bin/env python3
"""Run stock WLCS and check each GTest result against the reviewed baseline."""

from __future__ import annotations

import argparse
import configparser
import dataclasses
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Sequence

DEFAULT_PLUGIN = Path("build/host/libwlcs_oronix.so")
DEFAULT_EXPECTATIONS = Path("app/test/wlcs/expectations.txt")
DEFAULT_REPORT = Path("build/wlcs-report.json")
DEFAULT_RAW_LOG = Path("build/wlcs-raw.log")
DEFAULT_TIMEOUT_SECS = 180


@dataclasses.dataclass(frozen=True)
class Expectations:
    version: str
    suites: tuple[str, ...]
    signatures: dict[str, str]
    cases: dict[str, str]


def parse_expectations(text: str) -> Expectations:
    config = configparser.ConfigParser(interpolation=None, delimiters=("=",))
    config.optionxform = str
    config.read_string(text)
    if set(config.sections()) != {"wlcs", "failures", "cases"} or config.defaults():
        raise ValueError("expected [wlcs], [failures] and [cases]")
    version = config["wlcs"]["version"]
    suites = tuple(config["wlcs"]["suites"].split())
    signatures = {}
    for key, message in config["failures"].items():
        if key in ("PASS", "SKIP") or not message:
            raise ValueError(f"invalid failure signature: {key}")
        signatures[key] = "FAIL " + " ".join(message.split())
    cases = {}
    for name, row in config["cases"].items():
        # A trailing slash denotes GTest's zero-based numbered parameters.
        results = row.split()
        if not results or (len(results) != 1 and not name.endswith("/")):
            raise ValueError(f"invalid baseline row: {name}")
        for index, result in enumerate(results):
            case = name + str(index) if name.endswith("/") else name
            if case in cases or (result not in ("PASS", "SKIP") and result not in signatures):
                raise ValueError(f"duplicate case or unknown result: {case} = {result}")
            cases[case] = result
    if not suites or not cases or not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise ValueError("baseline requires a version, suites and cases")
    return Expectations(version, suites, signatures, cases)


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


def detect_wlcs_version(wlcs_bin: Path) -> str:
    # Never apply an unrelated system package's version to a custom WLCS_BIN.
    runner = _query_pkg_config_variable("wlcs", "test_runner")
    if runner and wlcs_bin.resolve() == Path(runner).resolve():
        proc = subprocess.run(
            ["pkg-config", "--modversion", "wlcs"], capture_output=True, text=True, timeout=5
        )
        if proc.returncode == 0:
            return proc.stdout.strip()
    return os.environ.get("WLCS_VERSION", "").strip() or "unknown"


def failure_signature(failures: list[dict]) -> str:
    # Retain every assertion, source line and error code. Build directories,
    # pointer addresses and GTest formatting vary between machines.
    messages = []
    for failure in failures:
        message = failure["failure"]
        message = re.sub(r"^.*/([^/]+\.cpp:\d+)\n", r"\1 ", message)
        message = re.sub(r"\b0x[0-9a-fA-F]{6,}\b", "<ptr>", message)
        messages.append(" ".join(message.split()))
    if not all(messages):
        raise ValueError("empty GTest failure")
    return " ".join(messages)


def parse_report(report: dict) -> dict[str, str]:
    results = {}
    failures = 0
    for suite in report["testsuites"]:
        for case in suite["testsuite"]:
            name = suite["name"] + "." + case["name"]
            if name in results:
                raise ValueError(f"duplicate case: {name}")
            # GTest counts WLCS's explicit skips as failures in the JSON totals.
            if case.get("failures"):
                failures += 1
            if ("wlcs-skip-test" in case or case["result"] == "SKIPPED"
                    or case["status"] == "NOTRUN"):
                results[name] = "SKIP"
            elif case["status"] != "RUN" or case["result"] != "COMPLETED":
                raise ValueError(f"incomplete case: {name}")
            elif case.get("failures"):
                results[name] = "FAIL " + failure_signature(case["failures"])
            else:
                results[name] = "PASS"
    if (not results or report["tests"] != len(results) or report["failures"] != failures
            or report.get("errors")):
        raise ValueError("empty, incomplete or erroneous GTest report")
    return results


@dataclasses.dataclass(frozen=True)
class Comparison:
    passed: int
    failed: int
    skipped: int
    improvements: list[str]
    regressions: list[str]


def compare_results(results: dict[str, str], baseline: Expectations) -> Comparison:
    improvements, regressions = [], []
    for name, expected in baseline.cases.items():
        actual = results.get(name)
        if actual is None:
            regressions.append(f"{name}: {expected} -> MISSING")
        elif actual == baseline.signatures.get(expected, expected):
            continue
        elif actual == "PASS":
            improvements.append(f"{name}: {expected} -> PASS")
        else:
            regressions.append(f"{name}: {expected} -> {actual}")
    for name in sorted(results.keys() - baseline.cases.keys()):
        regressions.append(f"{name}: unreviewed case -> {results[name]}")
    passed = sum(r == "PASS" for r in results.values())
    skipped = sum(r == "SKIP" for r in results.values())
    return Comparison(passed, len(results) - passed - skipped, skipped, improvements, regressions)


def format_summary_lines(diff: Comparison, version: str, elapsed: float) -> list[str]:
    verdict = "FAIL" if diff.regressions else "PASS"
    return [
        f"### WLCS regression check: {verdict} (WLCS {version})",
        "",
        "| Metric | Count |",
        "| :--- | ---: |",
        f"| Passed | {diff.passed} |",
        f"| Failed | {diff.failed} |",
        f"| Skipped | {diff.skipped} |",
        f"| Improvements | {len(diff.improvements)} |",
        f"| Regressions or unreviewed changes | {len(diff.regressions)} |",
        f"| Elapsed | {elapsed:.2f}s |",
        "",
        "A passing comparison means no regression against the reviewed baseline.",
    ]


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
        raise ValueError("WLCS runner missing. Check WLCS_BIN and the wlcs pkg-config entry")
    if not Path(args.plugin).is_file():
        raise ValueError(f"missing plugin: {args.plugin}")
    baseline = parse_expectations(Path(args.expectations).read_text(encoding="utf-8"))
    version = detect_wlcs_version(wlcs_bin)
    if version != baseline.version:
        raise ValueError(f"expected WLCS {baseline.version}, found {version}. See docs/building.md")

    report_path = Path(args.report)
    raw_log_path = Path(args.raw_log)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    raw_log_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.unlink(missing_ok=True)
    cmd = [
        str(wlcs_bin), args.plugin,
        f"--gtest_filter={build_gtest_filter(baseline.suites)}",
        f"--gtest_output=json:{report_path}",
    ]
    start = time.monotonic()
    with raw_log_path.open("wb") as log:
        proc = subprocess.run(cmd, stdout=log, stderr=subprocess.STDOUT, timeout=args.timeout)
    elapsed = time.monotonic() - start
    if proc.returncode not in (0, 1):
        raise ValueError(f"WLCS exited with {proc.returncode}, see {raw_log_path}")
    results = parse_report(json.loads(report_path.read_text(encoding="utf-8")))
    diff = compare_results(results, baseline)
    # WLCS itself returns 1 for any non-skipped failure, including known ones.
    if proc.returncode != int(diff.failed > 0):
        raise ValueError(f"WLCS exit status disagrees with {report_path}")

    lines = format_summary_lines(diff, version, elapsed)
    write_step_summary(lines)
    print("\n".join(lines))
    for change in diff.improvements:
        print(f"[IMPROVED] {change}")
    for change in diff.regressions:
        print(f"[REGRESSED] {change}", file=sys.stderr)
    return int(bool(diff.regressions))


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        description="Compare stock WLCS results with the reviewed Oronix baseline."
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
    try:
        return run_wlcs(args)
    except (OSError, ValueError, KeyError, TypeError, configparser.Error, subprocess.TimeoutExpired) as exc:
        print(f"WLCS error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
