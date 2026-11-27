/* net.c — TCP control/input channel + UDP video sender */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "common.h"
#include "net.h"

#define QSIZE 256

#define HIST 24

struct hist_frame {
	uint16_t id;
	int len;
	int key;
	uint8_t *data;
};

struct net {
	int tcp_fd, udp_fd;
	int client_fd;
	struct sockaddr_in caddr;
	int has_addr;
	int gen;

	uint8_t sps[512], pps[128];
	int sps_len, pps_len;
	int w, h, fps, codec;

	struct hist_frame hist[HIST];
	int hist_next;

	struct net_ev q[QSIZE];
	int qh, qt;

	pthread_t th;
	pthread_mutex_t lock;
	volatile int stop;
};

static void send_packets(struct net *n, const uint8_t *au, int len, int key,
			 uint16_t frame_id);

static void push_event(struct net *n, int type, int a, int b)
{
	pthread_mutex_lock(&n->lock);
	int next = (n->qt + 1) % QSIZE;
	if (next != n->qh) {
		n->q[n->qt].type = type;
		n->q[n->qt].a = a;
		n->q[n->qt].b = b;
		n->qt = next;
	}
	pthread_mutex_unlock(&n->lock);
}

int net_pop_event(struct net *n, struct net_ev *ev)
{
	int r = 0;
	pthread_mutex_lock(&n->lock);
	if (n->qh != n->qt) {
		*ev = n->q[n->qh];
		n->qh = (n->qh + 1) % QSIZE;
		r = 1;
	}
	pthread_mutex_unlock(&n->lock);
	return r;
}

static void send_stream_info(struct net *n, int fd)
{
	if (n->sps_len <= 0 || n->pps_len <= 0) return;
	/* payload: u16 w, u16 h, u8 fps, u8 rsv, u16 sps_len, u16 pps_len,
	 *          sps[], pps[]  (PROTOCOL.md \u00a71) */
	int len = 10 + n->sps_len + n->pps_len;
	uint8_t *buf = malloc(4 + len);
	buf[0] = MSG_STREAM_INFO;
	buf[1] = 0;
	buf[2] = (uint8_t)(len >> 8);
	buf[3] = (uint8_t)(len & 0xff);
	buf[4] = (uint8_t)(n->w >> 8);
	buf[5] = (uint8_t)(n->w & 0xff);
	buf[6] = (uint8_t)(n->h >> 8);
	buf[7] = (uint8_t)(n->h & 0xff);
	buf[8] = (uint8_t)n->fps;
	buf[9] = (uint8_t)n->codec;   /* 0=h264, 1=hevc */
	buf[10] = (uint8_t)(n->sps_len >> 8);
	buf[11] = (uint8_t)(n->sps_len & 0xff);
	buf[12] = (uint8_t)(n->pps_len >> 8);
	buf[13] = (uint8_t)(n->pps_len & 0xff);
	memcpy(buf + 14, n->sps, n->sps_len);
	memcpy(buf + 14 + n->sps_len, n->pps, n->pps_len);
	send(fd, buf, 4 + len, MSG_NOSIGNAL);
	free(buf);
}

/* parse control messages out of a stream buffer */
static void parse_msgs(struct net *n, uint8_t *buf, int *len)
{
	int off = 0;
	while (*len - off >= 4) {
		uint8_t type = buf[off];
		int mlen = (buf[off + 2] << 8) | buf[off + 3];
		if (*len - off - 4 < mlen) break;
		const uint8_t *p = buf + off + 4;
		switch (type) {
		case MSG_HELLO:
			LOG("client HELLO v%d %dx%d", mlen >= 1 ? p[0] : 0,
			    mlen >= 5 ? (p[1] << 8) | p[2] : 0,
			    mlen >= 5 ? (p[3] << 8) | p[4] : 0);
			break;
		case MSG_KEY:
			if (mlen >= 3) push_event(n, MSG_KEY, p[0] ? 1 : 0, (p[1] << 8) | p[2]);
			break;
		case MSG_MOUSE_MOVE:
			if (mlen >= 4) push_event(n, MSG_MOUSE_MOVE, (p[0] << 8) | p[1],
						  (p[2] << 8) | p[3]);
			break;
		case MSG_MOUSE_BTN:
			if (mlen >= 2) push_event(n, MSG_MOUSE_BTN, p[0], p[1] ? 1 : 0);
			break;
		case MSG_MOUSE_WHEEL:
			if (mlen >= 2) push_event(n, MSG_MOUSE_WHEEL,
						  (int16_t)((p[0] << 8) | p[1]), 0);
			break;
		case MSG_TEXT:
			if (mlen >= 1) push_event(n, MSG_TEXT, mlen, 0);
			break;
		case MSG_KEY_REQUEST:
			push_event(n, MSG_KEY_REQUEST, 0, 0);
			break;
		case MSG_NACK:
			if (mlen >= 2) {
				uint16_t fid = (uint16_t)((p[0] << 8) | p[1]);
				pthread_mutex_lock(&n->lock);
				for (int i = 0; i < HIST; i++) {
					struct hist_frame *h = &n->hist[i];
					if (h->len > 0 && h->id == fid) {
						LOG("nack: resending frame %u (%d bytes)", fid, h->len);
						send_packets(n, h->data, h->len, h->key, h->id);
						break;
					}
				}
				pthread_mutex_unlock(&n->lock);
			}
			break;
		default:
			break;
		}
		off += 4 + mlen;
	}
	if (off > 0) {
		memmove(buf, buf + off, *len - off);
		*len -= off;
	}
}

