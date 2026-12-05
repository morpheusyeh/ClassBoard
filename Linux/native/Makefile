CC ?= cc
CPPFLAGS += -D_GNU_SOURCE
CFLAGS ?= -O2 -g
CFLAGS += -std=c11 -Wall -Wextra -Wformat=2 -fstack-protector-strong
LDLIBS ?= -lsqlite3 -lssl -lcrypto -pthread
classboard: main.c routes.c calls.c relay.c storage.c board.h release.h
	$(CC) $(CPPFLAGS) $(CFLAGS) main.c routes.c calls.c relay.c storage.c -o $@ $(LDFLAGS) $(LDLIBS)
clean:
	rm -f classboard
.PHONY: clean
