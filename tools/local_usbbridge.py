"""Build the upstream UsbBridge in an isolated checkout copy."""

from pathlib import Path
import shutil
import subprocess


HOST = 'today.honkai.oronix'


def _replace(path: Path, old: str, new: str) -> None:
    text = path.read_text(encoding='utf-8')
    if text.count(old) != 1:
        raise ValueError(f'{path}: expected exactly one {old!r}')
    if old != new:
        path.write_text(text.replace(old, new), encoding='utf-8')


def configure_usb_logic(path: Path, host_id: str) -> None:
    """Set peer IDs in either staged UsbBridgeLogic.java, not class or wire names."""
    if host_id not in (HOST, HOST + '.local'):
        raise ValueError(f'Unsupported Oronix application ID: {host_id}')
    for key, suffix in [('HOST_PACKAGE', ''), ('COMPANION_PACKAGE', '.usbbridge')]:
        _replace(path, f'{key} = "{HOST}{suffix}";', f'{key} = "{host_id}{suffix}";')


def build_usbbridge(source: Path, work: Path, host: Path, host_id: str) -> Path:
    work.mkdir()
    for name in ('Makefile', 'AndroidManifest.xml', 'proguard-rules.pro'):
        shutil.copy2(source / name, work / name)
    for name in ('java', 'res', 'tools', 'cli', 'test'):
        shutil.copytree(source / name, work / name)

    # Compare pristine contracts before applying the same ID changes as the host.
    subprocess.run(['make', 'check-sync', f'WMDROID_DIR={host}'], cwd=work, check=True)
    configure_usb_logic(work / 'java/today/honkai/oronix/usb/UsbBridgeLogic.java', host_id)
    if host_id != HOST:
        _replace(work / 'AndroidManifest.xml', f'<package android:name="{HOST}"',
                 f'<package android:name="{host_id}"')
        for gate in ('check-arch.sh', 'verify-apk.py'):
            _replace(work / 'tools' / gate, f'EXPECTED_HOST_PKG = "{HOST}"',
                     f'EXPECTED_HOST_PKG = "{host_id}"')
        # EXPECTED_PKG still identifies the Java components in both gates.
        _replace(work / 'Makefile', '--manifest AndroidManifest.xml',
                 f'--manifest AndroidManifest.xml --rename-manifest-package {host_id}.usbbridge')
        verify = work / 'tools/verify-apk.py'
        _replace(verify, 'if pkg != EXPECTED_PKG:', f'if pkg != "{host_id}.usbbridge":')
        _replace(verify, 'package must be "{EXPECTED_PKG}"', f'package must be "{host_id}.usbbridge"')
        for strings in (work / 'res').glob('values*/strings.xml'):
            _replace(strings, '>Oronix UsbBridge</string>', '>Oronix UsbBridge Local</string>')
            _replace(strings, HOST, host_id)

    subprocess.run(['make', 'apk', 'ORONIX_MAIN_APK='], cwd=work, check=True)
    return work / 'build/oronix-usbbridge.apk'
