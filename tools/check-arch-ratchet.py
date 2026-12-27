#!/usr/bin/env python3
"""Gate 9. Compare the Java source tree with the last accepted debt ceilings.

Run --report to inspect the measurements and --update-baseline after a
reduction. Paths and type names are relative to today.honkai.oronix.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass, field
import json
from pathlib import Path
import re
import sys


PREFIX = "today.honkai.oronix."
JAVA_ROOT = Path("app/java/today/honkai/oronix")
BASELINE = Path("tools/arch-ratchet-baseline.json")
DEFAULTS = {"max_new_file_lines": 800, "max_new_ctor_params": 8}

# A single lexical pass keeps comment markers inside strings (and vice versa)
# inert. Preserve only the two section delimiters, as tokens illegal in Java.
NON_CODE = re.compile(r"""//[^\n]*|/\*.*?\*/|"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'""", re.S)
TOKEN = re.compile(r"[\w$]+|#\w+|[.{}();@,<>*=]")


def section_marker(match):
    comment = match[0]
    if comment.startswith("/"):
        if "Backward-compatible static facades" in comment:
            return " #facades "
        if re.match(r"/[*/]\s*-{3,}.*-{3,}", comment):
            return " #end "
    return " "


def declarations(tokens):
    """Split on structural boundaries, leaving annotation arguments intact."""
    start = parens = 0
    for i, word in enumerate(tokens):
        if word == "(":
            parens += 1
        elif word == ")":
            parens -= 1
        elif not parens and word in ("{", "}", ";", "#facades", "#end"):
            yield i, word, tokens[start:i]
            start = i + 1


def type_name(header):
    for i, token in enumerate(header):
        if token in ("class", "interface", "enum") and (not i or header[i - 1] != "."):
            return header[i + 1]
    return None


def without_annotations(tokens):
    """Skip qualified annotations including nested arguments and array values."""
    result = []
    i = 0
    while i < len(tokens):
        if tokens[i] != "@":
            result.append(tokens[i])
            i += 1
            continue
        i += 2
        while i < len(tokens) and tokens[i] == ".":
            i += 2
        if i < len(tokens) and tokens[i] == "(":
            depth = 1
            i += 1
            while depth and i < len(tokens):
                depth += (tokens[i] == "(") - (tokens[i] == ")")
                i += 1
    return result


def parameter_count(tokens):
    # Starts immediately after the opening parenthesis, annotations removed.
    if tokens[0] == ")":
        return 0
    count, depth = 1, 0
    for token in tokens:
        if token == ")" and not depth:
            return count
        if token == "," and not depth:
            count += 1
        depth += (token in ("<", "(")) - (token in (">", ")"))
    raise ValueError("unclosed constructor parameter list")


@dataclass
class JavaType:
    path: str
    simple: set[str]
    qualified: set[str]


def references(tokens, nested):
    # An identifier after a dot denotes a member or a qualified type. Only
    # unqualified identifiers are candidates for same-package resolution.
    simple = {word for i, word in enumerate(tokens) if not i or tokens[i - 1] != "."}
    qualified = set()
    if "today" in simple:
        for i, word in enumerate(tokens):
            if word != "today" or (i and tokens[i - 1] == "."):
                continue
            end = i + 1
            while end + 1 < len(tokens) and tokens[end] == ".":
                end += 2
            name = "".join(tokens[i:end])
            if name.startswith(PREFIX):
                qualified.add(name[len(PREFIX):])
    return simple - nested, qualified


