/* venc.h — V4L2 M2M H.264 hardware encoder (venus / qcom-iris) */
#pragma once
#include <stddef.h>
#include <stdint.h>

struct venc {
	int fd;
	int width, height;      /* requested (crop) size */
	int pad_h;              /* height the driver pads to (multiple of 32) */
	int stride;             /* bytes per row of the NV12 buffer we must fill */
	int size;               /* sizeimage of one NV12 frame */
	int n_out, n_cap;
	void *obuf[8];
	size_t obuf_len[8];
	void *cbuf[8];
	size_t cbuf_len[8];
	int free_idx[8];
	int nfree;
	int submitted;
	int pending;
	int eos;
};

/* returns 0 on success; fills width/height/pad_h/stride/size */
int venc_open(struct venc *v, const char *dev, int width, int height,
	      int bitrate, int gop, int qp, int hevc);
/* feed one NV12 frame: buffer must be stride*pad_h*3/2 bytes */
int venc_submit(struct venc *v, const void *nv12);
/* zero-copy path: get a free output buffer to convert into, then queue it */
uint8_t *venc_acquire(struct venc *v);
int venc_release(struct venc *v);
/* non-blocking: returns 1 and sets data/len/key when an access unit is ready */
int venc_poll(struct venc *v, uint8_t **data, size_t *len, int *key);
void venc_force_idr(struct venc *v);
void venc_close(struct venc *v);
