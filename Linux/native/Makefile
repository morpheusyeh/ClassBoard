# 两个生成头文件分别嵌入下载页面和版本读取命令。修改原文件后由依赖规则重新生成。
CC ?= cc
CB_VERSION := $(shell tr -d ' \r\n' < ../../VERSION 2>/dev/null || echo 3.3.0)
CPPFLAGS += -D_GNU_SOURCE -DCB_VERSION=\"$(CB_VERSION)\"
CFLAGS ?= -O2 -g
CFLAGS += -std=c11 -Wall -Wextra -Wformat=2 -fstack-protector-strong
LDLIBS ?= -lsqlite3 -lssl -lcrypto -pthread
classboard: main.c routes.c calls.c relay.c storage.c files.c database_backup.c board.h release.h downloads_html.h package_version_command.h
	$(CC) $(CPPFLAGS) $(CFLAGS) main.c routes.c calls.c relay.c storage.c files.c database_backup.c -o $@ $(LDFLAGS) $(LDLIBS)
downloads_html.h: ../downloads.html
	python3 -c 'import pathlib; b=pathlib.Path("../downloads.html").read_bytes(); print("static const unsigned char DOWNLOADS_HTML[] = {" + ",".join(str(x) for x in b) + "};")' > $@
package_version_command.h: package_version.py
	python3 -c 'import json, pathlib, shlex; print("#define PACKAGE_VERSION_COMMAND " + json.dumps("/usr/bin/python3 -I -c " + shlex.quote(pathlib.Path("package_version.py").read_text())))' > $@
clean:
	rm -f classboard downloads_html.h package_version_command.h
.PHONY: clean
