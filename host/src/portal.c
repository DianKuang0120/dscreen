/* portal.c — xdg-desktop-portal ScreenCast client (D-Bus) + PipeWire capture.
 *
 * Flow: CreateSession -> SelectSources(monitor) -> Start (shows the compositor's
 * "share screen" dialog) -> OpenPipeWireRemote -> consume the node with
 * libpipewire, forcing MemFd buffers so we get CPU-mappable frames.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <gio/gio.h>
#include <pipewire/pipewire.h>
#include <pthread.h>
#include <spa/param/buffers.h>
#include <spa/param/video/format-utils.h>
#include <spa/param/video/raw.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "common.h"
#include "portal.h"

#define PORTAL_BUS "org.freedesktop.portal.Desktop"
#define PORTAL_PATH "/org/freedesktop/portal/desktop"
#define PORTAL_SC "org.freedesktop.portal.ScreenCast"
#define PORTAL_REQ "org.freedesktop.portal.Request"

struct portal {
	GDBusConnection *bus;
	char *session;

	int pw_fd;
	int node_id;

	/* frame hand-off */
	pthread_mutex_t m;
	pthread_cond_t cv;
	uint8_t *buf[2];
	size_t cap[2];
	int cur;
	int width, height, stride;
	uint32_t format;      /* spa_video_format */
	int have_frame;
	int taken;
	int want;      /* consumer is blocked waiting for a frame */
	unsigned long skipped;
	unsigned long frames_in;
	unsigned long frames_copied;
	unsigned long copy_us;
	unsigned long serial;

	struct pw_thread_loop *tl;
	struct pw_stream *stream;
	struct spa_hook stream_listener;
	int fatal;
};

/* ---------------------------------------------------------------- */
/* D-Bus helpers                                                     */
/* ---------------------------------------------------------------- */

struct req_wait {
	GMainLoop *loop;
	guint code;
	GVariant *results;
};

static GMainLoop *g_wait_loop;

/* let a Ctrl-C / SIGTERM break out of a pending portal request */
void portal_abort_wait(void)
{
	if (g_wait_loop) g_main_loop_quit(g_wait_loop);
}

static gboolean on_wait_timeout(gpointer data)
{
	g_main_loop_quit((GMainLoop *)data);
	return G_SOURCE_REMOVE;
}

static void on_response(GDBusConnection *conn, const char *sender,
			const char *path, const char *iface, const char *signal,
			GVariant *params, gpointer userdata)
{
	(void)conn; (void)sender; (void)path; (void)iface; (void)signal;
	struct req_wait *w = userdata;
	guint code = 0;
	GVariant *results = NULL;
	g_variant_get(params, "(u@a{sv})", &code, &results);
	w->code = code;
	w->results = results;
	if (w->loop) g_main_loop_quit(w->loop);
}

/* call a portal method that returns a Request handle, then wait for Response */
static GVariant *portal_request(struct portal *p, const char *method,
				GVariant *args, guint *out_code, char *err,
				int errlen)
{
	GError *e = NULL;
	GVariant *ret = g_dbus_connection_call_sync(p->bus, PORTAL_BUS, PORTAL_PATH,
						    PORTAL_SC, method, args, NULL,
						    G_DBUS_CALL_FLAGS_NONE, -1,
						    NULL, &e);
	if (!ret) {
		snprintf(err, errlen, "%s: %s", method, e ? e->message : "failed");
		if (e) g_error_free(e);
		return NULL;
	}
	const char *req_path = NULL;
	g_variant_get(ret, "(&o)", &req_path);
	char *path = g_strdup(req_path);
	g_variant_unref(ret);

	struct req_wait w = { .loop = g_main_loop_new(NULL, FALSE) };
	guint sub = g_dbus_connection_signal_subscribe(p->bus, PORTAL_BUS, PORTAL_REQ,
		"Response", path, NULL, G_DBUS_SIGNAL_FLAGS_NONE,
		on_response, &w, NULL);
	guint timer = g_timeout_add_seconds(15, on_wait_timeout, w.loop);
	g_wait_loop = w.loop;
	g_main_loop_run(w.loop);
	g_wait_loop = NULL;
	g_source_remove(timer);
	g_dbus_connection_signal_unsubscribe(p->bus, sub);
	g_main_loop_unref(w.loop);
	g_free(path);

	if (out_code) *out_code = w.code;
	if (!w.results) {
		snprintf(err, errlen, "%s: no response (portal stuck? try "
			 "`systemctl --user restart plasma-xdg-desktop-portal-kde`)",
			 method);
		return NULL;
	}
	if (w.code != 0) {
		snprintf(err, errlen, "%s: request cancelled/denied (code %u)",
			 method, w.code);
		if (w.results) g_variant_unref(w.results);
		return NULL;
	}
	return w.results ? w.results : g_variant_new("(a{sv})", NULL);
}

