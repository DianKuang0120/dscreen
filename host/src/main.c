/* main.c — dscreen host: capture → NV12 → venus H.264 → UDP, input over TCP */
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "common.h"
#include "convert.h"
#include "net.h"
#include "portal.h"

void portal_abort_wait(void);
#include "venc.h"
#include "wl.h"

static volatile sig_atomic_t running = 1;
static void on_sig(int s)
{
	(void)s;
	running = 0;
	portal_abort_wait();
}

/* copy the first SPS (type 7) and PPS (type 8) NALs, start code included */
static void extract_csd(const uint8_t *au, int len, uint8_t *sps, int *sps_len,
			uint8_t *pps, int *pps_len, int hevc)
{
	int i = 0;
	while (i + 4 < len) {
		if (au[i] == 0 && au[i + 1] == 0 && au[i + 2] == 1) {
			int hdr = i + 3;
			int type = au[hdr] & 0x1f;
			if (hevc) type = (au[hdr] >> 1) & 0x3f;
			int j = hdr + 1;
			while (j + 3 < len &&
			       !(au[j] == 0 && au[j + 1] == 0 && au[j + 2] == 1))
				j++;
			int end = (j + 3 < len) ? j : len;
			int start = (i > 0 && au[i - 1] == 0) ? i - 1 : i;
			int n = end - start;
			if (!hevc && type == 7 && n > 0 && n < 512) {
				memcpy(sps, au + start, n);
				*sps_len = n;
			} else if (!hevc && type == 8 && n > 0 && n < 128) {
				memcpy(pps, au + start, n);
				*pps_len = n;
			} else if (hevc && (type == 32 || type == 33 || type == 34) &&
				   n > 0 && *sps_len + n < 512) {
				/* VPS + SPS + PPS all go into csd-0 for HEVC */
				memcpy(sps + *sps_len, au + start, n);
				*sps_len += n;
				if (type == 34) { *pps_len = 0; return; }
			}
			if (!hevc && *sps_len && *pps_len) return;
			i = end;
		} else {
			i++;
		}
	}
}

struct ctx {
	struct venc *v;
	struct net *net;
	FILE *fout;
	uint8_t sps[512], pps[128];
	int sps_len, pps_len;
	uint16_t frame_id;
	int fps;
};

/* send one encoded access unit; keyframes get SPS/PPS prepended because the
 * venus encoder cannot repeat sequence headers in-band. */
static void emit(struct ctx *c, const uint8_t *au, size_t len, int key, int *sent)
{
	if (key && c->sps_len && c->pps_len) {
		size_t n = c->sps_len + c->pps_len + len;
		uint8_t *tmp = malloc(n);
		memcpy(tmp, c->sps, c->sps_len);
		memcpy(tmp + c->sps_len, c->pps, c->pps_len);
		memcpy(tmp + c->sps_len + c->pps_len, au, len);
		if (c->fout) fwrite(tmp, 1, n, c->fout);
		if (c->net && net_has_client(c->net)) {
			net_send_frame(c->net, tmp, (int)n, key, c->frame_id++);
			*sent += (int)n;
		}
		free(tmp);
	} else {
		if (c->fout) fwrite(au, 1, len, c->fout);
		if (c->net && net_has_client(c->net)) {
			net_send_frame(c->net, au, (int)len, key, c->frame_id++);
			*sent += (int)len;
		}
	}
}

struct source_ctx {
	struct wl_state *wl;
	struct portal *pt;
};

static int src_frame(struct source_ctx *s, uint32_t **px, int *w, int *h,
		     int *stride, int timeout_ms)
{
	if (s->pt) return portal_frame(s->pt, px, w, h, stride, timeout_ms);
	return wl_frame(s->wl, px, w, h, stride);
}

