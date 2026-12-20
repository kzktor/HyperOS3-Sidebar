package com.yg.os4sidebar;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

public final class XposedInit extends XposedModule {
    private static final String TAG = GestureHook.TAG;
    private static final String HOME = "com.miui.home";
    private boolean installed;
    private String processName = "";

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
        Log.i(TAG, "module loaded in " + processName);
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!HOME.equals(processName)) {
            return;
        }
        ClassLoader cl = param.getClassLoader();
        if (cl == null) {
            Log.e(TAG, "package classloader is null");
            return;
        }
        try {
            if (!installed) {
                installHooks(cl);
                installed = true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "installHooks failed", t);
        }

        // Application.onCreate may already have happened depending on framework timing.
        // Retry a couple of times using the current application as a fallback.
        Handler h = new Handler(Looper.getMainLooper());
        for (long delay : new long[]{300L, 1200L, 3000L}) {
            h.postDelayed(() -> {
                try {
                    Context app = currentApplication();
                    if (app != null) {
                        GestureHook.initRuntime(app);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "delayed runtime init failed", t);
                }
            }, delay);
        }
    }

    private void installHooks(ClassLoader cl) throws Exception {
        Class<?> stub = Class.forName("com.miui.home.recents.GestureStubView", false, cl);
        Method onTouch = stub.getDeclaredMethod("onTouchEvent", android.view.MotionEvent.class);
        hook(onTouch).intercept(GestureHook::onTouchEvent);
        Log.i(TAG, "hooked GestureStubView.onTouchEvent");

        int swipeStopHooks = 0;
        // GestureStubView$3 is an anonymous callback class, so getDeclaredClasses()
        // does not reliably include it. Probe numbered anonymous classes explicitly.
        for (int i = 1; i <= 20; i++) {
            Class<?> inner;
            try {
                inner = Class.forName(stub.getName() + "$" + i, false, cl);
            } catch (Throwable ignored) {
                continue;
            }
            for (Method m : inner.getDeclaredMethods()) {
                if (!"onSwipeStop".equals(m.getName())) {
                    continue;
                }
                try {
                    hook(m).intercept(GestureHook::onSwipeStop);
                    swipeStopHooks++;
                    Log.i(TAG, "hooked " + inner.getName() + "." + m.getName());
                } catch (Throwable t) {
                    Log.e(TAG, "hook onSwipeStop failed on " + inner.getName(), t);
                }
            }
        }
        if (swipeStopHooks == 0) {
            Log.w(TAG, "no onSwipeStop callback hook found");
        } else {
            Log.i(TAG, "installed " + swipeStopHooks + " onSwipeStop hook(s)");
        }

        // Capture the native GestureBackArrowView and hide it only during the
        // ready-stage pill transition. Normal back gestures keep the stock view.
        try {
            Class<?> arrowCls = Class.forName("com.miui.home.recents.GestureBackArrowView", false, cl);
            Method onDraw = arrowCls.getDeclaredMethod("onDraw", android.graphics.Canvas.class);
            hook(onDraw).intercept(chain -> {
                Object self = chain.getThisObject();
                if (self instanceof android.view.View) {
                    GestureHook.setArrowView((android.view.View) self);
                }
                if (GestureHook.shouldSuppressNativeArrow()) {
                    return null;
                }
                return chain.proceed();
            });
            Log.i(TAG, "hooked GestureBackArrowView.onDraw");
        } catch (Throwable t) {
            Log.w(TAG, "hook GestureBackArrowView.onDraw failed: " + t);
        }

        // Capture the arrow view as soon as the gesture starts, before its first
        // draw. This avoids falling back when the dwell timer fires very early.
        for (String name : new String[]{"onSwipeStart", "onSwipeProgress"}) {
            try {
                Class<?> arrowCls = Class.forName("com.miui.home.recents.GestureBackArrowView",
                        false, cl);
                Method m;
                if ("onSwipeStart".equals(name)) {
                    m = arrowCls.getDeclaredMethod(name, float.class, float.class, float.class);
                } else {
                    m = arrowCls.getDeclaredMethod(name, float.class);
                }
                hook(m).intercept(chain -> {
                    Object self = chain.getThisObject();
                    if (self instanceof android.view.View) {
                        GestureHook.setArrowView((android.view.View) self);
                    }
                    return chain.proceed();
                });
                Log.i(TAG, "hooked GestureBackArrowView." + name);
            } catch (Throwable t) {
                Log.w(TAG, "hook GestureBackArrowView." + name + " failed: " + t);
            }
        }

        try {
            Method onCreate = Application.class.getDeclaredMethod("onCreate");
            hook(onCreate).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof Application) {
                        GestureHook.initRuntime((Application) self);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Application.onCreate init failed", t);
                }
                return result;
            });
            Log.i(TAG, "hooked Application.onCreate");
        } catch (Throwable t) {
            Log.w(TAG, "hook Application.onCreate failed: " + t);
        }

        // Capture the launcher DecorView so the ready-stage pill can be drawn in
        // its ViewOverlay, above home content but below gesture windows.
        try {
            Method onResume = android.app.Instrumentation.class.getDeclaredMethod(
                    "callActivityOnResume", android.app.Activity.class);
            hook(onResume).intercept(chain -> {
                Object result = chain.proceed();
                try {
                    Object arg = chain.getArg(0);
                    if (arg instanceof android.app.Activity) {
                        android.app.Activity activity = (android.app.Activity) arg;
                        if (HOME.equals(activity.getPackageName())) {
                            GestureHook.setLauncherRoot(activity.getWindow().getDecorView());
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "capture launcher decor failed: " + t);
                }
                return result;
            });
            Log.i(TAG, "hooked Instrumentation.callActivityOnResume");
        } catch (Throwable t) {
            Log.w(TAG, "hook Instrumentation.callActivityOnResume failed: " + t);
        }
    }

    private static Context currentApplication() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Method current = at.getDeclaredMethod("currentApplication");
        current.setAccessible(true);
        Object app = current.invoke(null);
        return app instanceof Context ? (Context) app : null;
    }
}
