#!/usr/bin/env bash
set -euo pipefail

# Zero-dependency static architecture boundary gate for Oronix Java sources.
# Enforces (9 gates):
#   1. Package-directory consistency & no wildcard internal imports
#   2. Root Manifest/JNI anchor pinning
#   3. core/ Oronix reference allowlist (core.*, I18n and S only)
#   4. store/ (NixStore) isolation from core/distro/gpu/display/input/x11/portal/platform/desktop/usb/api
#   5. Pure-JVM zero-Android boundary across all pure-JVM classes
#   6. Zero AndroidX & zero legacy AlertDialog/Spinner widgets
#   7. Manifest & Accessibility hygiene (main APK zero BIND_ACCESSIBILITY_SERVICE / AccessibilityService)
#   8. Agent docs gate (AGENTS.md / CLAUDE.md / .agents/maps/*.md budgets, prose wall, liveness & ownership)
#   9. Architecture ratchet (core dependencies, cycles, file/constructor limits & LinuxService facades)

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

JAVA_ROOT="app/java/today/honkai/oronix"
TEST_ROOT="app/test/today/honkai/oronix"

FAILURES=0

pass() {
    printf '  [PASS] %s\n' "$1"
}

fail() {
    printf '  [FAIL] %s\n' "$1" >&2
    FAILURES=$((FAILURES + 1))
}

# Scan Java files after stripping // comments, /* ... */ block comments, and
# string/char literals, printing "file:line:code" for lines matching regex $1.
scan_java_files() {
    local pat="$1"
    shift
    [ "$#" -eq 0 ] && return 0
    PAT="$pat" awk '
    BEGIN { pat = ENVIRON["PAT"] }
    FNR == 1 { in_bc = 0 }
    {
        line = $0
        n = length(line)
        out = ""
        in_str = 0
        in_chr = 0
        i = 1
        while (i <= n) {
            c = substr(line, i, 1)
            c2 = (i < n) ? substr(line, i, 2) : ""
            if (in_bc) {
                if (c2 == "*/") {
                    in_bc = 0
                    i += 2
                } else {
                    i++
                }
            } else if (in_str) {
                if (c == "\\") {
                    i += 2
                } else {
                    if (c == "\"") in_str = 0
                    i++
                }
            } else if (in_chr) {
                if (c == "\\") {
                    i += 2
                } else {
                    if (c == "\047") in_chr = 0
                    i++
                }
            } else if (c2 == "//") {
                break
            } else if (c2 == "/*") {
                in_bc = 1
                i += 2
            } else if (c == "\"") {
                in_str = 1
                out = out " "
                i++
            } else if (c == "\047") {
                in_chr = 1
                out = out " "
                i++
            } else {
                out = out c
                i++
            }
        }
        if (out ~ pat) {
            printf "%s:%d:%s\n", FILENAME, FNR, out
        }
    }' "$@"
}

echo "=== Oronix Architecture Boundary Gate ==="

mapfile -t ALL_SRC_FILES < <(find "$JAVA_ROOT" -name '*.java' | sort)
ALL_TEST_FILES=()
if [ -d "$TEST_ROOT" ]; then
    mapfile -t ALL_TEST_FILES < <(find "$TEST_ROOT" -name '*.java' | sort)
fi

# ---------------------------------------------------------------------------
# 1. Package-directory consistency & no wildcard internal imports
# ---------------------------------------------------------------------------
c1_err=0
if [ "${#ALL_SRC_FILES[@]}" -eq 0 ]; then
    fail "No Java source files found under $JAVA_ROOT"
    c1_err=1
