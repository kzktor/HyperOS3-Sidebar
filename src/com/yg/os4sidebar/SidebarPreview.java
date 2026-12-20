package com.yg.os4sidebar;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;

import java.lang.reflect.Field;

/**
 * OS4-style sidebar-ready transition.
 *
 * While dragging, the launcher's native GestureBackArrowView draws the stock
 * teardrop handle. When the pause threshold is reached, we capture that exact
 * native bitmap state (gesture_back_background + gesture_back_arrow) and draw
 * it in the launcher overlay, then morph it into the abstract sidebar icon
 * (a dark pill with three white dots). On release the real OS4 SecurityCenter
 * sidebar expands underneath; when ISidebarAnimCallback starts (Q1(0)), the
 * pill splits/scales away over the native app strip.
 */
final class SidebarPreview {
    private static final String TAG = GestureHook.TAG;

    private static final int TYPE_DISPLAY_OVERLAY = 2037;

    private static View host;
    private static PeekDrawable drawable;
    private static ValueAnimator morphAnimator;
    private static ValueAnimator exitAnimator;

    // System overlay mode: works above third-party apps, not just over the
    // launcher's DecorView. Falls back to the DecorView overlay if the window
    // manager refuses the window type.
    private static View overlayView;
    private static WindowManager overlayWindowManager;
    private static boolean usingOverlayWindow;

    private SidebarPreview() {
    }

    /**
     * Called on the main thread when the dwell timer arms the sidebar gesture.
     * arrowView is the launcher's native GestureBackArrowView instance; its
     * private fields contain the current teardrop geometry for this gesture.
     */
    static void enterReady(View target, View arrowView, boolean left,
                           int screenW, int screenH, float density,
                           float readyCenterX, float readyCenterY) {
        if (target == null) {
            Log.w(TAG, "preview enterReady without host");
            return;
        }
        try {
            hideInternal();
            host = target;
            drawable = new PeekDrawable(target.getContext());
            int[] hostLoc = new int[2];
            target.getLocationOnScreen(hostLoc);
            drawable.setViewport(left, screenW, screenH, density, hostLoc[0], hostLoc[1]);
            if (arrowView != null) {
                drawable.captureArrow(arrowView, readyCenterY);
            }
            if (!drawable.finishSetup(readyCenterX, readyCenterY)) {
                drawable.configureFallback(readyCenterX, readyCenterY);
            }
            attachOverlay(target, drawable, screenW, screenH);

            morphAnimator = ValueAnimator.ofFloat(0f, 1f);
            morphAnimator.setDuration(180L);
            morphAnimator.setInterpolator(new DecelerateInterpolator());
            morphAnimator.addUpdateListener(a -> {
                if (drawable != null) {
                    drawable.setMorph(((Float) a.getAnimatedValue()));
                }
            });
            morphAnimator.start();
            Log.i(TAG, "preview enterReady native=" + drawable.hasNativeHandle
                    + " start=" + drawable.startCenterX + "," + drawable.startCenterY
                    + " ready=" + drawable.pillCenterX + "," + drawable.pillCenterY);
        } catch (Throwable t) {
            Log.e(TAG, "preview enterReady failed", t);
            hideInternal();
        }
    }

    /** Called on the main thread when SecurityCenter signals its sidebar anim. */
    static void animateExit(long durationMs) {
        if (drawable == null) {
            return;
        }
        if (exitAnimator != null) {
            exitAnimator.cancel();
        }
        exitAnimator = ValueAnimator.ofFloat(0f, 1f);
        exitAnimator.setDuration(Math.max(1L, durationMs));
        exitAnimator.setInterpolator(new DecelerateInterpolator());
        exitAnimator.addUpdateListener(a -> {
            if (drawable != null) {
                drawable.setExit(((Float) a.getAnimatedValue()));
            }
        });
        exitAnimator.start();
    }

    static boolean isShowing() {
        return drawable != null;
    }

