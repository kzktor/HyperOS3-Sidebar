package com.yg.os4sidebar;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface.Chain;

/**
 * Recreates the HyperOS 4 "swipe in, then pause" sidebar gesture on the
 * HyperOS 3 (6.01) launcher.
 *
 * The OS3 launcher already owns edge-back gesture handling in GestureStubView.
 * We observe its touch events without consuming them. Once an inward edge swipe
 * has moved far enough and then stayed still for the dwell interval, the gesture
 * is armed. On finger-up we:
 *   1. tear down the in-flight native back gesture (synthetic UP, shouldBack=false),
 *   2. consume the physical UP so back cannot fire,
 *   3. ask SecurityCenter to show its native sidebar via ISidebarOverlay.
 *
 * Opening on release (instead of while the finger is still down) mirrors OS4
 * and prevents the still-down finger's MOVE/UP from clicking the new overlay
 * window closed.
 */
final class GestureHook {
    static final String TAG = "OS4SidebarGesture";

    private static final boolean DEBUG = false;
    private static final String DEBUG_ACTION = "com.yg.os4sidebar.action.DEBUG_SHOW";
    private static final String DEBUG_PREVIEW_ACTION = "com.yg.os4sidebar.action.DEBUG_PREVIEW";
    private static final String DEBUG_PREVIEW_HIDE_ACTION = "com.yg.os4sidebar.action.DEBUG_PREVIEW_HIDE";

    private static final float EDGE_DP = 28f;
    // Total trigger time: 180ms three-dot contraction + 220ms exit.
    private static final long TOTAL_TRIGGER_MS = 400L;
    // Minimal inward movement needed to distinguish an edge swipe from a hold.
    private static final float MIN_INWARD_DP = 24f;
    private static final float READY_CANCEL_DP = 12f;
    private static final float READY_Y_OFFSET_DP = 8f;
    // Fixed horizontal inset matching the OS4 three-dot handle: about two
    // pill widths from the screen edge. X does not follow the finger.
    private static final float READY_X_DP = 42f;
    // Allow edge swipes over almost the full height (leave only the extreme
    // status/navigation strips); low starting positions must work too.
    private static final float ZONE_TOP = 0.02f;
    private static final float ZONE_BOTTOM = 0.98f;
    private static final long HANDOFF_FALLBACK_MS = 180L;
    private static final long HANDOFF_EXIT_MS = 220L;
    private static final long HANDOFF_MAX_MS = 900L;

    // Geometry of the edge handle that protrudes during the drag. The same rect
    // is handed to SecurityCenter so its open/close transition starts and ends
    // at the handle instead of at a full-screen rectangle.
    private static final float HANDLE_WIDTH_DP = 61f;
    private static final float HANDLE_HEIGHT_DP = 117f;
    private static final float HANDLE_RADIUS_DP = 30f;

    private static final int STATE_IDLE = 0;
    private static final int STATE_TRACK = 1;
    private static final int STATE_PENDING = 2;
    private static final int STATE_READY = 3;

    private static final Object LOCK = new Object();

    // Touch-stream state. All accesses happen while holding LOCK.
    private static int sequence;
    private static int state = STATE_IDLE;
    private static boolean tracking;
    private static boolean fired;
    private static boolean leftSide;
    private static float downX;
    private static float downY;
    private static float anchorX;
    private static float anchorY;
    private static float lastX;
    private static float lastY;
    private static long downTime;
    private static long lastEventTime;
    private static int screenW;
    private static int screenH;
    private static float density;
    private static View stubRef;
    private static Handler handler;
    private static Runnable dwellRunnable;

    // Only touched on the touch thread around the synthetic UP call.
    private static volatile boolean suppressSwipeStop;

    private static boolean runtimeInitialized;
    private static boolean debugReceiverRegistered;

    // Ready-stage handle/pill transition state, read by view hooks.
    private static volatile View launcherRoot;
    private static volatile View arrowView;
    private static volatile boolean previewActive;
    private static volatile long suppressNativeArrowUntil;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    // All guarded by LOCK.
    private static int previewEpoch;
    private static boolean previewPresented;
    private static boolean handoffActive;
    private static int handoffId;
    private static boolean handoffExitRequested;
    private static boolean handoffExitStarted;

    private GestureHook() {
    }

    /** Used by the GestureBackArrowView.onDraw hook during the ready transition. */
    static boolean shouldSuppressNativeArrow() {
        return previewActive || SystemClock.uptimeMillis() < suppressNativeArrowUntil;
    }