else
    matches="$(awk '
        FNR == 1 {
            if (NR > 1 && !found) {
                printf "%s: missing package declaration\n", prev_file
            }
            prev_file = FILENAME
            found = 0
        }
        found { next }
        /^[[:space:]]*package[[:space:]]+[a-zA-Z0-9_.]+[[:space:]]*;/ {
            sub(/^[[:space:]]*package[[:space:]]+/, "")
            sub(/[[:space:]]*;.*$/, "")
            pkg = $0
            found = 1
            dir = FILENAME
            sub(/\/[^\/]+$/, "", dir)
            sub(/^app\/(java|test)\//, "", dir)
            gsub(/\//, ".", dir)
            if (pkg != dir) {
                printf "%s: package '\''%s'\'' does not match directory '\''%s'\''\n", FILENAME, pkg, dir
            }
        }
        END {
            if (NR > 0 && !found) {
                printf "%s: missing package declaration\n", prev_file
            }
        }' "${ALL_SRC_FILES[@]}" "${ALL_TEST_FILES[@]}")"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do
            fail "$m"
        done <<< "$matches"
        c1_err=1
    fi
    matches="$(grep -nH -E '^[[:space:]]*import[[:space:]]+(static[[:space:]]+)?today\.honkai\.oronix(\.[a-zA-Z0-9_]+)*\.\*[[:space:]]*;' "${ALL_SRC_FILES[@]}" "${ALL_TEST_FILES[@]}" || true)"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do
            fail "$m (wildcard internal import forbidden)"
        done <<< "$matches"
        c1_err=1
    fi
fi
if [ "$c1_err" -eq 0 ]; then
    pass "[1/9] Package-directory consistency & zero wildcard internal imports (${#ALL_SRC_FILES[@]} app, ${#ALL_TEST_FILES[@]} tests)"
fi

# ---------------------------------------------------------------------------
# 2. Root anchor pinning (6 Manifest anchors + 4 JNI anchors)
# ---------------------------------------------------------------------------
ROOT_ANCHORS=(
    OronixApp
    MainActivity
    ShortcutLaunchActivity
    OronixDocumentsProvider
    OronixClipProvider
    LinuxService
    WaylandServer
    PulseServer
    PtyBridge
    GamepadServer
)
c2_err=0
for cls in "${ROOT_ANCHORS[@]}"; do
    f="$JAVA_ROOT/${cls}.java"
    if [ ! -f "$f" ]; then
        fail "Missing root anchor: $f"
        c2_err=1
    else
        declared_pkg="$(sed -nE 's/^[[:space:]]*package[[:space:]]+([a-zA-Z0-9_.]+)[[:space:]]*;.*$/\1/p' "$f" | head -n 1)"
        if [ "$declared_pkg" != "today.honkai.oronix" ]; then
            fail "Root anchor $f declares package '$declared_pkg' (expected 'today.honkai.oronix')"
            c2_err=1
        fi
    fi
done
if [ "$c2_err" -eq 0 ]; then
    pass "[2/9] Root Manifest/JNI anchor pinning (${#ROOT_ANCHORS[@]} classes in today.honkai.oronix)"
fi

# ---------------------------------------------------------------------------
# 3. core/ boundary: only core.*, I18n and S in imports and qualified references
# ---------------------------------------------------------------------------
matches="$(python3 - <<'PY'
import re
import runpy

# Share Gate 9's Java lexer and root exceptions, independent of its debt baseline.
arch = runpy.run_path("tools/check-arch-ratchet.py")
allowed = {"core", *arch["CORE_ALLOWED_ROOT_LEAVES"]}
reference = re.compile(r"(?<![\w$.])today\s*\.\s*honkai\s*\.\s*oronix\s*\.\s*([\w$]+|\*)")
for path in sorted((arch["JAVA_ROOT"] / "core").rglob("*.java")):
    source = path.read_text(encoding="utf-8")
    code = arch["NON_CODE"].sub(lambda m: " " + "\n" * m[0].count("\n"), source)
    for match in reference.finditer(code):
        if match[1] not in allowed:
            line = code.count("\n", 0, match.start()) + 1
            print(f"{path}:{line}: {arch['PREFIX']}{match[1]}")
PY
)"
if [ -n "$matches" ]; then
    while IFS= read -r m; do
        fail "core/ boundary violation in $m"
    done <<< "$matches"
else
    pass "[3/9] core/ boundary (only core.*, I18n and S allowed within Oronix)"
fi

# ---------------------------------------------------------------------------
# 4. store/ (NixStore) isolation from core|distro|gpu|display|input|x11|portal|platform|desktop|usb|api
# ---------------------------------------------------------------------------
c4_err=0
STORE_ISOLATED_FILES=()
for sub in core distro gpu display input x11 portal platform desktop usb api; do
    [ -d "$JAVA_ROOT/$sub" ] || continue
    while IFS= read -r f; do
        STORE_ISOLATED_FILES+=("$f")
    done < <(find "$JAVA_ROOT/$sub" -name '*.java' | sort)
done
matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])today\.honkai\.oronix\.store\.' "${STORE_ISOLATED_FILES[@]}")"
if [ -n "$matches" ]; then
    while IFS= read -r m; do
        fail "store/ isolation violation in $m"
    done <<< "$matches"
    c4_err=1
fi
if [ "$c4_err" -eq 0 ]; then
    pass "[4/9] store/ isolation (no imports from core/distro/gpu/display/input/x11/portal/platform/desktop/usb/api)"
fi

# ---------------------------------------------------------------------------
# 5. Pure-JVM zero-Android boundary
# ---------------------------------------------------------------------------
PURE_JVM_MANIFEST="tools/pure-jvm-classes.txt"
PURE_JVM_FILES=()
declare -A pure_jvm_seen=()
c5_err=0
if [ ! -f "$PURE_JVM_MANIFEST" ]; then
    fail "Missing pure-JVM manifest: $PURE_JVM_MANIFEST"
    c5_err=1