static void add_token(GVariantBuilder *b, const char *token)
{
	GVariantBuilder opt;
	g_variant_builder_init(&opt, G_VARIANT_TYPE_VARDICT);
	g_variant_builder_add(&opt, "{sv}", "handle_token",
			      g_variant_new_string(token));
	g_variant_builder_add(b, "(a{sv})", &opt);
}

static struct portal *portal_open_dbus(char *err, int errlen)
{
	GError *e = NULL;
	struct portal *p = calloc(1, sizeof(*p));
	p->pw_fd = -1;
	char tok[64][64];
	unsigned run = (unsigned)getpid();
	pthread_mutex_init(&p->m, NULL);
	pthread_cond_init(&p->cv, NULL);

	p->bus = g_bus_get_sync(G_BUS_TYPE_SESSION, NULL, &e);
	if (!p->bus) {
		snprintf(err, errlen, "session bus: %s", e ? e->message : "?");
		portal_close(p);
		return NULL;
	}
	LOG("portal: creating screencast session");

	/* CreateSession */
	GVariantBuilder opts;
	g_variant_builder_init(&opts, G_VARIANT_TYPE_VARDICT);
	snprintf(tok[0], sizeof(tok[0]), "dscreen_create_%u", run);
	g_variant_builder_add(&opts, "{sv}", "handle_token",
			      g_variant_new_string(tok[0]));
	g_variant_builder_add(&opts, "{sv}", "session_handle_token",
			      g_variant_new_string("dscreen_session"));
	guint code = 0;
	GVariant *res = portal_request(p, "CreateSession",
		g_variant_new("(a{sv})", &opts), &code, err, errlen);
	if (!res) return NULL;
	GVariant *sh = g_variant_lookup_value(res, "session_handle",
					      G_VARIANT_TYPE_STRING);
	if (!sh) {
		snprintf(err, errlen, "CreateSession: no session_handle");
		portal_close(p);
		return NULL;
	}
	p->session = g_variant_dup_string(sh, NULL);
	g_variant_unref(sh);
	g_variant_unref(res);
	LOG("portal: session %s", p->session);

	/* SelectSources: monitors, cursor embedded */
	g_variant_builder_init(&opts, G_VARIANT_TYPE_VARDICT);
	snprintf(tok[1], sizeof(tok[1]), "dscreen_select_%u", run);
	g_variant_builder_add(&opts, "{sv}", "handle_token",
			      g_variant_new_string(tok[1]));
	{
		const char *t = getenv("DSCREEN_PORTAL_TYPES");
		guint32 types = t ? (guint32)atoi(t) : 1u;
		LOG("portal: requesting source types 0x%x (1=monitor 2=window 4=virtual)", types);
		g_variant_builder_add(&opts, "{sv}", "types", g_variant_new_uint32(types));
	}
	g_variant_builder_add(&opts, "{sv}", "multiple", g_variant_new_boolean(FALSE));
	g_variant_builder_add(&opts, "{sv}", "cursor_mode", g_variant_new_uint32(2));
	res = portal_request(p, "SelectSources",
		g_variant_new("(oa{sv})", p->session, &opts), &code, err, errlen);
	if (!res) return NULL;
	g_variant_unref(res);

