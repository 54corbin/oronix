"""Build and verify a matched Oronix + UsbBridge pair without editing either checkout."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


HOST = 'today.honkai.oronix'
USB_ASSET = 'companions/usbbridge.apk'
LOGIC = 'java/today/honkai/oronix/usb/UsbBridgeLogic.java'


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
    configure_usb_logic(work / LOGIC, host_id)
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


def configure_host(app: Path, host_id: str, apk: Path, code: int, version: str) -> None:
    """Keep component FQCNs intact. Only the Android identities vary by build."""
    if not 0 < code <= 2**31 - 1 or not re.fullmatch(r'[A-Za-z0-9.+_-]{1,64}', version):
        raise ValueError('Invalid UsbBridge version')
    if not 0 < apk.stat().st_size <= 64 * 1024 * 1024:
        raise ValueError('Invalid UsbBridge APK size')
    configure_usb_logic(app / LOGIC, host_id)
    profile = app / 'java/today/honkai/oronix/core/AppBuild.java'
    if host_id != HOST:
        _replace(profile, 'LOCAL = false;', 'LOCAL = true;')
        manifest = app / 'AndroidManifest.xml'
        _replace(manifest, 'android:label="Oronix"', 'android:label="Oronix Local"')
        _replace(manifest, 'android:scheme="oronix"', 'android:scheme="oronix-local"')
        for suffix in ('documents', 'clipboard', 'LAUNCH_APP', 'usbbridge'):
            _replace(manifest, f'"{HOST}.{suffix}"', f'"{host_id}.{suffix}"')
    data = apk.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    _replace(profile, 'usbRelease(0, "", "", 0L)',
             f'usbRelease({code}, "{version}", "{digest}", {len(data)}L)')
    asset = app / 'assets' / USB_ASSET
    asset.parent.mkdir(exist_ok=True)
    with asset.open('xb') as out:
        out.write(data)


def apk_info(apk: Path, expected: str):
    tools = Path(os.environ['BUILD_TOOLS'])
    subprocess.run([tools / 'zipalign', '-c', '-p', '4', apk], check=True)
    badging = subprocess.check_output([tools / 'aapt2', 'dump', 'badging', apk], text=True)
    pkg = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging, re.M)
    if not pkg or pkg[1] != expected:
        raise ValueError(f'{apk}: expected package {expected}')
    return int(pkg[2]), pkg[3]


def verify_host(host: Path, staged: Path, host_id: str, apk: Path, usb: Path) -> None:
    apk_info(apk, host_id)
    aapt = Path(os.environ['BUILD_TOOLS']) / 'aapt2'
    manifest = subprocess.check_output([aapt, 'dump', 'xmltree', apk, '--file', 'AndroidManifest.xml'], text=True)
    for suffix in ('usbbridge', 'documents', 'clipboard', 'LAUNCH_APP'):
        if f'"{host_id}.{suffix}"' not in manifest or (host_id != HOST and f'"{HOST}.{suffix}"' in manifest):
            raise ValueError(f'{apk}: incorrect {suffix} identity')
    java = Path(os.environ['JAVA_HOME']) / 'bin/java' if os.getenv('JAVA_HOME') else 'java'
    subprocess.run([java, '-cp', staged / 'build/classes', '--source', '11',
                    host / 'app/test/today/honkai/oronix/core/UsbApkInstallTest.java',
                    host_id, apk, usb], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('usb_source', type=Path)
    parser.add_argument('--local', action='store_true', help='Install alongside the official apps')
    args = parser.parse_args()
    host = Path(__file__).resolve().parents[1]
    host_id = HOST + '.local' if args.local else HOST
    if not (args.usb_source / 'tools/check-contract-sync.sh').is_file():
        parser.error('Set USBBRIDGE_DIR to a checkout of Era-Nova/oronix-usbbridge')

    # Nested makes run in different directories. Resolve the same signing inputs
    # as the normal host build without copying key material into either tree.
    for name in ('MAKEFLAGS', 'MAKEOVERRIDES', 'MFLAGS'):
        os.environ.pop(name, None)
    if not (os.getenv('KEYSTORE') or os.getenv('KEYSTORE_PROPERTIES')) and (host / 'keystore.properties').is_file():
        os.environ['KEYSTORE_PROPERTIES'] = str(host / 'keystore.properties')
    for name in ('KEYSTORE', 'KEYSTORE_PROPERTIES', 'PREBUILT_USB_TOOLS_ASSET', 'JAVA_HOME',
                 'ANDROID_HOME', 'ANDROID_SDK_ROOT', 'ANDROID_JAR', 'BUILD_TOOLS', 'D8_JAR', 'NDK_DIR', 'NDK_BIN'):
        if os.getenv(name):
            os.environ[name] = os.path.abspath(os.environ[name])

    output = host / 'build'
    output.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output, prefix='paired-') as tmp:
        bridge, staged = Path(tmp) / 'bridge', Path(tmp) / 'host'
        usb = build_usbbridge(args.usb_source.resolve(), bridge, host, host_id)
        code, version = apk_info(usb, host_id + '.usbbridge')
        staged.mkdir()
        for name in ('Makefile', 'tools', 'janux'):
            (staged / name).symlink_to(host / name)
        shutil.copytree(host / 'app', staged / 'app', ignore=shutil.ignore_patterns('test'))
        configure_host(staged / 'app', host_id, usb, code, version)
        subprocess.run(['make', 'check-sync', 'WMDROID_DIR=../host'], cwd=bridge, check=True)
        subprocess.run(['make', 'apk', f'APK_MANIFEST_PACKAGE={host_id if args.local else ""}'], cwd=staged, check=True)
        apk = staged / 'build/oronix.apk'
        verify_host(host, staged, host_id, apk, usb)
        subprocess.run(['make', 'verify-apk', 'ORONIX_MAIN_APK=../host/build/oronix.apk'], cwd=bridge, check=True)
        for src, filename in ((usb, 'oronix-usbbridge-local.apk' if args.local else 'oronix-usbbridge.apk'),
                              (apk, 'oronix-local.apk' if args.local else 'oronix-with-usb.apk')):
            src.replace(output / filename)
            print('Verified:', output / filename)


if __name__ == '__main__':
    main()
