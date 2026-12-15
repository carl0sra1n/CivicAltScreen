package dev.autohack.cluster111;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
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
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Properties;

/**
 * 3-Layer OEM Cluster UI Renderer (Layer 1: Horizontal Contrast Gradient,
 * Layer 2: Frameless Media Overlay) rendered over Layer 0 (100% CarPlay Map).
 * Loaded via DexClassLoader from /data/local/tmp/cluster_ui.jar.
 */
public final class OverlayRenderer implements Cluster111Hook.IOverlayRenderer {

    public static final int KEY_UP = 1;
    public static final int KEY_DOWN = 2;
    public static final int KEY_LEFT = 3;
    public static final int KEY_RIGHT = 4;
    public static final int KEY_ENTER = 5;

    private static final int MENU_COUNT = 5;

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
    private final Paint heroBgPaint = new Paint();
    private final Paint heroGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint heroSourcePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint heroTitlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint heroArtistPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint artPlaceholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artGlyphPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artLoadTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint artLoadArcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF artLoadRect = new RectF();
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint artistPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint timePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);

    private final RectF artRect = new RectF();
    private final RectF badgeRect = new RectF();
    private final RectF barRect = new RectF();
    private final RectF scrimOvalRect = new RectF();
    private final RectF menuAccentRect = new RectF();
    private final Matrix artMatrix = new Matrix();
    private final Typeface menuNormalTf;
    private final Typeface menuBoldTf;
    private Bitmap lastHeroGlowBmp = null;
    private int lastHeroGlowW = -1;
    private int lastHeroGlowH = -1;

    private final Paint menuScrimPaint = new Paint();
    private final Paint menuRowSelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint menuAccentPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint menuLinePaint = new Paint();
    private final TextPaint menuItemPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint menuValPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint menuHintPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF menuSelRect = new RectF();

    private static final long MENU_FADE_MS = 200L;
    private boolean menuOpen = false;
    private int menuIndex = 0;
    private boolean lastMenuTarget = false;
    private float menuAlpha = 0f;
    private float menuStartAlpha = 0f;
    private long menuFadeStartMs = 0L;
    private int optViewMode = 0; // 0=Mapa+Media, 1=Solo Mapa, 2=Solo Media
    private int optGradLevel = 0; // 0=Sutil(46%), 1=Medio(65%), 2=Oscuro(85%)
    private boolean optShowBadge = true;
    private boolean optSideFade = true;
    private File prefsFile = null;
    private boolean prefsLoaded = false;

    private static final long ART_CROSSFADE_MS = 220L;
    private static final long TEXT_CROSSFADE_MS = 220L;
    private Bitmap lastArtBmp = null;
    private BitmapShader lastArtShader = null;
    private String lastTrackKey = "";
    private String lastTitleText = "";
    private String lastArtistText = "";
    private String prevTitleText = "";
    private String prevArtistText = "";
    private long textFadeStartMs = 0L;
    private Bitmap lastShownArtBmp = null;
    private Bitmap staleArtBmp = null;
    private Bitmap prevArtFadeBmp = null;
    private boolean artLoading = false;
    private long artLoadStartMs = 0L;
    private long artRevealStartMs = 0L;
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
        artLoadTrackPaint.setColor(0x2E38D4FF);
        artLoadTrackPaint.setStyle(Paint.Style.STROKE);
        artLoadTrackPaint.setStrokeWidth(2.6f);
        artLoadArcPaint.setColor(0xFF00B8FF);
        artLoadArcPaint.setStyle(Paint.Style.STROKE);
        artLoadArcPaint.setStrokeWidth(2.6f);
        artLoadArcPaint.setStrokeCap(Paint.Cap.ROUND);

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

        menuScrimPaint.setColor(0xD202060B);
        menuRowSelPaint.setColor(0x2800B8FF);
        menuAccentPaint.setColor(0xFF00B8FF);
        menuLinePaint.setColor(0x3800B8FF);
        menuLinePaint.setStrokeWidth(1f);

        menuNormalTf = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL);
        menuBoldTf = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD);
        menuItemPaint.setColor(0xFFE6EFF7);
        menuItemPaint.setTypeface(menuNormalTf);
        menuValPaint.setColor(0xFF38D4FF);
        menuValPaint.setTypeface(menuBoldTf);
        menuHintPaint.setColor(0xFF7D97AD);
        menuHintPaint.setTypeface(menuNormalTf);

        heroBgPaint.setColor(0xFF000000);
        heroSourcePaint.setColor(0xFF38D4FF);
        heroSourcePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        heroTitlePaint.setColor(0xFFFFFFFF);
        heroTitlePaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        heroArtistPaint.setColor(0xFFC8D7E4);
        heroArtistPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
    }

    public boolean isMenuOpen() {
        return menuOpen;
    }

    public boolean onMenuKey(int key) {
        if (!menuOpen) {
            if (key == KEY_ENTER) {
                menuOpen = true;
                menuIndex = 0;
                return true;
            }
            return false;
        }
        if (key == KEY_UP) {
            menuIndex = (menuIndex + MENU_COUNT - 1) % MENU_COUNT;
            return true;
        }
        if (key == KEY_DOWN) {
            menuIndex = (menuIndex + 1) % MENU_COUNT;
            return true;
        }
        if (key == KEY_LEFT || key == KEY_RIGHT) {
            int dir = (key == KEY_RIGHT) ? 1 : -1;
            if (menuIndex == 0) {
                optViewMode = (optViewMode + 3 + dir) % 3;
            } else if (menuIndex == 1) {
                optGradLevel = (optGradLevel + 3 + dir) % 3;
                applyGradLevel();
            } else if (menuIndex == 2) {
                optShowBadge = !optShowBadge;
            } else if (menuIndex == 3) {
                optSideFade = !optSideFade;
            }
            if (menuIndex >= 0 && menuIndex <= 3) saveMenuPrefs();
            return true;
        }
        if (key == KEY_ENTER) {
            if (menuIndex == 0) optViewMode = (optViewMode + 1) % 3;
            else if (menuIndex == 1) { optGradLevel = (optGradLevel + 1) % 3; applyGradLevel(); }
            else if (menuIndex == 2) optShowBadge = !optShowBadge;
            else if (menuIndex == 3) optSideFade = !optSideFade;
            else if (menuIndex == 4) menuOpen = false;
            if (menuIndex >= 0 && menuIndex <= 3) saveMenuPrefs();
            return true;
        }
        return false;
    }

    private void applyGradLevel() {
        if (lastW <= 0) return;
        float gradW = lastW * cfg.gradPct;
        float s1 = Math.min(0.94f, (cfg.mediaPct * 0.90f) / cfg.gradPct);
        float s2 = Math.min(0.96f, cfg.mediaPct / cfg.gradPct);
        float s3 = Math.min(0.98f, (cfg.mediaPct + (cfg.gradPct - cfg.mediaPct) * 0.50f) / cfg.gradPct);
        int[] cols;
        if (optGradLevel == 1) {
            cols = new int[]{0xA6000000, 0x99000000, 0x7A000000, 0x3A000000, 0x00000000};
        } else if (optGradLevel == 2) {
            cols = new int[]{0xD9000000, 0xCC000000, 0xAD000000, 0x52000000, 0x00000000};
        } else {
            cols = new int[]{0x75000000, 0x6B000000, 0x57000000, 0x29000000, 0x00000000};
        }
        contrastGradPaint.setShader(new LinearGradient(
                0f, 0f, gradW, 0f, cols, new float[]{0f, s1, s2, s3, 1f}, Shader.TileMode.CLAMP));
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
        applyGradLevel();

        textScrimPaint.setShader(new RadialGradient(
                0f, 0f, 1f, 0x42000000, 0x00000000, Shader.TileMode.CLAMP));

        titlePaint.setTextSize(Math.max(15f, h * 0.095f));
        artistPaint.setTextSize(Math.max(13f, h * 0.079f));
        timePaint.setTextSize(Math.max(11.5f, h * 0.066f));
        menuItemPaint.setTextSize(Math.max(12f, h * 0.070f));
        menuValPaint.setTextSize(Math.max(12f, h * 0.068f));
        menuHintPaint.setTextSize(Math.max(10f, h * 0.052f));
        heroSourcePaint.setTextSize(Math.max(10f, h * 0.056f));
        heroTitlePaint.setTextSize(Math.max(18f, h * 0.112f));
        heroArtistPaint.setTextSize(Math.max(14f, h * 0.084f));
    }

    @Override
    public void draw(Canvas canvas, View host, int w, int h) {
        ensurePrefsLoaded(host);
        cfg.maybeReload();
        if (cfg.version != appliedCfgVersion || w != lastW || h != lastH) {
            applyConfig(w, h);
        }

        NowPlayingTracker.State np = NowPlayingTracker.snapshot();
        updateArtworkLoading(np, host);
        if (!np.streamActive || optViewMode == 2) {
            drawHeroDefault(canvas, w, h, np);
            renderMenuOverlay(canvas, host, w, h);
            return;
        }

        // Subtle cluster edge fades (top, bottom, and left/right tachometer separation)
        if (cfg.fadeH > 0) {
            canvas.drawRect(0, 0, w, cfg.fadeH, topFadePaint);
            canvas.drawRect(0, h - cfg.fadeH, w, h, botFadePaint);
        }
        if (optSideFade && cfg.sideFadeW > 0) {
            canvas.drawRect(0, 0, cfg.sideFadeW, h, leftFadePaint);
            canvas.drawRect(w - cfg.sideFadeW, 0, w, h, rightFadePaint);
        }

        boolean hasMedia = (optViewMode == 0) && np.title != null && !np.title.isEmpty();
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
            renderMenuOverlay(canvas, host, w, h);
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

        Bitmap activeArt = (artLoading || drawState.artwork == staleArtBmp) ? null : drawState.artwork;
        drawArtwork(canvas, ax, ay, artSize, activeArt, layerAlpha);
        if (optShowBadge && drawState.isCarPlay) {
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
        scrimOvalRect.set(scrimCx - scrimRx, scrimCy - scrimRy, scrimCx + scrimRx, scrimCy + scrimRy);
        canvas.drawOval(scrimOvalRect, textScrimPaint);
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

        float titleY = timeY + timeFm.descent + gapTimeTitle - titleFm.ascent;
        float artistY = titleY + timeFm.descent + gapTitleArtist - artistFm.ascent;
        drawCrossfadeText(canvas, prevTitleText, drawState.title.trim(), titlePaint,
                mediaLeft, mediaW, titleY, true, layerAlpha);
        if (hasArtist || (isTextCrossfading() && !prevArtistText.isEmpty())) {
            String curArt = hasArtist ? drawState.artist.trim() : "";
            drawCrossfadeText(canvas, prevArtistText, curArt, artistPaint,
                    mediaLeft, mediaW, artistY, true, layerAlpha);
        }

        renderMenuOverlay(canvas, host, w, h);
        if (fading) {
            host.postInvalidateDelayed(16L);
        }
    }

    private void renderMenuOverlay(Canvas canvas, View host, int w, int h) {
        long now = SystemClock.uptimeMillis();
        if (menuOpen != lastMenuTarget) {
            lastMenuTarget = menuOpen;
            menuStartAlpha = menuAlpha;
            menuFadeStartMs = now;
        }
        float desired = menuOpen ? 1f : 0f;
        boolean menuFading = false;
        if (menuAlpha != desired) {
            float progress = Math.min(1f, (float) (now - menuFadeStartMs) / MENU_FADE_MS);
            menuAlpha = menuStartAlpha + (desired - menuStartAlpha) * progress;
            menuFading = (progress < 1f);
        }
        if (menuAlpha > 0.005f) {
            drawMenuOverlay(canvas, w, h, Math.max(0, Math.min(255, Math.round(menuAlpha * 255f))));
        }
        if (menuFading && host != null) {
            host.postInvalidateDelayed(16L);
        }
    }

    private void drawMenuOverlay(Canvas canvas, int w, int h, int alpha) {
        menuScrimPaint.setAlpha(Math.round(0xD2 * (alpha / 255f)));
        menuLinePaint.setAlpha(Math.round(0x38 * (alpha / 255f)));
        menuRowSelPaint.setAlpha(Math.round(0x28 * (alpha / 255f)));
        menuAccentPaint.setAlpha(alpha);
        canvas.drawRect(0f, 0f, w, h, menuScrimPaint);

        float panelLeft = w * 0.14f;
        float panelRight = w * 0.86f;
        float topY = 16f;
        float rowH = 27f;

        canvas.drawLine(panelLeft, topY, panelRight, topY, menuLinePaint);

        String[] labels = {"Vista", "Degradado", "Logo CarPlay", "Bordes laterales", "Salir del menú"};
        String viewStr = optViewMode == 1 ? "< Solo Mapa >"
                : (optViewMode == 2 ? "< Solo Media >" : "< Mapa + Media >");
        String gradStr = optGradLevel == 1 ? "< Medio >" : (optGradLevel == 2 ? "< Oscuro >" : "< Sutil >");
        String[] values = {
                viewStr,
                gradStr,
                optShowBadge ? "< Activado >" : "< Oculto >",
                optSideFade ? "< Suaves >" : "< Desactivado >",
                ""
        };

        Paint.FontMetrics fm = menuItemPaint.getFontMetrics();
        float textOffset = (-fm.ascent - fm.descent) * 0.5f;

        for (int i = 0; i < MENU_COUNT; i++) {
            float ry = topY + 4f + i * rowH;
            boolean sel = (i == menuIndex);
            if (sel) {
                menuSelRect.set(panelLeft, ry, panelRight, ry + rowH - 2f);
                canvas.drawRoundRect(menuSelRect, 4f, 4f, menuRowSelPaint);
                menuAccentRect.set(panelLeft, ry + 3f, panelLeft + 3f, ry + rowH - 5f);
                canvas.drawRoundRect(menuAccentRect, 1.5f, 1.5f, menuAccentPaint);
                menuItemPaint.setColor(0xFFFFFFFF);
                menuItemPaint.setTypeface(menuBoldTf);
            } else {
                menuItemPaint.setColor(0xFFAEC2D4);
                menuItemPaint.setTypeface(menuNormalTf);
            }
            menuItemPaint.setAlpha(alpha);
            float cy = ry + (rowH - 2f) * 0.5f + textOffset;
            canvas.drawText(labels[i], panelLeft + 14f, cy, menuItemPaint);
            if (!values[i].isEmpty()) {
                float vw = menuValPaint.measureText(values[i]);
                menuValPaint.setColor(sel ? 0xFF38D4FF : 0xFF6B8DA8);
                menuValPaint.setAlpha(alpha);
                canvas.drawText(values[i], panelRight - 12f - vw, cy, menuValPaint);
            }
        }

        float botY = topY + 6f + MENU_COUNT * rowH;
        canvas.drawLine(panelLeft, botY, panelRight, botY, menuLinePaint);
        menuHintPaint.setAlpha(alpha);
        String hint = "▲▼ Navegar   ·   ◄► Cambiar   ·   ENTER Seleccionar";
        float hw = menuHintPaint.measureText(hint);
        canvas.drawText(hint, (w - hw) * 0.5f, h - 10f, menuHintPaint);
    }

    private void drawHeroDefault(Canvas canvas, int w, int h, NowPlayingTracker.State np) {
        canvas.drawRect(0f, 0f, w, h, heroBgPaint);

        boolean hasMedia = np.title != null && !np.title.trim().isEmpty();
        if (!hasMedia) {
            float cx = w * 0.5f;
            float cy = h * 0.44f;
            artGlyphPaint.setAlpha(255);
            canvas.drawRoundRect(new RectF(cx - 13f, cy - 5f, cx - 8f, cy + 12f), 2f, 2f, artGlyphPaint);
            canvas.drawRoundRect(new RectF(cx - 3f, cy - 16f, cx + 2f, cy + 12f), 2f, 2f, artGlyphPaint);
            canvas.drawRoundRect(new RectF(cx + 7f, cy - 9f, cx + 12f, cy + 12f), 2f, 2f, artGlyphPaint);
            String idle = "Sin reproducción";
            heroArtistPaint.setAlpha(185);
            float iw = heroArtistPaint.measureText(idle);
            canvas.drawText(idle, cx - iw * 0.5f, cy + 36f, heroArtistPaint);
            return;
        }

        int artSize = Math.round(h * 0.58f); // ~112x112 hero artwork
        float leftPad = Math.max(46f, w * 0.082f);
        float rightPad = w - leftPad;
        float ay = (h - artSize) * 0.5f;

        Bitmap activeArt = (artLoading || np.artwork == staleArtBmp) ? null : np.artwork;
        float gcx = leftPad + artSize * 0.5f;
        float gcy = ay + artSize * 0.5f;
        if (activeArt != lastHeroGlowBmp || w != lastHeroGlowW || h != lastHeroGlowH) {
            lastHeroGlowBmp = activeArt;
            lastHeroGlowW = w;
            lastHeroGlowH = h;
            int glowRgb = (activeArt != null && !activeArt.isRecycled()) ? sampleDominantRgb(activeArt) : 0x00B8FF;
            heroGlowPaint.setShader(new RadialGradient(gcx, gcy, artSize * 0.95f,
                    new int[]{(0x48 << 24) | (glowRgb & 0x00FFFFFF), 0x00000000},
                    new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        }
        canvas.drawCircle(gcx, gcy, artSize * 0.95f, heroGlowPaint);

        drawArtwork(canvas, leftPad, ay, artSize, activeArt, 255);
        if (optShowBadge && np.isCarPlay) {
            drawCarPlayBadge(canvas, leftPad, ay, artSize, 255);
        }

        float textLeft = leftPad + artSize + 22f;
        float textW = Math.max(80f, rightPad - textLeft);

        Paint.FontMetrics srcFm = heroSourcePaint.getFontMetrics();
        Paint.FontMetrics titFm = heroTitlePaint.getFontMetrics();
        Paint.FontMetrics artFm = heroArtistPaint.getFontMetrics();
        Paint.FontMetrics timFm = timePaint.getFontMetrics();

        String src = (np.sourceLabel != null && !np.sourceLabel.isEmpty())
                ? np.sourceLabel.toUpperCase() : "AUDIO";
        boolean hasArtist = np.artist != null && !np.artist.trim().isEmpty();

        float blockH = (-srcFm.ascent + srcFm.descent) + 8f
                + (-titFm.ascent + titFm.descent) + (hasArtist ? (6f + (-artFm.ascent + artFm.descent)) : 0f)
                + 14f + 3f + 6f + (-timFm.ascent + timFm.descent);
        float curY = (h - blockH) * 0.5f;

        curY -= srcFm.ascent;
        canvas.drawText(src, textLeft, curY, heroSourcePaint);
        curY += srcFm.descent + 8f - titFm.ascent;

        drawCrossfadeText(canvas, prevTitleText, np.title.trim(), heroTitlePaint,
                textLeft, textW, curY, false, 255);
        curY += titFm.descent;

        if (hasArtist || (isTextCrossfading() && !prevArtistText.isEmpty())) {
            curY += 6f - artFm.ascent;
            String curArt = hasArtist ? np.artist.trim() : "";
            drawCrossfadeText(canvas, prevArtistText, curArt, heroArtistPaint,
                    textLeft, textW, curY, false, 255);
            curY += artFm.descent;
        }

        curY += 14f;
        drawProgressBar(canvas, textLeft, rightPad, curY, 3f, np, 255);

        timePaint.setAlpha(255);
        String posStr = formatTime(np.positionSec);
        String durStr = formatTime(np.durationSec);
        float ty = curY + 3f + 6f - timFm.ascent;
        if (!posStr.isEmpty()) canvas.drawText(posStr, textLeft, ty, timePaint);
        if (!durStr.isEmpty()) canvas.drawText(durStr, rightPad - timePaint.measureText(durStr), ty, timePaint);
    }

    private void ensurePrefsLoaded(View host) {
        if (prefsLoaded || host == null) return;
        try {
            File dir = host.getContext().getFilesDir();
            if (dir == null) return;
            prefsFile = new File(dir, "cluster_menu.cfg");
            prefsLoaded = true;
            if (!prefsFile.exists()) return;
            Properties p = new Properties();
            FileInputStream fis = new FileInputStream(prefsFile);
            p.load(fis);
            fis.close();
            optViewMode = Math.max(0, Math.min(2, Integer.parseInt(p.getProperty("viewMode", "0").trim())));
            optGradLevel = Math.max(0, Math.min(2, Integer.parseInt(p.getProperty("gradLevel", "0").trim())));
            optShowBadge = Boolean.parseBoolean(p.getProperty("showBadge", "true").trim());
            optSideFade = Boolean.parseBoolean(p.getProperty("sideFade", "true").trim());
            applyGradLevel();
        } catch (Throwable ignored) {}
    }

    private void saveMenuPrefs() {
        File f = prefsFile;
        if (f == null) return;
        try {
            Properties p = new Properties();
            p.setProperty("viewMode", String.valueOf(optViewMode));
            p.setProperty("gradLevel", String.valueOf(optGradLevel));
            p.setProperty("showBadge", String.valueOf(optShowBadge));
            p.setProperty("sideFade", String.valueOf(optSideFade));
            FileOutputStream fos = new FileOutputStream(f);
            p.store(fos, "Cluster111 menu settings");
            fos.close();
        } catch (Throwable ignored) {}
    }

    private static int sampleDominantRgb(Bitmap bmp) {
        try {
            int bw = bmp.getWidth(), bh = bmp.getHeight();
            long rSum = 0, gSum = 0, bSum = 0, count = 0;
            for (int y = bh / 5; y < (bh * 4) / 5; y += Math.max(1, bh / 8)) {
                for (int x = bw / 5; x < (bw * 4) / 5; x += Math.max(1, bw / 8)) {
                    int c = bmp.getPixel(x, y);
                    int r = Color.red(c), g = Color.green(c), b = Color.blue(c);
                    if (Math.max(r, Math.max(g, b)) > 35 && Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) > 18) {
                        rSum += r; gSum += g; bSum += b; count++;
                    }
                }
            }
            return count == 0 ? 0x00B8FF : (((int) (rSum / count)) << 16) | (((int) (gSum / count)) << 8) | ((int) (bSum / count));
        } catch (Throwable t) {
            return 0x00B8FF;
        }
    }

    private void drawBitmapArtwork(Canvas canvas, float ax, float ay, int size, Bitmap bmp, int alpha) {
        if (alpha <= 0 || bmp == null || bmp.isRecycled()) return;
        artRect.set(ax, ay, ax + size, ay + size);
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
    }

    private void drawSpinnerBox(Canvas canvas, float ax, float ay, int size, int alpha) {
        if (alpha <= 0) return;
        artRect.set(ax, ay, ax + size, ay + size);
        artPlaceholderPaint.setAlpha(alpha);
        canvas.drawRoundRect(artRect, 6f, 6f, artPlaceholderPaint);
        float cx = ax + size * 0.5f;
        float cy = ay + size * 0.5f;
        float r = Math.max(9f, size * 0.20f);
        artLoadRect.set(cx - r, cy - r, cx + r, cy + r);
        artLoadTrackPaint.setAlpha(Math.round(alpha * 0.45f));
        artLoadArcPaint.setAlpha(alpha);
        canvas.drawArc(artLoadRect, 0f, 360f, false, artLoadTrackPaint);
        float sweepAngle = ((SystemClock.uptimeMillis() - artLoadStartMs) % 900L) * (360f / 900f) - 90f;
        canvas.drawArc(artLoadRect, sweepAngle, 110f, false, artLoadArcPaint);
    }

    private void drawPlaceholderBox(Canvas canvas, float ax, float ay, int size, int alpha) {
        if (alpha <= 0) return;
        artRect.set(ax, ay, ax + size, ay + size);
        artPlaceholderPaint.setAlpha(alpha);
        artGlyphPaint.setAlpha(alpha);
        canvas.drawRoundRect(artRect, 6f, 6f, artPlaceholderPaint);
        float cx = ax + size * 0.5f;
        float cy = ay + size * 0.5f;
        canvas.drawRoundRect(new RectF(cx - 10f, cy - 3f, cx - 6f, cy + 9f), 1.5f, 1.5f, artGlyphPaint);
        canvas.drawRoundRect(new RectF(cx - 2f, cy - 10f, cx + 2f, cy + 9f), 1.5f, 1.5f, artGlyphPaint);
        canvas.drawRoundRect(new RectF(cx + 6f, cy - 6f, cx + 10f, cy + 9f), 1.5f, 1.5f, artGlyphPaint);
    }

    private void drawArtwork(Canvas canvas, float ax, float ay, int size, Bitmap bmp, int alpha) {
        long now = SystemClock.uptimeMillis();
        if (artLoading) {
            float t = Math.min(1f, (float) (now - artLoadStartMs) / ART_CROSSFADE_MS);
            if (prevArtFadeBmp != null && !prevArtFadeBmp.isRecycled() && t < 1f) {
                drawBitmapArtwork(canvas, ax, ay, size, prevArtFadeBmp, Math.round(alpha * (1f - t)));
                drawSpinnerBox(canvas, ax, ay, size, Math.round(alpha * t));
            } else {
                prevArtFadeBmp = null;
                drawSpinnerBox(canvas, ax, ay, size, alpha);
            }
            return;
        }

        boolean revealing = artRevealStartMs > 0L && (now - artRevealStartMs) < ART_CROSSFADE_MS;
        if (revealing) {
            float t = Math.min(1f, (float) (now - artRevealStartMs) / ART_CROSSFADE_MS);
            drawSpinnerBox(canvas, ax, ay, size, Math.round(alpha * (1f - t)));
            int inAlpha = Math.round(alpha * t);
            if (bmp != null && !bmp.isRecycled()) {
                drawBitmapArtwork(canvas, ax, ay, size, bmp, inAlpha);
            } else {
                drawPlaceholderBox(canvas, ax, ay, size, inAlpha);
            }
            return;
        }
        artRevealStartMs = 0L;

        if (bmp != null && !bmp.isRecycled()) {
            drawBitmapArtwork(canvas, ax, ay, size, bmp, alpha);
        } else {
            drawPlaceholderBox(canvas, ax, ay, size, alpha);
        }
    }

    private boolean isTextCrossfading() {
        return textFadeStartMs > 0L && (SystemClock.uptimeMillis() - textFadeStartMs) < TEXT_CROSSFADE_MS;
    }

    private void drawCrossfadeText(Canvas canvas, String prev, String cur, TextPaint paint,
                                   float left, float maxW, float y, boolean centered, int baseAlpha) {
        long now = SystemClock.uptimeMillis();
        if (textFadeStartMs > 0L && (now - textFadeStartMs) < TEXT_CROSSFADE_MS) {
            float t = Math.min(1f, (float) (now - textFadeStartMs) / TEXT_CROSSFADE_MS);
            drawSingleLine(canvas, prev, paint, left, maxW, y, centered, Math.round(baseAlpha * (1f - t)));
            drawSingleLine(canvas, cur, paint, left, maxW, y, centered, Math.round(baseAlpha * t));
        } else {
            textFadeStartMs = 0L;
            drawSingleLine(canvas, cur, paint, left, maxW, y, centered, baseAlpha);
        }
    }

    private static void drawSingleLine(Canvas canvas, String text, TextPaint paint,
                                       float left, float maxW, float y, boolean centered, int alpha) {
        if (alpha <= 0 || text == null || text.isEmpty()) return;
        paint.setAlpha(alpha);
        CharSequence ell = TextUtils.ellipsize(text, paint, maxW, TextUtils.TruncateAt.END);
        float x = left;
        if (centered) {
            float tw = paint.measureText(ell, 0, ell.length());
            x = left + (maxW - tw) * 0.5f;
        }
        canvas.drawText(ell, 0, ell.length(), x, y, paint);
    }

    private void updateArtworkLoading(NowPlayingTracker.State np, View host) {
        long now = SystemClock.uptimeMillis();
        String t = (np.title != null) ? np.title.trim() : "";
        String a = (np.artist != null) ? np.artist.trim() : "";
        String trackKey = t + "\n" + a;
        if (!trackKey.equals(lastTrackKey)) {
            if (!lastTrackKey.isEmpty() && !t.isEmpty()) {
                artLoading = true;
                staleArtBmp = (np.artwork != null && !np.artwork.isRecycled()) ? np.artwork : lastShownArtBmp;
                prevArtFadeBmp = staleArtBmp;
                artLoadStartMs = now;
                artRevealStartMs = 0L;
                prevTitleText = lastTitleText;
                prevArtistText = lastArtistText;
                textFadeStartMs = now;
            } else if (t.isEmpty()) {
                artLoading = false;
                staleArtBmp = null;
                prevArtFadeBmp = null;
                artRevealStartMs = 0L;
                textFadeStartMs = 0L;
            }
            lastTrackKey = trackKey;
            lastTitleText = t;
            lastArtistText = a;
        }
        if (np.artwork != null && !np.artwork.isRecycled() && np.artwork != staleArtBmp) {
            lastShownArtBmp = np.artwork;
            if (artLoading) {
                artLoading = false;
                prevArtFadeBmp = null;
                artRevealStartMs = now;
            }
            staleArtBmp = null;
        } else if (artLoading && (now - artLoadStartMs > 7000L)) {
            artLoading = false;
            prevArtFadeBmp = null;
            artRevealStartMs = now;
        }
        boolean inFade = (artLoading && (now - artLoadStartMs) < ART_CROSSFADE_MS)
                || (artRevealStartMs > 0L && (now - artRevealStartMs) < ART_CROSSFADE_MS)
                || (textFadeStartMs > 0L && (now - textFadeStartMs) < TEXT_CROSSFADE_MS);
        if (host != null) {
            if (inFade) {
                host.postInvalidateDelayed(16L);
            } else if (artLoading) {
                host.postInvalidateDelayed(33L);
            }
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