	/* Start: this is where the compositor shows its dialog */
	LOG("portal: waiting for the screen-share dialog (click Share on the board)");
	g_variant_builder_init(&opts, G_VARIANT_TYPE_VARDICT);
	snprintf(tok[2], sizeof(tok[2]), "dscreen_start_%u", run);
	g_variant_builder_add(&opts, "{sv}", "handle_token",
			      g_variant_new_string(tok[2]));
	res = portal_request(p, "Start",
		g_variant_new("(osa{sv})", p->session, "", &opts), &code, err, errlen);
	if (!res) return NULL;

	GVariant *streams = g_variant_lookup_value(res, "streams",
						   G_VARIANT_TYPE("a(ua{sv})"));
	if (!streams) {
		snprintf(err, errlen, "Start: no streams");
		portal_close(p);
		return NULL;
	}
	gsize n = g_variant_n_children(streams);
	if (n < 1) {
		snprintf(err, errlen, "Start: empty stream list");
		portal_close(p);
		return NULL;
	}
	GVariant *ent = g_variant_get_child_value(streams, 0);
	guint32 node = 0;
	GVariant *props = NULL;
	g_variant_get(ent, "(u@a{sv})", &node, &props);
	p->node_id = (int)node;
	g_variant_unref(ent);
	g_variant_unref(streams);

	GVariant *sz = g_variant_lookup_value(props, "size",
					     G_VARIANT_TYPE("(ii)"));
	if (sz) {
		gint32 w = 0, h = 0;
		g_variant_get(sz, "(ii)", &w, &h);
		LOG("portal: node %d, size %dx%d", p->node_id, w, h);
		p->width = w;
		p->height = h;
		g_variant_unref(sz);
	}
	if (props) g_variant_unref(props);
	g_variant_unref(res);

	/* OpenPipeWireRemote */
	GVariantBuilder empty;
	g_variant_builder_init(&empty, G_VARIANT_TYPE_VARDICT);
	GUnixFDList *fd_list = NULL;
	GVariant *fdret = g_dbus_connection_call_with_unix_fd_list_sync(p->bus,
		PORTAL_BUS, PORTAL_PATH, PORTAL_SC, "OpenPipeWireRemote",
		g_variant_new("(oa{sv})", p->session, &empty), G_VARIANT_TYPE("(h)"),
		G_DBUS_CALL_FLAGS_NONE, -1, NULL, &fd_list, NULL, &e);
	if (!fdret) {
		snprintf(err, errlen, "OpenPipeWireRemote: %s",
			 e ? e->message : "failed");
		portal_close(p);
		return NULL;
	}
	gint32 fd_index = -1;
	g_variant_get(fdret, "(h)", &fd_index);
	g_variant_unref(fdret);
	GError *fe = NULL;
	int fd = fd_list ? g_unix_fd_list_get(fd_list, fd_index, &fe) : -1;
	if (fd_list) g_object_unref(fd_list);
	if (fd < 0) {
		snprintf(err, errlen, "OpenPipeWireRemote: no fd (%s)",
			 fe ? fe->message : "index out of range");
		if (fe) g_error_free(fe);
		portal_close(p);
		return NULL;
	}
	p->pw_fd = fd;
	LOG("portal: pipewire fd %d for node %d", p->pw_fd, p->node_id);
	return p;
}
/* ---------------------------------------------------------------- */
/* PipeWire consumer                                                 */
/* ---------------------------------------------------------------- */

static int fmt_is_rgba(uint32_t f)
{
	return f == SPA_VIDEO_FORMAT_RGBA || f == SPA_VIDEO_FORMAT_RGBx;
}

