package dev.autohack.cluster111;

import android.app.Application;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.hardware.display.DisplayManager;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import dalvik.system.DexClassLoader;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Properties;

@SuppressWarnings("deprecation")
public final class Cluster111Hook implements IXposedHookZygoteInit {
    private static final String DISPLAY_PACKAGE = "com.mitsubishielectric.ada.app.externaldisplay";
    private static final String AV_PACKAGE = "com.mitsubishielectric.ada.appservice.avapservice";
    private static final String SCREEN_CONTROLLER =
            DISPLAY_PACKAGE + ".contents.turnbyturn.ContentsTurnByTurnBase$MainScreenControl";
    private static final int COMPASS_SCREEN = 0x3c;
    private static final int TURN_BY_TURN_SCREEN = 0x3d;
    private static final int PANEL_WIDTH = 584;
    private static final int PANEL_HEIGHT = 192;
    private static final int PANEL_Y = 20;

    private boolean registered = false;
    private static volatile ViewGroup currentContainer = null;
    private static volatile View meterViewRef = null;
    private static volatile Object mainScreenControlRef = null;
    private static volatile int lastContentId = COMPASS_SCREEN;
    private static volatile Context appContext = null;
    private static volatile boolean pollerStarted = false;
    private static volatile boolean stream111Active = false;
    private static volatile GradientOverlayView persistentOverlay = null;
    private static volatile WindowManager.LayoutParams persistentOverlayLp = null;
    private static volatile WindowManager persistentWm = null;
    private static final int[] persistentBaseLoc = new int[2];

