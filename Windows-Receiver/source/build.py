"""Rebuild the Windows x64 receiver with Python 3 and a MinGW-w64 x64 toolchain."""
import argparse
import pathlib
import subprocess
import tempfile

source = pathlib.Path(__file__).resolve().parent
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
    resource = temp / "resources.o"
    subprocess.run([args.windres, "-i", "resources.rc", "-o", str(resource)], cwd=source, check=True)
    command = [
        args.cc, "-std=c11", "-Os", "-ffreestanding", "-fno-builtin", "-fno-stack-protector",
        "-fno-tree-loop-distribute-patterns", "-nostdlib", "-mwindows", "-I", str(temp),
        "board.c", str(resource), "-Wl,-e,entry", "-Wl,--subsystem,windows",
        "-Wl,--nxcompat,--dynamicbase,--high-entropy-va", "-Wl,--stack,4194304",
        "-lshell32", "-lgdiplus", "-lgdi32", "-luser32", "-lshlwapi", "-lwinmm", "-loleaut32",
        "-lole32", "-lbcrypt", "-lcrypt32", "-lwinhttp", "-liphlpapi", "-lws2_32", "-lmsvcrt", "-lgcc", "-lkernel32",
        "-o", str(output),
    ]
    subprocess.run(command, cwd=source, check=True)
print(output)
