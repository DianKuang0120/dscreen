CC ?= cc
CFLAGS ?= -O2 -g -Wall -Wextra -Wno-unused-parameter
PKGS = wayland-client xkbcommon libpipewire-0.3 gio-2.0 glib-2.0
CFLAGS += $(shell pkg-config --cflags $(PKGS)) -Iproto
LDFLAGS += $(shell pkg-config --libs $(PKGS)) -lpthread -lrt

SRC = src/main.c src/venc.c src/convert.c src/wl.c src/net.c src/portal.c
OBJ = $(SRC:.c=.o) proto/wlr-screencopy-unstable-v1-code.o \
      proto/wlr-virtual-pointer-unstable-v1-code.o \
      proto/virtual-keyboard-unstable-v1-code.o

all: dscreen

dscreen: $(OBJ)
	$(CC) -o $@ $(OBJ) $(LDFLAGS)

%.o: %.c
	$(CC) $(CFLAGS) -c -o $@ $<

# wl.c includes the generated protocol headers
src/wl.o: proto/wlr-screencopy-unstable-v1-client.h \
          proto/wlr-virtual-pointer-unstable-v1-client.h \
          proto/virtual-keyboard-unstable-v1-client.h

proto/%-code.o: proto/%-code.c proto/%-client.h
	$(CC) $(CFLAGS) -c -o $@ $<

# generated from the checked-in protocol XMLs
proto/%-client.h: proto/%.xml
	wayland-scanner client-header $< $@

proto/%-code.c: proto/%.xml
	wayland-scanner private-code $< $@

# standalone encoder smoke test (no wayland needed)
tests/venc_test: tests/venc_test.c
	$(CC) -O2 -Wall -o $@ $<

clean:
	rm -f $(OBJ) dscreen tests/venc_test \
	      proto/wlr-screencopy-unstable-v1-client.h \
	      proto/wlr-screencopy-unstable-v1-code.c \
	      proto/wlr-virtual-pointer-unstable-v1-client.h \
	      proto/wlr-virtual-pointer-unstable-v1-code.c \
	      proto/virtual-keyboard-unstable-v1-client.h \
	      proto/virtual-keyboard-unstable-v1-code.c

.PHONY: all clean
