package dev.autohack.cluster111;

import android.app.Application;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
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
    private static final String AV_PACKAGE = "com.mitsubishielectric.ada.appservice.avapservice";
    private static final String SCREEN_CONTROLLER =
            DISPLAY_PACKAGE + ".contents.turnbyturn.ContentsTurnByTurnBase$MainScreenControl";
    private static final int COMPASS_SCREEN = 0x3c;
    private static final int TURN_BY_TURN_SCREEN = 0x3d;
    private static final int PANEL_WIDTH = 584;
    private static final int PANEL_HEIGHT = 192;
    private static final int PANEL_Y = 20;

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
        final Handler mainHandler = new Handler(Looper.getMainLooper());
        for (;;) {
            AbsoluteLayout container = currentContainer;
            if (container == null) {
                try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
                continue;
            }
            LocalSocket sock = null;
            Cluster111View sv = null;
            GradientOverlayView gv = null;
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
                final AbsoluteLayout target = currentContainer;
                if (target == null) throw new RuntimeException("no container");
                final Cluster111View[] svRef = new Cluster111View[1];
                final GradientOverlayView[] gvRef = new GradientOverlayView[1];
                final WindowManager[] wmRef = new WindowManager[1];
                final WindowManager.LayoutParams[] svLpRef = new WindowManager.LayoutParams[1];
                final WindowManager.LayoutParams[] gvLpRef = new WindowManager.LayoutParams[1];
                final int[] baseLoc = new int[2];
                final Object readyLock = new Object();

                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        try {
                            target.getLocationOnScreen(baseLoc);
                            DisplayManager dm = (DisplayManager) target.getContext().getSystemService(Context.DISPLAY_SERVICE);
                            Display d1 = dm.getDisplay(1);
                            Context d1Ctx = (d1 != null) ? target.getContext().createDisplayContext(d1) : target.getContext();
                            WindowManager w = (WindowManager) d1Ctx.getSystemService(Context.WINDOW_SERVICE);

                            boolean shown = target.isShown();
                            int initX = shown ? baseLoc[0] : -2000;
                            int baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;

                            Cluster111View v = new Cluster111View(d1Ctx);
                            WindowManager.LayoutParams svLp = new WindowManager.LayoutParams(
                                    PANEL_WIDTH, PANEL_HEIGHT, initX, baseLoc[1] + PANEL_Y,
                                    WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
                                    baseFlags, PixelFormat.TRANSLUCENT);
                            svLp.gravity = Gravity.TOP | Gravity.LEFT;
                            w.addView(v, svLp);

                            GradientOverlayView g = new GradientOverlayView(d1Ctx);
                            NowPlayingTracker.setOverlayView(g);
                            WindowManager.LayoutParams gvLp = new WindowManager.LayoutParams(
                                    PANEL_WIDTH, PANEL_HEIGHT, initX, baseLoc[1] + PANEL_Y,
                                    WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY,
                                    baseFlags, PixelFormat.TRANSLUCENT);
                            gvLp.gravity = Gravity.TOP | Gravity.LEFT;
                            w.addView(g, gvLp);

                            svRef[0] = v;
                            gvRef[0] = g;
                            wmRef[0] = w;
                            svLpRef[0] = svLp;
                            gvLpRef[0] = gvLp;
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
                gv = gvRef[0];
                wm = wmRef[0];
                if (sv == null || wm == null) throw new RuntimeException("window null");

                Surface surface = sv.waitForSurface(3000);
                if (surface == null) throw new RuntimeException("surface timeout");

                /* Watch cluster page visibility and slide windows offscreen without destroying Surface */
                final WindowManager wFinal = wm;
                final Cluster111View svFinal = sv;
                final GradientOverlayView gvFinal = gv;
                final WindowManager.LayoutParams svLpFinal = svLpRef[0];
                final WindowManager.LayoutParams gvLpFinal = gvLpRef[0];
                mainHandler.post(new Runnable() {
                    boolean lastShown = target.isShown();
                    @Override public void run() {
                        if (!visLoop[0]) return;
                        AbsoluteLayout c = currentContainer;
                        boolean nowShown = (c != null && c.isShown());
                        if (nowShown != lastShown) {
                            lastShown = nowShown;
                            int nx = nowShown ? baseLoc[0] : -2000;
                            svLpFinal.x = nx;
                            gvLpFinal.x = nx;
                            try {
                                wFinal.updateViewLayout(svFinal, svLpFinal);
                                wFinal.updateViewLayout(gvFinal, gvLpFinal);
                            } catch (Throwable ignored) {}
                        }
                        mainHandler.postDelayed(this, 100);
                    }
                });

                MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", PANEL_WIDTH, PANEL_HEIGHT);
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(spsPps));
                final MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
                codec.configure(fmt, surface, null, 0);
                codec.start();
                logFile("MediaCodec started on Display 1 (584x192)");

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
                                    if (outCount == 1 || outCount % 60 == 0) {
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
                try {
                    while (sv.isSurfaceValid()) {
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
                    }
                } finally {
                    decAlive[0] = false;
                    try { drainThread.join(300); } catch (InterruptedException ignored) {}
                    try { codec.stop(); codec.release(); } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                logFile("poller: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                visLoop[0] = false;
                NowPlayingTracker.setOverlayView(null);
                try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
                final WindowManager wRem = wm;
                final Cluster111View svRem = sv;
                final GradientOverlayView gvRem = gv;
                if (wRem != null && (svRem != null || gvRem != null)) {
                    mainHandler.post(new Runnable() {
                        @Override public void run() {
                            if (gvRem != null) try { wRem.removeView(gvRem); } catch (Throwable ignored) {}
                            if (svRem != null) try { wRem.removeView(svRem); } catch (Throwable ignored) {}
                        }
                    });
                    logFile("removed Cluster111 windows -> OEM restored");
                }
            }
            try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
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
        private static final int MARGIN_X = 52;
        private static final int ART_SIZE = 60;
        private final Paint topPaint = new Paint();
        private final Paint botPaint = new Paint();
        private final Paint botMediaPaint = new Paint();
        private final Paint trackBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint artBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint artPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint artistPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF artRect = new RectF();
        private final Matrix artMatrix = new Matrix();
        private final int fadeH = 26;
        private final int fadeMediaH = 76;
        private Bitmap lastArtBmp = null;
        private BitmapShader lastArtShader = null;
        private String lastArtistText = "";
        private long artistAnimStartMs = 0L;

        GradientOverlayView(Context ctx) {
            super(ctx);
            trackBgPaint.setColor(0xFF1C2D3C);
            trackBgPaint.setStrokeWidth(2f);
            trackFgPaint.setColor(0xFF00B8FF);
            trackFgPaint.setStrokeWidth(2f);

            artBorderPaint.setStyle(Paint.Style.STROKE);
            artBorderPaint.setStrokeWidth(1f);
            artBorderPaint.setColor(0xFF235F82);

            artPlaceholderPaint.setColor(0xFF0B1622);

            titlePaint.setColor(0xFFF4F8FC);
            titlePaint.setTextSize(18.5f);
            titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

            artistPaint.setColor(0xFF8CA8BE);
            artistPaint.setTextSize(14.5f);
            artistPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));

            timePaint.setColor(0xFF8CA8BE);
            timePaint.setTextSize(13.5f);
            timePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            topPaint.setShader(new LinearGradient(0, 0, 0, fadeH, 0xFF000000, 0x00000000, Shader.TileMode.CLAMP));
            botPaint.setShader(new LinearGradient(0, h - fadeH, 0, h, 0x00000000, 0xFF000000, Shader.TileMode.CLAMP));
            botMediaPaint.setShader(new LinearGradient(0, h - fadeMediaH - 18, 0, h - 22,
                    0x00000000, 0xF2000000, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            canvas.drawRect(0, 0, w, fadeH, topPaint);

            NowPlayingTracker.State np = NowPlayingTracker.snapshot();
            if (np.title == null || np.title.isEmpty()) {
                canvas.drawRect(0, h - fadeH, w, h, botPaint);
                return;
            }

            canvas.drawRect(0, h - fadeMediaH - 18, w, h, botMediaPaint);

            int ax = MARGIN_X;
            int ay = h - ART_SIZE - 3;
            artRect.set(ax, ay, ax + ART_SIZE, ay + ART_SIZE);

            if (np.artwork != null && !np.artwork.isRecycled()) {
                if (np.artwork != lastArtBmp) {
                    lastArtBmp = np.artwork;
                    lastArtShader = new BitmapShader(np.artwork, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                }
                artMatrix.reset();
                float sx = (float) ART_SIZE / np.artwork.getWidth();
                float sy = (float) ART_SIZE / np.artwork.getHeight();
                artMatrix.setScale(sx, sy);
                artMatrix.postTranslate(ax, ay);
                lastArtShader.setLocalMatrix(artMatrix);
                artPaint.setShader(lastArtShader);
                canvas.drawRoundRect(artRect, 6f, 6f, artPaint);
            } else {
                canvas.drawRoundRect(artRect, 6f, 6f, artPlaceholderPaint);
            }
            canvas.drawRoundRect(artRect, 6f, 6f, artBorderPaint);

            float tx = ax + ART_SIZE + 14;
            float rightEdge = w - MARGIN_X;
            float barY = ay + 5f;
            canvas.drawLine(tx, barY, rightEdge, barY, trackBgPaint);
            float frac = (np.durationSec > 0)
                    ? Math.max(0f, Math.min(1f, (float) np.positionSec / np.durationSec))
                    : (np.playing ? 0.35f : 0f);
            if (frac > 0f) {
                canvas.drawLine(tx, barY, tx + (rightEdge - tx) * frac, barY, trackFgPaint);
            }

            float availW = Math.max(40f, rightEdge - tx);
            CharSequence titleEll = TextUtils.ellipsize(np.title, titlePaint, availW, TextUtils.TruncateAt.END);
            canvas.drawText(titleEll, 0, titleEll.length(), tx, ay + 30f, titlePaint);

            String timeStr = formatTime(np.positionSec, np.durationSec);
            float timeW = timeStr.isEmpty() ? 0f : timePaint.measureText(timeStr) + 10f;
            if (!timeStr.isEmpty()) {
                canvas.drawText(timeStr, rightEdge - timePaint.measureText(timeStr), ay + 53f, timePaint);
            }
            if (np.artist != null && !np.artist.isEmpty()) {
                float availArtistW = Math.max(30f, availW - timeW);
                float artistW = artistPaint.measureText(np.artist);
                if (artistW <= availArtistW) {
                    canvas.drawText(np.artist, tx, ay + 53f, artistPaint);
                } else {
                    if (!np.artist.equals(lastArtistText)) {
                        lastArtistText = np.artist;
                        artistAnimStartMs = SystemClock.uptimeMillis();
                    }
                    float overflow = artistW - availArtistW;
                    long pauseMs = 1400L;
                    long scrollMs = (long) Math.max(1200f, (overflow / 28f) * 1000f);
                    long halfCycle = pauseMs + scrollMs;
                    long elapsed = (SystemClock.uptimeMillis() - artistAnimStartMs) % (halfCycle * 2L);
                    float t;
                    if (elapsed < pauseMs) {
                        t = 0f;
                    } else if (elapsed < halfCycle) {
                        float u = (float) (elapsed - pauseMs) / scrollMs;
                        t = 0.5f - 0.5f * (float) Math.cos(Math.PI * u);
                    } else if (elapsed < halfCycle + pauseMs) {
                        t = 1f;
                    } else {
                        float u = (float) (elapsed - halfCycle - pauseMs) / scrollMs;
                        t = 0.5f + 0.5f * (float) Math.cos(Math.PI * u);
                    }
                    float offsetX = overflow * t;
                    canvas.save();
                    canvas.clipRect(tx, ay + 35f, tx + availArtistW, ay + 62f);
                    canvas.drawText(np.artist, tx - offsetX, ay + 53f, artistPaint);
                    canvas.restore();
                    postInvalidateDelayed(33L);
                }
            }
        }

        private static String formatTime(int pos, int dur) {
            if (dur <= 0 && pos <= 0) return "";
            if (dur > 0) {
                return String.format("%d:%02d / %d:%02d", pos / 60, pos % 60, dur / 60, dur % 60);
            }
            return String.format("%d:%02d", pos / 60, pos % 60);
        }
    }
}
