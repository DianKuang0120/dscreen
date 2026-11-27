/* wl.c — wayland client for dscreen: wlr-screencopy capture and
 * wlr-virtual-pointer / virtual-keyboard input injection.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>
#include <xkbcommon/xkbcommon.h>

#include "common.h"
#include "wl.h"
#include "virtual-keyboard-unstable-v1-client.h"
#include "wlr-screencopy-unstable-v1-client.h"
#include "wlr-virtual-pointer-unstable-v1-client.h"

struct wl_state {
	struct wl_display *dpy;
	struct wl_registry *reg;
	struct wl_shm *shm;
	struct wl_seat *seat;
	struct wl_output *output;
	char output_name[64];
	int out_w, out_h;

	struct zwlr_screencopy_manager_v1 *scm;
	struct zwlr_virtual_pointer_manager_v1 *vpm;
	struct zwp_virtual_keyboard_manager_v1 *vkm;
	struct zwlr_virtual_pointer_v1 *ptr;
	struct zwp_virtual_keyboard_v1 *kbd;

	/* shm buffer for capture */
	int shm_fd;
	void *shm_data;
	size_t shm_size;
	struct wl_buffer *buf;
	int buf_w, buf_h, buf_stride;
	uint32_t buf_format;

	int frame_done, frame_failed, buf_event;
	int have_frame;
	int key_offset;
	uint32_t *pixels;
	int px_w, px_h, px_stride;
};

static int create_shm_file(size_t size)
{
	int fd = memfd_create("dscreen-shm", MFD_CLOEXEC);
	if (fd < 0) return -1;
	if (ftruncate(fd, (off_t)size) < 0) { close(fd); return -1; }
	return fd;
}

static void buf_release(void *data, struct wl_buffer *b) { (void)data; (void)b; }

static const struct wl_buffer_listener buf_listener = { .release = buf_release };

static void sc_buffer(void *data, struct zwlr_screencopy_frame_v1 *f,
		      uint32_t format, uint32_t width, uint32_t height,
		      uint32_t stride)
{
	struct wl_state *w = data;
	if (w->shm_size < (size_t)stride * height || w->buf_w != (int)width ||
	    w->buf_h != (int)height) {
		if (w->buf) { wl_buffer_destroy(w->buf); w->buf = NULL; }
		if (w->shm_data) { munmap(w->shm_data, w->shm_size); w->shm_data = NULL; }
		if (w->shm_fd >= 0) { close(w->shm_fd); w->shm_fd = -1; }
		w->shm_size = (size_t)stride * height;
		w->shm_fd = create_shm_file(w->shm_size);
		if (w->shm_fd < 0) { LOGE("shm file: %s", strerror(errno)); return; }
		w->shm_data = mmap(NULL, w->shm_size, PROT_READ | PROT_WRITE,
				   MAP_SHARED, w->shm_fd, 0);
		if (w->shm_data == MAP_FAILED) { LOGE("shm mmap"); w->shm_data = NULL; return; }
		struct wl_shm_pool *pool = wl_shm_create_pool(w->shm, w->shm_fd,
							      (int)w->shm_size);
		w->buf = wl_shm_pool_create_buffer(pool, 0, width, height, stride, format);
		wl_shm_pool_destroy(pool);
		wl_buffer_add_listener(w->buf, &buf_listener, w);
		w->buf_w = width; w->buf_h = height; w->buf_stride = stride;
		w->buf_format = format;
	}
	w->buf_event = 1;
}

static void sc_flags(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t flags) { (void)data; (void)f; (void)flags; }
static void sc_damage(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t x, uint32_t y, uint32_t w, uint32_t h)
{ (void)data; (void)f; (void)x; (void)y; (void)w; (void)h; }
static void sc_linux_dmabuf(void *data, struct zwlr_screencopy_frame_v1 *f, uint32_t fmt, uint32_t w, uint32_t h)
{ (void)data; (void)f; (void)fmt; (void)w; (void)h; }
static void sc_buffer_done(void *data, struct zwlr_screencopy_frame_v1 *f) { (void)data; (void)f; }

