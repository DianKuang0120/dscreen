/* wl.h — wayland client: wlr-screencopy capture + virtual pointer/keyboard */
#pragma once
#include <stdint.h>

struct wl_state;

struct wl_state *wl_init(const char *socket_name, const char *output_name);
/* capture one frame; pixels are XRGB8888, valid until the next capture */
int wl_frame(struct wl_state *w, uint32_t **pixels, int *width, int *height,
	     int *stride);
int wl_frame_size(struct wl_state *w, int *width, int *height);

void wl_pointer_motion(struct wl_state *w, double nx, double ny);
void wl_pointer_button(struct wl_state *w, int button, int down);
void wl_pointer_axis(struct wl_state *w, int dy);
void wl_key(struct wl_state *w, uint16_t evdev_code, int down);
void wl_set_key_offset(struct wl_state *w, int off);
void wl_flush(struct wl_state *w);
void wl_destroy(struct wl_state *w);
