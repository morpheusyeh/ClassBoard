# 从安装包内部读取版本，外层文件名可能被浏览器改写。不同平台的元数据格式不能混用。
"""Read version metadata from a staged package. The relay embeds this script."""

import json
import plistlib
import re
import struct
import sys
import xml.etree.ElementTree as ET
import zipfile

ANDROID_NS = "http://schemas.android.com/apk/res/android"
METADATA_LIMIT = 1024 * 1024


# 版本读取只需要小型元数据，先检查条目长度再解压，避免整包展开到内存。
def zip_member(archive, entry, limit=METADATA_LIMIT):
    if not 0 < entry.file_size <= limit:
        raise ValueError("metadata size")
    return archive.read(entry)


def apk_version(data):
    if not data.startswith(b"\x03\x00"):
        root = ET.fromstring(data)
        if root.tag != "manifest":
            raise ValueError("manifest root")
        value = root.get("{" + ANDROID_NS + "}versionName", "")
        return "" if value.startswith(("@", "?")) else value

    xml_type, offset, size = struct.unpack_from("<HHI", data)
    if xml_type != 3 or not 8 <= offset <= size == len(data):
        raise ValueError("binary manifest header")
    strings = offsets = b""
    utf8 = False

    def decode_length(buffer, start, width):
        first = int.from_bytes(buffer[start:start + width], "little")
        if start + width > len(buffer):
            raise ValueError("string length")
        flag = 1 << (width * 8 - 1)
        if first & flag:
            end = start + 2 * width
            if end > len(buffer):
                raise ValueError("extended string length")
            return ((first ^ flag) << (width * 8)) | int.from_bytes(buffer[start + width:end], "little"), end
        return first, start + width

    def string(index):
        if index == 0xffffffff:
            return ""
        start, = struct.unpack_from("<I", offsets, index * 4)
        if utf8:
            _, start = decode_length(strings, start, 1)
            length, start = decode_length(strings, start, 1)
        else:
            length, start = decode_length(strings, start, 2)
            length *= 2
        end = start + length
        terminator = 1 if utf8 else 2
        if end + terminator > len(strings) or strings[end:end + terminator] != bytes(terminator):
            raise ValueError("string pool entry")
        return strings[start:end].decode("utf-8" if utf8 else "utf-16-le")

    while offset < size:
        kind, header, length = struct.unpack_from("<HHI", data, offset)
        if not 8 <= header <= length <= size - offset:
            raise ValueError("manifest chunk")
        chunk = data[offset:offset + length]
        if kind == 1:
            count, _, flags, start, style_start = struct.unpack_from("<IIIII", chunk, 8)
            end = style_start or length
            if not 28 <= header <= header + count * 4 <= start <= end <= length:
                raise ValueError("manifest string pool")
            offsets = chunk[header:header + count * 4]
            strings = chunk[start:end]
            utf8 = bool(flags & 0x100)
        if kind == 0x102:
            _, name, attr_start, attr_size, count = struct.unpack_from("<IIHHH", chunk, header)
            if string(name) != "manifest":
                raise ValueError("manifest root")
            first = header + attr_start
            if attr_start < 20 or attr_size < 20 or first + count * attr_size > length:
                raise ValueError("manifest attributes")
            for index in range(count):
                ns, name, _, _, _, value_type, value = struct.unpack_from(
                    "<IIIHBBI", chunk, first + index * attr_size)
                if string(name) == "versionName" and string(ns) == ANDROID_NS:
                    return string(value) if value_type == 3 else ""
            return ""
        offset += length
    raise ValueError("manifest root missing")


def read_version(slot):
    with open("state/db/" + slot + ".part", "rb") as package:
        if slot == "scriptable":
            package.seek(64)
            document = json.load(package)
            if not isinstance(document, dict) or not isinstance(document.get("script"), str):
                raise ValueError("Scriptable document")
            match = re.search(r'''(?m)^\s*(?:const|let|var)\s+APP_VERSION\s*=\s*["']([A-Za-z0-9._-]{1,31})["']''',
                              document["script"])
            return match[1] if match else ""
        # zipfile handles the relay's 64-byte prefix, just like a ZIP with a preamble.
        with zipfile.ZipFile(package) as archive:
            if slot == "ios":
                entries = [item for item in archive.infolist()
                           if re.fullmatch(r"Payload/[^/]+\.app/Info\.plist", item.filename)]
                if len(entries) != 1:
                    raise ValueError("main application plist")
                info = plistlib.loads(zip_member(archive, entries[0]))
                version = info["CFBundleShortVersionString"]
                if not isinstance(version, str) or len(version) > 31 or not re.fullmatch(r"[0-9]+(?:\.[0-9]+){0,2}", version):
                    raise ValueError("IPA version")
                return version
            if slot == "android":
                entries = [item for item in archive.infolist() if item.filename == "AndroidManifest.xml"]
                if len(entries) != 1:
                    raise ValueError("APK manifest")
                return apk_version(zip_member(archive, entries[0]))
            entries = [item for item in archive.infolist() if item.filename in ("VERSION", "ClassBoard.VERSION")]
            return zip_member(archive, entries[0], 33).decode("ascii").strip() if len(entries) == 1 else ""


if __name__ == "__main__":
    try:
        slot = sys.argv[1]
        if slot not in ("ios", "android", "scriptable", "asr"):
            raise ValueError("release slot")
        version = read_version(slot)
        sys.stdout.write(version if re.fullmatch(r"[A-Za-z0-9._-]{0,31}", version) else "")
    except (ValueError, TypeError, KeyError, OSError, RuntimeError, struct.error, zipfile.BadZipFile, ET.ParseError, plistlib.InvalidFileException):
        sys.exit(1)
