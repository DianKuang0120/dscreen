/* venc.c — V4L2 M2M H.264 encoder for SM8650 venus (qcom-iris) */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <unistd.h>

#include "common.h"
#include "venc.h"

static int xioctl(int fd, unsigned long req, void *arg)
{
	int r;
	do r = ioctl(fd, req, arg); while (r == -1 && errno == EINTR);
	return r;
}

static int set_ctrl(int fd, uint32_t id, int32_t val)
{
	struct v4l2_control c = { .id = id, .value = val };
	if (xioctl(fd, VIDIOC_S_CTRL, &c) < 0) {
		LOG("ctrl 0x%x=%d unsupported (%s)", id, val, strerror(errno));
		return -1;
	}
	return 0;
}

#define CID_HEVC_MIN_QP 0x00990b58
#define CID_HEVC_MAX_QP 0x00990b59
#define CID_HEVC_I_QP   0x00990b5a
#define CID_HEVC_P_QP   0x00990b5b
#define CID_HEVC_PROFILE 0x00990b67

int venc_open(struct venc *v, const char *dev, int width, int height,
	      int bitrate, int gop, int qp, int hevc)
{
	memset(v, 0, sizeof(*v));
	v->pending = -1;
	v->fd = open(dev, O_RDWR | O_NONBLOCK);
	if (v->fd < 0) {
		LOGE("open %s: %s", dev, strerror(errno));
		return -1;
	}

	struct v4l2_format f;
	memset(&f, 0, sizeof(f));
	f.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	f.fmt.pix_mp.width = width;
	f.fmt.pix_mp.height = height;
	f.fmt.pix_mp.pixelformat = V4L2_PIX_FMT_NV12;
	f.fmt.pix_mp.field = V4L2_FIELD_NONE;
	if (xioctl(v->fd, VIDIOC_S_FMT, &f) < 0) {
		LOGE("S_FMT out: %s", strerror(errno));
		return -1;
	}
	if (xioctl(v->fd, VIDIOC_G_FMT, &f) < 0) { LOGE("G_FMT out"); return -1; }
	v->width = f.fmt.pix_mp.width;
	v->height = height;
	v->pad_h = f.fmt.pix_mp.height;
	v->stride = f.fmt.pix_mp.plane_fmt[0].bytesperline;
	v->size = f.fmt.pix_mp.plane_fmt[0].sizeimage;
	if (!v->stride) v->stride = width;
	if (!v->size) v->size = v->stride * v->pad_h * 3 / 2;

	memset(&f, 0, sizeof(f));
	f.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	f.fmt.pix_mp.width = width;
	f.fmt.pix_mp.height = height;
	f.fmt.pix_mp.pixelformat = hevc ? V4L2_PIX_FMT_HEVC : V4L2_PIX_FMT_H264;
	f.fmt.pix_mp.field = V4L2_FIELD_NONE;
	f.fmt.pix_mp.num_planes = 1;
	if (xioctl(v->fd, VIDIOC_S_FMT, &f) < 0) {
		LOGE("S_FMT cap: %s", strerror(errno));
		return -1;
	}

	set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_BITRATE, bitrate);
	/* VBR first: CBR starves the IDR of a 1920x1200 text screen and the whole
	 * frame looks soft until the next P-frames refine it */
	if (set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_BITRATE_MODE,
		     V4L2_MPEG_VIDEO_BITRATE_MODE_VBR) < 0)
		set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_BITRATE_MODE,
			 V4L2_MPEG_VIDEO_BITRATE_MODE_CBR);
	set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_GOP_SIZE, gop);
	set_ctrl(v->fd, 0x009909d0 /* video_peak_bitrate */, bitrate + bitrate / 2);
	/* Quality: venus defaults to I/P QP 20 with a 1..51 range, and the rate
	 * controller happily picks very coarse quantisation for a text screen,
	 * which is exactly what looks "blurry". Pin the QP window instead. */
	if (hevc) {
		set_ctrl(v->fd, CID_HEVC_PROFILE, 0 /* Main */);
		set_ctrl(v->fd, CID_HEVC_I_QP, qp);
		set_ctrl(v->fd, CID_HEVC_P_QP, qp);
		set_ctrl(v->fd, CID_HEVC_MIN_QP, qp > 4 ? qp - 4 : 1);
		set_ctrl(v->fd, CID_HEVC_MAX_QP, qp + 10 <= 51 ? qp + 10 : 51);
	} else {
		if (set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_PROFILE,
			     V4L2_MPEG_VIDEO_H264_PROFILE_HIGH) < 0)
			set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_PROFILE,
				 V4L2_MPEG_VIDEO_H264_PROFILE_MAIN);
		set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_LEVEL,
			 V4L2_MPEG_VIDEO_H264_LEVEL_4_2);
		set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_I_FRAME_QP, qp);
		set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_P_FRAME_QP, qp);
		set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_MIN_QP, qp > 4 ? qp - 4 : 1);
		set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_MAX_QP,
			 qp + 10 <= 51 ? qp + 10 : 51);
		set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_H264_LOOP_FILTER_MODE,
			 V4L2_MPEG_VIDEO_H264_LOOP_FILTER_MODE_ENABLED);
	}
	set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_FORCE_KEY_FRAME, 1);

	struct v4l2_requestbuffers rb;
	memset(&rb, 0, sizeof(rb));
	rb.count = 4;
	rb.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	rb.memory = V4L2_MEMORY_MMAP;
	if (xioctl(v->fd, VIDIOC_REQBUFS, &rb) < 0) {
		LOGE("REQBUFS out: %s", strerror(errno));
		return -1;
	}
	v->n_out = rb.count;
	for (int i = 0; i < v->n_out; i++) {
		struct v4l2_buffer b; struct v4l2_plane p;
		memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
		b.type = rb.type; b.memory = V4L2_MEMORY_MMAP; b.index = i;
		b.length = 1; b.m.planes = &p;
		if (xioctl(v->fd, VIDIOC_QUERYBUF, &b) < 0) { LOGE("QUERYBUF out"); return -1; }
		v->obuf_len[i] = p.length;
		v->obuf[i] = mmap(NULL, p.length, PROT_READ | PROT_WRITE, MAP_SHARED,
				  v->fd, p.m.mem_offset);
		if (v->obuf[i] == MAP_FAILED) { LOGE("mmap out"); return -1; }
	}

	memset(&rb, 0, sizeof(rb));
	rb.count = 4;
	rb.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	rb.memory = V4L2_MEMORY_MMAP;
	if (xioctl(v->fd, VIDIOC_REQBUFS, &rb) < 0) {
		LOGE("REQBUFS cap: %s", strerror(errno));
		return -1;
	}
	v->n_cap = rb.count;
	for (int i = 0; i < v->n_cap; i++) {
		struct v4l2_buffer b; struct v4l2_plane p;
		memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
		b.type = rb.type; b.memory = V4L2_MEMORY_MMAP; b.index = i;
		b.length = 1; b.m.planes = &p;
		if (xioctl(v->fd, VIDIOC_QUERYBUF, &b) < 0) { LOGE("QUERYBUF cap"); return -1; }
		v->cbuf_len[i] = p.length;
		v->cbuf[i] = mmap(NULL, p.length, PROT_READ | PROT_WRITE, MAP_SHARED,
				  v->fd, p.m.mem_offset);
		if (v->cbuf[i] == MAP_FAILED) { LOGE("mmap cap"); return -1; }

		struct v4l2_buffer q; struct v4l2_plane qp;
		memset(&q, 0, sizeof(q)); memset(&qp, 0, sizeof(qp));
		q.type = rb.type; q.memory = V4L2_MEMORY_MMAP; q.index = i;
		q.length = 1; q.m.planes = &qp;
		qp.length = (unsigned)v->cbuf_len[i];
		if (xioctl(v->fd, VIDIOC_QBUF, &q) < 0) { LOGE("QBUF cap"); return -1; }
	}

	int t = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	if (xioctl(v->fd, VIDIOC_STREAMON, &t) < 0) { LOGE("STREAMON out"); return -1; }
	t = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	if (xioctl(v->fd, VIDIOC_STREAMON, &t) < 0) { LOGE("STREAMON cap"); return -1; }

	v->nfree = v->n_out;
	for (int i = 0; i < v->n_out; i++) v->free_idx[i] = i;

	LOG("venc: %dx%d (padded %dx%d) stride=%d size=%d bufs %d/%d",
	    v->width, height, v->width, v->pad_h, v->stride, v->size,
	    v->n_out, v->n_cap);
	return 0;
}

