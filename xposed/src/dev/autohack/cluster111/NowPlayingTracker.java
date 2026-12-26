package dev.autohack.cluster111;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.os.Message;
import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;

/**
 * Collects Now Playing metadata (title, artist, duration, position, artwork)
 * from externaldisplay and avapservice for the OEM-integrated cluster overlay.
 */
public final class NowPlayingTracker {
    private static final String AV_PACKAGE = "com.mitsubishielectric.ada.appservice.avapservice";
    private static final String DISPLAY_PACKAGE = "com.mitsubishielectric.ada.app.externaldisplay";
    private static final String CONTENTS_MANAGER = DISPLAY_PACKAGE + ".contents.ContentsManager";
    private static final String INTERFACE_AUDIO = DISPLAY_PACKAGE + ".interfaces.InterfaceAudio";
    private static final String ACTION_ARTIST = "dev.autohack.cluster111.ARTIST";
    private static final String ACTION_PLAYBACK = "dev.autohack.cluster111.PLAYBACK";
    private static final int CARPLAY_SOURCE = 0x2c;

    public static final class State {
        public final String title;
        public final String artist;
        public final int positionSec;
        public final int durationSec;
        public final boolean playing;
        public final boolean isCarPlay;
        public final boolean streamActive;
        public final String sourceLabel;
        public final Bitmap artwork;

        State(String title, String artist, int positionSec, int durationSec,
                boolean playing, boolean isCarPlay, boolean streamActive,
                String sourceLabel, Bitmap artwork) {
            this.title = title;
            this.artist = artist;
            this.positionSec = positionSec;
            this.durationSec = durationSec;
            this.playing = playing;
            this.isCarPlay = isCarPlay;
            this.streamActive = streamActive;
            this.sourceLabel = sourceLabel;
            this.artwork = artwork;
        }
    }

    private static volatile String title = "";
    private static volatile String artist = "";
    private static volatile int positionSec = 0;
    private static volatile int durationSec = 0;
    private static volatile boolean carPlayTimingActive = false;
    private static volatile boolean playing = false;
    private static volatile boolean isCarPlay = false;
    private static volatile boolean streamActive = false;
    private static volatile int currentSource = -1;
    private static volatile String sourceLabel = "Audio";
    private static volatile Bitmap artwork = null;
    private static volatile View overlayView = null;
    private static volatile ClassLoader displayLoader = null;
    private static boolean displayInstalled = false;
    private static boolean avInstalled = false;

    private NowPlayingTracker() {}

    public static void setOverlayView(View v) {
        overlayView = v;
    }

    private static void clearMetadata() {
        title = "";
        artist = "";
        positionSec = 0;
        durationSec = 0;
        playing = false;
        carPlayTimingActive = false;
        artwork = null;
    }

    public static void setStreamActive(boolean active) {
        if (streamActive != active) {
            streamActive = active;
            if (!active && isCarPlay) {
                clearMetadata();
                isCarPlay = false;
                sourceLabel = "Audio";
            }
            notifyOverlay();
        }
    }

    public static State snapshot() {
        return new State(title, artist, positionSec, durationSec,
                playing, isCarPlay, streamActive, sourceLabel, artwork);
    }

