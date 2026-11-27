/* portal.h — xdg-desktop-portal ScreenCast -> PipeWire capture source */
#pragma once
#include <stdint.h>

struct portal;

/* source: NULL for the default. Blocks until the user has approved the
 * screen-share dialog (when a new permission grant is needed). */
struct portal *portal_open(char *err, int errlen);
/* wait up to timeout_ms for a new frame; pixels are BGRA/BGRx/RGBA/RGBx
 * in `stride` bytes per row, valid until the next call */
int portal_frame(struct portal *p, uint32_t **pixels, int *width, int *height,
		 int *stride, int timeout_ms);
void portal_close(struct portal *p);
/* size announced by the portal (valid before the first frame arrives) */
int portal_size(struct portal *p, int *w, int *h);
void portal_stats(struct portal *p, unsigned long *in, unsigned long *copied,
		  unsigned long *skipped, unsigned long *copy_us);
