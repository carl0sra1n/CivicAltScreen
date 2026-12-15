package dev.autohack.cluster111;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Properties;

/**
 * 3-Layer OEM Cluster UI Renderer (Layer 1: Horizontal Contrast Gradient,
 * Layer 2: Frameless Media Overlay) rendered over Layer 0 (100% CarPlay Map).
 * Loaded via DexClassLoader from /data/local/tmp/cluster_ui.jar.
 */
public final class OverlayRenderer implements Cluster111Hook.IOverlayRenderer {

    private static final class StyleConfig {
        private static final String PATH = "/data/local/tmp/np_style.cfg";
        float mediaPct = 0.36f;
        float gradPct = 0.50f;
        float leftMarginPct = 0.055f;
        float artHeightPct = 0.47f;
        long fadeDurationMs = 250L;
        int fadeH = 10;
        int sideFadeW = 26;
        int version = 0;
        private long lastMtime = -1L;
        private long lastCheckMs = 0L;

        void maybeReload() {
            long now = SystemClock.uptimeMillis();
            if (now - lastCheckMs < 1000L) return;
            lastCheckMs = now;
            File f = new File(PATH);
            if (!f.exists()) return;
            long mt = f.lastModified();
            if (mt == lastMtime) return;
            lastMtime = mt;
            Properties p = new Properties();
            try {
                FileInputStream fis = new FileInputStream(f);
                p.load(fis);
                fis.close();
                mediaPct = clamp(parseFloat(p, "mediaPct", mediaPct), 0.22f, 0.42f);
                gradPct = clamp(parseFloat(p, "gradPct", gradPct), mediaPct, 0.60f);
                leftMarginPct = clamp(parseFloat(p, "leftMarginPct", leftMarginPct), 0.02f, 0.14f);
                artHeightPct = clamp(parseFloat(p, "artHeightPct", artHeightPct), 0.25f, 0.50f);
                fadeDurationMs = Math.max(50L, parseLong(p, "fadeDurationMs", fadeDurationMs));
                fadeH = Math.max(0, parseInt(p, "fadeH", fadeH));
                sideFadeW = Math.max(0, parseInt(p, "sideFadeW", sideFadeW));
                version++;
            } catch (Throwable ignored) {}
        }

        private static float clamp(float v, float lo, float hi) { return Math.max(lo, Math.min(hi, v)); }
        private static int parseInt(Properties p, String k, int def) {
            try { return Integer.parseInt(p.getProperty(k, String.valueOf(def)).trim()); }
            catch (Throwable t) { return def; }
        }
        private static long parseLong(Properties p, String k, long def) {
            try { return Long.parseLong(p.getProperty(k, String.valueOf(def)).trim()); }
            catch (Throwable t) { return def; }
        }
        private static float parseFloat(Properties p, String k, float def) {
            try { return Float.parseFloat(p.getProperty(k, String.valueOf(def)).trim()); }
            catch (Throwable t) { return def; }
        }
    }

    private final StyleConfig cfg = new StyleConfig();
    private int appliedCfgVersion = -1;
    private int lastW = -1;
    private int lastH = -1;

    private final Paint topFadePaint = new Paint();
    private final Paint botFadePaint = new Paint();
    private final Paint leftFadePaint = new Paint();
    private final Paint rightFadePaint = new Paint();
    private final Paint contrastGradPaint = new Paint();
    private final Paint textScrimPaint = new Paint();
    private final Paint trackBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint artPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artGlyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint artistPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    private final RectF artRect = new RectF();
    private final RectF badgeRect = new RectF();
    private final RectF barRect = new RectF();
    private final Matrix artMatrix = new Matrix();

    private Bitmap lastArtBmp = null;
    private BitmapShader lastArtShader = null;
    private Bitmap carPlayBadge = null;
    private Bitmap carPlayBadgeScaled = null;
    private int carPlayBadgeScaledPx = 0;
    private boolean carPlayBadgeLoaded = false;
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private NowPlayingTracker.State lastValidMedia = null;

    private boolean targetVisible = false;
    private float currentAlpha = 0f;
    private float startAlpha = 0f;
    private long fadeStartMs = 0L;

    public OverlayRenderer() {
        trackBgPaint.setColor(0x36FFFFFF);
        trackFgPaint.setColor(0xFF00B8FF);
        artPlaceholderPaint.setColor(0xFF101923);
        artGlyphPaint.setColor(0xFF4F7A96);

        titlePaint.setColor(0xFFFFFFFF);
        titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        titlePaint.setShadowLayer(2f, 0f, 1f, 0x88000000);

        artistPaint.setColor(0xFFD4E2EE);
        artistPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        artistPaint.setShadowLayer(2f, 0f, 1f, 0x88000000);

        timePaint.setColor(0xFFD8E5F0);
        timePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        timePaint.setShadowLayer(1.5f, 0f, 1f, 0x88000000);
        if (Build.VERSION.SDK_INT >= 21) {
            try {
                timePaint.setFontFeatureSettings("tnum");
            } catch (Throwable ignored) {}
        }
    }