int main(int argc, char **argv)
{
	const char *output = NULL, *device = "/dev/video-enc0", *file = NULL;
	const char *source = "wl";
	int req_w = 0, req_h = 0, bitrate = 6000000, fps = 30;
	int tcp_port = TCP_PORT, udp_port = UDP_PORT, max_frames = 0, key_offset = 0;
	int bench = 0, qp = 18, keepalive = 15, hevc = 0;

	for (int i = 1; i < argc; i++) {
		if (!strcmp(argv[i], "--output") && i + 1 < argc) output = argv[++i];
		else if (!strcmp(argv[i], "--device") && i + 1 < argc) device = argv[++i];
		else if (!strcmp(argv[i], "--file") && i + 1 < argc) file = argv[++i];
		else if (!strcmp(argv[i], "--bitrate") && i + 1 < argc) bitrate = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--fps") && i + 1 < argc) fps = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--tcp") && i + 1 < argc) tcp_port = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--udp") && i + 1 < argc) udp_port = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--frames") && i + 1 < argc) max_frames = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--keyoffset") && i + 1 < argc) key_offset = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--bench-capture")) bench = 1;
		else if (!strcmp(argv[i], "--source") && i + 1 < argc) source = argv[++i];
		else if (!strcmp(argv[i], "--virtual")) setenv("DSCREEN_PORTAL_TYPES", "4", 1);
		else if (!strcmp(argv[i], "--qp") && i + 1 < argc) qp = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--keepalive") && i + 1 < argc) keepalive = atoi(argv[++i]);
		else if (!strcmp(argv[i], "--codec") && i + 1 < argc) hevc = !strcmp(argv[++i], "hevc");
		else if (!strcmp(argv[i], "--size") && i + 1 < argc) {
			sscanf(argv[++i], "%dx%d", &req_w, &req_h);
		} else {
			LOGE("unknown arg %s", argv[i]);
			fprintf(stderr, "usage: %s [--output NAME] [--device PATH] [--size WxH]"
				" [--bitrate N] [--fps N] [--tcp N] [--udp N]"
				" [--file OUT --frames N]\n", argv[0]);
			return 1;
		}
	}

	signal(SIGINT, on_sig);
	signal(SIGTERM, on_sig);

	struct source_ctx src = { 0 };
	int use_portal = !strcmp(source, "portal");
	if (use_portal) {
		char err[512] = "";
		src.pt = portal_open(err, sizeof(err));
		if (!src.pt) {
			LOGE("portal: %s", err);
			return 1;
		}
	} else {
		src.wl = wl_init(NULL, output);
		if (!src.wl) return 1;
		wl_set_key_offset(src.wl, key_offset);
	}
	struct wl_state *wl = src.wl;

	uint32_t *px = NULL;
	int cw = 0, ch = 0, cstride = 0;
	/* portal may block until the user approves the share dialog */
	while (running && src_frame(&src, &px, &cw, &ch, &cstride,
				    use_portal ? 2000 : 500) < 0) {
		if (use_portal) break;   /* empty screen: use the announced size */
		usleep(10000);
	}
	if (!cw && use_portal && portal_size(src.pt, &cw, &ch) == 0)
		LOG("no frame yet, using the portal's announced size %dx%d", cw, ch);
	if (!cw) { LOGE("no frame from %s", source); return 1; }
	LOG("capture: %dx%d (stride %d px)", cw, ch, cstride);

	if (bench) {
		int n = 0;
		uint64_t tb = now_us();
		while (running && n < 300) {
			if (src_frame(&src, &px, &cw, &ch, &cstride, 500) < 0) continue;
			n++;
			if (n % 60 == 0) {
				double dt = (now_us() - tb) / 1e6;
				LOG("capture-only: %d frames, %.1f fps (%.2f ms/frame)",
				    n, n / dt, dt * 1000 / n);
			}
		}
		if (src.pt) portal_close(src.pt); else wl_destroy(wl);
		return 0;
	}

	if (req_w && (req_w != cw || req_h != ch))
		LOG("warning: --size %dx%d ignored, streaming native %dx%d",
		    req_w, req_h, cw, ch);

	struct venc v;
	if (venc_open(&v, device, cw, ch, bitrate, fps > 0 ? fps / 2 : 30, qp, hevc) < 0)
		return 1;

	size_t nv12_size = (size_t)v.stride * v.pad_h * 3 / 2;
	uint8_t *nv12 = malloc(nv12_size);   /* scratch / black bootstrap */
	uint8_t *last = malloc(nv12_size);   /* last converted frame */
	if (!nv12 || !last) return 1;
	memset(nv12, 0, nv12_size);
	memset(last, 16, (size_t)v.stride * v.pad_h);
	memset(last + (size_t)v.stride * v.pad_h, 128, (size_t)v.stride * v.pad_h / 2);
	int have_last = 0;

	struct net *net = NULL;
	if (!file) {
		net = net_init(tcp_port, udp_port);
		if (!net) return 1;
	}
	FILE *fout = file ? fopen(file, "wb") : NULL;
	if (file && !fout) { LOGE("fopen %s: %s", file, strerror(errno)); return 1; }

	struct ctx c = { .v = &v, .net = net, .fout = fout, .fps = fps };
	uint64_t next_frame_us = now_us();
	uint64_t stat_t0 = now_us(), t_cap = 0, t_conv = 0, t_enc = 0;
	int stat_frames = 0, stat_bytes = 0;
	int last_gen = -1, frames_done = 0, sent = 0;
	int ka_count = 0;
	uint64_t last_ka_us = 0;
	uint64_t last_idr_us = now_us();

	while (running) {
		for (;;) {
			struct net_ev ev;
			if (!net || !net_pop_event(net, &ev)) break;
			switch (ev.type) {
			case MSG_KEY:
				if (wl) wl_key(wl, (uint16_t)ev.b, ev.a);
				break;
			case MSG_MOUSE_MOVE:
				if (wl) wl_pointer_motion(wl, ev.a / 65535.0, ev.b / 65535.0);
				break;
			case MSG_MOUSE_BTN:
				if (wl) wl_pointer_button(wl, ev.a, ev.b);
				break;
			case MSG_MOUSE_WHEEL:
				if (wl) wl_pointer_axis(wl, ev.a);
				break;
			case MSG_TEXT:
				break;
			case MSG_EV_UDP_READY:
				/* client just started listening: push one frame out now,
				 * even if the compositor has been idle for a while */
				venc_force_idr(&v);
				last_idr_us = now_us();
				if (venc_submit(&v, have_last ? last : nv12) == -2) {
					uint8_t *d1; size_t l1; int k1;
					while (venc_poll(&v, &d1, &l1, &k1) == 1) { }
					venc_submit(&v, have_last ? last : nv12);
				}
				LOG("client udp ready -> kicking a frame");
				break;
			case MSG_KEY_REQUEST:
				if (now_us() - last_idr_us > 300000ull) {
					venc_force_idr(&v);
					last_idr_us = now_us();
					LOG("client requested IDR");
				}
				break;
			}
		}

		if (net && net_client_gen(net) != last_gen) {
			last_gen = net_client_gen(net);
			venc_force_idr(&v);
			last_idr_us = now_us();
			LOG("new client -> forcing IDR");
			if (!c.sps_len && venc_submit(&v, have_last ? last : nv12) == -2) {
				uint8_t *d0; size_t l0; int k0;
				while (venc_poll(&v, &d0, &l0, &k0) == 1) { }
				venc_submit(&v, have_last ? last : nv12);
			}
		}

		uint64_t t0 = now_us();
		/* when keepalive is on, poll the compositor at that cadence so the
		 * idle stream still ticks instead of waiting 500 ms per iteration */
		int cap_to = 500;
		if (keepalive > 0) {
			cap_to = 1000 / (keepalive > 100 ? 100 : keepalive);
			if (cap_to < 5) cap_to = 5;
		}
		int got = src_frame(&src, &px, &cw, &ch, &cstride, cap_to) >= 0;
		uint64_t t1 = now_us();

		if (got) {
			uint8_t *dst = venc_acquire(&v);
			if (!dst) {
				uint8_t *d0; size_t l0; int k0;
				while (venc_poll(&v, &d0, &l0, &k0) == 1) {
					if (!c.sps_len && l0)
						extract_csd(d0, (int)l0, c.sps, &c.sps_len,
							    c.pps, &c.pps_len, hevc);
					emit(&c, d0, l0, k0, &sent);
					stat_frames++;
					stat_bytes += sent;
					sent = 0;
				}
				dst = venc_acquire(&v);
			}
			if (dst) {
				xrgb_to_nv12(px, cw, ch, cstride, dst, v.stride, v.pad_h);
				memcpy(last, dst, nv12_size);
				have_last = 1;
				venc_release(&v);
			}
		}
		/* keep the stream ticking while the screen is quiet: re-encoding the
		 * last frame yields a few-hundred-byte P-frame, so the decoder stays
		 * warm and the client sees a steady cadence instead of long silences */
		if (!got && keepalive > 0 && net && net_has_client(net) && have_last) {
			uint64_t period = 1000000ull / (uint64_t)keepalive;
			if (now_us() - last_ka_us >= period) {
				if (venc_submit(&v, last) == 0) {
					last_ka_us = now_us();
					ka_count++;
				}
			}
		}
		uint64_t t2 = now_us();
		uint64_t t3 = t2;

		uint8_t *d; size_t l; int k;
		while (venc_poll(&v, &d, &l, &k) == 1) {
			if (!c.sps_len && l) {
				extract_csd(d, (int)l, c.sps, &c.sps_len, c.pps, &c.pps_len, hevc);
				if (c.sps_len && c.pps_len) {
					LOG("CSD: sps=%d pps=%d", c.sps_len, c.pps_len);
					if (net)
						net_set_stream_info(net, v.width, v.height,
							fps > 0 ? fps : 30, hevc,
							c.sps, c.sps_len, c.pps, c.pps_len);
				}
			}
			emit(&c, d, l, k, &sent);
			stat_frames++;
			stat_bytes += sent;
			sent = 0;
		}
		uint64_t t4 = now_us();

		t_cap += t1 - t0;
		t_conv += t2 - t1;
		t_enc += t4 - t3;
		frames_done++;
		if (max_frames && frames_done >= max_frames) break;

		if (now_us() - last_idr_us > 5000000ull) {
			venc_force_idr(&v);
			last_idr_us = now_us();
		}

		if (now_us() - stat_t0 >= 2000000ull) {
			double dt = (now_us() - stat_t0) / 1e6;
			unsigned long pin = 0, pcopied = 0, pskip = 0, pcus = 0;
			if (src.pt) portal_stats(src.pt, &pin, &pcopied, &pskip, &pcus);
			LOG("%.1f fps | %.2f Mbit/s | cap %.1f ms conv %.1f ms enc %.1f ms"
			    " | pw in %lu copy %lu skip %lu copy %.1f ms | ka %d | client=%d",
			    stat_frames / dt, stat_bytes * 8 / dt / 1e6,
			    t_cap / 1e3 / (stat_frames ? stat_frames : 1),
			    t_conv / 1e3 / (stat_frames ? stat_frames : 1),
			    t_enc / 1e3 / (stat_frames ? stat_frames : 1),
			    pin, pcopied, pskip,
			    pcopied ? (double)pcus / 1e3 / pcopied : 0.0,
			    ka_count, net ? net_has_client(net) : 0);
			stat_t0 = now_us();
			ka_count = 0;
			stat_frames = 0;
			stat_bytes = 0;
			sent = 0;
			t_cap = t_conv = t_enc = 0;
		}

		if (!got) {
			usleep(2000);
		} else if (fps > 0) {
			next_frame_us += 1000000ull / fps;
			int64_t wait = (int64_t)next_frame_us - (int64_t)now_us();
			if (wait > 0) usleep((useconds_t)wait);
			else next_frame_us = now_us();
		}
	}

	LOG("stopping");
	if (fout) fclose(fout);
	venc_close(&v);
	if (net) net_destroy(net);
	free(nv12);
	free(last);
	if (src.pt) portal_close(src.pt); else wl_destroy(wl);
	return 0;
}
