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
import android.os.Looper;
import android.view.Display;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.AbsoluteLayout;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

@SuppressWarnings("deprecation")
public final class Cluster111Hook implements IXposedHookZygoteInit {
    private static final String DISPLAY_PACKAGE = "com.mitsubishielectric.ada.app.externaldisplay";
    private static final String SCREEN_CONTROLLER =
            DISPLAY_PACKAGE + ".contents.turnbyturn.ContentsTurnByTurnBase$MainScreenControl";
    private static final int COMPASS_SCREEN = 0x3c;
    private static final int TURN_BY_TURN_SCREEN = 0x3d;
    private static final int PANEL_WIDTH = 584;
    private static final int PANEL_HEIGHT = 192;
    private static final int PANEL_Y = 20;
    private static final String PANEL_TAG = "dev.autohack.cluster111.panel";

    private boolean registered = false;
    private static volatile AbsoluteLayout currentContainer = null;
    private static volatile Context appContext = null;
    private static volatile boolean pollerStarted = false;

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
                if (DISPLAY_PACKAGE.equals(context.getPackageName())) {
                    registerHook(context, context.getClassLoader());
                }
            }
        });
    }

    private synchronized void registerHook(final Context context, ClassLoader loader) {
        if (registered) return;
        appContext = context;
        logFile("externaldisplay attached");
        try {
            Class<?> controller = loader.loadClass(SCREEN_CONTROLLER);
            Method showScreen = controller.getDeclaredMethod("showMainScreenCommon", int.class);
            final Method getView = controller.getDeclaredMethod("getMainScreenView", int.class);
            getView.setAccessible(true);
            XposedBridge.hookMethod(showScreen, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam hook) throws Throwable {
                    if (hook.hasThrowable()) return;
                    int screenId = (Integer) hook.args[0];
                    if (screenId != COMPASS_SCREEN && screenId != TURN_BY_TURN_SCREEN) return;
                    Object res = getView.invoke(hook.thisObject, screenId);
                    if (res instanceof AbsoluteLayout) {
                        currentContainer = (AbsoluteLayout) res;
                        ensurePoller();
                    }
                }
            });
            registered = true;
            logFile("hooked MainScreenControl");
        } catch (Throwable t) {
            logFile("hook ERR: " + t);
        }
    }

    private static synchronized void ensurePoller() {
        if (pollerStarted) return;
        pollerStarted = true;
        new Thread(new Runnable() {
            @Override public void run() { pollerLoop(); }
        }, "Cluster111Poller").start();
    }

    private static void pollerLoop() {
        for (;;) {
            AbsoluteLayout container = currentContainer;
            if (container == null) {
                try { Thread.sleep(1000); } catch (InterruptedException ignored) { break; }
                continue;
            }
            LocalSocket sock = null;
            Cluster111View view = null;
            GradientOverlayView gradView = null;
            WindowManager gradWm = null;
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

                /* Mount SurfaceView + top/bottom gradient overlay on Display 1 */
                final Cluster111View[] holderRef = new Cluster111View[1];
                final GradientOverlayView[] gradRef = new GradientOverlayView[1];
                final WindowManager[] wmRef = new WindowManager[1];
                final AbsoluteLayout target = currentContainer;
                if (target == null) throw new RuntimeException("no container");
                final Object readyLock = new Object();
                target.post(new Runnable() {
                    @Override public void run() {
                        View old = target.findViewWithTag(PANEL_TAG);
                        if (old != null) target.removeView(old);
                        Cluster111View sv = new Cluster111View(target.getContext());
                        sv.setTag(PANEL_TAG);
                        target.addView(sv, new AbsoluteLayout.LayoutParams(PANEL_WIDTH, PANEL_HEIGHT, 0, PANEL_Y));
                        try {
                            int[] loc = new int[2];
                            target.getLocationOnScreen(loc);
                            DisplayManager dm = (DisplayManager) target.getContext().getSystemService(Context.DISPLAY_SERVICE);
                            Display d1 = dm.getDisplay(1);
                            Context d1Ctx = (d1 != null) ? target.getContext().createDisplayContext(d1) : target.getContext();
                            WindowManager wm = (WindowManager) d1Ctx.getSystemService(Context.WINDOW_SERVICE);
                            GradientOverlayView gv = new GradientOverlayView(d1Ctx);
                            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                                    PANEL_WIDTH, PANEL_HEIGHT,
                                    loc[0], loc[1] + PANEL_Y,
                                    WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
                                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                                    PixelFormat.TRANSLUCENT);
                            lp.gravity = Gravity.TOP | Gravity.LEFT;
                            wm.addView(gv, lp);
                            gradRef[0] = gv;
                            wmRef[0] = wm;
                        } catch (Throwable t) {
                            logFile("gradOverlay ERR: " + t);
                        }
                        synchronized (readyLock) {
                            holderRef[0] = sv;
                            readyLock.notifyAll();
                        }
                    }
                });

                synchronized (readyLock) {
                    while (holderRef[0] == null) readyLock.wait(2000);
                }
                view = holderRef[0];
                gradView = gradRef[0];
                gradWm = wmRef[0];
                if (view == null) throw new RuntimeException("view null");

                Surface surface = view.waitForSurface(3000);
                if (surface == null) throw new RuntimeException("surface timeout");

                MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", 584, 192);
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(spsPps));
                MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(fmt, surface, null, 0);
                codec.start();
                logFile("MediaCodec started on Display 1 (584x216)");

                ByteBuffer[] inBufs = codec.getInputBuffers();
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long ptsUs = 0;
                int outCount = 0;

                try {
                    while (view.isSurfaceValid()) {
                        int len = dis.readInt();
                        int flags = dis.readUnsignedByte();
                        if (len <= 0 || len > 1024 * 1024) break;
                        byte[] data = new byte[len];
                        dis.readFully(data);
                        if (flags == 1) continue;

                        int inIdx = codec.dequeueInputBuffer(10000);
                        if (inIdx >= 0) {
                            ByteBuffer buf = inBufs[inIdx];
                            buf.clear();
                            buf.put(data);
                            ptsUs += 33333;
                            codec.queueInputBuffer(inIdx, 0, len, ptsUs, 0);
                        }
                        int outIdx = codec.dequeueOutputBuffer(info, 0);
                        while (outIdx >= 0) {
                            codec.releaseOutputBuffer(outIdx, true);
                            outCount++;
                            if (outCount == 1 || outCount % 60 == 0) {
                                logFile("Display 1 rendered frame #" + outCount);
                            }
                            outIdx = codec.dequeueOutputBuffer(info, 0);
                        }
                    }
                } finally {
                    try { codec.stop(); codec.release(); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                logFile("poller: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
                final AbsoluteLayout target = currentContainer;
                final Cluster111View toRemove = view;
                final GradientOverlayView gRemove = gradView;
                final WindowManager gWm = gradWm;
                if (target != null && (toRemove != null || gRemove != null)) {
                    target.post(new Runnable() {
                        @Override public void run() {
                            if (toRemove != null) target.removeView(toRemove);
                            if (gRemove != null && gWm != null) {
                                try { gWm.removeView(gRemove); } catch (Throwable ignored) {}
                            }
                        }
                    });
                    logFile("removed Cluster111View -> OEM restored");
                }
            }
            try { Thread.sleep(1000); } catch (InterruptedException ignored) { break; }
        }
    }

    private static final class Cluster111View extends SurfaceView implements SurfaceHolder.Callback {
        private final Object surfLock = new Object();
        private volatile Surface surf = null;

        Cluster111View(Context uiCtx) {
            super(uiCtx);
            setZOrderOnTop(true);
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

    private static final class GradientOverlayView extends View {
        private final Paint topPaint = new Paint();
        private final Paint botPaint = new Paint();
        private final int fadeH = 26;

        GradientOverlayView(Context ctx) {
            super(ctx);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            topPaint.setShader(new LinearGradient(0, 0, 0, fadeH, 0xFF000000, 0x00000000, Shader.TileMode.CLAMP));
            botPaint.setShader(new LinearGradient(0, h - fadeH, 0, h, 0x00000000, 0xFF000000, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            canvas.drawRect(0, 0, w, fadeH, topPaint);
            canvas.drawRect(0, h - fadeH, w, h, botPaint);
        }
    }
}