static void copy_frame(struct portal *p, const uint8_t *src, int sstride,
		       int w, int h)
{
	uint64_t t0 = now_us();
	pthread_mutex_lock(&p->m);
	p->frames_in++;
	if (!p->want && p->have_frame) {
		/* nobody is waiting and a frame is already buffered: skip the copy
		 * (KWin renders this output at ~120 Hz, copying everything is 1 GB/s) */
		p->skipped++;
		pthread_mutex_unlock(&p->m);
		return;
	}
	if (p->have_frame && !p->taken) {
		/* consumer is still busy with the previous frame: keep the newer one,
		 * but skip the copy so we do not burn 10 ms of memcpy per frame */
		p->skipped++;
		pthread_mutex_unlock(&p->m);
		return;
	}
	int back = p->cur ^ 1;
	size_t need = (size_t)w * 4 * h;
	if (p->cap[back] < need) {
		p->buf[back] = realloc(p->buf[back], need);
		p->cap[back] = need;
	}
	uint8_t *dst = p->buf[back];
	int rgba = fmt_is_rgba(p->format);
	for (int y = 0; y < h; y++) {
		const uint8_t *s = src + (size_t)y * sstride;
		uint8_t *d = dst + (size_t)y * w * 4;
		if (!rgba) {
			memcpy(d, s, (size_t)w * 4);
		} else {
			for (int x = 0; x < w; x++) {
				d[4 * x + 0] = s[4 * x + 2];
				d[4 * x + 1] = s[4 * x + 1];
				d[4 * x + 2] = s[4 * x + 0];
				d[4 * x + 3] = s[4 * x + 3];
			}
		}
	}
	p->width = w;
	p->height = h;
	p->stride = w * 4;
	p->cur = back;
	p->copy_us += now_us() - t0;
	p->have_frame = 1;
	p->taken = 0;
	p->serial++;
	pthread_cond_signal(&p->cv);
	p->frames_copied++;
	pthread_mutex_unlock(&p->m);
}

int portal_size(struct portal *p, int *w, int *h)
{
	if (p->width <= 0 || p->height <= 0) return -1;
	*w = p->width;
	*h = p->height;
	return 0;
}

void portal_stats(struct portal *p, unsigned long *in, unsigned long *copied,
		  unsigned long *skipped, unsigned long *copy_us)
{
	pthread_mutex_lock(&p->m);
	if (in) *in = p->frames_in;
	if (copied) *copied = p->frames_copied;
	if (skipped) *skipped = p->skipped;
	if (copy_us) *copy_us = p->copy_us;
	pthread_mutex_unlock(&p->m);
}

static void on_process(void *userdata)
{
	struct portal *p = userdata;
	struct pw_buffer *b = pw_stream_dequeue_buffer(p->stream);
	if (!b) return;
	struct spa_buffer *sb = b->buffer;
	struct spa_data *d = &sb->datas[0];
	if (!d->data || !d->chunk) {
		pw_stream_queue_buffer(p->stream, b);
		return;
	}
	int32_t stride = d->chunk->stride;
	int w = p->width, h = p->height;
	if (stride <= 0) stride = w * 4;
	if (w > 0 && h > 0 && d->chunk->size >= (uint32_t)(stride * (h - 1) + w * 4))
		copy_frame(p, d->data, stride, w, h);
	pw_stream_queue_buffer(p->stream, b);
}

static void on_param_changed(void *userdata, uint32_t id, const struct spa_pod *param)
{
	struct portal *p = userdata;
	LOG("portal: param_changed id=%u param=%p type=%d", id, (const void *)param,
	    param ? (int)SPA_POD_TYPE(param) : -1);
	if (!param || id != SPA_PARAM_Format) return;
	struct spa_video_info_raw info;
	int pr = spa_format_video_raw_parse(param, &info);
	LOG("portal: raw_parse=%d fmt=%u %dx%d", pr, info.format,
	    info.size.width, info.size.height);
	if (pr < 0) return;
	if (info.format != SPA_VIDEO_FORMAT_BGRA && info.format != SPA_VIDEO_FORMAT_BGRx
	    && info.format != SPA_VIDEO_FORMAT_RGBA && info.format != SPA_VIDEO_FORMAT_RGBx) {
		LOG("portal: unsupported pixel format %u", info.format);
		return;
	}
	p->format = info.format;
	p->width = info.size.width;
	p->height = info.size.height;
	LOG("portal: format %ux%u (0x%x)", p->width, p->height, p->format);
}

