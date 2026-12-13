# 先编译内部 WinForms 程序，再生成带负载的外层启动器。发布包应装入最终启动器。
"""Wrap a compiled WinForms ClassBoardTeacher.exe into the native x64 self-updating launcher."""
import argparse
import hashlib
import os
import pathlib
import shutil
import subprocess
import tempfile
import zipfile

launcher_dir = pathlib.Path(__file__).resolve().parent
repo_root = launcher_dir.parent.parent
teacher_dir = launcher_dir.parent
source_dir = teacher_dir / "source"
version_file = repo_root / "VERSION"
version = version_file.read_text(encoding="utf-8").strip() if version_file.exists() else "3.3.0"
parts = (version.split(".") + ["0", "0", "0", "0"])[:4]
ver_csv = ",".join(p if p.isdigit() else "0" for p in parts)


def pick_tool(explicit, candidates):
    if explicit:
        return explicit
    extra_dirs = []
    if os.name == "nt":
        for d in (
            r"C:\msys64\mingw64\bin",
            r"C:\ProgramData\mingw64\mingw64\bin",
            r"C:\mingw64\bin",
        ):
            if os.path.isdir(d):
                extra_dirs.append(d)
    search_path = os.pathsep.join(extra_dirs + [os.environ.get("PATH", "")])
    for c in candidates:
        found = shutil.which(c, path=search_path)
        if found:
            return found
    raise SystemExit(f"Required tool not found (tried: {', '.join(candidates)})")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--app", required=True, help="Compiled WinForms ClassBoardTeacher.exe")
    parser.add_argument("--output", required=True, help="Output launcher ClassBoardTeacher.exe")
    parser.add_argument("--zip", dest="zip_out", default="", help="Optional full release ZIP path")
    parser.add_argument("--cc", default="")
    parser.add_argument("--as-bin", dest="as_bin", default="")
    parser.add_argument("--windres", default="")
    args = parser.parse_args()

    cc = pick_tool(args.cc, ["x86_64-w64-mingw32-gcc", "gcc"])
    cc_dir = str(pathlib.Path(cc).resolve().parent)
    env = os.environ.copy()
    env["PATH"] = cc_dir + os.pathsep + env.get("PATH", "")

    def pick_sibling(explicit, candidates):
        if explicit:
            return explicit
        for c in candidates:
            found = shutil.which(c, path=env["PATH"])
            if found:
                return found
        raise SystemExit(f"Required tool not found (tried: {', '.join(candidates)})")

    as_bin = pick_sibling(args.as_bin, ["x86_64-w64-mingw32-as", "as"])
    windres = pick_sibling(args.windres, ["x86_64-w64-mingw32-windres", "windres"])

    machine = subprocess.check_output([cc, "-dumpmachine"], text=True, env=env).strip()
    if "x86_64" not in machine:
        raise SystemExit(f"Expected x86_64 MinGW-w64 compiler, got {cc} ({machine})")

    app_path = pathlib.Path(args.app).resolve()
    app_bytes = app_path.read_bytes()
    if len(app_bytes) < 128 or app_bytes[:2] != b"MZ":
        raise SystemExit(f"Invalid PE input: {app_path}")
    tag = hashlib.sha256(app_bytes).hexdigest()[:20]
    output = pathlib.Path(args.output).resolve()

    with tempfile.TemporaryDirectory() as scratch:
        temp = pathlib.Path(scratch)
        (temp / "tag.h").write_text(f'#define TAG L"\\\\{tag}"\n', encoding="utf-8")
        (temp / "app.bin").write_bytes(app_bytes)
        payload_s = temp / "payload.S"
        payload_s.write_text(
            '.section .rdata,"dr"\n'
            '.balign 8\n'
            '.globl app_size\n'
            'app_size:\n'
            f'.quad {len(app_bytes)}\n'
            '.globl app_data\n'
            'app_data:\n'
            '.incbin "app.bin"\n',
            encoding="ascii",
        )
        payload_o = temp / "payload.o"
        subprocess.run([as_bin, "payload.S", "-o", str(payload_o)], cwd=temp, env=env, check=True)

        shutil.copyfile(source_dir / "ClassBoard.ico", temp / "ClassBoard.ico")
        rc_file = temp / "launcher.rc"
        rc_file.write_text(
            f'1 ICON "ClassBoard.ico"\n'
            f'1 VERSIONINFO\n'
            f'FILEVERSION {ver_csv}\n'
            f'PRODUCTVERSION {ver_csv}\n'
            f'BEGIN\n'
            f'  BLOCK "StringFileInfo"\n'
            f'  BEGIN\n'
            f'    BLOCK "080404b0"\n'
            f'    BEGIN\n'
            f'      VALUE "ProductName", "ClassBoard Teacher"\n'
            f'      VALUE "FileDescription", "ClassBoard Windows Teacher Workbench"\n'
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
        res_o = temp / "launcher_res.o"
        subprocess.run([windres, "-i", "launcher.rc", "-o", str(res_o)], cwd=temp, env=env, check=True)

        cmd = [
            cc, "-std=c11", "-Os", "-s", "-ffreestanding", "-fno-builtin", "-fno-stack-protector",
            "-fno-tree-loop-distribute-patterns", "-nostdlib", "-mwindows",
            "-I", str(temp),
            str(launcher_dir / "wrap_launcher.c"), str(payload_o), str(res_o),
            "-Wl,-e,entry", "-Wl,--subsystem,windows",
            "-Wl,--nxcompat,--dynamicbase,--high-entropy-va", "-Wl,--stack,2097152",
            "-lshell32", "-luser32", "-lkernel32",
            "-o", str(output),
        ]
        subprocess.run(cmd, env=env, check=True)

    exe_size = output.stat().st_size
    if not (128 <= exe_size <= 64 * 1024 * 1024):
        raise SystemExit(f"Invalid launcher EXE size: {exe_size}")
    exe_sha = hashlib.sha256(output.read_bytes()).hexdigest()
    print(f"Built launcher {output} ({exe_size} bytes, tag={tag}, version={version}, cc={machine}) SHA256={exe_sha}")

    if args.zip_out:
        zip_path = pathlib.Path(args.zip_out).resolve()
        readme = (teacher_dir / "使用说明.txt").read_text(encoding="utf-8")
        readme = readme.replace("\r\n", "\n").replace("\n", "\r\n")
        licenses = [
            (source_dir / "NAudio-LICENSE.txt", "NAudio-LICENSE.txt"),
            (source_dir / "AForge-LGPL.txt", "AForge-LGPL.txt"),
            (source_dir / "ZXing-LICENSE.txt", "ZXing-LICENSE.txt"),
            (teacher_dir.parent / "Windows-Receiver" / "source" / "fonts" / "OFL.txt", "ClassBoardSans-OFL.txt"),
        ]
        with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            zf.write(output, "ClassBoardTeacher.exe")
            zf.writestr("ClassBoard.VERSION", version, compress_type=zipfile.ZIP_STORED)
            zf.writestr("使用说明.txt", readme.encode("utf-8-sig"))
            for src, arcname in licenses:
                zf.write(src, arcname)
        zip_size = zip_path.stat().st_size
        if zip_size > 128 * 1024 * 1024:
            raise SystemExit(f"ZIP exceeds 128 MB limit: {zip_size}")
        zip_sha = hashlib.sha256(zip_path.read_bytes()).hexdigest()
        print(f"Created {zip_path} ({zip_size} bytes) SHA256={zip_sha}")


if __name__ == "__main__":
    main()
