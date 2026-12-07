CC ?= cc
CB_VERSION := $(shell tr -d ' \r\n' < ../../VERSION 2>/dev/null || echo 3.3.0)
CPPFLAGS += -D_GNU_SOURCE -DCB_VERSION=\"$(CB_VERSION)\"
CFLAGS ?= -O2 -g
CFLAGS += -std=c11 -Wall -Wextra -Wformat=2 -fstack-protector-strong
LDLIBS ?= -lsqlite3 -lssl -lcrypto -pthread
classboard: main.c routes.c calls.c relay.c storage.c board.h release.h
	$(CC) $(CPPFLAGS) $(CFLAGS) main.c routes.c calls.c relay.c storage.c -o $@ $(LDFLAGS) $(LDLIBS)
clean:
	rm -f classboard
.PHONY: clean
