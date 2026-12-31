import runpy
import unittest


class JniCallbackTest(unittest.TestCase):
    def test_no_argument_callback(self):
        parse = runpy.run_path("tools/verify-dex-contracts.py")["parse_c_jni_callbacks"]
        self.assertIn(("today.honkai.oronix.WaylandServer", "onDesktopVsyncRequest()V"), parse())
