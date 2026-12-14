# 将本地控制页和版本资源打入接收端。只更新 Linux 上的网页不会改变已安装白板的直连页面。
"""Rebuild the Windows x64 receiver with Python 3 and a MinGW-w64 x64 toolchain."""
import argparse
import pathlib
import subprocess
import tempfile

source = pathlib.Path(__file__).resolve().parent
version_file = source.parent.parent / "VERSION"
version = version_file.read_text(encoding="utf-8").strip() if version_file.exists() else "3.3.0"
parts = (version.split(".") + ["0", "0", "0", "0"])[:4]
ver_csv = ",".join(p if p.isdigit() else "0" for p in parts)

parser = argparse.ArgumentParser()
parser.add_argument("--cc", default="x86_64-w64-mingw32-gcc")
parser.add_argument("--windres", default="x86_64-w64-mingw32-windres")
parser.add_argument("--output", default="ClassBoard-rebuilt.exe")
args = parser.parse_args()
output = pathlib.Path(args.output).resolve()
with tempfile.TemporaryDirectory() as scratch:
    temp = pathlib.Path(scratch)
    data = (source / "phone.html").read_bytes()
    with (temp / "phone.inc").open("w", encoding="ascii") as writer:
        for i in range(0, len(data), 32):
            writer.write(",".join(str(byte) for byte in data[i:i + 32]) + ",\n")
        writer.write("0\n")
    rc_file = temp / "combined.rc"
    rc_file.write_text(
        f'#include "{(source / "resources.rc").as_posix()}"\n'
        f'1 VERSIONINFO\n'
        f'FILEVERSION {ver_csv}\n'
        f'PRODUCTVERSION {ver_csv}\n'
        f'BEGIN\n'
        f'  BLOCK "StringFileInfo"\n'
        f'  BEGIN\n'
        f'    BLOCK "080404b0"\n'
        f'    BEGIN\n'
        f'      VALUE "ProductName", "ClassBoard Receiver"\n'
        f'      VALUE "FileDescription", "ClassBoard Classroom Receiver"\n'
        f'      VALUE "FileVersion", "{version}"\n'
        f'      VALUE "ProductVersion", "{version}"\n'
        f'    END\n'
        f'  END\n'
        f'  BLOCK "VarFileInfo"\n'
        f'  BEGIN\n'
        f'    VALUE "Translation", 0x0804, 1200\n'
        f'  END\n'
        f'END\n',
        encoding="utf-8",
    )
    resource = temp / "resources.o"
    subprocess.run([args.windres, "-i", str(rc_file), "-o", str(resource)], cwd=source, check=True)
    command = [
        args.cc, "-std=c11", "-Os", "-ffreestanding", "-fno-builtin", "-fno-stack-protector",
        "-fno-tree-loop-distribute-patterns", "-nostdlib", "-mwindows", "-I", str(temp),
        f'-DCB_VERSION="{version}"',
        "board.c", str(resource), "-Wl,-e,entry", "-Wl,--subsystem,windows",
        "-Wl,--nxcompat,--dynamicbase,--high-entropy-va", "-Wl,--stack,4194304",
        "-lshell32", "-lcomdlg32", "-lgdiplus", "-lgdi32", "-luser32", "-ladvapi32", "-lshlwapi", "-lwinmm", "-loleaut32",
        "-lole32", "-lbcrypt", "-lcrypt32", "-lwinhttp", "-liphlpapi", "-lws2_32", "-lmsvcrt", "-lgcc", "-lkernel32",
        "-o", str(output),
    ]
    subprocess.run(command, cwd=source, check=True)
print(output)
