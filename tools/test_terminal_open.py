"""Exercise the guest opener without contacting a desktop or session bus."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from urllib.parse import unquote


TEMPLATE = Path(__file__).resolve().parents[1] / 'app/assets/scripts/tpl/xdg-open.sh'


class TerminalOpenTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        # Redirect the entire absolute fallback list, including on developer hosts.
        before, loop = TEMPLATE.read_text().split('for _xo in ')
        self.script = before + 'for _xo in ./fallback; do' + loop.split('; do', 1)[1]
        # The desktop base provides dbus-send but not necessarily gdbus.
        for tool in ('od', 'tr', 'sed', 'touch'):
            (self.root / tool).symlink_to(shutil.which(tool))
        for name, body in {
            'dbus-send': 'printf "%s\\n" "$@" > bus; exit "${FAIL:-0}"',
            'fallback': 'printf "%s\\n" "$_ORONIX_XDG_OPEN_ACTIVE" "$@" > fallback.args',
        }.items():
            stub = self.root / name
            stub.write_text('#!/bin/sh\n' + body + '\n')
            stub.chmod(0o755)

    def invoke(self, target, **env):
        bus = self.root / 'bus'
        fallback = self.root / 'fallback.args'
        for log in (bus, fallback):
            if log.exists():
                log.unlink()
        result = subprocess.run(['/bin/sh', '-s', '--', target, 'extra arg'], input=self.script,
                                cwd=self.root, text=True, capture_output=True,
                                env=dict(PATH=str(self.root),
                                         DBUS_SESSION_BUS_ADDRESS='stub', **env))
        self.assertEqual(result.returncode, 3 if '_ORONIX_XDG_OPEN_ACTIVE' in env else 0,
                         result.stderr)
        if fallback.exists():
            self.assertEqual(fallback.read_text().splitlines(), ['1', target, 'extra arg'])
        if bus.exists():
            args = bus.read_text().splitlines()
            self.assertEqual(args[:-2], ['--session', '--print-reply',
                '--dest=org.freedesktop.portal.Desktop', '/org/freedesktop/portal/desktop',
                'org.freedesktop.portal.OpenURI.OpenURI', 'string:'])
            self.assertEqual(args[-1], 'dict:string:variant:')
            self.assertTrue(args[-2].startswith('string:'))
            self.assertEqual(fallback.exists(), 'FAIL' in env)
            return args[-2][len('string:'):]
        self.assertEqual(fallback.exists(), '_ORONIX_XDG_OPEN_ACTIVE' not in env)

    def test_source_locations(self):
        for name in ('main.c', '中文 源码 #5% $(touch marker) [1].c'):
            path = self.root / name
            path.touch()
            for suffix in ('', ':12', ':12:3', '#L12', '#L12-L20'):
                for target in (name + suffix, str(path) + suffix):
                    self.assertEqual(unquote(self.invoke(target)), 'file://' + str(path))
        self.assertFalse((self.root / 'marker').exists())

    def test_literal_and_invalid(self):
        (self.root / 'main.c').touch()
        (self.root / 'dir').mkdir()
        for name in ('main.c:12', 'main.c#L12'):
            literal = self.root / name
            literal.touch()
            self.assertEqual(unquote(self.invoke(name)), 'file://' + str(literal))
        for target in ('missing:2', 'dir:2', 'main.c:', 'main.c:3x', 'main.c:2:',
                       'main.c#L', 'main.c#L3-L', 'main.c#L3-L4-L5', 'main.c#L2x'):
            self.assertIsNone(self.invoke(target), target)

    def test_uris_and_fallback(self):
        for uri in ('https://example.org/a?x=1&y=2#L3', 'http://host:80', 'mailto:a@b:2',
                    'tel:123', 'file:///tmp/main.c:12'):
            self.assertEqual(self.invoke(uri), uri)
        (self.root / 'file').touch()
        self.assertIsNone(self.invoke('file:123'))
        (self.root / 'custom:thing').touch()
        self.assertIsNone(self.invoke('custom:thing#L2'))
        (self.root / 'main.c').touch()
        self.assertIsNotNone(self.invoke('main.c:2', FAIL='1'))
        self.assertIsNone(self.invoke('main.c:2', _ORONIX_XDG_OPEN_ACTIVE='1'))


if __name__ == '__main__':
    unittest.main()