    private static Typeface createSemiboldTypeface() {
        try {
            Typeface tf = Typeface.create("sans-serif-medium", Typeface.NORMAL);
            if (tf != null) return tf;
        } catch (Throwable ignored) {}
        return Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);
    }

    private void applyConfig(int w, int h) {
        if (w <= 0 || h <= 0) return;
        lastW = w;
        lastH = h;
        appliedCfgVersion = cfg.version;

        if (cfg.fadeH > 0) {
            topFadePaint.setShader(new LinearGradient(0, 0, 0, cfg.fadeH, 0x88000000, 0x00000000, Shader.TileMode.CLAMP));
            botFadePaint.setShader(new LinearGradient(0, h - cfg.fadeH, 0, h, 0x00000000, 0x88000000, Shader.TileMode.CLAMP));
        }
        if (cfg.sideFadeW > 0) {
            leftFadePaint.setShader(new LinearGradient(0, 0, cfg.sideFadeW, 0, 0xCC000000, 0x00000000, Shader.TileMode.CLAMP));
            rightFadePaint.setShader(new LinearGradient(w - cfg.sideFadeW, 0, w, 0, 0x00000000, 0xCC000000, Shader.TileMode.CLAMP));
        }

        // Layer 1: Light ~46% translucent gradient so map color & streets stay clearly visible
        float gradW = w * cfg.gradPct;
        float s1 = Math.min(0.94f, (cfg.mediaPct * 0.90f) / cfg.gradPct);
        float s2 = Math.min(0.96f, cfg.mediaPct / cfg.gradPct);
        float s3 = Math.min(0.98f, (cfg.mediaPct + (cfg.gradPct - cfg.mediaPct) * 0.50f) / cfg.gradPct);
        contrastGradPaint.setShader(new LinearGradient(
                0f, 0f, gradW, 0f,
                new int[]{0x75000000, 0x6B000000, 0x57000000, 0x29000000, 0x00000000},
                new float[]{0f, s1, s2, s3, 1f},
                Shader.TileMode.CLAMP));

        textScrimPaint.setShader(new RadialGradient(
                0f, 0f, 1f, 0x42000000, 0x00000000, Shader.TileMode.CLAMP));

        titlePaint.setTextSize(Math.max(15f, h * 0.095f));
        artistPaint.setTextSize(Math.max(13f, h * 0.079f));
        timePaint.setTextSize(Math.max(11.5f, h * 0.066f));
    }

    @Override
    public void draw(Canvas canvas, View host, int w, int h) {
        cfg.maybeReload();
        if (cfg.version != appliedCfgVersion || w != lastW || h != lastH) {
            applyConfig(w, h);
        }

        // Subtle cluster edge fades (top, bottom, and left/right tachometer separation)
        if (cfg.fadeH > 0) {
            canvas.drawRect(0, 0, w, cfg.fadeH, topFadePaint);
            canvas.drawRect(0, h - cfg.fadeH, w, h, botFadePaint);
        }
        if (cfg.sideFadeW > 0) {
            canvas.drawRect(0, 0, cfg.sideFadeW, h, leftFadePaint);
            canvas.drawRect(w - cfg.sideFadeW, 0, w, h, rightFadePaint);
        }

        NowPlayingTracker.State np = NowPlayingTracker.snapshot();
        boolean hasMedia = np.title != null && !np.title.isEmpty();
        if (hasMedia) {
            lastValidMedia = np;
        }

        long now = SystemClock.uptimeMillis();
        if (hasMedia != targetVisible) {
            targetVisible = hasMedia;
            startAlpha = currentAlpha;
            fadeStartMs = now;
        }

        float desired = targetVisible ? 1f : 0f;
        boolean fading = false;
        if (currentAlpha != desired) {
            float progress = Math.min(1f, (float) (now - fadeStartMs) / cfg.fadeDurationMs);
            currentAlpha = startAlpha + (desired - startAlpha) * progress;
            fading = (progress < 1f);
        }

        if (currentAlpha <= 0.005f || lastValidMedia == null) {
            if (!hasMedia) lastValidMedia = null;
            if (fading) host.postInvalidateDelayed(16L);
            return;
        }

        NowPlayingTracker.State drawState = hasMedia ? np : lastValidMedia;
        int layerAlpha = Math.max(0, Math.min(255, Math.round(currentAlpha * 255f)));

        // Layer 1: Contrast Gradient
        contrastGradPaint.setAlpha(layerAlpha);
        canvas.drawRect(0f, 0f, w * cfg.gradPct, h, contrastGradPaint);

        // Layer 2: Frameless Media Overlay (left 28-33% of viewport)
        float mediaLeft = w * cfg.leftMarginPct;
        float mediaRight = w * cfg.mediaPct;
        float mediaW = Math.max(80f, mediaRight - mediaLeft);

        int artSize = Math.round(h * cfg.artHeightPct);
        float barH = 2.25f;
        float gapArtBar = Math.max(6f, h * 0.036f);
        float gapBarTime = 2f;
        float gapTimeTitle = 5f;
        float gapTitleArtist = 4f;

        Paint.FontMetrics timeFm = timePaint.getFontMetrics();
        Paint.FontMetrics titleFm = titlePaint.getFontMetrics();
        Paint.FontMetrics artistFm = artistPaint.getFontMetrics();
        float timeH = -timeFm.ascent + timeFm.descent;
        float titleH = -titleFm.ascent + titleFm.descent;
        float artistH = -artistFm.ascent + artistFm.descent;
        boolean hasArtist = drawState.artist != null && !drawState.artist.trim().isEmpty();

        float totalGroupH = artSize + gapArtBar + barH + gapBarTime + timeH + gapTimeTitle + titleH
                + (hasArtist ? (gapTitleArtist + artistH) : 0f);
        float ax = mediaLeft + (mediaW - artSize) * 0.5f;
        float ay = Math.max(4f, (h - totalGroupH) * 0.5f);

        drawArtwork(canvas, ax, ay, artSize, drawState.artwork, layerAlpha);
        if (drawState.isCarPlay) {
            drawCarPlayBadge(canvas, ax, ay, artSize, layerAlpha);
        }

        float barY = ay + artSize + gapArtBar;
        textScrimPaint.setAlpha(layerAlpha);
        float scrimCx = mediaLeft + mediaW * 0.45f;
        float scrimCy = barY + (h - barY) * 0.52f;
        float scrimRx = Math.max(80f, mediaW * 0.95f);
        float scrimRy = Math.max(36f, (h - barY) * 0.72f);
        artMatrix.reset();
        artMatrix.setScale(scrimRx, scrimRy);
        artMatrix.postTranslate(scrimCx, scrimCy);
        if (textScrimPaint.getShader() != null) {
            textScrimPaint.getShader().setLocalMatrix(artMatrix);
        }
        canvas.drawOval(new RectF(scrimCx - scrimRx, scrimCy - scrimRy, scrimCx + scrimRx, scrimCy + scrimRy),
                textScrimPaint);
        drawProgressBar(canvas, mediaLeft, mediaRight, barY, barH, drawState, layerAlpha);

        timePaint.setAlpha(layerAlpha);
        String posStr = formatTime(drawState.positionSec);
        String durStr = formatTime(drawState.durationSec);
        float timeY = barY + barH + gapBarTime - timeFm.ascent;
        if (!posStr.isEmpty()) {
            canvas.drawText(posStr, mediaLeft, timeY, timePaint);
        }
        if (!durStr.isEmpty()) {
            canvas.drawText(durStr, mediaRight - timePaint.measureText(durStr), timeY, timePaint);
        }

        titlePaint.setAlpha(layerAlpha);
        float titleY = timeY + timeFm.descent + gapTimeTitle - titleFm.ascent;
        String cleanTitle = drawState.title.trim();
        CharSequence titleEll = TextUtils.ellipsize(
                cleanTitle, titlePaint, mediaW, TextUtils.TruncateAt.END);
        float titleW = titlePaint.measureText(titleEll, 0, titleEll.length());
        canvas.drawText(titleEll, 0, titleEll.length(), mediaLeft + (mediaW - titleW) * 0.5f, titleY, titlePaint);

        if (hasArtist) {
            artistPaint.setAlpha(layerAlpha);
            float artistY = titleY + titleFm.descent + gapTitleArtist - artistFm.ascent;
            CharSequence artistEll = TextUtils.ellipsize(
                    drawState.artist.trim(), artistPaint, mediaW, TextUtils.TruncateAt.END);
            float artistW = artistPaint.measureText(artistEll, 0, artistEll.length());
            canvas.drawText(artistEll, 0, artistEll.length(), mediaLeft + (mediaW - artistW) * 0.5f, artistY, artistPaint);
        }

        if (fading) {
            host.postInvalidateDelayed(16L);
        }
    }

    private void drawArtwork(Canvas canvas, float ax, float ay, int size, Bitmap bmp, int alpha) {
        artRect.set(ax, ay, ax + size, ay + size);
        if (bmp != null && !bmp.isRecycled()) {
            if (bmp != lastArtBmp) {
                lastArtBmp = bmp;
                lastArtShader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            }
            float bw = bmp.getWidth();
            float bh = bmp.getHeight();
            float scale = Math.max((float) size / bw, (float) size / bh);
            float dx = ax + (size - bw * scale) * 0.5f;
            float dy = ay + (size - bh * scale) * 0.5f;
            artMatrix.reset();
            artMatrix.setScale(scale, scale);
            artMatrix.postTranslate(dx, dy);
            lastArtShader.setLocalMatrix(artMatrix);
            artPaint.setShader(lastArtShader);
            artPaint.setAlpha(alpha);
            canvas.drawRoundRect(artRect, 6f, 6f, artPaint);
        } else {
            artPlaceholderPaint.setAlpha(alpha);
            artGlyphPaint.setAlpha(alpha);
            canvas.drawRoundRect(artRect, 6f, 6f, artPlaceholderPaint);
            float cx = ax + size * 0.5f;
            float cy = ay + size * 0.5f;
            canvas.drawRoundRect(new RectF(cx - 10f, cy - 3f, cx - 6f, cy + 9f), 1.5f, 1.5f, artGlyphPaint);
            canvas.drawRoundRect(new RectF(cx - 2f, cy - 10f, cx + 2f, cy + 9f), 1.5f, 1.5f, artGlyphPaint);
            canvas.drawRoundRect(new RectF(cx + 6f, cy - 6f, cx + 10f, cy + 9f), 1.5f, 1.5f, artGlyphPaint);
        }
    }

    private void drawCarPlayBadge(Canvas canvas, float ax, float ay, int artSize, int alpha) {
        if (!carPlayBadgeLoaded) {
            carPlayBadgeLoaded = true;
            carPlayBadge = loadCarPlayBadge();
        }
        if (carPlayBadge == null || carPlayBadge.isRecycled()) return;
        float badgeSize = artSize * 0.27f;
        int targetPx = Math.max(16, Math.round(badgeSize));
        if (carPlayBadgeScaled == null || carPlayBadgeScaledPx != targetPx) {
            carPlayBadgeScaled = downscaleSmooth(carPlayBadge, targetPx);
            carPlayBadgeScaledPx = targetPx;
        }
        float bx = ax + artSize - badgeSize * 0.78f;
        float by = ay + artSize - badgeSize * 0.78f - 3f;
        badgeRect.set(bx, by, bx + badgeSize, by + badgeSize);
        badgePaint.setAlpha(alpha);
        canvas.drawBitmap(carPlayBadgeScaled != null ? carPlayBadgeScaled : carPlayBadge,
                null, badgeRect, badgePaint);
    }

    private static Bitmap downscaleSmooth(Bitmap src, int targetPx) {
        Bitmap cur = src;
        while (cur.getWidth() / 2 >= targetPx && cur.getHeight() / 2 >= targetPx) {
            int nw = Math.max(targetPx, cur.getWidth() / 2);
            int nh = Math.max(targetPx, cur.getHeight() / 2);
            Bitmap next = Bitmap.createScaledBitmap(cur, nw, nh, true);
            if (cur != src) cur.recycle();
            cur = next;
        }
        if (cur.getWidth() != targetPx || cur.getHeight() != targetPx) {
            Bitmap fin = Bitmap.createScaledBitmap(cur, targetPx, targetPx, true);
            if (cur != src) cur.recycle();
            cur = fin;
        }
        return cur;
    }

    private static Bitmap loadCarPlayBadge() {
        try {
            InputStream is = OverlayRenderer.class.getResourceAsStream("/carplay_logo.png");
            if (is != null) {
                Bitmap b = BitmapFactory.decodeStream(is);
                is.close();
                if (b != null) return b;
            }
        } catch (Throwable ignored) {}
        try {
            File f = new File("/data/local/tmp/carplay_logo.png");
            if (f.exists()) {
                return BitmapFactory.decodeFile(f.getAbsolutePath());
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void drawProgressBar(Canvas canvas, float left, float right, float y, float h,
            NowPlayingTracker.State np, int alpha) {
        barRect.set(left, y, right, y + h);
        trackBgPaint.setAlpha(Math.round(alpha * 0.21f));
        canvas.drawRoundRect(barRect, h * 0.5f, h * 0.5f, trackBgPaint);
        float frac = (np.durationSec > 0)
                ? Math.max(0f, Math.min(1f, (float) np.positionSec / np.durationSec))
                : (np.playing ? 0.35f : 0f);
        if (frac > 0f) {
            barRect.right = left + (right - left) * frac;
            trackFgPaint.setAlpha(alpha);
            canvas.drawRoundRect(barRect, h * 0.5f, h * 0.5f, trackFgPaint);
        }
    }

    private static String formatTime(int sec) {
        if (sec < 0) return "";
        return String.format("%d:%02d", sec / 60, sec % 60);
    }
}
