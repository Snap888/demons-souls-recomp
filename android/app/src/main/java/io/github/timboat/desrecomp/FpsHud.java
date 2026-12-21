package io.github.timboat.desrecomp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.MotionEvent;

/** Lightweight in-game FPS monitor, independent of touch-control visibility. */
final class FpsHud extends View {
    private static final String TAG = "DeSFpsHud";
    private static native long nativePresentedFrames();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF panel = new RectF();
    private long lastFrames;
    private long lastSampleNs;
    private float fps;
    private boolean sampled;
    private boolean nativeCounterAvailable;
    private float hudLeft = Float.NaN, hudTop = Float.NaN;
    private float dragOffsetX, dragOffsetY;
    private boolean dragging;
    private final android.content.SharedPreferences positionPrefs;

    private final Runnable sampler = new Runnable() {
        @Override public void run() {
            if (!nativeCounterAvailable) return;
            long now = System.nanoTime();
            final long frames;
            try {
                frames = nativePresentedFrames();
            } catch (UnsatisfiedLinkError error) {
                // The game library may have been built before the FPS JNI export was added.
                // Never let an optional HUD crash the entire game.
                nativeCounterAvailable = false;
                Log.w(TAG, "Native FPS counter is unavailable; rebuild/install the updated libmain.so", error);
                invalidate();
                return;
            }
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
        positionPrefs = context.getSharedPreferences("des_fps_hud", Context.MODE_PRIVATE);
        paint.setTextSize(getResources().getDisplayMetrics().density * 14f);
        paint.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        try {
            lastFrames = nativePresentedFrames();
            nativeCounterAvailable = true;
            lastSampleNs = System.nanoTime();
            sampled = false;
            handler.removeCallbacks(sampler);
            handler.postDelayed(sampler, 500);
        } catch (UnsatisfiedLinkError error) {
            nativeCounterAvailable = false;
            sampled = false;
            Log.w(TAG, "Native FPS counter is unavailable; rebuild/install the updated libmain.so", error);
        }
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacks(sampler);
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float d = getResources().getDisplayMetrics().density;
        String value = getResources().getString(R.string.fps_label) + "  " +
                (nativeCounterAvailable && sampled ? String.format(java.util.Locale.US, "%.1f", fps) : "--");
        paint.setTextSize(14f * d);
        float width = paint.measureText(value) + 20f * d;
        float height = 30f * d;
        if (Float.isNaN(hudLeft)) hudLeft = positionPrefs.getFloat("left", 14f * d);
        if (Float.isNaN(hudTop)) hudTop = positionPrefs.getFloat("top", 58f * d);
        float left = clamp(hudLeft, 0f, Math.max(0f, getWidth() - width));
        float top = clamp(hudTop, 0f, Math.max(0f, getHeight() - height));
        hudLeft = left;
        hudTop = top;
        panel.set(left, top, left + width, top + height);
        paint.setColor(0xB8000000);
        canvas.drawRoundRect(panel, 7f * d, 7f * d, paint);
        paint.setColor(0xFFF0D28A);
        canvas.drawText(value, left + 10f * d, top + 20f * d, paint);
    }
    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!panel.contains(event.getX(), event.getY())) return false;
                dragging = true;
                dragOffsetX = event.getX() - panel.left;
                dragOffsetY = event.getY() - panel.top;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) return false;
                hudLeft = event.getX() - dragOffsetX;
                hudTop = event.getY() - dragOffsetY;
                float d = getResources().getDisplayMetrics().density;
                paint.setTextSize(14f * d);
                String value = getResources().getString(R.string.fps_label) + "  " +
                        (nativeCounterAvailable && sampled ? String.format(java.util.Locale.US, "%.1f", fps) : "--");
                float width = paint.measureText(value) + 20f * d;
                float height = 30f * d;
                hudLeft = clamp(hudLeft, 0f, Math.max(0f, getWidth() - width));
                hudTop = clamp(hudTop, 0f, Math.max(0f, getHeight() - height));
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!dragging) return false;
                dragging = false;
                positionPrefs.edit().putFloat("left", hudLeft).putFloat("top", hudTop).apply();
                performClick();
                return true;
            default:
                return dragging;
        }
    }

    @Override public boolean performClick() {
        super.performClick();
        return true;
    }
}
