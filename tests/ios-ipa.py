# 直接读取打包后的应用与 WebRTC 二进制，避免只检查源码而遗漏构建设置覆盖。
"""Check the personal device IPA produced by package-all.yml without macOS tools."""
import argparse
import plistlib
import struct
from pathlib import Path
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
APP = 'Payload/ClassBoard.app/'
ARM64 = 0x0100000C


def has_arm64(binary):
    magic = binary.read(4)
    if magic == b'\xcf\xfa\xed\xfe':  # little-endian Mach-O 64
        return int.from_bytes(binary.read(4), 'little') == ARM64
    if magic in (b'\xca\xfe\xba\xbe', b'\xca\xfe\xba\xbf'):
        count, = struct.unpack('>I', binary.read(4))
        width = 20 if magic[-1] == 0xbe else 32
        for _ in range(min(count, 64)):
            if int.from_bytes(binary.read(width)[:4], 'big') == ARM64:
                return True
    return False


def check(path):
    source = plistlib.loads((ROOT / 'iOS/ClassBoard/Sources/Info.plist').read_bytes())
    version = (ROOT / 'VERSION').read_text().strip()
    expected = {
        'CFBundleName': 'ClassroomWhiteboard',
        'CFBundleDisplayName': 'ClassroomWhiteboard',
        'CFBundleIdentifier': 'org.classboard.localremote',
        'CFBundleShortVersionString': version,
        'CFBundleVersion': source['CFBundleVersion'],
        'CFBundleSupportedPlatforms': ['iPhoneOS'],
    }
    with ZipFile(path) as ipa:
        failed = ipa.testzip()
        if failed:
            raise ValueError(f'CRC error in {failed}')
        info = plistlib.loads(ipa.read(APP + 'Info.plist'))
        for key, value in expected.items():
            if info.get(key) != value:
                raise ValueError(f'{key}: expected {value}, got {info.get(key)}')
        localized = plistlib.loads(ipa.read(APP + 'zh-Hans.lproj/InfoPlist.strings'))
        if localized.get('CFBundleDisplayName') != '课堂白板':
            raise ValueError('Incorrect Simplified Chinese display name')
        for name in (info['CFBundleExecutable'], 'Frameworks/WebRTC.framework/WebRTC'):
            with ipa.open(APP + name) as binary:
                if not has_arm64(binary):
                    raise ValueError(f'No arm64 slice in {name}')
    print(f"PASS: {version} ({info['CFBundleVersion']}), iPhoneOS, arm64 app and WebRTC, "
          "bundle ID, default and Chinese names, ZIP CRC")


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('ipa', type=Path)
    check(parser.parse_args().ipa)