uint8_t *venc_acquire(struct venc *v)
{
	if (v->nfree <= 0) return NULL;
	int idx = v->free_idx[--v->nfree];
	v->pending = idx;
	return v->obuf[idx];
}

int venc_release(struct venc *v)
{
	int idx = v->pending;
	if (idx < 0) return -1;
	v->pending = -1;

	struct v4l2_buffer b; struct v4l2_plane p;
	memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
	b.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	b.memory = V4L2_MEMORY_MMAP;
	b.index = idx;
	b.length = 1; b.m.planes = &p;
	p.length = (unsigned)v->obuf_len[idx];
	p.bytesused = (unsigned)v->size;
	if (xioctl(v->fd, VIDIOC_QBUF, &b) < 0) {
		if (errno == EAGAIN) { v->free_idx[v->nfree++] = idx; return -2; }
		LOGE("QBUF out: %s", strerror(errno));
		return -1;
	}
	v->submitted++;
	return 0;
}

int venc_submit(struct venc *v, const void *nv12)
{
	if (v->nfree <= 0) return -2; /* no free output buffer, caller should retry */
	int idx = v->free_idx[--v->nfree];
	memcpy(v->obuf[idx], nv12, v->size);

	struct v4l2_buffer b; struct v4l2_plane p;
	memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
	b.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	b.memory = V4L2_MEMORY_MMAP;
	b.index = idx;
	b.length = 1; b.m.planes = &p;
	p.length = (unsigned)v->obuf_len[idx];
	p.bytesused = (unsigned)v->size;
	if (xioctl(v->fd, VIDIOC_QBUF, &b) < 0) {
		if (errno == EAGAIN) { v->free_idx[v->nfree++] = idx; return -2; }
		LOGE("QBUF out: %s", strerror(errno));
		return -1;
	}
	v->submitted++;
	return 0;
}

