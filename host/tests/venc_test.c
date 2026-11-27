/*
 * venc_test.c — minimal V4L2 M2M H.264 encoder smoke test for SM8650 venus
 * (qcom-iris / aa00000.video-codec).
 *
 * Feeds a synthetic 4:2:0 pattern, writes Annex-B H.264 to a file.
 * Build: cc -O2 -o venc_test venc_test.c
 * Run:   ./venc_test /dev/video-enc0 1920 1200 120 out.h264
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define PERF(...) fprintf(stderr, __VA_ARGS__)

#define NQ 4

struct buf {
	void *addr;
	size_t len;
};

static int xioctl(int fd, unsigned long req, void *arg)
{
	int r;
	do r = ioctl(fd, req, arg); while (r == -1 && errno == EINTR);
	return r;
}

static const char *fourcc(uint32_t f)
{
	static char s[5];
	s[0] = f & 0xff; s[1] = (f >> 8) & 0xff; s[2] = (f >> 16) & 0xff;
	s[3] = (f >> 24) & 0xff; s[4] = 0;
	return s;
}

static int set_ctrl(int fd, uint32_t id, int32_t val)
{
	struct v4l2_control c = { .id = id, .value = val };
	if (xioctl(fd, VIDIOC_S_CTRL, &c) < 0) {
		PERF("  [warn] S_CTRL 0x%x=%d: %s\n", id, val, strerror(errno));
		return -1;
	}
	return 0;
}

static void fill_nv12(uint8_t *base, int w, int h, int stride, int pad_h, int frame)
{
	uint8_t *y = base;
	uint8_t *uv = base + (size_t)stride * pad_h;
	for (int yy = 0; yy < h; yy++) {
		uint8_t *row = y + (size_t)yy * stride;
		for (int x = 0; x < w; x++)
			row[x] = (uint8_t)((x + yy + frame * 4) & 0xff);
	}
	for (int yy = 0; yy < h / 2; yy++) {
		uint8_t *row = uv + (size_t)yy * stride;
		for (int x = 0; x < w / 2; x++) {
			row[2 * x] = (uint8_t)(128 + ((x - yy + frame) & 0x3f));
			row[2 * x + 1] = (uint8_t)(128 - ((x + yy + frame) & 0x3f));
		}
	}
}

static double now_ms(void)
{
	struct timespec ts;
	clock_gettime(CLOCK_MONOTONIC, &ts);
	return ts.tv_sec * 1000.0 + ts.tv_nsec / 1e6;
}

int main(int argc, char **argv)
{
	const char *dev = argc > 1 ? argv[1] : "/dev/video-enc0";
	int w = argc > 2 ? atoi(argv[2]) : 1920;
	int h = argc > 3 ? atoi(argv[3]) : 1200;
	int nframes = argc > 4 ? atoi(argv[4]) : 120;
	const char *out = argc > 5 ? argv[5] : "out.h264";
	const char *raw = argc > 6 ? argv[6] : NULL;
	int bitrate = argc > 7 ? atoi(argv[7]) : 6000000;
	int qp = argc > 8 ? atoi(argv[8]) : 0;
	int hevc = argc > 9 && !strcmp(argv[9], "hevc");

	int fd = open(dev, O_RDWR | O_NONBLOCK);
	if (fd < 0) { PERF("open %s: %s\n", dev, strerror(errno)); return 1; }

	struct v4l2_capability cap;
	memset(&cap, 0, sizeof(cap));
	if (xioctl(fd, VIDIOC_QUERYCAP, &cap) < 0) { perror("QUERYCAP"); return 1; }
	PERF("driver=%s card=%s caps=0x%x m2m_mplane=%d\n", cap.driver, cap.card,
	     cap.capabilities, !!(cap.capabilities & V4L2_CAP_VIDEO_M2M_MPLANE));

	/* ---- OUTPUT (raw NV12) ---- */
	struct v4l2_format ofmt;
	memset(&ofmt, 0, sizeof(ofmt));
	ofmt.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	ofmt.fmt.pix_mp.width = w;
	ofmt.fmt.pix_mp.height = h;
	ofmt.fmt.pix_mp.pixelformat = V4L2_PIX_FMT_NV12;
	ofmt.fmt.pix_mp.field = V4L2_FIELD_NONE;
	if (xioctl(fd, VIDIOC_S_FMT, &ofmt) < 0) { perror("S_FMT out"); return 1; }
	if (xioctl(fd, VIDIOC_G_FMT, &ofmt) < 0) { perror("G_FMT out"); return 1; }
	int ow = ofmt.fmt.pix_mp.width, oh = ofmt.fmt.pix_mp.height;
	int ostride = ofmt.fmt.pix_mp.plane_fmt[0].bytesperline;
	int osize = ofmt.fmt.pix_mp.plane_fmt[0].sizeimage;
	PERF("out: %dx%d %s planes=%u stride=%d sizeimage=%d\n", ow, oh,
	     fourcc(ofmt.fmt.pix_mp.pixelformat), ofmt.fmt.pix_mp.num_planes,
	     ostride, osize);

	/* ---- CAPTURE (H.264) ---- */
	struct v4l2_format cfmt;
	memset(&cfmt, 0, sizeof(cfmt));
	cfmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	cfmt.fmt.pix_mp.width = w;
	cfmt.fmt.pix_mp.height = h;
	cfmt.fmt.pix_mp.pixelformat = hevc ? V4L2_PIX_FMT_HEVC : V4L2_PIX_FMT_H264;
	cfmt.fmt.pix_mp.field = V4L2_FIELD_NONE;
	cfmt.fmt.pix_mp.num_planes = 1;
	if (xioctl(fd, VIDIOC_S_FMT, &cfmt) < 0) { perror("S_FMT cap"); return 1; }
	if (xioctl(fd, VIDIOC_G_FMT, &cfmt) < 0) { perror("G_FMT cap"); return 1; }
	int csize = cfmt.fmt.pix_mp.plane_fmt[0].sizeimage;
	PERF("cap: %dx%d %s sizeimage=%d\n", cfmt.fmt.pix_mp.width,
	     cfmt.fmt.pix_mp.height, fourcc(cfmt.fmt.pix_mp.pixelformat), csize);

	PERF("controls:\n");
	set_ctrl(fd, V4L2_CID_MPEG_VIDEO_BITRATE, bitrate);
	set_ctrl(fd, V4L2_CID_MPEG_VIDEO_BITRATE_MODE, V4L2_MPEG_VIDEO_BITRATE_MODE_CBR);
	set_ctrl(fd, V4L2_CID_MPEG_VIDEO_H264_PROFILE, V4L2_MPEG_VIDEO_H264_PROFILE_MAIN);
	set_ctrl(fd, V4L2_CID_MPEG_VIDEO_H264_LEVEL, V4L2_MPEG_VIDEO_H264_LEVEL_4_2);
	set_ctrl(fd, V4L2_CID_MPEG_VIDEO_GOP_SIZE, 30);
	set_ctrl(fd, V4L2_CID_MPEG_VIDEO_REPEAT_SEQ_HEADER, 1);
	set_ctrl(fd, V4L2_CID_MPEG_VIDEO_FORCE_KEY_FRAME, 1);
	if (qp > 0) {
		if (hevc) {
			set_ctrl(fd, 0x00990b5a, qp);
			set_ctrl(fd, 0x00990b5b, qp);
			set_ctrl(fd, 0x00990b58, qp > 4 ? qp - 4 : 1);
			set_ctrl(fd, 0x00990b59, qp + 10 <= 51 ? qp + 10 : 51);
		} else {
			set_ctrl(fd, V4L2_CID_MPEG_VIDEO_H264_I_FRAME_QP, qp);
			set_ctrl(fd, V4L2_CID_MPEG_VIDEO_H264_P_FRAME_QP, qp);
			set_ctrl(fd, V4L2_CID_MPEG_VIDEO_H264_MIN_QP, qp > 4 ? qp - 4 : 1);
			set_ctrl(fd, V4L2_CID_MPEG_VIDEO_H264_MAX_QP, qp + 10 <= 51 ? qp + 10 : 51);
		}
	}

	struct v4l2_requestbuffers rb;
	struct buf obufs[NQ], cbufs[NQ];
	unsigned n_out, n_cap;

	memset(&rb, 0, sizeof(rb));
	rb.count = NQ;
	rb.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	rb.memory = V4L2_MEMORY_MMAP;
	if (xioctl(fd, VIDIOC_REQBUFS, &rb) < 0) { perror("REQBUFS out"); return 1; }
	n_out = rb.count;
	for (unsigned i = 0; i < n_out; i++) {
		struct v4l2_buffer b; struct v4l2_plane p;
		memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
		b.type = rb.type; b.memory = V4L2_MEMORY_MMAP; b.index = i;
		b.length = 1; b.m.planes = &p;
		if (xioctl(fd, VIDIOC_QUERYBUF, &b) < 0) { perror("QUERYBUF out"); return 1; }
		obufs[i].len = p.length;
		obufs[i].addr = mmap(NULL, obufs[i].len, PROT_READ | PROT_WRITE,
				     MAP_SHARED, fd, p.m.mem_offset);
		if (obufs[i].addr == MAP_FAILED) { perror("mmap out"); return 1; }
	}

	memset(&rb, 0, sizeof(rb));
	rb.count = NQ;
	rb.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	rb.memory = V4L2_MEMORY_MMAP;
	if (xioctl(fd, VIDIOC_REQBUFS, &rb) < 0) { perror("REQBUFS cap"); return 1; }
	n_cap = rb.count;
	for (unsigned i = 0; i < n_cap; i++) {
		struct v4l2_buffer b; struct v4l2_plane p;
		memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
		b.type = rb.type; b.memory = V4L2_MEMORY_MMAP; b.index = i;
		b.length = 1; b.m.planes = &p;
		if (xioctl(fd, VIDIOC_QUERYBUF, &b) < 0) { perror("QUERYBUF cap"); return 1; }
		cbufs[i].len = p.length;
		cbufs[i].addr = mmap(NULL, cbufs[i].len, PROT_READ | PROT_WRITE,
				     MAP_SHARED, fd, p.m.mem_offset);
		if (cbufs[i].addr == MAP_FAILED) { perror("mmap cap"); return 1; }

		struct v4l2_buffer q; struct v4l2_plane qp;
		memset(&q, 0, sizeof(q)); memset(&qp, 0, sizeof(qp));
		q.type = rb.type; q.memory = V4L2_MEMORY_MMAP; q.index = i;
		q.length = 1; q.m.planes = &qp;
		qp.length = (unsigned)cbufs[i].len;
		if (xioctl(fd, VIDIOC_QBUF, &q) < 0) { perror("QBUF cap"); return 1; }
	}
	PERF("queues: out=%u cap=%u\n", n_out, n_cap);

	int t = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
	if (xioctl(fd, VIDIOC_STREAMON, &t) < 0) { perror("STREAMON out"); return 1; }
	t = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
	if (xioctl(fd, VIDIOC_STREAMON, &t) < 0) { perror("STREAMON cap"); return 1; }

	FILE *f = fopen(out, "wb");
	if (!f) { perror("fopen"); return 1; }

	int free_idx[NQ], nfree = (int)n_out;
	for (int i = 0; i < (int)n_out; i++) free_idx[i] = i;

	int submitted = 0, received = 0;
	size_t total = 0;
	double t0 = now_ms();

	while (received < nframes) {
		while (nfree > 0 && submitted < nframes) {
			int idx = free_idx[--nfree];
			if (raw) {
				FILE *rf = fopen(raw, "rb");
				size_t want = (size_t)ostride * oh * 3 / 2;
				if (rf && fread(obufs[idx].addr, 1, want, rf) != want)
					fprintf(stderr, "short read from %s\n", raw);
				if (rf) fclose(rf);
			} else {
				fill_nv12(obufs[idx].addr, ow, oh, ostride, oh, submitted);
			}
			struct v4l2_buffer b; struct v4l2_plane p;
			memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
			b.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
			b.memory = V4L2_MEMORY_MMAP;
			b.index = idx;
			b.length = 1; b.m.planes = &p;
			p.length = (unsigned)obufs[idx].len;
			p.bytesused = (unsigned)osize;
			if (xioctl(fd, VIDIOC_QBUF, &b) < 0) {
				if (errno == EAGAIN) { free_idx[nfree++] = idx; break; }
				perror("QBUF out"); return 1;
			}
			submitted++;
		}

		/* drain finished output buffers */
		for (;;) {
			struct v4l2_buffer b; struct v4l2_plane p;
			memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
			b.type = V4L2_BUF_TYPE_VIDEO_OUTPUT_MPLANE;
			b.memory = V4L2_MEMORY_MMAP;
			b.length = 1; b.m.planes = &p;
			if (xioctl(fd, VIDIOC_DQBUF, &b) < 0) break;
			if (nfree < NQ) free_idx[nfree++] = b.index;
		}

		struct v4l2_buffer b; struct v4l2_plane p;
		memset(&b, 0, sizeof(b)); memset(&p, 0, sizeof(p));
		b.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
		b.memory = V4L2_MEMORY_MMAP;
		b.length = 1; b.m.planes = &p;
		if (xioctl(fd, VIDIOC_DQBUF, &b) < 0) {
			if (errno == EAGAIN) { usleep(500); continue; }
			perror("DQBUF cap"); return 1;
		}
		if (p.bytesused) {
			fwrite(cbufs[b.index].addr, 1, p.bytesused, f);
			total += p.bytesused;
		}
		received++;

		struct v4l2_buffer q; struct v4l2_plane qp;
		memset(&q, 0, sizeof(q)); memset(&qp, 0, sizeof(qp));
		q.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
		q.memory = V4L2_MEMORY_MMAP; q.index = b.index;
		q.length = 1; q.m.planes = &qp;
		qp.length = (unsigned)cbufs[b.index].len;
		if (xioctl(fd, VIDIOC_QBUF, &q) < 0) { perror("QBUF cap2"); return 1; }

		if ((received % 30) == 0) {
			double dt = (now_ms() - t0) / 1000.0;
			PERF("  %d/%d frames  %zu bytes  %.1f fps  last=%u\n",
			     received, nframes, total, received / dt, p.bytesused);
		}
	}
	fclose(f);
	double dt = (now_ms() - t0) / 1000.0;
	PERF("ok: %d frames, %zu bytes in %.2fs (%.1f fps) -> %s\n",
	     received, total, dt, received / dt, out);
	return 0;
}