@dataclass
class Sources:
    types: dict[str, JavaType] = field(default_factory=dict)
    lines: dict[str, int] = field(default_factory=dict)
    constructors: dict[str, list[int]] = field(default_factory=lambda: defaultdict(list))
    facades: list[str] = field(default_factory=list)

    def read(self, path, source):
        self.lines[path] = source.count("\n") + int(bool(source) and not source.endswith("\n"))
        clean = NON_CODE.sub(section_marker if path == "LinuxService.java" else " ", source)
        tokens = TOKEN.findall(clean)
        # Gate 1 checks that the package matches the directory.
        package = path.rpartition("/")[0].replace("/", ".")
        imports = []
        declared = {}
        scopes = []  # Type name for a named type, None for any other brace pair.
        in_facades = False
        for i, boundary, header in declarations(tokens):
            if boundary in ("#facades", "#end"):
                if scopes == ["LinuxService"]:
                    in_facades = boundary == "#facades"
                continue
            if boundary == "}":
                name = scopes.pop()
                if not scopes:
                    simple, qualified = references(tokens[begin:i], nested)
                    declared[name] = JavaType(path, simple, qualified)
                    in_facades = False
                continue
            if boundary == ";" and not scopes:
                if header and header[0] == "import":
                    first = 2 if header[1] == "static" else 1
                    imports.append("".join(header[first:]))
                continue

            name = type_name(header) if boundary == "{" else None
            if name:
                if not scopes:
                    begin, nested = i - len(header), set()
                else:
                    nested.add(name)
            elif scopes and scopes[-1] and "(" in header:
                facade = in_facades and len(scopes) == 1
                if facade or scopes[-1] in header:
                    method = self.member(path, scopes, header)
                    if facade and method == "syncAudioFocusPolicy":
                        in_facades = False
                    elif facade and method and "static" in header:
                        self.facades.append(method)
            if boundary == "{":
                scopes.append(name)

        # Attribute imports to the top-level types that use them. An unused
        # explicit import still couples its compilation unit to the target.
        if not declared:
            return
        primary = declared.get(Path(path).stem, next(iter(declared.values())))
        for ref in imports:
            symbol = ref.rsplit(".", 1)[-1]
            users = [t for t in declared.values() if symbol in t.simple]
            for t in users:
                t.simple.discard(symbol)
            if ref.startswith(PREFIX):
                for t in users or [primary]:
                    t.qualified.add(ref[len(PREFIX):])
        for name, info in declared.items():
            self.types[f"{package}.{name}" if package else name] = info

    def member(self, path, scopes, header):
        """Recognize declarations at type depth, excluding calls and field initializers."""
        header = without_annotations(header)
        if "(" not in header:
            return None
        pos = header.index("(")
        if not pos or "=" in header[:pos] or "new" in header[:pos]:
            return None
        name = header[pos - 1]
        if name == scopes[-1]:
            prefix = header[:pos - 1]
            if prefix and prefix[0] in ("public", "protected", "private"):
                prefix = prefix[1:]
            if not prefix or (prefix[0] == "<" and prefix[-1] == ">"):
                owner = ".".join(s for s in scopes if s)
                self.constructors[f"{path}:{owner}"].append(parameter_count(header[pos + 1:]))
        return name

    def class_graph(self):
        graph = {}
        by_package = defaultdict(dict)
        for name in self.types:
            package, _, simple = name.rpartition(".")
            by_package[package][simple] = name
        for name, info in self.types.items():
            siblings = by_package[name.rpartition(".")[0]]
            targets = {siblings[s] for s in info.simple & siblings.keys()}
            for ref in info.qualified:
                # Resolve a static member or nested class to its outer type.
                # Generated classes (R, S) may have no source in this tree.
                parts = ref.split(".")
                for i in range(1, len(parts) + 1):
                    target = ".".join(parts[:i])
                    if target in self.types:
                        break
                else:
                    for i, part in enumerate(parts, 1):
                        if part[0].isupper():
                            target = ".".join(parts[:i])
                            break
                targets.add(target)
            targets.discard(name)
            graph[name] = targets
        return graph


def package_of(name):
    return name.rpartition(".")[0] or "(root)"