static void sc_ready(void *data, struct zwlr_screencopy_frame_v1 *f,
		     uint32_t tv_sec_hi, uint32_t tv_sec_lo, uint32_t tv_nsec)
{
	struct wl_state *w = data;
	(void)f; (void)tv_sec_hi; (void)tv_sec_lo; (void)tv_nsec;
	w->frame_done = 1;
	w->have_frame = 1;
	w->pixels = w->shm_data;
	w->px_w = w->buf_w;
	w->px_h = w->buf_h;
	w->px_stride = w->buf_stride;
}

static void sc_failed(void *data, struct zwlr_screencopy_frame_v1 *f)
{
	struct wl_state *w = data;
	(void)f;
	w->frame_failed = 1;
	w->frame_done = 1;
}

static const struct zwlr_screencopy_frame_v1_listener sc_listener = {
	.buffer = sc_buffer,
	.flags = sc_flags,
	.ready = sc_ready,
	.failed = sc_failed,
	.damage = sc_damage,
	.linux_dmabuf = sc_linux_dmabuf,
	.buffer_done = sc_buffer_done,
};

static void output_geometry(void *d, struct wl_output *o, int32_t x, int32_t y,
			    int32_t pw, int32_t ph, int32_t subpixel,
			    const char *make, const char *model, int32_t transform)
{ (void)d; (void)o; (void)x; (void)y; (void)pw; (void)ph; (void)subpixel; (void)make; (void)model; (void)transform; }

static void output_mode(void *d, struct wl_output *o, uint32_t flags,
			int32_t width, int32_t height, int32_t refresh)
{
	struct wl_state *w = d;
	(void)o; (void)refresh;
	if (flags & WL_OUTPUT_MODE_CURRENT) { w->out_w = width; w->out_h = height; }
}

static void output_done(void *d, struct wl_output *o) { (void)d; (void)o; }
static void output_scale(void *d, struct wl_output *o, int32_t factor) { (void)d; (void)o; (void)factor; }
static void output_name(void *d, struct wl_output *o, const char *name)
{
	struct wl_state *w = d;
	(void)o;
	snprintf(w->output_name, sizeof(w->output_name), "%s", name);
}
static void output_description(void *d, struct wl_output *o, const char *desc) { (void)d; (void)o; (void)desc; }

static const struct wl_output_listener output_listener = {
	.geometry = output_geometry,
	.mode = output_mode,
	.done = output_done,
	.scale = output_scale,
	.name = output_name,
	.description = output_description,
};

static void seat_capabilities(void *d, struct wl_seat *s, uint32_t caps)
{ (void)d; (void)s; (void)caps; }
static void seat_name(void *d, struct wl_seat *s, const char *name) { (void)d; (void)s; (void)name; }

static const struct wl_seat_listener seat_listener = {
	.capabilities = seat_capabilities,
	.name = seat_name,
};


static void reg_global(void *data, struct wl_registry *reg, uint32_t name,
		       const char *iface, uint32_t version)
{
	struct wl_state *w = data;
	if (!strcmp(iface, wl_shm_interface.name)) {
		w->shm = wl_registry_bind(reg, name, &wl_shm_interface, 1);
	} else if (!strcmp(iface, wl_output_interface.name)) {
		struct wl_output *o = wl_registry_bind(reg, name, &wl_output_interface,
						       version >= 4 ? 4 : 2);
		wl_output_add_listener(o, &output_listener, w);
		if (!w->output) w->output = o;
	} else if (!strcmp(iface, wl_seat_interface.name)) {
		if (!w->seat) {
			w->seat = wl_registry_bind(reg, name, &wl_seat_interface, 5);
			wl_seat_add_listener(w->seat, &seat_listener, w);
		}
	} else if (!strcmp(iface, zwlr_screencopy_manager_v1_interface.name)) {
		w->scm = wl_registry_bind(reg, name, &zwlr_screencopy_manager_v1_interface,
					  version < 3 ? version : 3);
	} else if (!strcmp(iface, zwlr_virtual_pointer_manager_v1_interface.name)) {
		w->vpm = wl_registry_bind(reg, name, &zwlr_virtual_pointer_manager_v1_interface,
					  version < 2 ? version : 2);
	} else if (!strcmp(iface, zwp_virtual_keyboard_manager_v1_interface.name)) {
		w->vkm = wl_registry_bind(reg, name, &zwp_virtual_keyboard_manager_v1_interface, 1);
	}
}

