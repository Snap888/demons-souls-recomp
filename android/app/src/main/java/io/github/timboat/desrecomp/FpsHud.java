package io.github.timboat.desrecomp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

/** Lightweight in-game FPS monitor, independent of touch-control visibility. */
final class FpsHud extends View {
    private static native long nativePresentedFrames();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF panel = new RectF();
    private long lastFrames;
    private long lastSampleNs;
    private float fps;
    private boolean sampled;

    private final Runnable sampler = new Runnable() {
        @Override public void run() {
            long now = System.nanoTime();
            long frames = nativePresentedFrames();
            if (sampled && now > lastSampleNs && frames >= lastFrames) {
                fps = (frames - lastFrames) * 1_000_000_000f / (now - lastSampleNs);
                if (fps > 1000f) fps = 0f;
            }
            lastFrames = frames;
            lastSampleNs = now;
            sampled = true;
            invalidate();
            handler.postDelayed(this, 500);
        }
    };

    FpsHud(Context context) {
        super(context);
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        paint.setTextSize(getResources().getDisplayMetrics().density * 14f);
        paint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        lastFrames = nativePresentedFrames();
        lastSampleNs = System.nanoTime();
        sampled = false;
        handler.removeCallbacks(sampler);
        handler.postDelayed(sampler, 500);
    }

    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacks(sampler);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float d = getResources().getDisplayMetrics().density;
        String value = getResources().getString(R.string.fps_label) + "  " +
                (sampled ? String.format(java.util.Locale.US, "%.1f", fps) : "--");
        paint.setTextSize(14f * d);
        float width = paint.measureText(value) + 20f * d;
        float left = 14f * d, top = 58f * d, height = 30f * d;
        panel.set(left, top, left + width, top + height);
        paint.setColor(0xB8000000);
        canvas.drawRoundRect(panel, 7f * d, 7f * d, paint);
        paint.setColor(0xFFF0D28A);
        canvas.drawText(value, left + 10f * d, top + 20f * d, paint);
    }
}