def components(graph):
    """Tarjan's strongly connected components, including isolated vertices."""
    index, low = {}, {}
    stack, active = [], set()

    def visit(node):
        low[node] = index[node] = len(index)
        stack.append(node)
        active.add(node)
        for target in graph.get(node, ()):
            if target not in index:
                yield from visit(target)
                low[node] = min(low[node], low[target])
            elif target in active:
                low[node] = min(low[node], index[target])
        if low[node] == index[node]:
            group = set()
            while node not in group:
                member = stack.pop()
                active.remove(member)
                group.add(member)
            yield group

    for node in graph:
        if node not in index:
            yield from visit(node)


def edges(graph):
    return {(a, b) for a, targets in graph.items() for b in targets}


def cycles(graph):
    size = {}
    cyclic = set()
    for group in components(graph):
        for node in group:
            size[node] = len(group)
            cyclic.update((node, other) for other in group.intersection(graph.get(node, ())))
    pairs = {(a, b) for a, b in cyclic if a < b and (b, a) in cyclic}
    return size, cyclic, pairs


def package_graph(classes):
    packages = defaultdict(set)
    for name, targets in classes.items():
        package = package_of(name)
        packages[package].update(package_of(t) for t in targets if package_of(t) != package)
    return packages


def measure(root, limits):
    sources = Sources()
    base = root / JAVA_ROOT
    for path in sorted(base.rglob("*.java")):
        sources.read(path.relative_to(base).as_posix(), path.read_text(encoding="utf-8"))
    if not sources.types:
        raise ValueError(f"no Java types found under {base}")

    classes = sources.class_graph()
    core = set()
    for name, targets in classes.items():
        path = sources.types[name].path
        if path.startswith("core/"):
            core.update(f"{path} -> {t}" for t in targets if not t.startswith("core."))

    # Rank overloads by arity so reordering or deleting one cannot grant an
    # extra large constructor. Every unpinned rank gets the default limit.
    ctor_caps = {}
    for owner, counts in sources.constructors.items():
        for rank, count in enumerate(sorted(counts, reverse=True), 1):
            if count > limits["max_new_ctor_params"]:
                ctor_caps[owner if rank == 1 else f"{owner}#{rank}"] = count

    package_sizes, package_edges, package_pairs = cycles(package_graph(classes))
    class_sizes, _, class_pairs = cycles(classes)
    return {
        **limits,
        "core_dependencies": sorted(core),
        "bidirectional_package_pairs": len(package_pairs),
        "max_package_scc_size": max(package_sizes.values()),
        "package_cycle_edges": sorted(f"{a} -> {b}" for a, b in package_edges),
        "bidirectional_class_pairs": len(class_pairs),
        "max_class_scc_size": max(class_sizes.values()),
        "file_line_caps": {p: n for p, n in sources.lines.items() if n > limits["max_new_file_lines"]},
        "ctor_param_caps": ctor_caps,
        "linux_service_static_facades": len(sources.facades),
        # Diagnostic evidence only. Acyclic additions are allowed and class
        # cycles are checked by size/count, not by edge identity.
        "facade_names": sorted(sources.facades),
        "class_dependencies": {n: sorted(ts) for n, ts in classes.items() if ts},
    }


GRAPH_METRICS = ("bidirectional_package_pairs", "max_package_scc_size",
                 "bidirectional_class_pairs", "max_class_scc_size")
BREAK_CYCLE = "Break the cycle by extracting an interface or moving shared code down a layer."


def graph_offenders(key, before, current):
    """Show the new class edges responsible for a larger SCC or mutual pair."""
    classes = current["class_dependencies"]
    package = "package" in key
    graph = package_graph(classes) if package else classes
    sizes, cyclic, _ = cycles(graph)
    added = edges(classes) - edges(before["class_dependencies"])
    evidence = []
    for a, b in sorted(added):
        x, y = (package_of(a), package_of(b)) if package else (a, b)
        if (x, y) not in cyclic:
            continue
        if "pairs" in key:
            if (y, x) not in cyclic:
                continue
        elif sizes[x] <= before[key]:
            continue
        evidence.append(f"{a} -> {b}")
    return ", ".join(evidence)