static void reg_remove(void *data, struct wl_registry *reg, uint32_t name)
{ (void)data; (void)reg; (void)name; }

static const struct wl_registry_listener reg_listener = {
	.global = reg_global,
	.global_remove = reg_remove,
};

static int send_keymap(struct wl_state *w)
{
	struct xkb_context *ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
	if (!ctx) return -1;
	struct xkb_rule_names names = {
		.rules = "evdev", .model = "pc105", .layout = "us", .variant = NULL,
		.options = NULL,
	};
	struct xkb_keymap *km = xkb_keymap_new_from_names(ctx, &names,
						XKB_KEYMAP_COMPILE_NO_FLAGS);
	if (!km) { xkb_context_unref(ctx); return -1; }
	char *str = xkb_keymap_get_as_string(km, XKB_KEYMAP_FORMAT_TEXT_V1);
	if (!str) { xkb_keymap_unref(km); xkb_context_unref(ctx); return -1; }
	size_t len = strlen(str) + 1;
	int fd = create_shm_file(len);
	if (fd >= 0) {
		void *p = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
		if (p != MAP_FAILED) {
			memcpy(p, str, len);
			munmap(p, len);
			zwp_virtual_keyboard_v1_keymap(w->kbd, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1,
						       fd, (uint32_t)len);
			wl_display_flush(w->dpy);
		}
		close(fd);
	}
	free(str);
	xkb_keymap_unref(km);
	xkb_context_unref(ctx);
	return 0;
}

struct wl_state *wl_init(const char *socket_name, const char *output_name)
{
	struct wl_state *w = calloc(1, sizeof(*w));
	w->shm_fd = -1;
	w->output = NULL;
	w->key_offset = 0;
	w->dpy = wl_display_connect(socket_name);
	if (!w->dpy) {
		LOGE("cannot connect to wayland (%s)", socket_name ? socket_name : "default");
		free(w);
		return NULL;
	}
	w->reg = wl_display_get_registry(w->dpy);
	wl_registry_add_listener(w->reg, &reg_listener, w);
	wl_display_roundtrip(w->dpy);
	wl_display_roundtrip(w->dpy);

	if (!w->shm || !w->output || !w->scm) {
		LOGE("missing globals: shm=%p output=%p screencopy=%p",
		     (void *)w->shm, (void *)w->output, (void *)w->scm);
		return NULL;
	}
	LOG("output %s %dx%d", w->output_name[0] ? w->output_name : "?",
	    w->out_w, w->out_h);

	if (w->seat && w->vpm)
		w->ptr = zwlr_virtual_pointer_manager_v1_create_virtual_pointer(w->vpm, w->seat);
	if (w->seat && w->vkm) {
		w->kbd = zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(w->vkm, w->seat);
		if (w->kbd) send_keymap(w);
	}
	if (!w->ptr) LOG("warning: no virtual pointer (input will be keyboard only)");
	if (!w->kbd) LOG("warning: no virtual keyboard (no keyboard input)");
	wl_display_flush(w->dpy);
	return w;
}

static void pump(struct wl_state *w)
{
	while (wl_display_prepare_read(w->dpy) != 0)
		wl_display_dispatch_pending(w->dpy);
	wl_display_flush(w->dpy);
	struct pollfd pfd = { .fd = wl_display_get_fd(w->dpy), .events = POLLIN };
	int r = poll(&pfd, 1, 200);
	if (r > 0) {
		wl_display_read_events(w->dpy);
		wl_display_dispatch_pending(w->dpy);
	} else {
		wl_display_cancel_read(w->dpy);
	}
}

