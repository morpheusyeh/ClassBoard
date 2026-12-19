#!/usr/bin/env bash
# 在 Linux 上执行离线回归。测试使用临时数据库、模拟推送和本机 TLS，不上传产物。
set -euo pipefail
cd "$(dirname "$0")/.."
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
make -C Linux/native
for check in tests/*.cjs; do node "$check"; done
for check in preview-delta receiver-health file-chunk media-upload-core playback-history; do
  cc -std=c11 -Wall -Wextra -fsanitize=undefined -fno-sanitize-recover=all "tests/$check.c" -o "$scratch/$check"
  "$scratch/$check"
done
cc -D_GNU_SOURCE -ffunction-sections -fdata-sections -Wl,--gc-sections tests/release-poll.c Linux/native/storage.c -pthread -lcrypto -lsqlite3 -o "$scratch/release"
"$scratch/release"
python3 tests/camera-feed.py
python3 tests/ios-source-membership.py
# 预览调速测试仅依赖 JDK，未安装时保留其他平台回归。
if command -v javac >/dev/null && command -v java >/dev/null; then
  javac -encoding UTF-8 -d "$scratch" Android/app/src/main/java/school/classboard/teacher/PreviewPacer.java tests/PreviewPacerTest.java
  java -cp "$scratch" school.classboard.teacher.PreviewPacerTest
fi
# 有 Swift 工具链时运行真实坐标与输入队列代码，纯 C 环境保留其他测试。
if command -v swiftc >/dev/null; then
  python3 tests/ios-control.py
  python3 tests/ios-navigation.py
fi
python3 tests/lan-http.py
python3 tests/lan-signature.py
python3 tests/tray-visibility.py
python3 tests/bark-delivery.py
python3 tests/database-backup.py
python3 tests/classroom-transport.py
