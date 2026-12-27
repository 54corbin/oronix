#!/usr/bin/env python3
"""End-to-end tests for Gate 9 against small Java trees, without a JDK."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().with_name("check-arch-ratchet.py")
PREFIX = "today.honkai.oronix"


def params(n):
    return ", ".join(f"int arg{i}" for i in range(n))


class ArchitectureRatchetTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.java = self.root / "app/java/today/honkai/oronix"
        self.baseline = self.root / "tools/arch-ratchet-baseline.json"

    def write(self, name, source):
        path = self.java / (name + ".java")
        path.parent.mkdir(parents=True, exist_ok=True)
        package = ".".join([PREFIX] + name.split("/")[:-1])
        path.write_text(f"package {package};\n{source}", encoding="utf-8")

    def check(self, *args, status=0):
        result = subprocess.run(
            [sys.executable, "-IS", str(SCRIPT), "--root", str(self.root), *args],
            cwd=self.root, env=dict(os.environ, PATH=""), capture_output=True, text=True,
        )
        output = result.stdout + result.stderr
        self.assertEqual(status, result.returncode, output)
        self.assertNotIn("Traceback", output)
        return output

    def update(self):
        self.check("--update-baseline")
        return json.loads(self.baseline.read_text(encoding="utf-8"))

    def test_baseline_pass_report_compact_and_reproducible(self):
        self.write("a/A", "import today.honkai.oronix.B; class A { B b; }")
        self.write("B", "class B { today.honkai.oronix.a.A a; }")
        metrics = self.update()
        self.assertNotIn("class_dependencies", metrics)
        self.assertEqual(metrics["package_cycle_edges"], ["(root) -> a", "a -> (root)"])
        self.assertEqual(metrics["bidirectional_package_pairs"], 1)
        self.assertEqual(metrics["max_package_scc_size"], 2)
        self.assertEqual(metrics["bidirectional_class_pairs"], 1)
        self.assertEqual(metrics["max_class_scc_size"], 2)
        self.assertEqual(metrics["max_new_file_sloc"], 1200)
        self.assertEqual(metrics["max_new_ctor_params"], 8)
        self.assertEqual(metrics["max_new_method_params"], 10)
        self.assertEqual(self.check(), "")
        report = self.check("--report")
        self.assertRegex(report, r"current\s+baseline")
        self.assertRegex(report, r"package_cycle_edges\s+2\s+2")
        original = self.baseline.read_bytes()
        self.update()
        self.assertEqual(original, self.baseline.read_bytes())

    def test_comments_strings_chars_and_shadowed_names(self):
        self.write("core/A", r'''
            import external.Shadow;
            // import today.honkai.oronix.Root;
            /* today.honkai.oronix.b.B
               Fake f; } ' " */
            class A {
                String s = "quote \" // /* today.honkai.oronix.C */ Fake";
                char quote = '\'';
                char brace = '}';
                Shadow s2;
                Other.Fake f;
                String s3 = "/*";
                class Inner {}
                Inner value;
                Real r;
            }''')
        for name in ("Fake", "Shadow", "Other", "Inner", "Real"):
            self.write("core/" + name, f"class {name} {{}}")
        metrics = self.update()
        self.assertEqual(metrics["core_dependencies"], [])
        self.assertEqual(metrics["max_class_scc_size"], 1)

    def test_core_exempts_root_i18n_and_s_leaves_only(self):
        self.write("I18n", "public final class I18n {}")
        self.write("core/Client", "class Client {}")
        self.write("ui/Outer", "class Outer { static class Inner {} }")
        self.update()
        # Adding pure-leaf I18n and S refs in core/ must PASS without regression
        self.write("core/Client", """
            import today.honkai.oronix.I18n;
            import today.honkai.oronix.S;
            class Client { int id = S.ok; I18n i; }""")
        self.check()
        # Adding any other non-core ref MUST fail
        self.write("core/Client", """
            import today.honkai.oronix.I18n;
            import today.honkai.oronix.S;
            import today.honkai.oronix.ui.Outer.Inner;
            import static today.honkai.oronix.platform.Dispatch.send;
            class Client {
                today /* comment */ . honkai.oronix.Root.Type t;
                today.honkai.oronix.distro.sub.Instance i;
                void run() { send(); }
            }""")
        output = self.check(status=1)
        for ref in ("ui.Outer", "platform.Dispatch", "Root", "distro.sub.Instance"):
            self.assertIn(f"core/Client.java -> {ref} ", output)
        self.assertNotIn("-> I18n", output)
        self.assertNotIn("-> S ", output)
        self.assertIn("interface", output)

    def test_core_allowlist_is_per_file_and_per_target(self):
        self.write("core/A", "import today.honkai.oronix.p.X; class A {}")
        self.write("core/B", "class B {}")
        metrics = self.update()
        self.assertEqual(metrics["core_dependencies"], ["core/A.java -> p.X"])
        self.write("core/A", "import today.honkai.oronix.p.Y; class A {}")
        self.write("core/B", "import today.honkai.oronix.p.X; class B {}")
        output = self.check(status=1)
        self.assertIn("core/A.java -> p.Y", output)
        self.assertIn("core/B.java -> p.X", output)
        self.assertNotIn("core/A.java -> p.X", output)

    def test_package_cycle_without_class_cycle(self):
        self.write("a/A", "class A { today.honkai.oronix.b.B b; }")
        self.write("a/Target", "class Target {}")
        self.write("b/B", "class B {}")
        self.write("b/Client", "class Client {}")
        self.update()
        self.write("b/Client", "import today.honkai.oronix.a.Target; class Client {}")
        output = self.check("--report", status=1)
        self.assertIn("max_package_scc_size regressed (baseline 1, current 2)", output)
        self.assertIn("bidirectional_package_pairs regressed (baseline 0, current 1)", output)
        self.assertIn("b.Client -> a.Target", output)
        self.assertIn("a -> b", output)
        self.assertIn("b -> a", output)
        self.assertRegex(output, r"package_cycle_edges\s+2\s+0")
        self.assertRegex(output, r"max_class_scc_size\s+1\s+1")

    def test_new_package_cycle_edges_fail_even_when_counts_are_unchanged(self):
        def ring(order):
            for name, target in zip(order, order[1:] + order[:1]):
                self.write(f"{name}/Node", f"class Node {{ {PREFIX}.{target}.Node next; }}")

        ring("abc")
        metrics = self.update()
        self.assertEqual(metrics["max_package_scc_size"], 3)
        self.assertEqual(metrics["bidirectional_package_pairs"], 0)
        ring("acb")
        output = self.check("--report", status=1)
        self.assertRegex(output, r"package_cycle_edges\s+3\s+3")
        self.assertIn("a -> c", output)
        self.assertIn("Break the cycle", output)
        original = self.baseline.read_bytes()
        self.check("--update-baseline", status=1)
        self.assertEqual(original, self.baseline.read_bytes())

    def test_same_package_class_scc_and_pair_are_independent(self):
        self.write("p/A", "class A { B b; }")
        self.write("p/B", "class B { C c; }")
        self.write("p/C", "class C {}")
        self.update()
        self.write("p/C", "class C { A a; }")
        output = self.check(status=1)
        self.assertIn("max_class_scc_size regressed (baseline 1, current 3)", output)
        self.assertNotIn("bidirectional", output)
        self.assertNotIn("package_cycle_edges", output)
        # Re-initialize baseline from scratch to simulate existing 3-cycle, then test mutual pair
        self.baseline.unlink()
        self.update()
        self.write("p/B", "class B { C c; A a; }")
        output = self.check(status=1)
        self.assertIn("bidirectional_class_pairs regressed (baseline 0, current 1)", output)
        self.assertIn("p.A <-> p.B", output)
        self.assertNotIn("scc_size", output)

    def test_multiple_top_level_types_static_import_and_disjoint_components(self):
        self.write("p/A", """
            import static today.honkai.oronix.q.B.send;
            class A { Helper h; }
            class Helper { void run() { send(); } }
            interface C { D get(); }
            enum D { VALUE; C c; }""")
        self.write("q/B", "class B { static void send() {} today.honkai.oronix.p.A a; }")
        metrics = self.update()
        self.assertEqual(metrics["max_class_scc_size"], 3)
        self.assertEqual(metrics["bidirectional_class_pairs"], 1)

    def test_sloc_cap_ignores_comments_and_blank_lines(self):
        self.write("A", "class A {}\n")
        self.update()
        # 1 package + 1 class + 1197 fields + 1 closing brace = 1200 SLOC, plus 500 comments & blanks
        body = "\n".join(f"int f{i};" for i in range(1197))
        comments = "\n".join(["// doc comment", "", "/* block\n * comment\n */"] * 100)
        self.write("B", f"class B {{\n{comments}\n{body}\n}}\n")
        self.check()
        # Adding 1 real code line exceeds 1200 SLOC even if all comments & blanks are stripped
        body_over = "\n".join(f"int f{i};" for i in range(1198))
        self.write("B", f"class B {{\n{body_over}\n}}\n")
        output = self.check(status=1)
        self.assertIn("file_sloc_caps exceeded by B.java (baseline 1200, current 1201)", output)
        self.assertIn("Split", output)

    def test_oversize_sloc_pin_and_tightening(self):
        def resize(sloc_count):
            # package line (1) + class header (1) + body fields + closing brace (1)
            fields = "\n".join(f"int f{i};" for i in range(sloc_count - 3))
            self.write("p/Big", f"class Big {{\n{fields}\n}}\n")

        resize(1250)
        self.assertEqual(self.update()["file_sloc_caps"], {"p/Big.java": 1250})
        resize(1251)
        self.assertIn("p/Big.java (baseline 1250, current 1251)", self.check(status=1))
        resize(1249)
        self.assertIn("--update-baseline", self.check())
        self.assertEqual(self.update()["file_sloc_caps"], {"p/Big.java": 1249})
        resize(1200)
        self.assertEqual(self.update()["file_sloc_caps"], {})
        resize(1201)
        self.check(status=1)

    def test_nested_generics_annotations_ctors_and_methods(self):
        def write_types(extra_ctor, extra_method):
            self.write("Outer", """
                enum Kind {
                    A(1,2,3,4,5,6,7,8,9,10,11,12),
                    B(1,2,3,4,5,6,7,8,9,10,11,12);
                    Kind(%s) {}
                }
                class Outer {
                    static class Inner {
                        @Mark({1, 2}) private <K, V> Inner(
                            @a.Attr(values = {"a,b", ")", "/*"}, nested = @Other(x = (1 + 2)))
                            Map<K, V> table, Map<String, List<Integer>> nested,
                            /* int hidden, */ List<Map<K, V>> list,
                            int a, int b, int c, char d, String e %s
                        ) throws Exception {}
                        static Inner Inner(%s) { return null; }
                        static Map<String, List<Integer>> compute(%s %s) { return null; }
                        Inner value = new Inner(1,2,3,4,5,6,7,8,9,10,11,12) {};
                        void test() { new Inner(1,2,3,4,5,6,7,8,9,10,11,12); }
                    }
                }""" % (params(8), extra_ctor, params(10), params(10), extra_method))

        write_types("", "")
        metrics = self.update()
        self.assertEqual(metrics["ctor_param_caps"], {})
        self.assertEqual(metrics["method_param_caps"], {})

        write_types(", String... rest", "")
        output = self.check(status=1)
        self.assertIn("ctor_param_caps exceeded by Outer.java:Outer.Inner (baseline 8, current 9)", output)

        write_types("", ", String extra")
        output = self.check(status=1)
        self.assertIn("method_param_caps exceeded by Outer.java:Outer.Inner.compute (baseline 10, current 11)", output)
        self.assertIn("parameter object", output)

    def test_large_constructor_and_method_overload_pins(self):
        def write_session(c1, c2, m1, m2):
            self.write("platform/SessionManager", """
                class SessionManager {
                    static void buildBinds(%s) {}
                    static void buildBinds(%s) {}
                    class InstanceSession {
                        InstanceSession(%s) {}
                        InstanceSession(%s) {}
                    }
                }""" % (params(m1), params(m2), params(c1), params(c2)))

        c_owner = "platform/SessionManager.java:SessionManager.InstanceSession"
        m_owner = "platform/SessionManager.java:SessionManager.buildBinds"
        write_session(10, 23, 12, 18)
        metrics = self.update()
        self.assertEqual(metrics["ctor_param_caps"], {c_owner: 23, c_owner + "#2": 10})
        self.assertEqual(metrics["method_param_caps"], {m_owner: 18, m_owner + "#2": 12})
        # Reordering overloads must still pass
        write_session(23, 10, 18, 12)
        self.check()
        # Growing any overload must fail
        write_session(24, 11, 19, 13)
        output = self.check(status=1)
        self.assertIn(c_owner + " (baseline 23, current 24)", output)
        self.assertIn(c_owner + "#2 (baseline 10, current 11)", output)
        self.assertIn(m_owner + " (baseline 18, current 19)", output)
        self.assertIn(m_owner + "#2 (baseline 12, current 13)", output)
        # Tightening works and locks in new smaller caps
        write_session(22, 8, 16, 10)
        tightened = self.update()
        self.assertEqual(tightened["ctor_param_caps"], {c_owner: 22})
        self.assertEqual(tightened["method_param_caps"], {m_owner: 16})

    def test_facade_section_counts_only_direct_static_methods(self):
        def service(extra):
            self.write("LinuxService", """
                class LinuxService {
                    String s = "/* Backward-compatible static facades */";
                    static void before() {}
                    /* -------- Backward-compatible static facades -------- */
                    static final Object field = init();
                    // static void fake() {}
                    void instance() {}
                    static class Nested { static void other() {} }
                    @Deprecated public static <T> List<T>
                        get(T t) { syncAudioFocusPolicy(); return null; }
                    static void old() {}
                    %s
                    public static void
                        syncAudioFocusPolicy() {}
                    static void after() {}
                }""" % extra)

        service("")
        self.assertEqual(self.update()["linux_service_static_facades"], 2)
        service("static void newFacade() {}")
        output = self.check(status=1)
        self.assertIn("LinuxService.java (baseline 2, current 3)", output)
        self.assertIn("newFacade", output)

    def test_facade_next_banner_also_ends_section(self):
        self.write("LinuxService", """
            class LinuxService {
                // Backward-compatible static facades
                static int old() { return 0; }
                /* -------- Service Lifecycle & Command Queue -------- */
                static void unrelated() {}
            }""")
        self.assertEqual(self.update()["facade_names"], ["old"])

    def test_final_facade_can_be_removed_and_pinned_at_zero(self):
        source = """class LinuxService {
            /* Backward-compatible static facades */
            static void old() {}
            public static void syncAudioFocusPolicy() {}
        }"""
        self.write("LinuxService", source)
        self.update()
        self.write("LinuxService", source.replace("static void old() {}", ""))
        self.assertIn("--update-baseline", self.check())
        self.assertEqual(self.update()["linux_service_static_facades"], 0)
        self.write("LinuxService", source)
        self.assertIn("baseline 0, current 1", self.check(status=1))

    def test_update_unconditionally_refuses_regression_and_no_override_flag(self):
        self.write("core/A", "import today.honkai.oronix.X; class A {}")
        self.write("B", "class B {}")
        self.update()
        original = self.baseline.read_bytes()
        self.write("core/A", "class A {}")
        self.write("B", f"class B {{ B({params(9)}) {{}} }}")
        output = self.check("--update-baseline", status=1)
        self.assertIn("strictly monotonic", output)
        self.assertEqual(original, self.baseline.read_bytes())
        # --allow-regression shortcut must not exist
        self.check("--update-baseline", "--allow-regression", status=2)
        self.assertEqual(original, self.baseline.read_bytes())

    def test_removal_and_acyclic_growth(self):
        self.write("core/A", "import today.honkai.oronix.X; class A {}")
        self.write("X", "class X { today.honkai.oronix.core.A a; }")
        self.update()
        self.write("core/A", "class A {}")
        self.assertIn("--update-baseline", self.check())
        metrics = self.update()
        self.assertEqual(metrics["core_dependencies"], [])
        self.assertEqual(metrics["package_cycle_edges"], [])
        self.assertEqual(metrics["max_class_scc_size"], 1)
        self.write("Y", "class Y { X x; }")
        self.assertEqual(self.check(), "")
        self.write("core/A", "import today.honkai.oronix.X; class A {}")
        self.check(status=1)

    def test_missing_custom_and_invalid_baselines(self):
        self.write("A", "class A {}")
        self.assertIn("--update-baseline", self.check(status=2))
        custom = self.root / "custom.json"
        self.check("--baseline", custom, "--update-baseline")
        self.check("--baseline", custom)
        self.assertFalse(self.baseline.exists())
        custom.write_text("{broken", encoding="utf-8")
        self.check("--baseline", custom, "--update-baseline", status=2)
        self.assertEqual(custom.read_text(encoding="utf-8"), "{broken")


if __name__ == "__main__":
    unittest.main()
