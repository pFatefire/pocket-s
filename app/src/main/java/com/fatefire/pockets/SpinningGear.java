package com.fatefire.pockets;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/**
 * Rotation of the gear is kept separate from its colour: the bitmap alpha
 * mask turns, while the magenta-to-red gradient stays fixed from top to
 * bottom of the screen-facing view.
 */
final class SpinningGear extends View {
    /**
     * Furthest non-transparent sample of loading_gear_mask.png from its centre,
     * in source pixels. The PNG is 1286x1270 and its outline comes within a
     * pixel of every edge, so drawing it across the whole square view let the
     * rotating outer strokes cross the view edge and be clipped by a few dp.
     */
    private static final float MASK_RADIUS_PX = 676f;
    /** Portion of the shorter view side the mask's full rotation may use. */
    private static final float MASK_FIT = 0.49f;

    private final Bitmap mask;
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF destination = new RectF();
    private LinearGradient gradient;
    private float angle;

    SpinningGear(Context context) {
        super(context);
        mask = BitmapFactory.decodeResource(context.getResources(), R.drawable.loading_gear_mask);
        gradientPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SRC_IN));
    }

    void setAngle(float value) {
        angle = value % 360f;
        invalidate();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        gradient = new LinearGradient(0f, 0f, 0f, height,
                0xFFFF00FF, 0xFFFF0000, Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mask == null || gradient == null) {
            return;
        }
        int width = getWidth();
        int height = getHeight();
        float side = Math.min(width, height);
        // Fit the whole mask's rotation circle inside the view instead of
        // stretching the bitmap to the view square; its outermost points are
        // farther from the centre than half the square. Aspect stays as in PNG.
        float scale = side * MASK_FIT / MASK_RADIUS_PX;
        float drawWidth = mask.getWidth() * scale;
        float drawHeight = mask.getHeight() * scale;
        float left = (width - drawWidth) * 0.5f;
        float top = (height - drawHeight) * 0.5f;
        destination.set(left, top, left + drawWidth, top + drawHeight);

        int layer = canvas.saveLayer(0f, 0f, width, height, null);
        canvas.save();
        canvas.rotate(angle, width * 0.5f, height * 0.5f);
        canvas.drawBitmap(mask, null, destination, bitmapPaint);
        canvas.restore();

        gradientPaint.setShader(gradient);
        canvas.drawRect(0f, 0f, width, height, gradientPaint);
        canvas.restoreToCount(layer);
    }
}