static void *net_thread(void *arg)
{
	struct net *n = arg;
	uint8_t rbuf[8192];
	int rlen = 0;

	while (!n->stop) {
		struct pollfd pfd[3];
		int np = 0, i_tcp = -1, i_udp = -1, i_cli = -1;
		pfd[np].fd = n->tcp_fd; pfd[np].events = POLLIN; i_tcp = np++;
		pfd[np].fd = n->udp_fd; pfd[np].events = POLLIN; i_udp = np++;
		pthread_mutex_lock(&n->lock);
		int cli = n->client_fd;
		pthread_mutex_unlock(&n->lock);
		if (cli >= 0) { pfd[np].fd = cli; pfd[np].events = POLLIN; i_cli = np++; }

		int r = poll(pfd, np, 200);
		if (r <= 0) continue;

		if (i_udp >= 0 && (pfd[i_udp].revents & POLLIN)) {
			struct sockaddr_in sa; socklen_t sl = sizeof(sa);
			uint8_t b[64];
			int k = (int)recvfrom(n->udp_fd, b, sizeof(b), 0,
					      (struct sockaddr *)&sa, &sl);
			if (k >= 4 && !memcmp(b, PROBE_MAGIC, 4)) {
				pthread_mutex_lock(&n->lock);
				int was = n->has_addr;
				if (!n->has_addr || n->caddr.sin_addr.s_addr != sa.sin_addr.s_addr ||
				    n->caddr.sin_port != sa.sin_port) {
					n->caddr = sa;
					n->has_addr = 1;
					LOG("udp client %s:%d", inet_ntoa(sa.sin_addr),
					    ntohs(sa.sin_port));
				}
				pthread_mutex_unlock(&n->lock);
				if (!was) push_event(n, MSG_EV_UDP_READY, 0, 0);
				pthread_mutex_lock(&n->lock);
				pthread_mutex_unlock(&n->lock);
			}
		}

		if (i_tcp >= 0 && (pfd[i_tcp].revents & POLLIN)) {
			struct sockaddr_in sa; socklen_t sl = sizeof(sa);
			int fd = accept(n->tcp_fd, (struct sockaddr *)&sa, &sl);
			if (fd >= 0) {
				int one = 1;
				setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
				pthread_mutex_lock(&n->lock);
				if (n->client_fd >= 0) close(n->client_fd);
				n->client_fd = fd;
				n->gen++;
				n->has_addr = 0;
				pthread_mutex_unlock(&n->lock);
				LOG("control client %s:%d", inet_ntoa(sa.sin_addr), ntohs(sa.sin_port));
				pthread_mutex_lock(&n->lock);
				send_stream_info(n, fd);
				pthread_mutex_unlock(&n->lock);
			}
		}

		if (i_cli >= 0 && (pfd[i_cli].revents & (POLLIN | POLLHUP | POLLERR))) {
			int k = (int)read(cli, rbuf + rlen, sizeof(rbuf) - rlen);
			if (k <= 0) {
				pthread_mutex_lock(&n->lock);
				LOG("control client gone");
				close(n->client_fd);
				n->client_fd = -1;
				n->has_addr = 0;
				pthread_mutex_unlock(&n->lock);
				rlen = 0;
			} else {
				rlen += k;
				parse_msgs(n, rbuf, &rlen);
				/* TEXT payload needs the string; we only note the length */
				if (rlen < 0) rlen = 0;
			}
		}
	}
	return NULL;
}

struct net *net_init(int tcp_port, int udp_port)
{
	struct net *n = calloc(1, sizeof(*n));
	n->tcp_fd = n->udp_fd = n->client_fd = -1;
	pthread_mutex_init(&n->lock, NULL);