def regressions(before, current):
    for key, hint in (("core_dependencies", "Extract an interface in core and inject its implementation."),
                      ("package_cycle_edges", BREAK_CYCLE)):
        for edge in sorted(set(current[key]) - set(before[key])):
            yield (f"{key} added {edge} (baseline {len(before[key])}, current {len(current[key])}, "
                   f"edge previously absent). {hint}")

    for key in GRAPH_METRICS:
        if current[key] > before[key]:
            offenders = graph_offenders(key, before, current)
            yield f"{key} (baseline {before[key]}, current {current[key]}) via {offenders}. {BREAK_CYCLE}"

    for key, default, hint in (
        ("file_line_caps", "max_new_file_lines", "Split the class or extract a focused helper."),
        ("ctor_param_caps", "max_new_ctor_params", "Group related parameters or split the class."),
    ):
        for name, count in current[key].items():
            cap = before[key].get(name, before[default])
            if count > cap:
                yield f"{key} exceeded by {name} (baseline {cap}, current {count}). {hint}"

    key = "linux_service_static_facades"
    if current[key] > before[key]:
        added = Counter(current["facade_names"]) - Counter(before["facade_names"])
        yield (f"{key} in LinuxService.java (baseline {before[key]}, current {current[key]}) "
               f"added {', '.join(added.elements())}. Call the owning controller directly.")


def report(before, current):
    def value(metrics, key):
        if metrics is None:
            return "-"
        item = metrics[key]
        return item if isinstance(item, int) else len(item)

    print(f"{'Architecture ratchet':<34} {'current':>9} {'baseline':>9}")
    for key in (*DEFAULTS, "core_dependencies", *GRAPH_METRICS[:2], "package_cycle_edges",
                *GRAPH_METRICS[2:], "file_line_caps", "ctor_param_caps", "linux_service_static_facades"):
        print(f"{key:<34} {value(current, key):>9} {value(before, key):>9}")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--baseline", type=Path, help=f"default: <root>/{BASELINE}")
    parser.add_argument("--report", action="store_true", help="compare current metrics to baseline")
    parser.add_argument("--update-baseline", action="store_true", help="initialize or tighten the baseline")
    parser.add_argument("--allow-regression", action="store_true", help="allow raising limits during an update")
    args = parser.parse_args(argv)
    if args.allow_regression and not args.update_baseline:
        parser.error("--allow-regression requires --update-baseline")
    path = args.baseline or args.root / BASELINE
    try:
        before = None
        limits = DEFAULTS
        if path.exists():
            before = json.loads(path.read_text(encoding="utf-8"))
            limits = {k: before[k] for k in DEFAULTS}
        elif not args.update_baseline:
            raise ValueError(f"missing {path}. Initialize it with --update-baseline.")
        current = measure(args.root, limits)
        if args.report:
            report(before, current)
        failures = list(regressions(before, current)) if before is not None else []
        for failure in failures:
            print(f"Architecture ratchet: {failure}", file=sys.stderr)
        if failures and not args.allow_regression:
            if args.update_baseline:
                print("Refusing to loosen the baseline without --allow-regression.", file=sys.stderr)
            return 1
        if args.update_baseline:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(current, indent=2, sort_keys=True) + "\n", encoding="utf-8")
            print(f"Updated {path}")
        elif any(current[k] != before[k] for k in current if k not in ("class_dependencies", "facade_names")):
            print("Architecture debt decreased. Run tools/check-arch-ratchet.py --update-baseline "
                  "to lock in the improvement.")
        return 0
    except (OSError, ValueError, KeyError, IndexError, TypeError) as exc:
        print(f"Architecture ratchet could not check {args.root} against {path}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