static void on_state_changed(void *userdata, enum pw_stream_state old,
			     enum pw_stream_state state, const char *error)
{
	struct portal *p = userdata;
	(void)old;
	LOG("portal: stream %s%s%s", pw_stream_state_as_string(state),
	    error ? ": " : "", error ? error : "");
	if (state == PW_STREAM_STATE_ERROR) {
		pthread_mutex_lock(&p->m);
		p->fatal = 1;
		pthread_cond_signal(&p->cv);
		pthread_mutex_unlock(&p->m);
	}
}

static const struct pw_stream_events stream_events = {
	PW_VERSION_STREAM_EVENTS,
	.state_changed = on_state_changed,
	.param_changed = on_param_changed,
	.process = on_process,
};

static int portal_start_pipewire(struct portal *p, char *err, int errlen)
{
	static int pw_inited;
	if (!pw_inited) { pw_init(NULL, NULL); pw_inited = 1; }

	p->tl = pw_thread_loop_new("dscreen-portal", NULL);
	if (!p->tl) { snprintf(err, errlen, "pw_thread_loop_new"); return -1; }

	pw_thread_loop_lock(p->tl);
	struct pw_context *ctx = pw_context_new(pw_thread_loop_get_loop(p->tl), NULL, 0);
	if (!ctx) { pw_thread_loop_unlock(p->tl); snprintf(err, errlen, "pw_context_new"); return -1; }
	struct pw_core *core = pw_context_connect_fd(ctx, p->pw_fd, NULL, 0);
	if (!core) { pw_thread_loop_unlock(p->tl); snprintf(err, errlen, "pw_context_connect_fd"); return -1; }

	p->stream = pw_stream_new(core, "dscreen", pw_properties_new(
		PW_KEY_MEDIA_TYPE, "Video",
		PW_KEY_MEDIA_CATEGORY, "Capture",
		PW_KEY_MEDIA_ROLE, "Screen", NULL));
	if (!p->stream) { pw_thread_loop_unlock(p->tl); snprintf(err, errlen, "pw_stream_new"); return -1; }
	pw_stream_add_listener(p->stream, &p->stream_listener, &stream_events, p);

	uint8_t buffer[2048];
	struct spa_pod_builder b = SPA_POD_BUILDER_INIT(buffer, sizeof(buffer));
	struct spa_pod *params[2];
	struct spa_pod_frame f[2];

	spa_pod_builder_push_object(&b, &f[0], SPA_TYPE_OBJECT_Format, SPA_PARAM_EnumFormat);
	spa_pod_builder_add(&b,
		SPA_FORMAT_mediaType, SPA_POD_Id(SPA_MEDIA_TYPE_video),
		SPA_FORMAT_mediaSubtype, SPA_POD_Id(SPA_MEDIA_SUBTYPE_raw), 0);
	spa_pod_builder_prop(&b, SPA_FORMAT_VIDEO_format, 0);
	spa_pod_builder_push_choice(&b, &f[1], SPA_CHOICE_Enum, 0);
	spa_pod_builder_id(&b, SPA_VIDEO_FORMAT_BGRA);   /* default */
	spa_pod_builder_id(&b, SPA_VIDEO_FORMAT_BGRA);
	spa_pod_builder_id(&b, SPA_VIDEO_FORMAT_BGRx);
	spa_pod_builder_id(&b, SPA_VIDEO_FORMAT_RGBA);
	spa_pod_builder_id(&b, SPA_VIDEO_FORMAT_RGBx);
	spa_pod_builder_pop(&b, &f[1]);
	params[0] = spa_pod_builder_pop(&b, &f[0]);

	/* force CPU-mappable buffers: no dmabuf */
	spa_pod_builder_push_object(&b, &f[0], SPA_TYPE_OBJECT_ParamBuffers, SPA_PARAM_Buffers);
	spa_pod_builder_add(&b,
		SPA_PARAM_BUFFERS_buffers, SPA_POD_CHOICE_RANGE_Int(4, 2, 8),
		SPA_PARAM_BUFFERS_dataType,
		SPA_POD_CHOICE_FLAGS_Int((1 << SPA_DATA_MemFd) | (1 << SPA_DATA_MemPtr)),
		0);
	params[1] = spa_pod_builder_pop(&b, &f[0]);

	int r = pw_stream_connect(p->stream, PW_DIRECTION_INPUT, (uint32_t)p->node_id,
		PW_STREAM_FLAG_AUTOCONNECT | PW_STREAM_FLAG_MAP_BUFFERS,
		(const struct spa_pod **)params, 2);
	pw_thread_loop_unlock(p->tl);
	if (r < 0) { snprintf(err, errlen, "pw_stream_connect: %d", r); return -1; }
	pw_stream_set_active(p->stream, true);
	if (pw_thread_loop_start(p->tl) < 0) {
		snprintf(err, errlen, "pw_thread_loop_start");
		return -1;
	}
	return 0;
}

