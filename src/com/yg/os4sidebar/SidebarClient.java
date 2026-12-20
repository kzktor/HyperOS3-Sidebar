package com.yg.os4sidebar;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * Client for MIUI SecurityCenter's ISidebarOverlay Binder.
 *
 * The service is exported by com.miui.securitycenter as
 * com.miui.gamebooster.service.DockWindowManagerService. Binding with the
 * DockWindowService action returns an ISidebarOverlay implementation.
 *
 * AIDL transaction 1 is the 5-int show call:
 *     showSidebar(x, y, width, height, radius)
 * (method names are obfuscated in the installed APK; the AIDL order is stable
 * for the targeted SecurityCenter 13.2.0 build).
 */
final class SidebarClient {
    private static final String TAG = GestureHook.TAG;
    private static final String PKG = "com.miui.securitycenter";
    private static final String ACTION = "com.miui.gamebooster.service.DockWindowService";
    private static final String SERVICE = "com.miui.gamebooster.service.DockWindowManagerService";
    private static final String DESCRIPTOR = "com.miui.sidebar.ISidebarOverlay";
    private static final String CALLBACK_DESCRIPTOR = "com.miui.sidebar.ISidebarAnimCallback";
    private static final int TX_SHOW = 1;
    private static final int TX_REGISTER_ANIM = 2;
    // D() = canShowNewDock; it posts prepareNewDockSidebarWrapper(H1) on the
    // service main thread. Calling it immediately before TX_SHOW guarantees the
    // wrapper is prepared (SecurityCenter removes it when the sidebar closes).
    private static final int TX_CAN_SHOW = 5;

    private static final Object LOCK = new Object();
    // The official launcher registers this callback; SecurityCenter calls Q1(0)
    // when the real sidebar animation starts, which starts our pill exit.
    private static final Binder ANIM_CALLBACK = new Binder() {
        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            if (code == 1) {
                data.enforceInterface(CALLBACK_DESCRIPTOR);
                int value = data.readInt();
                GestureHook.onSidebarAnimStarted(value);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };
    private static Context appContext;
    private static IBinder binder;
    private static boolean binding;
    private static int[] pending;

    private SidebarClient() {
    }

    private static final ServiceConnection CONN = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            int[] showArgs;
            synchronized (LOCK) {
                binder = service;
                binding = false;
                showArgs = pending;
                pending = null;
            }
            Log.i(TAG, "sidebar service connected: " + name);
            if (service != null) {
                transactRegisterAnim(service);
                boolean canShow = transactCanShow(service);
                if (showArgs != null) {
                    if (canShow) {
                        transactShow(service, showArgs);
                    } else {
                        Log.w(TAG, "sidebar canShow=false after connect; skip show");
                    }
                }
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (LOCK) {
                binder = null;
                binding = false;
            }
            Log.i(TAG, "sidebar service disconnected: " + name);
        }

        @Override
        public void onBindingDied(ComponentName name) {
            synchronized (LOCK) {
                binder = null;
                binding = false;
            }
            Log.w(TAG, "sidebar binding died: " + name);
        }

        @Override
        public void onNullBinding(ComponentName name) {
            synchronized (LOCK) {
                binder = null;
                binding = false;
                pending = null;
            }
            Log.w(TAG, "sidebar service returned null binder: " + name);
        }
    };

    static void init(Application app) {
        if (app == null) {
            return;
        }
        boolean needBind = false;
        synchronized (LOCK) {
            if (appContext == null) {
                appContext = app.getApplicationContext();
            }
            if (binder == null && !binding && appContext != null) {
                binding = true;
                needBind = true;
            }
        }
        if (needBind) {
            bindInternal();
        }
    }

    static void show(Context context, int x, int y, int width, int height, int radius) {
        if (context != null && width <= 0) {
            width = context.getResources().getDisplayMetrics().widthPixels;
        }
        if (context != null && height <= 0) {
            height = context.getResources().getDisplayMetrics().heightPixels;
        }
        int[] args = new int[]{x, y, width, height, radius};

        IBinder current;
        boolean requestBind = false;
        synchronized (LOCK) {
            if (appContext == null && context != null) {
                appContext = context.getApplicationContext();
            }
            current = binder;
            if (current == null || !current.isBinderAlive()) {
                current = null;
                pending = args;
                if (!binding && appContext != null) {
                    binding = true;
                    requestBind = true;
                }
            }
        }

        if (current != null) {
            if (transactCanShow(current)) {
                transactShow(current, args);
            } else {
                Log.w(TAG, "sidebar canShow=false; skip show");
            }
            return;
        }
        if (!requestBind) {
            if (appContext == null) {
                Log.e(TAG, "cannot bind sidebar service: no Context");
            }
            return;
        }
        bindInternal();
    }

    private static void bindInternal() {
        Context ctx;
        synchronized (LOCK) {
            ctx = appContext;
        }
        if (ctx == null) {
            synchronized (LOCK) {
                binding = false;
            }
            return;
        }
        Intent intent = new Intent(ACTION);
        intent.setComponent(new ComponentName(PKG, SERVICE));
        intent.setPackage(PKG);
        boolean ok = false;
        try {
            ok = ctx.bindService(intent, CONN, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.e(TAG, "bindService threw", t);
        }
        if (!ok) {
            synchronized (LOCK) {
                binding = false;
                pending = null;
            }
            Log.e(TAG, "bindService returned false");
        } else {
            Log.i(TAG, "bindService requested");
        }
    }

    private static void transactRegisterAnim(IBinder service) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeStrongBinder(ANIM_CALLBACK);
            boolean ok = service.transact(TX_REGISTER_ANIM, data, reply, 0);
            reply.readException();
            Log.i(TAG, "registerAnimCallback tx=" + ok);
        } catch (Throwable t) {
            Log.w(TAG, "registerAnimCallback failed: " + t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static boolean transactCanShow(IBinder service) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            boolean ok = service.transact(TX_CAN_SHOW, data, reply, 0);
            reply.readException();
            boolean can = reply.readInt() != 0;
            Log.i(TAG, "canShowNewDock tx=" + ok + " can=" + can);
            return can;
        } catch (Throwable t) {
            Log.w(TAG, "canShowNewDock failed: " + t);
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    private static void transactShow(IBinder service, int[] a) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(a[0]);
            data.writeInt(a[1]);
            data.writeInt(a[2]);
            data.writeInt(a[3]);
            data.writeInt(a[4]);
            boolean ok = service.transact(TX_SHOW, data, reply, 0);
            reply.readException();
            Log.i(TAG, "showSidebar tx=" + ok + " x=" + a[0] + " y=" + a[1]
                    + " w=" + a[2] + " h=" + a[3] + " r=" + a[4]);
        } catch (Throwable t) {
            Log.e(TAG, "showSidebar transaction failed", t);
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
