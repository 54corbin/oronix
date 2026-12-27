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
DEFAULTS = {
    "max_new_file_sloc": 1200,
    "max_new_ctor_params": 8,
    "max_new_method_params": 10,
}
# Foundational zero-dependency root utilities allowed from core/ without cycle risk.
CORE_ALLOWED_ROOT_LEAVES = frozenset({"I18n", "S"})
JAVA_KEYWORDS = frozenset({
    "assert", "catch", "do", "else", "for", "if", "new",
    "return", "super", "switch", "synchronized", "this", "throw", "while",
})

# A single lexical pass keeps comment markers inside strings (and vice versa)
# inert. Preserve only the two section delimiters, as tokens illegal in Java.
NON_CODE = re.compile(r"""//[^\n]*|/\*.*?\*/|"(?:[^"\\]|\\.)*"|'(?:[^'\\]|\\.)*'""", re.S)
TOKEN = re.compile(r"[\w$]+|#\w+|[.{}();@,<>*=]")


def count_sloc(source):
    """Count non-blank, non-comment logical source lines (immune to comment/blank-line edits)."""
    def strip_comments_keep_literals(match):
        text = match[0]
        if text.startswith("/"):
            return "\n" * text.count("\n")
        return "s"

    cleaned = NON_CODE.sub(strip_comments_keep_literals, source)
    return sum(1 for line in cleaned.splitlines() if line.strip())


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
            if i + 1 < len(header):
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
    raise ValueError("unclosed parameter list")


def has_top_level_comma(tokens):
    depth = 0
    for token in tokens:
        if token == "," and not depth:
            return True
        depth += (token in ("<", "(")) - (token in (">", ")"))
    return False


def is_constructor_prefix(prefix):
    if prefix and prefix[0] in ("public", "protected", "private"):
        prefix = prefix[1:]
    return not prefix or (prefix[0] == "<" and prefix[-1] == ">")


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
    sloc: dict[str, int] = field(default_factory=dict)
    constructors: dict[str, list[int]] = field(default_factory=lambda: defaultdict(list))
    methods: dict[str, list[int]] = field(default_factory=lambda: defaultdict(list))
    facades: list[str] = field(default_factory=list)

    def read(self, path, source):
        self.sloc[path] = count_sloc(source)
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
        """Recognize constructor and method declarations at direct type depth."""
        header = without_annotations(header)
        if "(" not in header:
            return None
        pos = header.index("(")
        if not pos or "=" in header[:pos] or "new" in header[:pos]:
            return None
        name = header[pos - 1]
        if name in JAVA_KEYWORDS or not re.match(r"^[A-Za-z_$][\w$]*$", name):
            return None
        prefix = header[:pos - 1]
        if has_top_level_comma(prefix):
            return None
        owner = ".".join(s for s in scopes if s)
        n_params = parameter_count(header[pos + 1:])
        if name == scopes[-1] and is_constructor_prefix(prefix):
            self.constructors[f"{path}:{owner}"].append(n_params)
            return name
        if prefix:
            self.methods[f"{path}:{owner}.{name}"].append(n_params)
            return name
        return None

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


def cycles(graph):
    size = {}
    cyclic = set()
    largest_group = set()
    for group in components(graph):
        if len(group) > len(largest_group):
            largest_group = group
        for node in group:
            size[node] = len(group)
            cyclic.update((node, other) for other in group.intersection(graph.get(node, ())))
    pairs = {(a, b) for a, b in cyclic if a < b and (b, a) in cyclic}
    return size, cyclic, pairs, largest_group


def package_graph(classes):
    packages = defaultdict(set)
    for name, targets in classes.items():
        package = package_of(name)
        packages[package].update(package_of(t) for t in targets if package_of(t) != package)
    return packages


def rank_caps(mapping, threshold):
    """Rank overloads by arity so reordering or deleting one cannot grant an extra large signature."""
    caps = {}
    for owner, counts in sorted(mapping.items()):
        for rank, count in enumerate(sorted(counts, reverse=True), 1):
            if count > threshold:
                caps[owner if rank == 1 else f"{owner}#{rank}"] = count
    return caps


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
            core.update(
                f"{path} -> {t}"
                for t in targets
                if not t.startswith("core.") and t not in CORE_ALLOWED_ROOT_LEAVES
            )

    pkg_sizes, pkg_edges, pkg_pairs, pkg_largest = cycles(package_graph(classes))
    cls_sizes, _, cls_pairs, cls_largest = cycles(classes)
    metrics = {
        **limits,
        "core_dependencies": sorted(core),
        "bidirectional_package_pairs": len(pkg_pairs),
        "max_package_scc_size": max(pkg_sizes.values()),
        "package_cycle_edges": sorted(f"{a} -> {b}" for a, b in pkg_edges),
        "bidirectional_class_pairs": len(cls_pairs),
        "max_class_scc_size": max(cls_sizes.values()),
        "file_sloc_caps": {p: n for p, n in sorted(sources.sloc.items()) if n > limits["max_new_file_sloc"]},
        "ctor_param_caps": rank_caps(sources.constructors, limits["max_new_ctor_params"]),
        "method_param_caps": rank_caps(sources.methods, limits["max_new_method_params"]),
        "linux_service_static_facades": len(sources.facades),
        "facade_names": sorted(sources.facades),
    }
    diagnostics = {
        "classes": classes,
        "pkg_largest": sorted(pkg_largest),
        "cls_largest": sorted(cls_largest),
        "cls_pairs": sorted(f"{a} <-> {b}" for a, b in cls_pairs),
        "pkg_pairs": sorted(f"{a} <-> {b}" for a, b in pkg_pairs),
    }
    return metrics, diagnostics