struct portal *portal_open(char *err, int errlen)
{
	struct portal *p = portal_open_dbus(err, errlen);
	if (!p) return NULL;
	if (portal_start_pipewire(p, err, errlen) < 0) {
		portal_close(p);
		return NULL;
	}
	return p;
}

int portal_frame(struct portal *p, uint32_t **pixels, int *width, int *height,
		 int *stride, int timeout_ms)
{
	pthread_mutex_lock(&p->m);
	/* a frame may already be waiting (the mailbox skipped newer ones) */
	p->want = 1;
	if (p->have_frame && !p->taken) {
		p->taken = 1;
		p->want = 0;
		*pixels = (uint32_t *)p->buf[p->cur];
		*width = p->width;
		*height = p->height;
		*stride = p->stride / 4;
		pthread_mutex_unlock(&p->m);
		return 0;
	}
	struct timespec ts;
	clock_gettime(CLOCK_REALTIME, &ts);
	ts.tv_sec += timeout_ms / 1000;
	ts.tv_nsec += (long)(timeout_ms % 1000) * 1000000L;
	if (ts.tv_nsec >= 1000000000L) { ts.tv_sec++; ts.tv_nsec -= 1000000000L; }
	unsigned long before = p->serial;
	while (p->serial == before && !p->fatal)
		if (pthread_cond_timedwait(&p->cv, &p->m, &ts) != 0) break;
	p->want = 0;
	int ok = p->serial != before && p->have_frame;
	if (ok) {
		p->taken = 1;
		*pixels = (uint32_t *)p->buf[p->cur];
		*width = p->width;
		*height = p->height;
		*stride = p->stride / 4;
	}
	pthread_mutex_unlock(&p->m);
	return ok ? 0 : -1;
}

void portal_close(struct portal *p)
{
	if (!p) return;
	if (p->bus && p->session) {
		/* release the compositor's screencast session immediately, otherwise
		 * the next Start() blocks until the portal times it out */
		g_dbus_connection_call_sync(p->bus, PORTAL_BUS, p->session,
			"org.freedesktop.portal.Session", "Close", NULL, NULL,
			G_DBUS_CALL_FLAGS_NONE, 2000, NULL, NULL);
	}
	if (p->tl) {
		pw_thread_loop_stop(p->tl);
		if (p->stream) pw_stream_destroy(p->stream);
		pw_thread_loop_destroy(p->tl);
	}
	if (p->pw_fd >= 0) close(p->pw_fd);
	free(p->buf[0]);
	free(p->buf[1]);
	if (p->session) g_free(p->session);
	if (p->bus) g_object_unref(p->bus);
	free(p);
}