int wl_frame(struct wl_state *w, uint32_t **pixels, int *width, int *height,
	     int *stride)
{
	w->frame_done = 0;
	w->frame_failed = 0;
	w->have_frame = 0;
	w->buf_event = 0;

	struct zwlr_screencopy_frame_v1 *f =
		zwlr_screencopy_manager_v1_capture_output(w->scm, 0, w->output);
	zwlr_screencopy_frame_v1_add_listener(f, &sc_listener, w);
	wl_display_flush(w->dpy);

	uint64_t deadline = now_us() + 500000;
	while (!w->buf_event && !w->frame_failed && now_us() < deadline)
		pump(w);
	if (w->frame_failed || !w->buf) {
		zwlr_screencopy_frame_v1_destroy(f);
		return -1;
	}

	zwlr_screencopy_frame_v1_copy(f, w->buf);
	while (!w->frame_done && now_us() < deadline)
		pump(w);
	zwlr_screencopy_frame_v1_destroy(f);

	if (w->frame_failed || !w->have_frame)
		return -1;

	*pixels = w->pixels;
	*width = w->px_w;
	*height = w->px_h;
	*stride = w->px_stride / 4;
	return 0;
}

int wl_frame_size(struct wl_state *w, int *width, int *height)
{
	if (!w->have_frame) return -1;
	*width = w->px_w;
	*height = w->px_h;
	return 0;
}

static uint32_t now_ms32(void) { return (uint32_t)(now_us() / 1000); }

void wl_pointer_motion(struct wl_state *w, double nx, double ny)
{
	if (!w->ptr) return;
	uint32_t extent = 65535;
	uint32_t x = (uint32_t)(nx * (extent - 1));
	uint32_t y = (uint32_t)(ny * (extent - 1));
	zwlr_virtual_pointer_v1_motion_absolute(w->ptr, now_ms32(), x, y, extent, extent);
	zwlr_virtual_pointer_v1_frame(w->ptr);
}

void wl_pointer_button(struct wl_state *w, int button, int down)
{
	if (!w->ptr) return;
	uint32_t btn = 0x110; /* BTN_LEFT */
	if (button == 2) btn = 0x111;      /* BTN_RIGHT */
	else if (button == 3) btn = 0x112; /* BTN_MIDDLE */
	zwlr_virtual_pointer_v1_button(w->ptr, now_ms32(), btn,
				       down ? 1 : 0);
	zwlr_virtual_pointer_v1_frame(w->ptr);
}

void wl_pointer_axis(struct wl_state *w, int dy)
{
	if (!w->ptr || !dy) return;
	zwlr_virtual_pointer_v1_axis(w->ptr, now_ms32(), 0, wl_fixed_from_int(dy));
	zwlr_virtual_pointer_v1_frame(w->ptr);
}

void wl_key(struct wl_state *w, uint16_t evdev_code, int down)
{
	if (!w->kbd) return;
	zwp_virtual_keyboard_v1_key(w->kbd, now_ms32(), evdev_code + w->key_offset,
				    down ? 1 : 0);
}

void wl_set_key_offset(struct wl_state *w, int off) { w->key_offset = off; }

void wl_flush(struct wl_state *w) { wl_display_flush(w->dpy); }

void wl_destroy(struct wl_state *w)
{
	if (!w) return;
	if (w->buf) wl_buffer_destroy(w->buf);
	if (w->shm_data) munmap(w->shm_data, w->shm_size);
	if (w->shm_fd >= 0) close(w->shm_fd);
	if (w->ptr) zwlr_virtual_pointer_v1_destroy(w->ptr);
	if (w->kbd) zwp_virtual_keyboard_v1_destroy(w->kbd);
	if (w->dpy) wl_display_disconnect(w->dpy);
	free(w);
}
