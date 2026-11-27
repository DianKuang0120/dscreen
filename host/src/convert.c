/* convert.c — XRGB8888 -> NV12 (NEON on aarch64, scalar fallback) */
#include <string.h>

#include "convert.h"

#if defined(__aarch64__)
#include <arm_neon.h>

/* 16 pixels -> 16 luma samples */
static inline void y_row_neon(const uint32_t *src, uint8_t *dst, int n)
{
	int i = 0;
	for (; i + 16 <= n; i += 16) {
		uint8x16x4_t p = vld4q_u8((const uint8_t *)(src + i));
		uint16x8_t b0 = vmovl_u8(vget_low_u8(p.val[0]));
		uint16x8_t g0 = vmovl_u8(vget_low_u8(p.val[1]));
		uint16x8_t r0 = vmovl_u8(vget_low_u8(p.val[2]));
		uint16x8_t b1 = vmovl_u8(vget_high_u8(p.val[0]));
		uint16x8_t g1 = vmovl_u8(vget_high_u8(p.val[1]));
		uint16x8_t r1 = vmovl_u8(vget_high_u8(p.val[2]));
		uint16x8_t y0 = vmulq_n_u16(r0, 77);
		uint16x8_t y1 = vmulq_n_u16(r1, 77);
		y0 = vmlaq_n_u16(y0, g0, 150);
		y1 = vmlaq_n_u16(y1, g1, 150);
		y0 = vmlaq_n_u16(y0, b0, 29);
		y1 = vmlaq_n_u16(y1, b1, 29);
		y0 = vshrq_n_u16(vaddq_u16(y0, vdupq_n_u16(128)), 8);
		y1 = vshrq_n_u16(vaddq_u16(y1, vdupq_n_u16(128)), 8);
		vst1q_u8(dst + i, vcombine_u8(vmovn_u16(y0), vmovn_u16(y1)));
	}
	for (; i < n; i++) {
		uint32_t p = src[i];
		int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
		dst[i] = (uint8_t)((77 * r + 150 * g + 29 * b + 128) >> 8);
	}
}
#else
static inline void y_row_neon(const uint32_t *src, uint8_t *dst, int n)
{
	for (int i = 0; i < n; i++) {
		uint32_t p = src[i];
		int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
		dst[i] = (uint8_t)((77 * r + 150 * g + 29 * b + 128) >> 8);
	}
}
#endif

void xrgb_to_nv12(const uint32_t *src, int sw, int sh, int sstride,
		  uint8_t *dst, int dstride, int dpad_h)
{
	uint8_t *y = dst;
	uint8_t *uv = dst + (size_t)dstride * dpad_h;

	for (int j = 0; j < sh; j++)
		y_row_neon(src + (size_t)j * sstride, y + (size_t)j * dstride, sw);

	/* chroma: point-sample the top-left pixel of every 2x2 block (luma carries
	 * text detail; chroma detail is far below what H.264 4:2:0 keeps anyway) */
	for (int j = 0; j < sh / 2; j++) {
		const uint32_t *s0 = src + (size_t)(2 * j) * sstride;
		uint8_t *up = uv + (size_t)j * dstride;
		for (int i = 0; i < sw / 2; i++) {
			uint32_t p = s0[2 * i];
			int r = (p >> 16) & 0xff, g = (p >> 8) & 0xff, b = p & 0xff;
			int u = ((-43 * r - 85 * g + 128 * b + 128) >> 8) + 128;
			int v = ((128 * r - 107 * g - 21 * b + 128) >> 8) + 128;
			up[2 * i] = (uint8_t)(u < 0 ? 0 : u > 255 ? 255 : u);
			up[2 * i + 1] = (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v);
		}
	}
	/* pad rows below the real image (encoder crop ignores them) */
	for (int j = sh; j < dpad_h; j++) {
		memcpy(y + (size_t)j * dstride, y + (size_t)(sh - 1) * dstride, dstride);
		if ((j % 2) == 0 && j / 2 < dpad_h / 2)
			memcpy(uv + (size_t)(j / 2) * dstride,
			       uv + (size_t)((sh / 2) - 1) * dstride, dstride);
	}
}
