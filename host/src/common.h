/* common.h — shared helpers */
#pragma once
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <stdint.h>
#include <stdio.h>
#include <time.h>

#define LOG(...) do { fprintf(stderr, "[dscreen] " __VA_ARGS__); fputc('\n', stderr); } while (0)
#define LOGE(...) do { fprintf(stderr, "[dscreen] ERROR: " __VA_ARGS__); fputc('\n', stderr); } while (0)

static inline uint64_t now_us(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return (uint64_t)ts.tv_sec * 1000000ull + ts.tv_nsec / 1000;
}

/* wire protocol (see PROTOCOL.md) */
#define TCP_PORT 4711
#define UDP_PORT 4712
#define MAX_PAYLOAD 1200

enum msg_type {
	MSG_HELLO = 0x01,
	MSG_STREAM_INFO = 0x02,
	MSG_KEY_REQUEST = 0x03,
	MSG_NACK = 0x04,
	MSG_KEY = 0x10,
	MSG_MOUSE_MOVE = 0x11,
	MSG_MOUSE_BTN = 0x12,
	MSG_MOUSE_WHEEL = 0x13,
	MSG_TEXT = 0x14,
	/* internal (never on the wire): first UDP probe seen, kick a frame */
	MSG_EV_UDP_READY = 0x7f,
};

struct __attribute__((packed)) msg_hdr {
	uint8_t type;
	uint8_t flags;
	uint16_t len;
};

struct __attribute__((packed)) vid_hdr {
	uint32_t magic;
	uint16_t frame_id;
	uint16_t seq;
	uint16_t total;
	uint8_t flags;
	uint8_t reserved;
	uint16_t len;
};

#define VID_MAGIC 0x44535631u /* "DSV1" */
#define VID_FLAG_KEY 0x01
#define VID_FLAG_LAST 0x02
#define VID_FLAG_CONFIG 0x04
#define PROBE_MAGIC "DSV1"
