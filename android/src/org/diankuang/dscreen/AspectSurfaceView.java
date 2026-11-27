package org.diankuang.dscreen;

import android.content.Context;
import android.util.AttributeSet;
import android.view.SurfaceView;

/**
 * SurfaceView that letterboxes itself inside its parent to preserve the stream aspect ratio.
 * The parent (FrameLayout with CENTER gravity) places the measured box in the middle of the
 * screen; SurfaceView's Surface is resized by the framework accordingly.
 */
final class AspectSurfaceView extends SurfaceView {

    private float aspect; // width / height; 0 = fill the parent

    AspectSurfaceView(Context context) {
        super(context);
    }

    AspectSurfaceView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    void setStreamAspect(float newAspect) {
        float value = (newAspect > 0.05f && newAspect < 20f) ? newAspect : 0f;
        if (Math.abs(value - aspect) < 0.0005f) {
            return;
        }
        aspect = value;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = MeasureSpec.getSize(heightMeasureSpec);
        if (aspect > 0f && width > 0 && height > 0) {
            if ((float) width / height > aspect) {
                width = Math.max(1, Math.round(height * aspect));
            } else {
                height = Math.max(1, Math.round(width / aspect));
            }
        }
        setMeasuredDimension(width, height);
    }
}