    private static void logFile(String msg) {
        Context ctx = appContext;
        if (ctx == null) return;
        try {
            File f = new File(ctx.getFilesDir(), "cluster111.log");
            FileOutputStream fos = new FileOutputStream(f, true);
            fos.write((msg + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {}
    }

    @Override
    public void initZygote(StartupParam parameter) throws NoSuchMethodException {
        Method attach = Application.class.getDeclaredMethod("attach", Context.class);
        XposedBridge.hookMethod(attach, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam hook) {
                Context context = (Context) hook.args[0];
                if (hook.hasThrowable() || context == null) return;
                String pkg = context.getPackageName();
                if (DISPLAY_PACKAGE.equals(pkg)) {
                    registerHook(context, context.getClassLoader());
                } else if (AV_PACKAGE.equals(pkg)) {
                    NowPlayingTracker.installAvHooks(context.getClassLoader());
                }
            }
        });
    }

    private synchronized void registerHook(final Context context, ClassLoader loader) {
        if (registered) return;
        appContext = context;
        NowPlayingTracker.installDisplayHooks(context, loader);
        logFile("externaldisplay attached");
        try {
            final Class<?> controller = loader.loadClass(SCREEN_CONTROLLER);
            final Method getView = controller.getDeclaredMethod("getMainScreenView", int.class);
            getView.setAccessible(true);
            XC_MethodHook screenHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam hook) throws Throwable {
                    if (hook.hasThrowable()) return;
                    int screenId = (Integer) hook.args[0];
                    if (screenId != COMPASS_SCREEN && screenId != TURN_BY_TURN_SCREEN) return;
                    Object res = getView.invoke(hook.thisObject, screenId);
                    if (res instanceof ViewGroup) {
                        ViewGroup container = (ViewGroup) res;
                        hideContainerChildren(container);
                        currentContainer = container;
                        ensurePersistentOverlay(container);
                        ensurePoller();
                    }
                }
            };
            for (Constructor<?> ctor : controller.getDeclaredConstructors()) {
                ctor.setAccessible(true);
                XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam hook) {
                        if (hook.hasThrowable() || hook.thisObject == null) return;
                        mainScreenControlRef = hook.thisObject;
                        final Object ctrl = hook.thisObject;
                        final Handler h = new Handler(Looper.getMainLooper());
                        h.postDelayed(new Runnable() {
                            int tries = 0;
                            @Override public void run() {
                                if (currentContainer != null || tries++ > 120) return;
                                try {
                                    Object res = getView.invoke(ctrl, COMPASS_SCREEN);
                                    if (res instanceof ViewGroup) {
                                        ViewGroup container = (ViewGroup) res;
                                        hideContainerChildren(container);
                                        currentContainer = container;
                                        ensurePersistentOverlay(container);
                                        ensurePoller();
                                        return;
                                    }
                                } catch (Throwable ignored) {}
                                h.postDelayed(this, 500);
                            }
                        }, 500);
                    }
                });
            }
            for (Method m : controller.getDeclaredMethods()) {
                if ("showMainScreenCommon".equals(m.getName()) || "showMainScreen".equals(m.getName())) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 1 && pts[0] == int.class) {
                        m.setAccessible(true);
                        XposedBridge.hookMethod(m, screenHook);
                    }
                }
            }
            registered = true;
            logFile("hooked MainScreenControl");
            hookSuppressTrackPopup(loader);
            hookDestroyCompass(loader);
            hookHondaHackMeter();
            hookContentIdTracker(loader);
            hookSteeringMenu(loader);
            ensurePersistentOverlay(null);
            ensurePoller();
        } catch (Throwable t) {
            logFile("hook ERR: " + t);
        }
    }

    private static void hookSteeringMenu(ClassLoader loader) {
        try {
            Class<?> listener = loader.loadClass(
                    DISPLAY_PACKAGE + ".ExternalDisplayOutService$StrgSwEventPriorityApServiceListener");
            Method m = listener.getDeclaredMethod("onNotifyStrgKeyEventPriority", int.class, int.class, int.class);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                private boolean eatNextEnterRelease = false;

                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNavPageVisible()) return;
                    GradientOverlayView gv = persistentOverlay;
                    if (gv == null) return;
                    int key = (Integer) param.args[0];
                    int state = (Integer) param.args[1]; // 1=press, 0=release
                    if (key < 4 || key > 8) return;

                    int mapped = 0;
                    if (key == 7) mapped = 1;       // UP
                    else if (key == 8) mapped = 2;  // DOWN
                    else if (key == 5) mapped = 3;  // LEFT
                    else if (key == 6) mapped = 4;  // RIGHT
                    else if (key == 4) mapped = 5;  // ENTER

                    boolean open = gv.isMenuOpen();
                    if (!open) {
                        if (key == 4 && state == 1) {
                            if (gv.dispatchMenuKey(mapped)) {
                                eatNextEnterRelease = true;
                                invalidateOnUi(gv);
                                logFile("menu opened via ENTER");
                                param.setResult(Boolean.TRUE);
                            }
                        } else if (key == 4 && state == 0 && eatNextEnterRelease) {
                            eatNextEnterRelease = false;
                            param.setResult(Boolean.TRUE);
                        }
                        return;
                    }

                    if (state == 1) {
                        gv.dispatchMenuKey(mapped);
                        invalidateOnUi(gv);
                        logFile("menu key=" + key + " openNow=" + gv.isMenuOpen());
                        if (key == 4 && !gv.isMenuOpen()) {
                            eatNextEnterRelease = true;
                        }
                    } else if (key == 4 && state == 0 && eatNextEnterRelease) {
                        eatNextEnterRelease = false;
                    }
                    param.setResult(Boolean.TRUE);
                }
            });
            logFile("hooked onNotifyStrgKeyEventPriority");
        } catch (Throwable t) {
            logFile("hookSteeringMenu ERR: " + t);
        }
    }

    private static void invalidateOnUi(final View v) {
        if (v == null) return;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                v.invalidate();
            }
        });
    }

    private static boolean isNavPageVisible() {
        ViewGroup c = currentContainer;
        if (c != null) return c.isShown();
        return lastContentId == COMPASS_SCREEN || lastContentId == TURN_BY_TURN_SCREEN;
    }

    private static void hookContentIdTracker(ClassLoader loader) {
        try {
            Class<?> listener = loader.loadClass(
                    DISPLAY_PACKAGE + ".ExternalDisplayOutService$StrgSwStatusApServiceListener");
            for (Method m : listener.getDeclaredMethods()) {
                if ("onNotifyStrgSwStatus".equals(m.getName())) {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length == 0 || param.args[0] == null) return;
                            try {
                                Method getCid = param.args[0].getClass().getMethod("getContentId");
                                Object res = getCid.invoke(param.args[0]);
                                if (res instanceof Integer) {
                                    lastContentId = (Integer) res;
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void hookDestroyCompass(ClassLoader loader) {
        String[] tbtClasses = {
                DISPLAY_PACKAGE + ".contents.turnbyturn.ContentsTurnByTurnBase",
                DISPLAY_PACKAGE + ".contents.turnbyturn.ContentsTurnByTurnNormal"
        };
        String[] compassMethods = {
                "createCompass",
                "createCompassView",
                "createEntUnAreaOnConpassTurnByTurnView"
        };
        XC_MethodHook hideHook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(final MethodHookParam param) {
                Object res = param.getResult();
                if (res instanceof View) {
                    hideViewTree((View) res);
                }
                if (currentContainer == null && param.thisObject != null) {
                    final Object owner = param.thisObject;
                    new Handler(Looper.getMainLooper()).post(new Runnable() {
                        @Override public void run() {
                            if (currentContainer != null) return;
                            try {
                                Object ctrl = mainScreenControlRef;
                                if (ctrl == null) {
                                    Method getCtrl = null;
                                    for (Class<?> c = owner.getClass(); c != null && getCtrl == null; c = c.getSuperclass()) {
                                        try {
                                            getCtrl = c.getDeclaredMethod("getMainScreenControl");
                                        } catch (NoSuchMethodException ignored) {}
                                    }
                                    if (getCtrl != null) {
                                        getCtrl.setAccessible(true);
                                        ctrl = getCtrl.invoke(owner);
                                    }
                                }
                                if (ctrl != null) {
                                    Method getView = ctrl.getClass().getDeclaredMethod("getMainScreenView", int.class);
                                    getView.setAccessible(true);
                                    Object v = getView.invoke(ctrl, COMPASS_SCREEN);
                                    if (v instanceof ViewGroup) {
                                        ViewGroup container = (ViewGroup) v;
                                        hideContainerChildren(container);
                                        currentContainer = container;
                                        ensurePersistentOverlay(container);
                                        ensurePoller();
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                }
                if (currentContainer != null) {
                    hideContainerChildren(currentContainer);
                }
            }
        };
        for (String clsName : tbtClasses) {
            try {
                Class<?> cls = loader.loadClass(clsName);
                for (Method m : cls.getDeclaredMethods()) {
                    for (String mName : compassMethods) {
                        if (m.getName().equals(mName)) {
                            XposedBridge.hookMethod(m, hideHook);
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void hookSuppressTrackPopup(ClassLoader loader) {
        try {
            Class<?> fbData = loader.loadClass("com.mitsubishielectric.ada.appservice.externaldisplay.StrgFeedbackData");
            final Method getFbType = fbData.getMethod("getRequestFbType");
            Class<?> i2d = loader.loadClass(DISPLAY_PACKAGE + ".interfaces.Interface2Display");
            Method m = i2d.getDeclaredMethod("requestStrgSwEventFb", fbData);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!isNavPageVisible() || param.args[0] == null) return;
                    try {
                        Object fbType = getFbType.invoke(param.args[0]);
                        if (fbType instanceof Integer && ((Integer) fbType) == 6) {
                            param.setResult(Boolean.FALSE);
                        }
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
        try {
            Class<?> acm = loader.loadClass(DISPLAY_PACKAGE + ".contents.audio.AudioContentsManager");
            for (Method m : acm.getDeclaredMethods()) {
                if ("dispCurrentTrack".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (isNavPageVisible()) {
                                param.setResult(null);
                            }
                        }
                    });
                }
            }
        } catch (Throwable ignored) {}
        String[] audioClasses = {
                DISPLAY_PACKAGE + ".contents.audio.ContentsAudio",
                DISPLAY_PACKAGE + ".contents.audio.ContentsAudioCarAuto"
        };
        for (String clsName : audioClasses) {
            try {
                Class<?> cls = loader.loadClass(clsName);
                Method m = cls.getDeclaredMethod("createAudioCurrentTrack", int.class, boolean.class, boolean.class);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (isNavPageVisible()) {
                            param.setResult(null);
                        }
                    }
                });
            } catch (Throwable ignored) {}
        }
    }

    private static void hideViewTree(View v) {
        if (v == null) return;
        if (v.getBackground() != null) {
            v.setBackgroundDrawable(null);
        }
        if (v.getVisibility() != View.GONE) {
            v.setVisibility(View.GONE);
        }
        if (v.getAlpha() != 0f) {
            v.setAlpha(0f);
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                hideViewTree(vg.getChildAt(i));
            }
        }
    }

    private static boolean hasResourceName(View v, String targetName) {
        if (v == null) return false;
        int id = v.getId();
        if (id != View.NO_ID) {
            try {
                if (targetName.equals(v.getResources().getResourceEntryName(id))) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                if (hasResourceName(vg.getChildAt(i), targetName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void hookHondaHackMeter() {
        try {
            Method addView = ViewGroup.class.getDeclaredMethod(
                    "addView", View.class, int.class, ViewGroup.LayoutParams.class);
            XposedBridge.hookMethod(addView, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || !(param.args[0] instanceof View)) return;
                    View added = (View) param.args[0];
                    if (!hasResourceName(added, "navi_layout")) return;
                    meterViewRef = added;
                    hideViewTree(added);
                    if (currentContainer == null && param.thisObject instanceof ViewGroup) {
                        ViewGroup container = (ViewGroup) param.thisObject;
                        currentContainer = container;
                        ensurePersistentOverlay(container);
                        ensurePoller();
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private static void hideContainerChildren(ViewGroup container) {
        if (container == null) return;
        if (container.getBackground() != null) {
            container.setBackgroundDrawable(null);
        }
        for (int i = 0; i < container.getChildCount(); i++) {
            hideViewTree(container.getChildAt(i));
        }
        if (meterViewRef != null) {
            hideViewTree(meterViewRef);
        }
    }

    private static synchronized void ensurePersistentOverlay(final ViewGroup target) {
        if (persistentOverlay != null) return;
        final Context baseCtx = (target != null) ? target.getContext() : appContext;
        if (baseCtx == null) return;
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (persistentOverlay != null) return;
                try {
                    if (target != null) {
                        target.getLocationOnScreen(persistentBaseLoc);
                    }
                    DisplayManager dm = (DisplayManager) baseCtx.getSystemService(Context.DISPLAY_SERVICE);
                    Display d1 = dm.getDisplay(1);
                    if (d1 == null) {
                        mainHandler.postDelayed(this, 500);
                        return;
                    }
                    Context d1Ctx = baseCtx.createDisplayContext(d1);
                    WindowManager w = (WindowManager) d1Ctx.getSystemService(Context.WINDOW_SERVICE);
                    int initX = isNavPageVisible() ? persistentBaseLoc[0] : -2000;
                    int baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
                    GradientOverlayView g = new GradientOverlayView(d1Ctx);
                    NowPlayingTracker.setOverlayView(g);
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            PANEL_WIDTH, PANEL_HEIGHT, initX, persistentBaseLoc[1] + PANEL_Y,
                            WindowManager.LayoutParams.TYPE_SYSTEM_ERROR,
                            baseFlags, PixelFormat.TRANSLUCENT);
                    lp.gravity = Gravity.TOP | Gravity.LEFT;
                    w.addView(g, lp);
                    persistentOverlay = g;
                    persistentOverlayLp = lp;
                    persistentWm = w;
                    logFile("mounted persistent default overlay on Display 1");

                    mainHandler.post(new Runnable() {
                        boolean lastShown = isNavPageVisible();
                        @Override public void run() {
                            ViewGroup c = currentContainer;
                            if (c != null && c.isShown()) {
                                hideContainerChildren(c);
                            }
                            boolean nowShown = isNavPageVisible();
                            if (nowShown != lastShown && persistentOverlay != null && persistentWm != null) {
                                lastShown = nowShown;
                                if (nowShown) {
                                    if (c != null) {
                                        c.getLocationOnScreen(persistentBaseLoc);
                                    }
                                    persistentOverlayLp.x = persistentBaseLoc[0];
                                    persistentOverlayLp.y = persistentBaseLoc[1] + PANEL_Y;
                                    persistentOverlay.invalidate();
                                } else {
                                    persistentOverlayLp.x = -2000;
                                }
                                try {
                                    persistentWm.updateViewLayout(persistentOverlay, persistentOverlayLp);
                                } catch (Throwable ignored) {}
                            }
                            mainHandler.postDelayed(this, 100);
                        }
                    });
                } catch (Throwable t) {
                    logFile("persistentOverlay ERR: " + t);
                }
            }
        });
    }

    private static synchronized void ensurePoller() {
        if (pollerStarted) return;
        pollerStarted = true;
        new Thread(new Runnable() {
            @Override public void run() { pollerLoop(); }
        }, "Cluster111Poller").start();
    }

    private static void pollerLoop() {
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        for (;;) {
            if (currentContainer == null && appContext == null) {
                try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
                continue;
            }
            LocalSocket sock = null;
            Cluster111View sv = null;
            WindowManager wm = null;
            final boolean[] visLoop = new boolean[]{true};

            try {
                sock = new LocalSocket();
                sock.connect(new LocalSocketAddress("cp_s111", LocalSocketAddress.Namespace.ABSTRACT));
                logFile("connected to @cp_s111");
                DataInputStream dis = new DataInputStream(sock.getInputStream());

                /* Wait for SPS/PPS config packet first */
                byte[] spsPps = null;
                while (true) {
                    int len = dis.readInt();
                    int flags = dis.readUnsignedByte();
                    if (len <= 0 || len > 1024 * 1024) throw new RuntimeException("bad len");
                    byte[] data = new byte[len];
                    dis.readFully(data);
                    if (flags == 1) {
                        spsPps = data;
                        break;
                    }
                }

                /* Mount persistent Display 1 windows (never destroyed on page switch) */
                final int[] mapRect = readMapRect();
                final int mapX = mapRect[0];
                final int mapW = mapRect[1];
                final ViewGroup target = currentContainer;
                final Context baseCtx = (target != null) ? target.getContext() : appContext;
                if (baseCtx == null) throw new RuntimeException("no context");
                final Cluster111View[] svRef = new Cluster111View[1];
                final WindowManager[] wmRef = new WindowManager[1];
                final WindowManager.LayoutParams[] svLpRef = new WindowManager.LayoutParams[1];
                final int[] baseLoc = new int[2];
                final Object readyLock = new Object();

                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        try {
                            if (target != null) {
                                target.getLocationOnScreen(baseLoc);
                            }
                            DisplayManager dm = (DisplayManager) baseCtx.getSystemService(Context.DISPLAY_SERVICE);
                            Display d1 = dm.getDisplay(1);
                            Context d1Ctx = (d1 != null) ? baseCtx.createDisplayContext(d1) : baseCtx;
                            WindowManager w = (WindowManager) d1Ctx.getSystemService(Context.WINDOW_SERVICE);

                            boolean shown = isNavPageVisible();
                            int initMapX = shown ? (baseLoc[0] + mapX) : -2000;
                            int baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;

                            Cluster111View v = new Cluster111View(d1Ctx);
                            WindowManager.LayoutParams svLp = new WindowManager.LayoutParams(
                                    mapW, PANEL_HEIGHT, initMapX, baseLoc[1] + PANEL_Y,
                                    WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
                                    baseFlags, PixelFormat.TRANSLUCENT);
                            svLp.gravity = Gravity.TOP | Gravity.LEFT;
                            w.addView(v, svLp);

                            svRef[0] = v;
                            wmRef[0] = w;
                            svLpRef[0] = svLp;
                        } catch (Throwable t) {
                            logFile("winAdd ERR: " + t);
                        }
                        synchronized (readyLock) { readyLock.notifyAll(); }
                    }
                });

                synchronized (readyLock) {
                    while (svRef[0] == null && wmRef[0] == null) readyLock.wait(2000);
                }
                sv = svRef[0];
                wm = wmRef[0];
                if (sv == null || wm == null) throw new RuntimeException("window null");

                Surface surface = sv.waitForSurface(3000);
                if (surface == null) throw new RuntimeException("surface timeout");

                /* Watch cluster page visibility and slide SurfaceView offscreen without destroying Surface */
                final WindowManager wFinal = wm;
                final Cluster111View svFinal = sv;
                final WindowManager.LayoutParams svLpFinal = svLpRef[0];
                mainHandler.post(new Runnable() {
                    boolean lastShown = isNavPageVisible();
                    @Override public void run() {
                        if (!visLoop[0]) return;
                        boolean nowShown = isNavPageVisible();
                        if (nowShown != lastShown) {
                            lastShown = nowShown;
                            if (nowShown && currentContainer != null) {
                                currentContainer.getLocationOnScreen(baseLoc);
                            }
                            svLpFinal.x = nowShown ? (baseLoc[0] + mapX) : -2000;
                            svLpFinal.y = baseLoc[1] + PANEL_Y;
                            try {
                                wFinal.updateViewLayout(svFinal, svLpFinal);
                            } catch (Throwable ignored) {}
                        }
                        mainHandler.postDelayed(this, 100);
                    }
                });

                MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", mapW, PANEL_HEIGHT);
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(spsPps));
                final MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(fmt, surface, null, 0);
                codec.start();
                stream111Active = true;
                logFile("MediaCodec started on Display 1 (" + mapW + "x" + PANEL_HEIGHT + " @ x=" + mapX + ")");

                ByteBuffer[] inBufs = codec.getInputBuffers();
                final Cluster111View vRef = sv;
                final boolean[] decAlive = new boolean[]{true};
                Thread drainThread = new Thread(new Runnable() {
                    @Override public void run() {
                        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                        int outCount = 0;
                        while (decAlive[0] && vRef.isSurfaceValid()) {
                            try {
                                int outIdx = codec.dequeueOutputBuffer(info, 20000);
                                while (outIdx >= 0) {
                                    codec.releaseOutputBuffer(outIdx, true);
                                    outCount++;
                                    if (outCount == 1) {
                                        NowPlayingTracker.setStreamActive(true);
                                        logFile("Display 1 rendered frame #" + outCount);
                                    }
                                    outIdx = codec.dequeueOutputBuffer(info, 0);
                                }
                            } catch (Throwable ignored) {
                                break;
                            }
                        }
                    }
                }, "Cluster111Drain");
                drainThread.start();

                long ptsUs = 0;
                boolean seenIdr = false;
                try {
                    while (sv.isSurfaceValid()) {
                        int len = dis.readInt();
                        int flags = dis.readUnsignedByte();
                        if (len <= 0 || len > 1024 * 1024) break;
                        byte[] data = new byte[len];
                        dis.readFully(data);
                        if (flags == 1) continue;

                        int nalType = (len > 4) ? (data[4] & 0x1f) : 0;
                        if (nalType == 5) {
                            seenIdr = true;
                        } else if (!seenIdr && nalType != 7 && nalType != 8) {
                            continue;
                        }

                        int inIdx = -1;
                        for (int tries = 0; tries < 20 && sv.isSurfaceValid(); tries++) {
                            inIdx = codec.dequeueInputBuffer(25000);
                            if (inIdx >= 0) break;
                        }
                        if (inIdx >= 0) {
                            ByteBuffer buf = inBufs[inIdx];
                            buf.clear();
                            buf.put(data);
                            ptsUs += 16667;
                            int bufFlags = (nalType == 5) ? MediaCodec.BUFFER_FLAG_SYNC_FRAME : 0;
                            codec.queueInputBuffer(inIdx, 0, len, ptsUs, bufFlags);
                        }
                    }
                } finally {
                    decAlive[0] = false;
                    try { drainThread.join(300); } catch (InterruptedException ignored) {}
                    try { codec.stop(); codec.release(); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                logFile("poller: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                stream111Active = false;
                NowPlayingTracker.setStreamActive(false);
                visLoop[0] = false;
                try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
                final WindowManager wRem = wm;
                final Cluster111View svRem = sv;
                if (wRem != null && svRem != null) {
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            try { wRem.removeView(svRem); } catch (Throwable ignored) {}
                        }
                    });
                    logFile("removed Cluster111 SurfaceView -> default Now Playing active");
                }
            }
            try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
        }
    }

    private static int[] readMapRect() {
        int mapX = 0;
        int mapW = PANEL_WIDTH;
        File f = new File("/data/local/tmp/np_style.cfg");
        if (f.exists()) {
            Properties p = new Properties();
            try {
                FileInputStream fis = new FileInputStream(f);
                p.load(fis);
                fis.close();
                mapX = Integer.parseInt(p.getProperty("mapX", "0").trim());
                mapW = Integer.parseInt(p.getProperty("mapWidth", String.valueOf(PANEL_WIDTH)).trim());
            } catch (Throwable ignored) {}
        }
        if (mapX < 0 || mapX >= PANEL_WIDTH) mapX = 0;
        if (mapW <= 0 || mapX + mapW > PANEL_WIDTH) mapW = PANEL_WIDTH - mapX;
        return new int[]{mapX, mapW};
    }

    private static final class Cluster111View extends SurfaceView implements SurfaceHolder.Callback {
        private final Object surfLock = new Object();
        private volatile Surface surf = null;

        Cluster111View(Context uiCtx) {
            super(uiCtx);
            getHolder().addCallback(this);
        }

        Surface waitForSurface(long ms) throws InterruptedException {
            long end = System.currentTimeMillis() + ms;
            synchronized (surfLock) {
                while (surf == null) {
                    long rem = end - System.currentTimeMillis();
                    if (rem <= 0) break;
                    surfLock.wait(rem);
                }
                return surf;
            }
        }

        boolean isSurfaceValid() {
            return surf != null;
        }

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            logFile("surfaceCreated!");
            synchronized (surfLock) {
                surf = holder.getSurface();
                surfLock.notifyAll();
            }
        }

        @Override public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {}

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            logFile("surfaceDestroyed");
            synchronized (surfLock) {
                surf = null;
                surfLock.notifyAll();
            }
        }
    }

    public interface IOverlayRenderer {
        void draw(Canvas canvas, View host, int w, int h);
        boolean isMenuOpen();
        boolean onMenuKey(int key);
    }

    private static final class GradientOverlayView extends View {
        private static final String UI_JAR_PATH = "/data/local/tmp/cluster_ui.jar";
        private static final String UI_CLASS = "dev.autohack.cluster111.OverlayRenderer";
        private final Paint topPaint = new Paint();
        private final Paint botPaint = new Paint();
        private final int fadeH = 26;
        private IOverlayRenderer dynamicRenderer = null;
        private long lastJarMtime = -1L;
        private long lastJarCheckMs = 0L;

        GradientOverlayView(Context ctx) {
            super(ctx);
            maybeReloadRenderer();
        }

        boolean isMenuOpen() {
            IOverlayRenderer r = dynamicRenderer;
            return r != null && r.isMenuOpen();
        }

        boolean dispatchMenuKey(int key) {
            IOverlayRenderer r = dynamicRenderer;
            return r != null && r.onMenuKey(key);
        }

        private void maybeReloadRenderer() {
            long now = SystemClock.uptimeMillis();
            if (now - lastJarCheckMs < 1000L) return;
            lastJarCheckMs = now;
            File jar = new File(UI_JAR_PATH);
            if (!jar.exists()) return;
            long mt = jar.lastModified();
            if (mt == lastJarMtime) return;
            lastJarMtime = mt;
            try {
                Context ctx = appContext != null ? appContext : getContext();
                File optDir = ctx.getDir("cluster_ui_opt", Context.MODE_PRIVATE);
                File[] old = optDir.listFiles();
                if (old != null) {
                    for (File f : old) {
                        f.delete();
                    }
                }
                DexClassLoader dcl = new DexClassLoader(
                        UI_JAR_PATH, optDir.getAbsolutePath(), null, Cluster111Hook.class.getClassLoader());
                Class<?> cls = dcl.loadClass(UI_CLASS);
                Object inst = cls.newInstance();
                if (inst instanceof IOverlayRenderer) {
                    dynamicRenderer = (IOverlayRenderer) inst;
                    logFile("loaded hot UI renderer mtime=" + mt);
                }
            } catch (Throwable t) {
                logFile("hot UI load ERR: " + t);
            }
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            topPaint.setShader(new LinearGradient(0, 0, 0, fadeH, 0xFF000000, 0x00000000, Shader.TileMode.CLAMP));
            botPaint.setShader(new LinearGradient(0, h - fadeH, 0, h, 0x00000000, 0xFF000000, Shader.TileMode.CLAMP));
        }

        private boolean lastLoggedMenu = false;
        private boolean firstDrawLogged = false;

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            maybeReloadRenderer();
            IOverlayRenderer r = dynamicRenderer;
            boolean menu = (r != null && r.isMenuOpen());
            if (!firstDrawLogged || menu != lastLoggedMenu) {
                firstDrawLogged = true;
                lastLoggedMenu = menu;
                logFile("onDraw w=" + w + " h=" + h + " hw=" + canvas.isHardwareAccelerated()
                        + " shown=" + isShown() + " menu=" + menu + " stream=" + stream111Active);
            }
            if (r != null) {
                try {
                    r.draw(canvas, this, w, h);
                    return;
                } catch (Throwable t) {
                    logFile("hot UI draw ERR: " + t);
                }
            }
            canvas.drawRect(0, 0, w, fadeH, topPaint);
            canvas.drawRect(0, h - fadeH, w, h, botPaint);
        }
    }
}