else
    while IFS=$' \t\r' read -r f || [ -n "$f" ]; do
        [[ -z "$f" || "$f" == \#* ]] && continue
        if [[ "$f" != "$JAVA_ROOT/"*.java ]]; then
            fail "Invalid pure-JVM source path: $f"
            c5_err=1
        elif [[ -n "${pure_jvm_seen[$f]:-}" ]]; then
            fail "Duplicate pure-JVM class: $f"
            c5_err=1
        elif [ ! -f "$f" ]; then
            fail "Missing pure-JVM class: $f"
            c5_err=1
        else
            pure_jvm_seen[$f]=1
            PURE_JVM_FILES+=("$f")
        fi
    done < "$PURE_JVM_MANIFEST"
    if [ "${#PURE_JVM_FILES[@]}" -eq 0 ]; then
        fail "Empty pure-JVM manifest: $PURE_JVM_MANIFEST"
        c5_err=1
    fi
fi
matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])android\.' "${PURE_JVM_FILES[@]}" "${ALL_TEST_FILES[@]}")"
if [ -n "$matches" ]; then
    while IFS= read -r m; do
        fail "Pure-JVM zero-Android violation in $m"
    done <<< "$matches"
    c5_err=1
fi
if [ "$c5_err" -eq 0 ]; then
    pass "[5/9] Pure-JVM zero-Android boundary (${#PURE_JVM_FILES[@]} production, ${#ALL_TEST_FILES[@]} test sources)"
fi

# ---------------------------------------------------------------------------
# 6. Zero AndroidX & zero legacy AlertDialog / Spinner widgets
# ---------------------------------------------------------------------------
c6_err=0
mapfile -t ALL_APP_JAVA < <(find app/java -name '*.java' | sort)
matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])(androidx\.|android\.app\.AlertDialog([^A-Za-z0-9_]|$)|android\.widget\.Spinner([^A-Za-z0-9_]|$))' "${ALL_APP_JAVA[@]}")"
if [ -n "$matches" ]; then
    while IFS= read -r m; do
        fail "Forbidden AndroidX/legacy widget reference in $m"
    done <<< "$matches"
    c6_err=1
fi
if [ "$c6_err" -eq 0 ]; then
    pass "[6/9] Zero AndroidX & zero legacy AlertDialog/Spinner widgets"
fi

# ---------------------------------------------------------------------------
# 7. Manifest & Accessibility hygiene (main APK zero BIND_ACCESSIBILITY_SERVICE)
# ---------------------------------------------------------------------------
c7_err=0
c7_out="$(python3 - <<'PY'
import sys
import xml.etree.ElementTree as ET

errs = []

try:
    main_root = ET.parse("app/AndroidManifest.xml").getroot()
    for elem in main_root.iter():
        if "AccessibilityService" in elem.tag:
            errs.append("app/AndroidManifest.xml must NOT declare AccessibilityService element")
        for k, v in elem.attrib.items():
            if "BIND_ACCESSIBILITY_SERVICE" in v or "AccessibilityService" in v:
                errs.append(f"app/AndroidManifest.xml must NOT reference {v} in {elem.tag}@{k}")
except Exception as e:
    errs.append(f"Failed to parse app/AndroidManifest.xml: {e}")

for err in errs:
    print(err)
sys.exit(1 if errs else 0)
PY
)" || c7_err=1
if [ -n "$c7_out" ]; then
    while IFS= read -r m; do
        fail "$m"
    done <<< "$c7_out"
fi
if [ "$c7_err" -eq 0 ]; then
    pass "[7/9] Manifest & Accessibility hygiene (main APK zero BIND_ACCESSIBILITY_SERVICE / AccessibilityService)"
fi

# ---------------------------------------------------------------------------
# 8. Agent docs gate (AGENTS.md / CLAUDE.md / .agents/maps/*.md)
# ---------------------------------------------------------------------------
c8_err=0
c8_out="$(python3 "$ROOT_DIR/tools/check-agents.py" --root "$ROOT_DIR" 2>&1)" || c8_err=1
if [ "$c8_err" -ne 0 ]; then
    if [ -n "$c8_out" ]; then
        while IFS= read -r m; do
            fail "$m"
        done <<< "$c8_out"
    else
        fail "[8/9] Agent docs gate failed (tools/check-agents.py exited non-zero)"
    fi
else
    pass "[8/9] Agent docs gate ($c8_out)"
fi

# ---------------------------------------------------------------------------
# 9. Architecture ratchet (Python stdlib only, also runs without a JDK)
# ---------------------------------------------------------------------------
if python3 "$ROOT_DIR/tools/check-arch-ratchet.py" --root "$ROOT_DIR"; then
    pass "[9/9] Architecture ratchet"
else
    fail "[9/9] Architecture ratchet"
fi

if [ "$FAILURES" -gt 0 ]; then
    printf '=== Architecture gate FAILED (%d violation(s)) ===\n' "$FAILURES" >&2
    exit 1
fi
echo "=== Architecture gate PASSED ==="