    private static void notifyOverlay() {
        final View v = overlayView;
        if (v != null) {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    v.invalidate();
                }
            });
        }
    }

    public static synchronized void installDisplayHooks(final Context context, final ClassLoader loader) {
        if (displayInstalled) return;
        displayInstalled = true;
        displayLoader = loader;

        Context target = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        try {
            IntentFilter filter = new IntentFilter(ACTION_ARTIST);
            filter.addAction(ACTION_PLAYBACK);
            target.registerReceiver(new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    if (ACTION_PLAYBACK.equals(intent.getAction())) {
                        isCarPlay = true;
                        sourceLabel = "Apple CarPlay";
                        if (intent.hasExtra("status")) {
                            int st = intent.getIntExtra("status", -1);
                            playing = (st == 1 || st == 2);
                        }
                        if (intent.hasExtra("position")) {
                            carPlayTimingActive = true;
                            positionSec = Math.max(0, intent.getIntExtra("position", 0) / 1000);
                        }
                        notifyOverlay();
                    } else if (ACTION_ARTIST.equals(intent.getAction())) {
                        isCarPlay = true;
                        sourceLabel = "Apple CarPlay";
                        String t = intent.getStringExtra("title");
                        String a = intent.getStringExtra("artist");
                        int d = intent.getIntExtra("duration", 0);
                        if (t != null && !t.trim().isEmpty()) {
                            title = t.trim();
                        }
                        if (a != null) {
                            artist = a.trim();
                        }
                        if (d > 0) {
                            carPlayTimingActive = true;
                            durationSec = d / 1000;
                        }
                        fetchArtworkAsync(CARPLAY_SOURCE);
                        notifyOverlay();
                    }
                }
            }, filter);
        } catch (Throwable ignored) {}

        try {
            Class<?> cm = loader.loadClass(CONTENTS_MANAGER);
            Method onDisplayData = cm.getDeclaredMethod("callOnDisplayDataEvent", Message.class);
            onDisplayData.setAccessible(true);
            XposedBridge.hookMethod(onDisplayData, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Message msg = (Message) param.args[0];
                    if (msg != null && msg.obj != null) {
                        handleDisplayDataInfo(msg.obj);
                    }
                }
            });

            Method onPlayTime = cm.getDeclaredMethod("callOnCurrentPlayTimeEvent", Message.class);
            onPlayTime.setAccessible(true);
            XposedBridge.hookMethod(onPlayTime, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Message msg = (Message) param.args[0];
                    if (msg != null && msg.arg1 >= 0 && !carPlayTimingActive) {
                        positionSec = msg.arg1;
                        notifyOverlay();
                    }
                }
            });

            Method onAudioStatus = cm.getDeclaredMethod("callAudioStatusEvent", Message.class);
            XposedBridge.hookMethod(onAudioStatus, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Message msg = (Message) param.args[0];
                    if (msg != null && msg.obj != null) {
                        int src = invokeInt(msg.obj, "getType", -1);
                        int st = invokeInt(msg.obj, "getStatus", -1);
                        if (st >= 0) {
                            playing = (st == 1 || st == 2);
                        }
                        if (src >= 0) {
                            if (currentSource != -1 && src != currentSource) {
                                clearMetadata();
                            }
                            currentSource = src;
                            isCarPlay = (src == CARPLAY_SOURCE);
                            sourceLabel = mapSourceName(src);
                            if (!isCarPlay) carPlayTimingActive = false;
                            fetchArtworkAsync(src);
                        }
                        notifyOverlay();
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    public static synchronized void installAvHooks(ClassLoader loader) {
        if (avInstalled) return;
        avInstalled = true;
        try {
            Class<?> source = loader.loadClass(AV_PACKAGE + ".AudioSourceControl");
            Class<?> trackChanged = loader.loadClass("com.mitsubishielectric.ada.framework.mcservice.TrackChanged");
            Method doTrack = source.getDeclaredMethod("doTrackChanged", trackChanged);
            final Method currentSource = source.getDeclaredMethod("getCurrentSourceInternal");
            currentSource.setAccessible(true);
            final Field sourceContext = source.getDeclaredField("mContext");
            sourceContext.setAccessible(true);

            XposedBridge.hookMethod(doTrack, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.hasThrowable()) return;
                        Object active = currentSource.invoke(param.thisObject);
                        if (!Integer.valueOf(CARPLAY_SOURCE).equals(active)) return;
                        Object change = param.args[0];
                        if (change == null) return;
                        int kind = invokeInt(change, "getmType", -1);
                        if (kind != 0 && kind != 2) return;
                        Object info = invokeObj(change, "getmTrackInfo");
                        if (info == null) return;
                        String t = invokeString(info, "getmTitle");
                        if (t == null || t.trim().isEmpty()) return;
                        String a = invokeString(info, "getmArtist");
                        int dur = invokeInt(info, "getmDuration", 0);
                        Context app = (Context) sourceContext.get(param.thisObject);
                        if (app != null) {
                            app.sendBroadcast(new Intent(ACTION_ARTIST)
                                    .setPackage(DISPLAY_PACKAGE)
                                    .putExtra("title", t.trim())
                                    .putExtra("artist", a == null ? "" : a.trim())
                                    .putExtra("duration", dur));
                        }
                    } catch (Throwable ignored) {}
                }
            });

            hookPlayback(source, currentSource, sourceContext, "onPlayStatus", "status");
            hookPlayback(source, currentSource, sourceContext, "onPositionUpdate", "position");
        } catch (Throwable ignored) {}
    }

    private static void hookPlayback(Class<?> source, final Method currentSource,
            final Field sourceContext, String methodName, final String extra) throws NoSuchMethodException {
        XposedBridge.hookMethod(source.getDeclaredMethod(methodName, int.class), new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (param.hasThrowable()) return;
                    if (!Integer.valueOf(CARPLAY_SOURCE).equals(currentSource.invoke(param.thisObject))) return;
                    Context app = (Context) sourceContext.get(param.thisObject);
                    if (app != null) {
                        app.sendBroadcast(new Intent(ACTION_PLAYBACK)
                                .setPackage(DISPLAY_PACKAGE)
                                .putExtra(extra, (Integer) param.args[0]));
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void handleDisplayDataInfo(Object notifyInfo) {
        int source = invokeInt(notifyInfo, "getSource", -1);
        Object displayData = invokeObj(notifyInfo, "getData");
        Object payload = displayData != null ? invokeObj(displayData, "getData") : null;
        if (payload == null) return;
        String cls = payload.getClass().getSimpleName();
        if (source >= 0) {
            if (currentSource != -1 && source != currentSource) {
                clearMetadata();
            }
            currentSource = source;
            isCarPlay = (source == CARPLAY_SOURCE);
            sourceLabel = mapSourceName(source);
            if (!isCarPlay) carPlayTimingActive = false;
        }
        if ("CarPlayInfo".equals(cls)) {
            isCarPlay = true;
            sourceLabel = "Apple CarPlay";
            String t = invokeString(payload, "getTrackName");
            if (t != null && !t.trim().isEmpty()) {
                title = t.trim();
            }
        } else if ("IpodInfo".equals(cls) || "AndroidAutoInfo".equals(cls)) {
            String t = invokeString(payload, "getTrackName");
            String a = invokeString(payload, "getArtistName");
            if (t != null && !t.trim().isEmpty()) title = t.trim();
            if (a != null) artist = a.trim();
            if ("IpodInfo".equals(cls)) {
                int dur = invokeInt(payload, "getTotalPlaytime", 0);
                if (dur > 0) durationSec = dur;
            }
        } else if ("DataInfo".equals(cls)) {
            String t = invokeString(payload, "getTrackName");
            int fileNo = invokeInt(payload, "getFileNo", -1);
            if (t != null && !t.trim().isEmpty()) title = t.trim();
            artist = fileNo > 0 ? ("Archivo #" + fileNo) : sourceLabel;
            int dur = invokeInt(payload, "getDuration", 0);
            if (dur > 0) durationSec = dur;
        } else if ("AvTrack".equals(cls)) {
            String t = invokeString(payload, "getName");
            int trackNo = invokeInt(payload, "getTrackNo", -1);
            if (t != null && !t.trim().isEmpty()) title = t.trim();
            artist = trackNo > 0 ? ("Pista " + trackNo) : sourceLabel;
        } else if ("AvRadioStatus".equals(cls)) {
            int band = invokeInt(payload, "getBandType", -1);
            int freq = invokeInt(payload, "getFrequency", 0);
            String station = invokeString(payload, "getStationName");
            String name = invokeString(payload, "getName");
            String freqStr = formatRadioFreq(band, freq);
            String bandLabel = (band == 0) ? "Radio AM" : "Radio FM";
            sourceLabel = bandLabel;
            title = (station != null && !station.trim().isEmpty()) ? station.trim()
                    : ((name != null && !name.trim().isEmpty()) ? name.trim()
                    : (!freqStr.isEmpty() ? freqStr : bandLabel));
            artist = (!freqStr.isEmpty() && !freqStr.equals(title)) ? freqStr : bandLabel;
            durationSec = 0;
            positionSec = 0;
        }
        if (source >= 0) {
            fetchArtworkAsync(source);
        }
        notifyOverlay();
    }

    private static String mapSourceName(int source) {
        switch (source) {
            case 0: case 23: case 24: return "Radio FM";
            case 1: return "Radio AM";
            case 2: case 11: case 12: return "USB / iPod";
            case 5: case 6: return "Bluetooth";
            case CARPLAY_SOURCE: return "Apple CarPlay";
            default: return "Audio";
        }
    }

    private static String formatRadioFreq(int band, int freq) {
        if (freq <= 0) return "";
        if (band == 0) return freq + " kHz";
        return String.format("%.1f MHz", freq / 100.0);
    }

    private static void fetchArtworkAsync(final int source) {
        final ClassLoader loader = displayLoader;
        if (loader == null || source < 0) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Class<?> ifAudioClass = loader.loadClass(INTERFACE_AUDIO);
                    Object ifAudio = ifAudioClass.getMethod("getInstance").invoke(null);
                    if (ifAudio == null) return;
                    Method getArtWork = ifAudioClass.getMethod("getArtWork", int.class, HashMap.class);
                    Object bmp = getArtWork.invoke(ifAudio, source, null);
                    if (bmp instanceof Bitmap && !((Bitmap) bmp).isRecycled()) {
                        artwork = (Bitmap) bmp;
                    } else {
                        artwork = null;
                    }
                    notifyOverlay();
                } catch (Throwable ignored) {}
            }
        }, "Cluster111Art").start();
    }

    private static Object invokeObj(Object target, String name) {
        try { return target.getClass().getMethod(name).invoke(target); } catch (Throwable t) { return null; }
    }

    private static String invokeString(Object target, String name) {
        Object res = invokeObj(target, name);
        return res instanceof String ? (String) res : null;
    }

    private static int invokeInt(Object target, String name, int fallback) {
        Object res = invokeObj(target, name);
        return res instanceof Integer ? (Integer) res : fallback;
    }
}