GRAPH_METRICS = (
    "bidirectional_package_pairs",
    "max_package_scc_size",
    "bidirectional_class_pairs",
    "max_class_scc_size",
)
BREAK_CYCLE = "Break the cycle by extracting an interface or moving shared code down a layer."


def sample_items(items, limit=6):
    if len(items) <= limit:
        return ", ".join(items)
    return ", ".join(items[:limit]) + f", ... (+{len(items) - limit} more)"


def package_edge_classes(classes, pkg_edge):
    src_pkg, _, dst_pkg = pkg_edge.partition(" -> ")
    hits = [
        f"{a} -> {b}"
        for a, targets in sorted(classes.items())
        if package_of(a) == src_pkg
        for b in sorted(targets)
        if package_of(b) == dst_pkg
    ]
    return sample_items(hits, limit=4)


def regressions(before, current, diagnostics):
    for edge in sorted(set(current["core_dependencies"]) - set(before["core_dependencies"])):
        yield (
            f"core_dependencies added {edge} "
            f"(baseline {len(before['core_dependencies'])}, current {len(current['core_dependencies'])}). "
            "Extract an interface in core and inject its implementation."
        )

    for edge in sorted(set(current["package_cycle_edges"]) - set(before["package_cycle_edges"])):
        via = package_edge_classes(diagnostics["classes"], edge)
        suffix = f" via {via}" if via else ""
        yield (
            f"package_cycle_edges added {edge}{suffix} "
            f"(baseline {len(before['package_cycle_edges'])}, current {len(current['package_cycle_edges'])}). "
            f"{BREAK_CYCLE}"
        )

    for key in GRAPH_METRICS:
        if current[key] > before[key]:
            detail = ""
            if key == "max_package_scc_size":
                detail = f" (largest SCC: {sample_items(diagnostics['pkg_largest'])})"
            elif key == "bidirectional_package_pairs":
                detail = f" (mutual pairs: {sample_items(diagnostics['pkg_pairs'])})"
            elif key == "max_class_scc_size":
                detail = f" (largest SCC sample: {sample_items(diagnostics['cls_largest'])})"
            elif key == "bidirectional_class_pairs":
                detail = f" (mutual pairs sample: {sample_items(diagnostics['cls_pairs'])})"
            yield (
                f"{key} regressed (baseline {before[key]}, current {current[key]}){detail}. "
                f"{BREAK_CYCLE}"
            )

    for key, default, hint in (
        ("file_sloc_caps", "max_new_file_sloc", "Split the class or extract a focused helper."),
        ("ctor_param_caps", "max_new_ctor_params", "Group related parameters or extract a resource owner."),
        ("method_param_caps", "max_new_method_params", "Pass a cohesive parameter object instead of a wide argument list."),
    ):
        for name, count in current[key].items():
            cap = before[key].get(name, before[default])
            if count > cap:
                yield f"{key} exceeded by {name} (baseline {cap}, current {count}). {hint}"

    key = "linux_service_static_facades"
    if current[key] > before[key]:
        added = Counter(current["facade_names"]) - Counter(before["facade_names"])
        yield (
            f"{key} in LinuxService.java (baseline {before[key]}, current {current[key]}) "
            f"added {', '.join(added.elements())}. Call the owning controller directly."
        )


def report(before, current):
    def value(metrics, key):
        if metrics is None:
            return "-"
        item = metrics[key]
        return item if isinstance(item, int) else len(item)

    print(f"{'Architecture ratchet':<34} {'current':>9} {'baseline':>9}")
    for key in (
        *DEFAULTS,
        "core_dependencies",
        *GRAPH_METRICS[:2],
        "package_cycle_edges",
        *GRAPH_METRICS[2:],
        "file_sloc_caps",
        "ctor_param_caps",
        "method_param_caps",
        "linux_service_static_facades",
    ):
        print(f"{key:<34} {value(current, key):>9} {value(before, key):>9}")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--baseline", type=Path, help=f"default: <root>/{BASELINE}")
    parser.add_argument("--report", action="store_true", help="compare current metrics to baseline")
    parser.add_argument("--update-baseline", action="store_true", help="initialize or tighten the baseline")
    args = parser.parse_args(argv)
    path = args.baseline or args.root / BASELINE
    try:
        before = None
        limits = DEFAULTS
        if path.exists():
            before = json.loads(path.read_text(encoding="utf-8"))
            limits = {k: before[k] for k in DEFAULTS}
        elif not args.update_baseline:
            raise ValueError(f"missing {path}. Initialize it with --update-baseline.")
        current, diagnostics = measure(args.root, limits)
        if args.report:
            report(before, current)
        failures = list(regressions(before, current, diagnostics)) if before is not None else []
        for failure in failures:
            print(f"Architecture ratchet: {failure}", file=sys.stderr)
        if failures:
            if args.update_baseline:
                print(
                    "Refusing to loosen the baseline. Refactor the regression instead "
                    "(baseline updates are strictly monotonic).",
                    file=sys.stderr,
                )
            return 1
        if args.update_baseline:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps(current, indent=2, sort_keys=True) + "\n", encoding="utf-8")
            print(f"Updated {path}")
        elif any(current[k] != before[k] for k in current if k != "facade_names"):
            print(
                "Architecture debt decreased. Run tools/check-arch-ratchet.py --update-baseline "
                "to lock in the improvement."
            )
        return 0
    except (OSError, ValueError, KeyError, IndexError, TypeError) as exc:
        print(f"Architecture ratchet could not check {args.root} against {path}: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