    static void setArrowView(View view) {
        if (view != null) {
            arrowView = view;
        }
    }

    static void setLauncherRoot(View root) {
        if (root != null && launcherRoot != root) {
            launcherRoot = root;
            Log.i(TAG, "captured launcher decor for preview");
        }
    }

    private static View previewHost() {
        return launcherRoot;
    }

    private static void invalidateNativeArrowMain() {
        View arrow = arrowView;
        if (arrow != null) {
            arrow.invalidate();
        }
    }

    private static void setArrowVisibleMain(boolean visible) {
        View arrow = arrowView;
        if (arrow != null) {
            arrow.setAlpha(visible ? 1f : 0f);
            arrow.invalidate();
        }
    }

    /** Called from ISidebarAnimCallback.Q1 via SidebarClient (Binder thread). */
    static void onSidebarAnimStarted(int value) {
        Log.i(TAG, "ISidebarAnimCallback onAnimStarted value=" + value);
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                boolean start;
                int token = 0;
                synchronized (LOCK) {
                    if (!handoffActive) {
                        return;
                    }
                    handoffExitRequested = true;
                    start = previewPresented && !handoffExitStarted;
                    if (start) {
                        handoffExitStarted = true;
                        token = handoffId;
                    }
                }
                if (start) {
                    startExitAnimation(token);
                }
            }
        });
    }

    /** Called from Application.onCreate / delayed init with a host application context. */
    static void initRuntime(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (app instanceof Application) {
            SidebarClient.init((Application) app);
        }
        synchronized (LOCK) {
            runtimeInitialized = true;
        }
        if (DEBUG) {
            registerDebugReceiver(app);
        }
    }

    private static void registerDebugReceiver(Context context) {
        synchronized (LOCK) {
            if (debugReceiverRegistered || context == null) {
                return;
            }
            debugReceiverRegistered = true;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    String action = intent.getAction();
                    if (DEBUG_PREVIEW_HIDE_ACTION.equals(action)) {
                        synchronized (LOCK) {
                            previewEpoch++;
                            previewActive = false;
                            previewPresented = false;
                            handoffActive = false;
                            handoffExitRequested = false;
                            handoffExitStarted = false;
                        }
                        SidebarPreview.hide();
                        invalidateNativeArrowMain();
                        setArrowVisibleMain(true);
                        Log.i(TAG, "DEBUG_PREVIEW_HIDE");
                        return;
                    }
                    if (DEBUG_PREVIEW_ACTION.equals(action)) {
                        boolean left = intent.getBooleanExtra("left", true);
                        View host = previewHost();
                        if (host == null) {
                            Log.w(TAG, "DEBUG_PREVIEW no launcher host");
                            return;
                        }
                        DisplayMetrics dm = host.getContext().getResources().getDisplayMetrics();
                        synchronized (LOCK) {
                            previewEpoch++;
                        }
                        float dbgX = left ? dm.density * READY_X_DP
                                : dm.widthPixels - dm.density * READY_X_DP;
                        SidebarPreview.enterReady(host, null, left, dm.widthPixels,
                                dm.heightPixels, dm.density, dbgX,
                                dm.heightPixels / 2f);
                        synchronized (LOCK) {
                            previewActive = SidebarPreview.isShowing();
                            previewPresented = previewActive;
                            handoffActive = false;
                            handoffExitRequested = false;
                            handoffExitStarted = false;
                        }
                        invalidateNativeArrowMain();
                        setArrowVisibleMain(false);
                        Log.i(TAG, "DEBUG_PREVIEW left=" + left);
                        return;
                    }
                    int x = intent.getIntExtra("x", 0);
                    int y = intent.getIntExtra("y", 0);
                    int w = intent.getIntExtra("w", 0);
                    int h = intent.getIntExtra("h", 0);
                    int r = intent.getIntExtra("r", 0);
                    Log.i(TAG, "DEBUG_SHOW x=" + x + " y=" + y + " w=" + w + " h=" + h + " r=" + r);
                    SidebarClient.show(c, x, y, w, h, r);
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(DEBUG_ACTION);
            filter.addAction(DEBUG_PREVIEW_ACTION);
            filter.addAction(DEBUG_PREVIEW_HIDE_ACTION);
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            Log.i(TAG, "debug receiver registered");
        } catch (Throwable t) {
            Log.e(TAG, "register debug receiver failed", t);
        }
    }

    /** Hooker for GestureStubView.onTouchEvent(MotionEvent). */
    static Object onTouchEvent(Chain chain) throws Throwable {
        MotionEvent ev = null;
        View stub = null;
        try {
            ev = (MotionEvent) chain.getArg(0);
            Object self = chain.getThisObject();
            if (self instanceof View) {
                stub = (View) self;
            }
        } catch (Throwable t) {
            Log.e(TAG, "cannot read onTouchEvent args", t);
        }

        boolean consume = false;
        try {
            if (ev != null && stub != null) {
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    onDown(ev, stub);
                } else if (action == MotionEvent.ACTION_MOVE) {
                    consume = onMove(ev, stub);
                } else if (action == MotionEvent.ACTION_UP) {
                    consume = onUp(stub);
                } else if (action == MotionEvent.ACTION_CANCEL) {
                    cancelGesture();
                    consume = false;
                } else if (action == MotionEvent.ACTION_POINTER_DOWN || ev.getPointerCount() > 1) {
                    cancelGesture();
                } else {
                    synchronized (LOCK) {
                        consume = fired;
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "gesture state error", t);
            cancelGesture();
        }

        if (consume) {
            return Boolean.TRUE;
        }
        return chain.proceed();
    }

    /** Hooker for the native gesture callback (GestureStubView$3).onSwipeStop. */
    static Object onSwipeStop(Chain chain) throws Throwable {
        if (suppressSwipeStop) {
            try {
                List<Object> args = new ArrayList<>(chain.getArgs());
                if (!args.isEmpty()) {
                    args.set(0, Boolean.FALSE);
                    Log.i(TAG, "onSwipeStop -> shouldBack=false");
                    return chain.proceed(args.toArray());
                }
            } catch (Throwable t) {
                Log.e(TAG, "onSwipeStop redirect failed", t);
            }
        }
        return chain.proceed();
    }

    private static void onDown(MotionEvent ev, View stub) {
        synchronized (LOCK) {
            resetLocked();
            if (!runtimeInitialized && stub != null && stub.getContext() != null) {
                // Host Application may not have invoked onCreate yet; bind lazily.
                Context app = stub.getContext().getApplicationContext();
                if (app instanceof Application) {
                    SidebarClient.init((Application) app);
                }
            }
            if (stub == null) {
                return;
            }
            Context ctx = stub.getContext();
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int w = dm.widthPixels;
            int h = dm.heightPixels;
            if (w <= 0 || h <= 0) {
                return;
            }
            // Portrait and landscape both use the current screen width/height;
            // the edge, vertical zone and sidebar geometry are computed live.
            float x = ev.getRawX();
            float y = ev.getRawY();
            float edgePx = dp(dm.density, EDGE_DP);
            boolean isLeft;
            if (x <= edgePx) {
                isLeft = true;
            } else if (x >= w - edgePx) {
                isLeft = false;
            } else {
                return;
            }
            if (y < h * ZONE_TOP || y > h * ZONE_BOTTOM) {
                Log.i(TAG, "gesture DOWN ignored outside vertical zone y=" + y + " h=" + h);
                return;
            }

            sequence++;
            tracking = true;
            fired = false;
            state = STATE_TRACK;
            leftSide = isLeft;
            downX = x;
            downY = y;
            anchorX = x;
            anchorY = y;
            lastX = x;
            lastY = y;
            downTime = ev.getDownTime();
            lastEventTime = ev.getEventTime();
            screenW = w;
            screenH = h;
            density = dm.density;
            stubRef = stub;
            Looper looper = Looper.myLooper();
            if (looper == null) {
                looper = Looper.getMainLooper();
            }
            handler = new Handler(looper);
            Log.i(TAG, "gesture DOWN x=" + x + " y=" + y + " side=" + (isLeft ? "L" : "R")
                    + " screen=" + w + "x" + h + " density=" + density);
        }
    }

    private static boolean onMove(MotionEvent ev, View stub) {
        synchronized (LOCK) {
            if (!tracking) {
                return false;
            }
            if (fired) {
                return true;
            }
            if (ev.getPointerCount() > 1) {
                resetLocked();
                return false;
            }

            lastX = ev.getRawX();
            lastY = ev.getRawY();
            lastEventTime = ev.getEventTime();
            if (stub != null) {
                stubRef = stub;
            }

            // Measure the trigger distance from the screen edge, like the native
            // OS4 launcher, instead of from the first touch-down coordinate.
            float edgeDist = leftSide ? lastX : (screenW - lastX);
            float movedInward = leftSide ? (lastX - downX) : (downX - lastX);

            // Once ready, keep waiting for finger-up. Pulling back close to the
            // edge cancels instead of opening on release.
            if (state == STATE_READY) {
                if (edgeDist < dp(density, READY_CANCEL_DP)) {
                    state = STATE_TRACK;
                    cancelReadyPreviewLocked();
                    Log.i(TAG, "gesture ready cancelled by outward move edge=" + edgeDist + "px");
                }
                return false;
            }

            // A deliberate inward edge swipe (at least 24dp of actual travel)
            // arms one fixed timer measured from the original touch-down. It
            // never restarts while the finger stays down.
            if (movedInward >= dp(density, MIN_INWARD_DP)) {
                if (state != STATE_PENDING) {
                    state = STATE_PENDING;
                    anchorX = lastX;
                    anchorY = lastY;
                    long elapsed = Math.max(0L, lastEventTime - downTime);
                    long delay = Math.max(0L, TOTAL_TRIGGER_MS - elapsed);
                    armDwellLocked(sequence, delay);
                    Log.i(TAG, "gesture armed moved=" + movedInward + "px edge=" + edgeDist
                            + "px totalDelay=" + delay + "ms");
                }
            } else if (state == STATE_PENDING) {
                cancelTimerLocked();
                state = STATE_TRACK;
            }
            return false;
        }
    }

    private static int handleWidthPx() {
        return Math.max(1, Math.round(dp(density, HANDLE_WIDTH_DP)));
    }

    private static int handleHeightPx() {
        return Math.max(1, Math.round(dp(density, HANDLE_HEIGHT_DP)));
    }

    private static int handleTopPx() {
        int h = handleHeightPx();
        // Always anchor the sidebar/handle to the vertical center of the screen.
        return Math.max(0, (screenH - h) / 2);
    }

    private static int handleRadiusPx() {
        return Math.round(dp(density, HANDLE_RADIUS_DP));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /**
     * The sidebar is opened on release, not while the finger is still down.
     * OS4 behaves the same way: pause to arm, release to pop out. Opening earlier
     * lets the still-down finger's MOVE/UP land on the newly added overlay window
     * and immediately click it closed.
     */
    private static boolean onUp(View stub) {
        synchronized (LOCK) {
            if (!tracking) {
                return false;
            }
            if (state != STATE_READY) {
                // The total-duration trigger may complete on the UI thread just
                // after the finger lifts. Accept it here if the full 400ms has
                // already elapsed and the inward travel is still valid.
                if (state == STATE_PENDING) {
                    float movedInward = leftSide ? (lastX - downX) : (downX - lastX);
                    long elapsed = SystemClock.uptimeMillis() - downTime;
                    if (movedInward >= dp(density, MIN_INWARD_DP)
                            && elapsed >= TOTAL_TRIGGER_MS) {
                        state = STATE_READY;
                        cancelTimerLocked();
                        beginReadyPreviewLocked();
                        Log.i(TAG, "UP total-time ready elapsed=" + elapsed + "ms");
                    } else {
                        resetLocked();
                        return false;
                    }
                } else {
                    resetLocked();
                    return false;
                }
            }

            fired = true;
            state = STATE_IDLE;
            cancelTimerLocked();

            View target = stub != null ? stub : stubRef;
            int handleW = handleWidthPx();
            int handleH = handleHeightPx();
            int x = leftSide ? 0 : Math.max(0, screenW - handleW);
            int y = handleTopPx();
            int radius = handleRadiusPx();
            Log.i(TAG, "RELEASE trigger side=" + (leftSide ? "L" : "R")
                    + " handle x=" + x + " y=" + y + " w=" + handleW + " h=" + handleH
                    + " r=" + radius);
            if (target != null) {
                handoffId++;
                final int token = handoffId;
                handoffActive = true;
                handoffExitRequested = false;
                handoffExitStarted = false;
                cancelNativeGesture(target);
                SidebarClient.show(target.getContext(), x, y, handleW, handleH, radius);
                MAIN_HANDLER.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        requestHandoffExit(token);
                    }
                }, HANDOFF_FALLBACK_MS);
                MAIN_HANDLER.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        finishHandoff(token, true);
                    }
                }, HANDOFF_MAX_MS);
                resetTrackingLocked();
            } else {
                resetLocked();
            }
            // Consume the physical UP: native got a synthetic UP with shouldBack=false.
            return true;
        }
    }

    private static void cancelGesture() {
        synchronized (LOCK) {
            resetLocked();
        }
    }

    private static void armDwellLocked(final int seq, final long delayMs) {
        if (handler == null) {
            return;
        }
        cancelTimerLocked();
        dwellRunnable = new Runnable() {
            @Override
            public void run() {
                synchronized (LOCK) {
                    if (seq != sequence || !tracking || fired || state != STATE_PENDING) {
                        return;
                    }
                    state = STATE_READY;
                    dwellRunnable = null;
                    beginReadyPreviewLocked();
                    Log.i(TAG, "TRIGGER ready; lift finger to open sidebar");
                }
            }
        };
        handler.postDelayed(dwellRunnable, Math.max(0L, delayMs));
    }

    private static void cancelTimerLocked() {
        if (handler != null && dwellRunnable != null) {
            handler.removeCallbacks(dwellRunnable);
        }
        dwellRunnable = null;
    }

    /**
     * Enters the OS4 ready presentation: hide the stock teardrop, draw its
     * captured frame in the overlay, then morph it into the abstract sidebar
     * icon (dark pill + three dots). Runs on the main thread via MAIN_HANDLER.
     */
    private static void beginReadyPreviewLocked() {
        final int epoch = ++previewEpoch;
        final boolean side = leftSide;
        final int sw = screenW;
        final int sh = screenH;
        final float dens = density;
        final float readyX = leftSide ? dp(density, READY_X_DP)
                : screenW - dp(density, READY_X_DP);
        // Fallback anchor uses the original touch-down Y; the native handle
        // path uses its captured center. Neither follows later finger motion.
        final float readyY = downY - dp(density, READY_Y_OFFSET_DP);
        final View host = previewHost();
        final View arrow = arrowView;
        if (host == null) {
            Log.w(TAG, "ready preview skipped: no launcher host");
            return;
        }
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                boolean stillValid;
                synchronized (LOCK) {
                    stillValid = epoch == previewEpoch;
                }
                if (!stillValid) {
                    return;
                }
                SidebarPreview.enterReady(host, arrow, side, sw, sh, dens,
                        readyX, readyY);
                boolean shown = SidebarPreview.isShowing();
                synchronized (LOCK) {
                    stillValid = epoch == previewEpoch;
                    if (stillValid && shown) {
                        previewActive = true;
                        previewPresented = true;
                    }
                }
                invalidateNativeArrowMain();
                if (!stillValid || !shown) {
                    if (!stillValid) {
                        SidebarPreview.hide();
                    }
                    return;
                }
                // The overlay teardrop is already the captured stock frame;
                // hide the stock view so it cannot linger as a second handle.
                setArrowVisibleMain(false);
                maybeStartHandoffExitMain();
            }
        });
    }

    /** Cancels an armed (pill shown) gesture when the user drags back outward. */
    private static void cancelReadyPreviewLocked() {
        previewEpoch++;
        previewActive = false;
        previewPresented = false;
        handoffActive = false;
        handoffExitRequested = false;
        handoffExitStarted = false;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                SidebarPreview.hide();
                invalidateNativeArrowMain();
                setArrowVisibleMain(true);
            }
        });
    }

    /** Full preview cleanup used by resetting/cancelling touch streams. */
    private static void clearPreviewLocked() {
        previewEpoch++;
        previewActive = false;
        previewPresented = false;
        handoffActive = false;
        handoffExitRequested = false;
        handoffExitStarted = false;
        suppressNativeArrowUntil = 0L;
        MAIN_HANDLER.post(new Runnable() {
            @Override
            public void run() {
                SidebarPreview.hide();
                invalidateNativeArrowMain();
                setArrowVisibleMain(true);
            }
        });
    }

    private static void resetTrackingLocked() {
        cancelTimerLocked();
        sequence++;
        tracking = false;
        fired = false;
        state = STATE_IDLE;
        stubRef = null;
        handler = null;
    }

    private static void resetLocked() {
        cancelTimerLocked();
        clearPreviewLocked();
        sequence++;
        tracking = false;
        fired = false;
        state = STATE_IDLE;
        stubRef = null;
        handler = null;
    }

    /** Starts the exit of the ready pill once the real sidebar animation is under way. */
    private static void requestHandoffExit(final int token) {
        boolean start = false;
        int activeToken = 0;
        synchronized (LOCK) {
            if (!handoffActive || handoffId != token) {
                return;
            }
            handoffExitRequested = true;
            if (previewPresented && !handoffExitStarted) {
                handoffExitStarted = true;
                activeToken = handoffId;
                start = true;
            }
        }
        if (start) {
            startExitAnimation(activeToken);
        }
    }

    /** Called after the overlay has actually been presented. */
    private static void maybeStartHandoffExitMain() {
        boolean start = false;
        int token = 0;
        synchronized (LOCK) {
            if (handoffActive && handoffExitRequested && previewPresented
                    && !handoffExitStarted) {
                handoffExitStarted = true;
                token = handoffId;
                start = true;
            }
        }
        if (start) {
            startExitAnimation(token);
        }
    }

    private static void startExitAnimation(final int token) {
        SidebarPreview.animateExit(HANDOFF_EXIT_MS);
        MAIN_HANDLER.postDelayed(new Runnable() {
            @Override
            public void run() {
                finishHandoff(token, false);
            }
        }, HANDOFF_EXIT_MS + 60L);
    }

    private static void finishHandoff(final int token, final boolean force) {
        boolean apply = false;
        synchronized (LOCK) {
            if (!handoffActive || handoffId != token) {
                return;
            }
            if (!force && !handoffExitStarted) {
                return;
            }
            apply = true;
            handoffActive = false;
            handoffExitRequested = false;
            handoffExitStarted = false;
            previewPresented = false;
            previewEpoch++;
            previewActive = false;
            suppressNativeArrowUntil = SystemClock.uptimeMillis() + 350L;
        }
        if (apply) {
            SidebarPreview.hide();
            invalidateNativeArrowMain();
            MAIN_HANDLER.postDelayed(new Runnable() {
                @Override
                public void run() {
                    boolean restore;
                    synchronized (LOCK) {
                        restore = !previewActive;
                    }
                    if (restore) {
                        setArrowVisibleMain(true);
                    }
                }
            }, 400L);
        }
    }

    private static void cancelNativeGesture(View stub) {
        MotionEvent up = null;
        try {
            Object processor = resolveGestureProcessor(stub);
            if (processor == null) {
                Log.w(TAG, "native gesture processor not found; consuming gesture only");
                return;
            }
            Method onPointerEvent = findOnPointerEvent(processor.getClass(), stub.getClass());
            if (onPointerEvent == null) {
                Log.w(TAG, "onPointerEvent not found on " + processor.getClass().getName());
                return;
            }
            onPointerEvent.setAccessible(true);
            long eventTime = Math.max(lastEventTime, SystemClock.uptimeMillis());
            up = MotionEvent.obtain(downTime, eventTime, MotionEvent.ACTION_UP, lastX, lastY, 0);
            suppressSwipeStop = true;
            onPointerEvent.invoke(processor, up, stub);
            Log.i(TAG, "synthetic UP delivered to " + processor.getClass().getSimpleName());
        } catch (Throwable t) {
            Log.e(TAG, "cancelNativeGesture failed", t);
        } finally {
            suppressSwipeStop = false;
            if (up != null) {
                up.recycle();
            }
        }
    }

    private static Object resolveGestureProcessor(View stub) {
        Class<?> cls = stub.getClass();
        String[] names = new String[]{"mGesturesBackTouchProcessor", "mGesturesBackController"};
        for (String name : names) {
            Field f = findField(cls, name);
            if (f == null) {
                continue;
            }
            if (findOnPointerEvent(f.getType(), cls) == null) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object value = f.get(stub);
                if (value != null) {
                    return value;
                }
            } catch (Throwable t) {
                Log.w(TAG, "read processor field " + name + " failed: " + t);
            }
        }
        for (Field f : cls.getDeclaredFields()) {
            if (findOnPointerEvent(f.getType(), cls) == null) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object value = f.get(stub);
                if (value != null) {
                    Log.i(TAG, "processor resolved structurally from field " + f.getName());
                    return value;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static Method findOnPointerEvent(Class<?> owner, Class<?> stubClass) {
        if (owner == null) {
            return null;
        }
        List<Method> methods = new ArrayList<>();
        for (Method m : owner.getDeclaredMethods()) {
            methods.add(m);
        }
        for (Method m : owner.getMethods()) {
            methods.add(m);
        }
        for (Method m : methods) {
            if (!"onPointerEvent".equals(m.getName()) || m.getParameterTypes().length != 2) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (MotionEvent.class.isAssignableFrom(p[0]) && p[1].isAssignableFrom(stubClass)) {
                return m;
            }
        }
        return null;
    }

    private static float dp(float density, float value) {
        return value * density;
    }
}
