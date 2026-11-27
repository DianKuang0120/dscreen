/* convert.h — pixel format conversion */
#pragma once
#include <stdint.h>

/* Convert an XRGB8888 (little endian 0x00RRGGBB) image into an NV12 frame.
 *   src   : source pixels, `sstride` pixels per row
 *   sw/sh : source size
 *   dst   : destination, `dstride` bytes per row, &dpad_h/2 rows of UV
 * Rows [sh, dpad_h) are filled by replicating the last source row.
 */
void xrgb_to_nv12(const uint32_t *src, int sw, int sh, int sstride,
		  uint8_t *dst, int dstride, int dpad_h);