	n->tcp_fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
	int one = 1;
	setsockopt(n->tcp_fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
	struct sockaddr_in a = { .sin_family = AF_INET,
				 .sin_addr.s_addr = htonl(INADDR_ANY),
				 .sin_port = htons(tcp_port) };
	if (bind(n->tcp_fd, (struct sockaddr *)&a, sizeof(a)) < 0) {
		LOGE("tcp bind %d: %s", tcp_port, strerror(errno));
		return NULL;
	}
	listen(n->tcp_fd, 4);

	n->udp_fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
	setsockopt(n->udp_fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
	{
		int sndbuf = 1 << 20;
		setsockopt(n->udp_fd, SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof(sndbuf));
	}
	a.sin_port = htons(udp_port);
	if (bind(n->udp_fd, (struct sockaddr *)&a, sizeof(a)) < 0) {
		LOGE("udp bind %d: %s", udp_port, strerror(errno));
		return NULL;
	}
	pthread_create(&n->th, NULL, net_thread, n);
	LOG("listening: tcp/%d udp/%d", tcp_port, udp_port);
	return n;
}

void net_set_stream_info(struct net *n, int w, int h, int fps, int codec,
			 const uint8_t *sps, int sps_len,
			 const uint8_t *pps, int pps_len)
{
	pthread_mutex_lock(&n->lock);
	n->w = w; n->h = h; n->fps = fps; n->codec = codec;
	n->sps_len = sps_len < (int)sizeof(n->sps) ? sps_len : (int)sizeof(n->sps);
	n->pps_len = pps_len < (int)sizeof(n->pps) ? pps_len : (int)sizeof(n->pps);
	memcpy(n->sps, sps, n->sps_len);
	memcpy(n->pps, pps, n->pps_len);
	int fd = n->client_fd;
	if (fd >= 0) send_stream_info(n, fd);
	pthread_mutex_unlock(&n->lock);
}

int net_has_client(struct net *n)
{
	pthread_mutex_lock(&n->lock);
	int r = n->client_fd >= 0 && n->has_addr;
	pthread_mutex_unlock(&n->lock);
	return r;
}

int net_client_gen(struct net *n)
{
	pthread_mutex_lock(&n->lock);
	int g = n->gen;
	pthread_mutex_unlock(&n->lock);
	return g;
}

static void hist_store(struct net *n, const uint8_t *au, int len, int key, uint16_t id)
{
	struct hist_frame *h = &n->hist[n->hist_next];
	n->hist_next = (n->hist_next + 1) % HIST;
	free(h->data);
	h->data = malloc(len);
	if (!h->data) { h->len = 0; return; }
	memcpy(h->data, au, len);
	h->len = len;
	h->key = key;
	h->id = id;
}

static void send_packets(struct net *n, const uint8_t *au, int len, int key, uint16_t frame_id)
{
	int total = (len + MAX_PAYLOAD - 1) / MAX_PAYLOAD;
	if (total <= 0) return;
	for (int seq = 0; seq < total; seq++) {
		int off = seq * MAX_PAYLOAD;
		int chunk = len - off;
		if (chunk > MAX_PAYLOAD) chunk = MAX_PAYLOAD;
		uint8_t pkt[sizeof(struct vid_hdr) + MAX_PAYLOAD];
		struct vid_hdr h;
		h.magic = htonl(VID_MAGIC);
		h.frame_id = htons(frame_id);
		h.seq = htons((uint16_t)seq);
		h.total = htons((uint16_t)total);
		h.flags = (uint8_t)((key ? VID_FLAG_KEY : 0) |
				    (seq == total - 1 ? VID_FLAG_LAST : 0));
		h.reserved = 0;
		h.len = htons((uint16_t)chunk);
		memcpy(pkt, &h, sizeof(h));
		memcpy(pkt + sizeof(h), au + off, chunk);
		/* never let a slow link stall capture: drop instead of blocking */
		sendto(n->udp_fd, pkt, sizeof(h) + chunk, MSG_DONTWAIT,
		       (struct sockaddr *)&n->caddr, sizeof(n->caddr));
	}
}

void net_send_frame(struct net *n, const uint8_t *au, int len, int key, uint16_t frame_id)
{
	pthread_mutex_lock(&n->lock);
	int fd = n->udp_fd;
	struct sockaddr_in sa = n->caddr;
	int ok = n->client_fd >= 0 && n->has_addr;
	pthread_mutex_unlock(&n->lock);
	if (!ok) return;

	(void)fd; (void)sa;
	hist_store(n, au, len, key, frame_id);
	send_packets(n, au, len, key, frame_id);
	pthread_mutex_unlock(&n->lock);
}

void net_destroy(struct net *n)
{
	if (!n) return;
	n->stop = 1;
	pthread_join(n->th, NULL);
	if (n->client_fd >= 0) close(n->client_fd);
	close(n->tcp_fd);
	close(n->udp_fd);
	for (int i = 0; i < HIST; i++) free(n->hist[i].data);
	pthread_mutex_destroy(&n->lock);
	free(n);
}