/* is this Annex-B access unit starting with an IDR slice? */
static int au_is_idr(const uint8_t *d, size_t n)
{
	for (size_t i = 0; i + 4 < n; i++) {
		if (d[i] == 0 && d[i + 1] == 0 && (d[i + 2] == 1 ||
		    (d[i + 2] == 0 && d[i + 3] == 1))) {
			size_t off = (d[i + 2] == 0) ? i + 4 : i + 3;
			if (off < n && (d[off] & 0x1f) == 5) return 1;
			if (off < n) i = off - 1;
		}
	}
	return 0;
}

int venc_poll(struct venc *v, uint8_t **data, size_t *len, int *key)
{
	/* recycle finished output buffers */
	for (;;) {
		struct v4l2_buffer b; struct v4l2_plane p;
		memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
		b.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
		b.memory = V4L2_MEMORY_MMAP;
		b.length = 1; b.m.planes = &p;
		if (xioctl(v->fd, VIDIOC_DQBUF, &b) < 0) break;
		if (v->nfree < v->n_out) v->free_idx[v->nfree++] = b.index;
	}

	struct pollfd pfd = { .fd = v->fd, .events = POLLIN };
	if (poll(&pfd, 1, 0) <= 0) return 0;

	struct v4l2_buffer b; struct v4l2_plane p;
	memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
	b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	b.memory = V4L2_MEMORY_MMAP;
	b.length = 1; b.m.planes = &p;
	if (xioctl(v->fd, VIDIOC_DQBUF, &b) < 0) return 0;

	*data = v->cbuf[b.index];
	*len = p.bytesused;
	*key = au_is_idr(*data, *len);

	struct v4l2_buffer q; struct v4l2_plane qp;
	memset(&q, 0, sizeof(q)); memset(&qp, 0, sizeof(qp));
	q.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	q.memory = V4L2_MEMORY_MMAP; q.index = b.index;
	q.length = 1; q.m.planes = &qp;
	qp.length = (unsigned)v->cbuf_len[b.index];
	if (xioctl(v->fd, VIDIOC_QBUF, &q) < 0) LOGE("QBUF cap2: %s", strerror(errno));

	return *len ? 1 : 0;
}

void venc_force_idr(struct venc *v)
{
	set_ctrl(v->fd, V4L2_CID_MPEG_VIDEO_FORCE_KEY_FRAME, 1);
}

void venc_close(struct venc *v)
{
	if (v->fd < 0) return;
	int t = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	xioctl(v->fd, VIDIOC_STREAMOFF, &t);
	t = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	xioctl(v->fd, VIDIOC_STREAMOFF, &t);
	for (int i = 0; i < v->n_out; i++)
		if (v->obuf[i]) munmap(v->obuf[i], v->obuf_len[i]);
	for (int i = 0; i < v->n_cap; i++)
		if (v->cbuf[i]) munmap(v->cbuf[i], v->cbuf_len[i]);
	close(v->fd);
	v->fd = -1;
}
