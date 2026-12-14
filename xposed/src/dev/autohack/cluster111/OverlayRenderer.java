package dev.autohack.cluster111;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import java.io.File;
import java.io.FileInputStream;
import java.util.Properties;

/**
 * Hot-reloadable UI renderer loaded from /data/local/tmp/cluster_ui.jar via DexClassLoader.
 */
public final class OverlayRenderer implements Cluster111Hook.IOverlayRenderer {
    private static final int MARGIN_X = 52;
    private static final int FADE_MEDIA_H = 76;

    private static final class StyleConfig {
        private static final String PATH = "/data/local/tmp/np_style.cfg";
        boolean vertical = true;
        int leftPanelW = 196;
        int artSize = 82;
        int artY = 22;
        int scrimAlpha = 80;
        float titleSize = 16.5f;
        float artistSize = 13.5f;
        float timeSize = 11.5f;
        int shadowAlpha = 221;
        int fadeH = 26;
        boolean centerVertical = true;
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
                vertical = !"horizontal".equalsIgnoreCase(p.getProperty("mode", "vertical").trim());
                leftPanelW = parseInt(p, "leftPanelW", leftPanelW);
                artSize = parseInt(p, "artSize", artSize);
                artY = parseInt(p, "artY", artY);
                scrimAlpha = Math.max(0, Math.min(255, parseInt(p, "scrimAlpha", scrimAlpha)));
                titleSize = parseFloat(p, "titleSize", titleSize);
                artistSize = parseFloat(p, "artistSize", artistSize);
                timeSize = parseFloat(p, "timeSize", timeSize);
                shadowAlpha = Math.max(0, Math.min(255, parseInt(p, "shadowAlpha", shadowAlpha)));
                fadeH = parseInt(p, "fadeH", fadeH);
                centerVertical = !"false".equalsIgnoreCase(p.getProperty("centerVertical", "true").trim());
                version++;
            } catch (Throwable ignored) {}
        }

        private static int parseInt(Properties p, String k, int def) {
            try { return Integer.parseInt(p.getProperty(k, String.valueOf(def)).trim()); }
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
    private final Paint topPaint = new Paint();
    private final Paint botPaint = new Paint();
    private final Paint botMediaPaint = new Paint();
    private final Paint leftMediaPaint = new Paint();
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
    private Bitmap lastArtBmp = null;
    private BitmapShader lastArtShader = null;
    private String lastTitleText = "";
    private long titleAnimStartMs = 0L;
    private String lastArtistText = "";
    private long artistAnimStartMs = 0L;

    public OverlayRenderer() {
        trackBgPaint.setColor(0xFF1C2D3C);
        trackBgPaint.setStrokeWidth(2f);
        trackFgPaint.setColor(0xFF00B8FF);
        trackFgPaint.setStrokeWidth(2f);

        artBorderPaint.setStyle(Paint.Style.STROKE);
        artBorderPaint.setStrokeWidth(1f);
        artBorderPaint.setColor(0xFF235F82);
        artPlaceholderPaint.setColor(0xFF0B1622);

        titlePaint.setColor(0xFFF4F8FC);
        titlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        artistPaint.setColor(0xFF8CA8BE);
        artistPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
        timePaint.setColor(0xFF8CA8BE);
        timePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
    }

    private void applyConfig(int w, int h) {
        if (w <= 0 || h <= 0) return;
        lastW = w;
        lastH = h;
        appliedCfgVersion = cfg.version;
        topPaint.setShader(new LinearGradient(0, 0, 0, cfg.fadeH, 0xFF000000, 0x00000000, Shader.TileMode.CLAMP));
        botPaint.setShader(new LinearGradient(0, h - cfg.fadeH, 0, h, 0x00000000, 0xFF000000, Shader.TileMode.CLAMP));
        botMediaPaint.setShader(new LinearGradient(0, h - FADE_MEDIA_H - 18, 0, h - 22,
                0x00000000, (cfg.scrimAlpha << 24), Shader.TileMode.CLAMP));
        leftMediaPaint.setShader(new LinearGradient(cfg.leftPanelW - 24, 0, cfg.leftPanelW + 28, 0,
                (cfg.scrimAlpha << 24), 0x00000000, Shader.TileMode.CLAMP));

        int sh = (cfg.shadowAlpha << 24);
        titlePaint.setTextSize(cfg.titleSize);
        titlePaint.setShadowLayer(3f, 0f, 1f, sh);
        artistPaint.setTextSize(cfg.artistSize);
        artistPaint.setShadowLayer(3f, 0f, 1f, sh);
        timePaint.setTextSize(cfg.timeSize);
        timePaint.setShadowLayer(3f, 0f, 1f, sh);
    }

    @Override
    public void draw(Canvas canvas, View host, int w, int h) {
        cfg.maybeReload();
        if (cfg.version != appliedCfgVersion || w != lastW || h != lastH) {
            applyConfig(w, h);
        }
        canvas.drawRect(0, 0, w, cfg.fadeH, topPaint);

        NowPlayingTracker.State np = NowPlayingTracker.snapshot();
        if (np.title == null || np.title.isEmpty()) {
            canvas.drawRect(0, h - cfg.fadeH, w, h, botPaint);
            return;
        }

        if (cfg.vertical) {
            drawVerticalLeft(canvas, host, w, h, np);
            return;
        }

        canvas.drawRect(0, h - FADE_MEDIA_H - 18, w, h, botMediaPaint);

        int hArt = Math.min(68, cfg.artSize);
        int ax = MARGIN_X;
        int ay = h - hArt - 3;
        drawArtwork(canvas, ax, ay, hArt, np.artwork);

        float tx = ax + hArt + 14;
        float rightEdge = w - MARGIN_X;
        float barY = ay + 5f;
        drawProgressBar(canvas, tx, rightEdge, barY, np);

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
            if (drawMarqueeText(canvas, np.artist, artistPaint, tx, ay + 53f, availArtistW, false, false)) {
                host.postInvalidateDelayed(33L);
            }
        }
    }

    private void drawVerticalLeft(Canvas canvas, View host, int w, int h, NowPlayingTracker.State np) {
        canvas.drawRect(0, h - cfg.fadeH, w, h, botPaint);
        if (cfg.scrimAlpha > 0) {
            canvas.drawRect(0, 0, cfg.leftPanelW + 28, h, leftMediaPaint);
        }

        int colLeft = 46;
        int colW = cfg.leftPanelW - colLeft - 8;
        int ax = colLeft + (colW - cfg.artSize) / 2;
        int ay = cfg.artY;
        drawArtwork(canvas, ax, ay, cfg.artSize, np.artwork);

        float barY = ay + cfg.artSize + 9f;
        float barLeft = colLeft + 4f;
        float barRight = colLeft + colW - 4f;
        drawProgressBar(canvas, barLeft, barRight, barY, np);

        boolean animating = false;
        float textW = barRight - barLeft;

        if (drawMarqueeText(canvas, np.title, titlePaint, barLeft, barY + 21f, textW, true, cfg.centerVertical)) {
            animating = true;
        }
        if (np.artist != null && !np.artist.isEmpty()) {
            if (drawMarqueeText(canvas, np.artist, artistPaint, barLeft, barY + 39f, textW, false, cfg.centerVertical)) {
                animating = true;
            }
        }
        String timeStr = formatTime(np.positionSec, np.durationSec);
        if (!timeStr.isEmpty()) {
            float tw = timePaint.measureText(timeStr);
            canvas.drawText(timeStr, barLeft + Math.max(0f, (textW - tw) * 0.5f), barY + 56f, timePaint);
        }
        if (animating) {
            host.postInvalidateDelayed(33L);
        }
    }

    private void drawArtwork(Canvas canvas, int ax, int ay, int size, Bitmap bmp) {
        artRect.set(ax, ay, ax + size, ay + size);
        if (bmp != null && !bmp.isRecycled()) {
            if (bmp != lastArtBmp) {
                lastArtBmp = bmp;
                lastArtShader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            }
            artMatrix.reset();
            artMatrix.setScale((float) size / bmp.getWidth(), (float) size / bmp.getHeight());
            artMatrix.postTranslate(ax, ay);
            lastArtShader.setLocalMatrix(artMatrix);
            artPaint.setShader(lastArtShader);
            canvas.drawRoundRect(artRect, 7f, 7f, artPaint);
        } else {
            canvas.drawRoundRect(artRect, 7f, 7f, artPlaceholderPaint);
        }
        canvas.drawRoundRect(artRect, 7f, 7f, artBorderPaint);
    }

    private void drawProgressBar(Canvas canvas, float left, float right, float y, NowPlayingTracker.State np) {
        canvas.drawLine(left, y, right, y, trackBgPaint);
        float frac = (np.durationSec > 0)
                ? Math.max(0f, Math.min(1f, (float) np.positionSec / np.durationSec))
                : (np.playing ? 0.35f : 0f);
        if (frac > 0f) {
            canvas.drawLine(left, y, left + (right - left) * frac, y, trackFgPaint);
        }
    }

    private boolean drawMarqueeText(Canvas canvas, String text, TextPaint paint,
            float x, float baselineY, float availW, boolean isTitle, boolean centerIfFits) {
        float fullW = paint.measureText(text);
        if (fullW <= availW) {
            float drawX = centerIfFits ? (x + (availW - fullW) * 0.5f) : x;
            canvas.drawText(text, drawX, baselineY, paint);
            return false;
        }
        long now = SystemClock.uptimeMillis();
        long startMs;
        if (isTitle) {
            if (!text.equals(lastTitleText)) {
                lastTitleText = text;
                titleAnimStartMs = now;
            }
            startMs = titleAnimStartMs;
        } else {
            if (!text.equals(lastArtistText)) {
                lastArtistText = text;
                artistAnimStartMs = now;
            }
            startMs = artistAnimStartMs;
        }
        float overflow = fullW - availW;
        long pauseMs = 1400L;
        long scrollMs = (long) Math.max(1200f, (overflow / 28f) * 1000f);
        long halfCycle = pauseMs + scrollMs;
        long elapsed = (now - startMs) % (halfCycle * 2L);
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
        canvas.save();
        canvas.clipRect(x, baselineY - 18f, x + availW, baselineY + 8f);
        canvas.drawText(text, x - overflow * t, baselineY, paint);
        canvas.restore();
        return true;
    }

    private static String formatTime(int pos, int dur) {
        if (dur <= 0 && pos <= 0) return "";
        if (dur > 0) {
            return String.format("%d:%02d / %d:%02d", pos / 60, pos % 60, dur / 60, dur % 60);
        }
        return String.format("%d:%02d", pos / 60, pos % 60);
    }
}