    /** Move the ready pill with the finger while the user is still holding. */
    static void updateReadyCenter(float x, float y) {
        if (drawable != null) {
            drawable.setReadyCenter(x, y);
        }
    }

    static void hide() {
        hideInternal();
    }

    /**
     * Adds the preview to a full-screen system overlay window so it is visible
     * above third-party apps. If that fails, falls back to the launcher
     * DecorView's ViewOverlay (visible on the home screen).
     */
    private static void attachOverlay(View target, PeekDrawable d, int screenW, int screenH) {
        Context ctx = target.getContext();
        Context appCtx = ctx != null && ctx.getApplicationContext() != null
                ? ctx.getApplicationContext() : ctx;
        if (appCtx != null) {
            WindowManager wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                int[] types = new int[]{
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        TYPE_DISPLAY_OVERLAY
                };
                for (int type : types) {
                    try {
                        View v = new View(appCtx);
                        d.setHostLoc(0, 0);
                        v.setBackground(d);
                        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
                        lp.type = type;
                        lp.format = PixelFormat.TRANSLUCENT;
                        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
                        lp.gravity = Gravity.TOP | Gravity.START;
                        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
                        lp.height = WindowManager.LayoutParams.MATCH_PARENT;
                        lp.x = 0;
                        lp.y = 0;
                        lp.layoutInDisplayCutoutMode = 3;
                        lp.setTitle("OS4SidebarPreview");
                        wm.addView(v, lp);
                        overlayView = v;
                        overlayWindowManager = wm;
                        usingOverlayWindow = true;
                        host = target;
                        Log.i(TAG, "preview system overlay added type=" + type);
                        return;
                    } catch (Throwable t) {
                        Log.w(TAG, "preview overlay type " + type + " failed: " + t);
                    }
                }
            }
        }
        // Fallback: launcher DecorView overlay.
        try {
            usingOverlayWindow = false;
            overlayView = null;
            overlayWindowManager = null;
            host = target;
            int[] loc = new int[2];
            target.getLocationOnScreen(loc);
            d.setHostLoc(loc[0], loc[1]);
            int bw = target.getWidth() > 0 ? target.getWidth() : screenW;
            int bh = target.getHeight() > 0 ? target.getHeight() : screenH;
            d.setBounds(0, 0, bw, bh);
            target.getOverlay().add(d);
            Log.i(TAG, "preview decor overlay added");
        } catch (Throwable t) {
            Log.e(TAG, "preview attach failed", t);
            host = null;
        }
    }

    private static void hideInternal() {
        if (morphAnimator != null) {
            morphAnimator.cancel();
            morphAnimator = null;
        }
        if (exitAnimator != null) {
            exitAnimator.cancel();
            exitAnimator = null;
        }
        if (usingOverlayWindow) {
            if (overlayView != null && overlayWindowManager != null) {
                try {
                    overlayWindowManager.removeViewImmediate(overlayView);
                } catch (Throwable ignored) {
                }
            }
        } else if (host != null && drawable != null) {
            try {
                host.getOverlay().remove(drawable);
            } catch (Throwable ignored) {
            }
        }
        overlayView = null;
        overlayWindowManager = null;
        usingOverlayWindow = false;
        host = null;
        drawable = null;
    }

    private static final class PeekDrawable extends Drawable {
        private final Context context;

        // Native GestureBackArrowView snapshot (stock teardrop handle).
        private boolean hasNativeHandle;
        private Bitmap bg;
        private Bitmap arrow;
        private final RectF bgRect = new RectF();
        private final RectF arrowRect = new RectF();
        private float arrowAlpha = 1f;

        // Viewport / target geometry.
        private boolean leftSide;
        private int screenW;
        private int screenH;
        private int hostLocX;
        private int hostLocY;
        private float density;
        private float startCenterX;
        private float startCenterY;
        private float pillCenterX;
        private float pillCenterY;
        private float pillW;
        private float pillH;

        private float morph;
        private float exit;

        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint shapePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        PeekDrawable(Context context) {
            this.context = context;
            strokePaint.setStyle(Paint.Style.STROKE);
            dotPaint.setStyle(Paint.Style.FILL);
            dotPaint.setColor(Color.WHITE);
            shapePaint.setStyle(Paint.Style.FILL);
        }

        void setViewport(boolean left, int w, int h, float d, int lx, int ly) {
            leftSide = left;
            screenW = w;
            screenH = h;
            density = d;
            hostLocX = lx;
            hostLocY = ly;
        }

        void setHostLoc(int lx, int ly) {
            hostLocX = lx;
            hostLocY = ly;
        }

        private float dp(float v) {
            return v * density;
        }

        /**
         * Mirrors GestureBackArrowView.onDraw() using its current private
         * fields so the transition starts from the exact stock bitmap frame.
         */
        void captureArrow(View view, float fallbackCenterY) {
            try {
                Class<?> cls = view.getClass();
                Object bgObj = field(cls, view, "mBackground");
                Object arrowObj = field(cls, view, "mArrow");
                if (!(bgObj instanceof Bitmap)) {
                    return;
                }
                bg = (Bitmap) bgObj;
                arrow = arrowObj instanceof Bitmap ? (Bitmap) arrowObj : null;

                int bgW = intField(cls, view, "mBackgroundWidth", bg.getWidth());
                int bgH = intField(cls, view, "mBackgroundHeight", bg.getHeight());
                int arrowW = intField(cls, view, "mArrowWidth", arrow != null ? arrow.getWidth() : 0);
                int arrowH = intField(cls, view, "mArrowHeight", arrow != null ? arrow.getHeight() : 0);
                float scale = floatField(cls, view, "mBackgroundScale", 0f);
                float expectH = floatField(cls, view, "mExpectBackHeight", 0f);
                float startX = floatField(cls, view, "mStartX", 0f);
                float startY = floatField(cls, view, "mStartY", fallbackCenterY);
                int position = intField(cls, view, "mPosition", leftSide ? 0 : 1);
                int alphaInt = intField(cls, view, "mCurArrowAlpha", 255);
                boolean iconNeedDraw = true;
                try {
                    Object iconNeed = field(cls, view, "mIconNeedDraw");
                    if (iconNeed instanceof Boolean) {
                        iconNeedDraw = (Boolean) iconNeed;
                    }
                } catch (Throwable ignored) {
                }
                try {
                    Object trigger = field(cls, view, "mTriggerType");
                    if (trigger != null && !"TRIGGER_TYPE_BACK".equals(String.valueOf(trigger))) {
                        iconNeedDraw = false;
                    }
                } catch (Throwable ignored) {
                }

                float f = bgW * scale;
                if (bgW <= 0 || bgH <= 0 || f <= 0f || expectH <= 0f) {
                    return;
                }
                float x1;
                float x2;
                float ax1;
                float ax2;
                int width = view.getWidth();
                if (position == 0) {
                    x1 = startX;
                    x2 = startX + f;
                    ax1 = ((f - arrowW) / 2f) + startX;
                    ax2 = startX + ((f + arrowW) / 2f);
                } else if (position == 1) {
                    x1 = width - (f + startX);
                    x2 = width - startX;
                    ax1 = width - (((arrowW + f) / 2f) + startX);
                    ax2 = width - (startX + ((f - arrowW) / 2f));
                } else {
                    return;
                }

                float top = startY - expectH / 2f;
                float bottom = startY + expectH / 2f;
                float ay1 = startY - arrowH / 2f;
                float ay2 = startY + arrowH / 2f;

                int[] loc = new int[2];
                view.getLocationOnScreen(loc);
                bgRect.set(x1 + loc[0], top + loc[1], x2 + loc[0], bottom + loc[1]);
                arrowRect.set(ax1 + loc[0], ay1 + loc[1], ax2 + loc[0], ay2 + loc[1]);
                arrowAlpha = iconNeedDraw && scale > 0.1f
                        ? Math.max(0f, Math.min(1f, alphaInt / 255f)) : 0f;

                // The whole teardrop bitmap (not just the chevron) defines the
                // visual center that contracts into the three-dot pill.
                startCenterX = bgRect.centerX();
                startCenterY = bgRect.centerY();
                hasNativeHandle = true;
                Log.i(TAG, "native handle captured scale=" + scale + " expectH=" + expectH
                        + " bg=" + bgRect + " arrow=" + arrowRect + " alpha=" + alphaInt
                        + " pos=" + position + " viewW=" + width);
            } catch (Throwable t) {
                Log.w(TAG, "capture native handle failed: " + t);
                hasNativeHandle = false;
            }
        }

        boolean finishSetup(float readyCenterX, float readyCenterY) {
            if (!hasNativeHandle) {
                return false;
            }
            pillW = dp(22f);
            pillH = dp(46f);
            // Stay on the stock handle's center line vertically; only move
            // horizontally inward to the fixed 42dp inset.
            setReadyCenter(readyCenterX, startCenterY);
            return true;
        }

        void configureFallback(float readyCenterX, float readyCenterY) {
            hasNativeHandle = false;
            pillW = dp(22f);
            pillH = dp(46f);
            setReadyCenter(readyCenterX, readyCenterY);
            // Synthetic fallback starts as an edge-attached teardrop and
            // contracts into the same final center as the pill.
            startCenterX = leftSide ? 0f : screenW;
            startCenterY = pillCenterY;
        }

        void setReadyCenter(float x, float y) {
            pillCenterX = clamp(x, pillW / 2f + dp(8f), screenW - pillW / 2f - dp(8f));
            pillCenterY = clamp(y, pillH / 2f + dp(8f), screenH - pillH / 2f - dp(8f));
            invalidateSelf();
        }

        void setMorph(float value) {
            morph = value;
            invalidateSelf();
        }

        void setExit(float value) {
            exit = value;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas canvas) {
            if (density <= 0f || screenW <= 0 || screenH <= 0) {
                return;
            }
            float m = smooth(clamp(morph, 0f, 1f));
            float e = smooth(clamp(exit, 0f, 1f));

            canvas.save();
            canvas.translate(-hostLocX, -hostLocY);

            // The teardrop and the pill share exactly the same center during
            // the contraction. The teardrop moves along the straight line from
            // its captured center to the pill's fixed center and shrinks toward
            // the pill size; the pill fades in at that same center.
            float centerX = startCenterX + (pillCenterX - startCenterX) * m;
            float centerY = startCenterY + (pillCenterY - startCenterY) * m;
            float teardropAlpha = 1f - m;
            if (teardropAlpha > 0.005f) {
                if (hasNativeHandle && bg != null) {
                    float sx = 1f;
                    float sy = 1f;
                    if (bgRect.width() > 0f) {
                        sx = 1f + (pillW / bgRect.width() - 1f) * m;
                    }
                    if (bgRect.height() > 0f) {
                        sy = 1f + (pillH / bgRect.height() - 1f) * m;
                    }
                    canvas.save();
                    canvas.translate(centerX, centerY);
                    canvas.scale(sx, sy);
                    canvas.translate(-startCenterX, -startCenterY);
                    bitmapPaint.setColorFilter(null);
                    bitmapPaint.setAlpha(Math.round(255f * teardropAlpha));
                    canvas.drawBitmap(bg, null, bgRect, bitmapPaint);
                    if (arrow != null && arrowAlpha > 0f) {
                        bitmapPaint.setAlpha(Math.round(255f * teardropAlpha * arrowAlpha));
                        canvas.drawBitmap(arrow, null, arrowRect, bitmapPaint);
                    }
                    canvas.restore();
                } else {
                    float shapeW = dp(26f);
                    float shapeH = dp(74f);
                    float sx = 1f + (pillW / shapeW - 1f) * m;
                    float sy = 1f + (pillH / shapeH - 1f) * m;
                    canvas.save();
                    canvas.translate(centerX, centerY);
                    canvas.scale(sx, sy);
                    canvas.translate(-startCenterX, -startCenterY);
                    drawFallbackTeardrop(canvas, teardropAlpha);
                    canvas.restore();
                }
            }

            float pillAlpha = m * (1f - e);
            if (pillAlpha > 0.005f) {
                float pillScale = (0.68f + 0.32f * m) * (1f + 0.30f * e);
                drawPill(canvas, centerX, centerY, pillScale, pillAlpha, e);
            }
            canvas.restore();
        }

        private void drawFallbackTeardrop(Canvas canvas, float alpha) {
            float h = dp(74f);
            float w = dp(26f);
            float cy = startCenterY;
            float cx = startCenterX;
            shapePaint.setShader(null);
            shapePaint.setColor(0xFF20242C);
            shapePaint.setAlpha(Math.round(240f * alpha));
            canvas.drawOval(new RectF(cx - (leftSide ? w * 2f : w), cy - h / 2f,
                    cx + (leftSide ? w : w * 2f), cy + h / 2f), shapePaint);

            Path chevron = new Path();
            float cxp = leftSide ? cx + w * 0.58f : cx - w * 0.58f;
            float dx = dp(3.4f);
            float dyy = dp(7.5f);
            if (leftSide) {
                chevron.moveTo(cxp - dx, cy - dyy);
                chevron.lineTo(cxp + dx, cy);
                chevron.lineTo(cxp - dx, cy + dyy);
            } else {
                chevron.moveTo(cxp + dx, cy - dyy);
                chevron.lineTo(cxp - dx, cy);
                chevron.lineTo(cxp + dx, cy + dyy);
            }
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
            strokePaint.setStrokeWidth(dp(2.7f));
            strokePaint.setColor(Color.WHITE);
            strokePaint.setAlpha(Math.round(245f * alpha));
            canvas.drawPath(chevron, strokePaint);
        }

        private void drawPill(Canvas canvas, float cx, float cy, float scale,
                              float alpha, float exitProgress) {
            float w = pillW;
            float h = pillH;
            float radius = w / 2f;
            canvas.save();
            canvas.translate(cx, cy);
            canvas.scale(scale, scale);
            canvas.translate(-cx, -cy);

            float left = cx - w / 2f;
            float top = cy - h / 2f;
            float right = cx + w / 2f;
            float bottom = cy + h / 2f;

            // soft shadow
            shapePaint.setShader(null);
            shapePaint.setColor(Color.BLACK);
            shapePaint.setAlpha(Math.round(70f * alpha));
            canvas.drawRoundRect(left + dp(1f), top + dp(2f), right + dp(1.2f),
                    bottom + dp(3f), radius + dp(1f), radius + dp(1f), shapePaint);

            shapePaint.setShader(new LinearGradient(left, top, right, bottom,
                    new int[]{0xF01A2130, 0xE6111620}, null, Shader.TileMode.CLAMP));
            shapePaint.setAlpha(Math.round(255f * alpha));
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, shapePaint);

            float spacing = dp(13.2f);
            float dotRadius = dp(3.3f);
            dotPaint.setColor(Color.WHITE);
            dotPaint.setAlpha(Math.round(250f * alpha));
            for (int i = -1; i <= 1; i++) {
                canvas.drawCircle(cx, cy + i * spacing, dotRadius, dotPaint);
            }
            canvas.restore();
        }

        private float clamp(float v, float lo, float hi) {
            return Math.max(lo, Math.min(hi, v));
        }

        private float smooth(float t) {
            return t * t * (3f - 2f * t);
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private static Object field(Class<?> cls, Object target, String name) throws Exception {
        Field f = findField(cls, name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static int intField(Class<?> cls, Object target, String name, int def) {
        try {
            Object v = field(cls, target, name);
            return v instanceof Number ? ((Number) v).intValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static float floatField(Class<?> cls, Object target, String name, float def) {
        try {
            Object v = field(cls, target, name);
            return v instanceof Number ? ((Number) v).floatValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static Field findField(Class<?> cls, String name) throws NoSuchFieldException {
        Class<?> c = cls;
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
