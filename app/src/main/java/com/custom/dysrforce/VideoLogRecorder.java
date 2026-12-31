package com.custom.dysrforce;

import android.app.AndroidAppHelper;
import android.app.Application;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.BatteryManager;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * Low-overhead rolling log (max 10 videos) for DySrForce v4.2.
 * Writes concise single lines to XposedBridge.log and atomically overwrites
 * /sdcard/Android/data/com.ss.android.ugc.aweme/files/dysrforce_last10.txt
 * (falls back to internal filesDir if external files dir is unavailable).
 */
final class VideoLogRecorder {
    private static final String TAG = "SRHookV4";
    private static final String LOG_FILE_NAME = "dysrforce_last10.txt";
    private static final int MAX_VIDEOS = 10;
    private static final long DEDUP_WINDOW_MS = 800L;
    private static final long BAT_CACHE_MS = 5000L;

    static final int FLAG_SR_BOOL       = 1;
    static final int FLAG_1080P_SR      = 1 << 1;
    static final int FLAG_GEAR          = 1 << 2;
    static final int FLAG_VC2DEC        = 1 << 3;
    static final int FLAG_DECODE_FILTER = 1 << 4;
    static final int FLAG_DOWN_GRATE    = 1 << 5;
    static final int FLAG_TEMP          = 1 << 6;
    static final int FLAG_BAT           = 1 << 7;
    static final int FLAG_BITRATE       = 1 << 8;
    static final int FLAG_SR_SUB        = 1 << 9;
    static final int FLAG_1080P_CAP     = 1 << 10;

    private static final AtomicInteger PATCH_MASK = new AtomicInteger(0);
    private static final AtomicLong OVERRIDE_HITS = new AtomicLong(0L);
    private static final AtomicLong VIDEO_SEQ = new AtomicLong(0L);

    private static final ArrayDeque<String> RING = new ArrayDeque<String>(MAX_VIDEOS);
    private static final SimpleDateFormat TIME_FMT =
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static final ExecutorService IO_EXEC = Executors.newSingleThreadExecutor(
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "dysr-last10-io");
                    t.setDaemon(true);
                    return t;
                }
            });

    private static String sLastSig = "";
    private static long sLastSigTimeMs = 0L;

    private static volatile boolean sEnabled = false;
    private static volatile boolean sInstalled = false;
    private static volatile boolean sLoggedPath = false;

    private static volatile int sMaxFps = 30;
    private static volatile int sMaxTempC = 38;
    private static volatile int sMinBatPct = 20;
    private static volatile boolean sEnable1080pSr = true;

    private static volatile long sLastBatReadMs = 0L;
    private static volatile int sCachedBatPct = -1;
    private static volatile float sCachedTempC = -1f;

    private VideoLogRecorder() {
    }

    static void setEnabled(boolean enabled) {
        sEnabled = enabled;
    }

    static void markPatch(int flag) {
        if (!sEnabled) return;
        OVERRIDE_HITS.incrementAndGet();
        boolean added = false;
        while (true) {
            int cur = PATCH_MASK.get();
            int next = cur | flag;
            if (cur == next) break;
            if (PATCH_MASK.compareAndSet(cur, next)) {
                added = true;
                break;
            }
        }
        if (added) {
            String snapshot;
            synchronized (RING) {
                snapshot = buildReportLocked();
            }
            flushAsync(snapshot);
        }
    }

    static void markOverrideHit() {
        if (!sEnabled) return;
        OVERRIDE_HITS.incrementAndGet();
    }

    static synchronized void install(int maxFps, int maxTempC, int minBatPct, boolean enable1080pSr) {
        if (!sEnabled || sInstalled) return;
        sMaxFps = maxFps;
        sMaxTempC = maxTempC;
        sMinBatPct = minBatPct;
        sEnable1080pSr = enable1080pSr;
        sInstalled = true;

        try {
            int n = XposedBridge.hookAllMethods(MediaCodec.class, "configure", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param == null || param.hasThrowable()
                            || param.args == null || param.args.length < 1
                            || !(param.args[0] instanceof MediaFormat)) {
                        return;
                    }
                    if (isEncoderFlags(param.args)) {
                        return;
                    }
                    MediaFormat fmt = (MediaFormat) param.args[0];
                    String mime = readStringSafe(fmt, MediaFormat.KEY_MIME);
                    if (mime == null || !mime.startsWith("video/")) {
                        return;
                    }
                    int w = readIntSafe(fmt, MediaFormat.KEY_WIDTH);
                    int h = readIntSafe(fmt, MediaFormat.KEY_HEIGHT);
                    if (w > 0 && h > 0 && w < 360 && h < 360) {
                        return;
                    }
                    float fps = readFloatSafe(fmt, MediaFormat.KEY_FRAME_RATE);
                    int codecId = param.thisObject != null ? System.identityHashCode(param.thisObject) : 0;
                    recordVideoSession(codecId, mime, w, h, fps);
                }
            }).size();
            XposedBridge.log(TAG + ": VideoLogRecorder hooked " + n + " MediaCodec.configure methods");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " [WARN] VideoLogRecorder hook failed: " + t.getMessage());
        }
    }

    private static boolean isEncoderFlags(Object[] args) {
        if (args.length >= 4 && args[3] instanceof Integer) {
            return (((Integer) args[3]) & MediaCodec.CONFIGURE_FLAG_ENCODE) != 0;
        }
        if (args.length >= 3 && args[2] instanceof Integer) {
            return (((Integer) args[2]) & MediaCodec.CONFIGURE_FLAG_ENCODE) != 0;
        }
        return false;
    }

    private static void recordVideoSession(int codecId, String mime, int w, int h, float fps) {
        long now = System.currentTimeMillis();
        String shortMime = mime.length() > 6 ? mime.substring(6) : mime;
        String fpsStr = fps > 0f ? String.format(Locale.US, "%.0f", fps) : "?";
        String sig = codecId + "|" + shortMime + "|" + w + "x" + h + "|" + fpsStr;

        refreshBatteryIfNeeded(now);
        int batPct = sCachedBatPct;
        float tempC = sCachedTempC;
        int mask = PATCH_MASK.get();
        String status = evaluateStatus(mask, w, h, fps, batPct, tempC);

        String latestLine;
        String snapshot;
        synchronized (RING) {
            if (sig.equals(sLastSig) && (now - sLastSigTimeMs) < DEDUP_WINDOW_MS) {
                return;
            }
            sLastSig = sig;
            sLastSigTimeMs = now;

            long seq = VIDEO_SEQ.incrementAndGet();
            String ts = TIME_FMT.format(new Date(now));
            String batStr = batPct >= 0 ? (batPct + "%") : "?";
            String tmpStr = tempC > 0f ? String.format(Locale.US, "%.1fC", tempC) : "?";
            String dimStr = (w > 0 && h > 0) ? (w + "x" + h) : "?";

            latestLine = String.format(Locale.US,
                    "#%d [%s] %s %s@%sfps | bat=%s tmp=%s | %s",
                    seq, ts, shortMime, dimStr, fpsStr, batStr, tmpStr, status);

            if (RING.size() >= MAX_VIDEOS) {
                RING.removeFirst();
            }
            RING.addLast(latestLine);
            snapshot = buildReportLocked();
        }

        XposedBridge.log(TAG + " [LAST10] " + latestLine);
        flushAsync(snapshot);
    }

    private static String evaluateStatus(int mask, int w, int h, float fps, int batPct, float tempC) {
        if (mask == 0) {
            return "未生效(未命中任何Keva补丁)";
        }
        if (fps > sMaxFps + 0.5f) {
            return "配置已注入 / 本条跳过(超" + sMaxFps + "fps)";
        }
        if (tempC > 0f && tempC > sMaxTempC) {
            return "配置已注入 / 本条受限(温度高于" + sMaxTempC + "C)";
        }
        if (batPct >= 0 && batPct < sMinBatPct) {
            return "配置已注入 / 本条受限(电量低于" + sMinBatPct + "%)";
        }
        int shortEdge = (w > 0 && h > 0) ? Math.min(w, h) : 0;
        if (shortEdge >= 1000 && !sEnable1080pSr) {
            return "配置已注入 / 1080p超分开关已关闭";
        }
        if (fps <= 0f) {
            return "配置已注入(fps未知,待底层SR确认)";
        }
        return "配置已注入+满足SR门槛(待底层SR确认)";
    }

    private static String buildReportLocked() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("=== DySrForce v4.4 最近 ").append(MAX_VIDEOS).append(" 条视频记录 ===\n");
        sb.append("生效补丁: ").append(formatMask(PATCH_MASK.get()))
                .append(" | 累计改写/缓存命中: ").append(OVERRIDE_HITS.get()).append(" 次\n");
        sb.append("门槛规则: maxFps=").append(sMaxFps)
                .append(" maxTemp=").append(sMaxTempC)
                .append("C minBat=").append(sMinBatPct)
                .append("% 1080pSR=").append(sEnable1080pSr).append("\n");
        sb.append("----------------------------------------------\n");
        if (RING.isEmpty()) {
            sb.append("(暂无 MediaCodec 视频会话；若走 ByteVC2 软解或复用解码器不会新增条目)\n");
        } else {
            for (String line : RING) {
                sb.append(line).append('\n');
            }
        }
        sb.append("注: 本记录验证的是 Keva 配置注入与单条视频门槛状态，不直接等价于底层 BMF 着色器渲染结果。\n");
        return sb.toString();
    }

    private static String formatMask(int mask) {
        if (mask == 0) return "无";
        StringBuilder sb = new StringBuilder(64);
        appendFlag(sb, mask, FLAG_SR_BOOL, "srBool");
        appendFlag(sb, mask, FLAG_1080P_SR, "1080pSR");
        appendFlag(sb, mask, FLAG_GEAR, "gear");
        appendFlag(sb, mask, FLAG_VC2DEC, "vc2dec");
        appendFlag(sb, mask, FLAG_DECODE_FILTER, "decodeFilter");
        appendFlag(sb, mask, FLAG_DOWN_GRATE, "no720->540");
        appendFlag(sb, mask, FLAG_TEMP, "temp");
        appendFlag(sb, mask, FLAG_BAT, "bat");
        appendFlag(sb, mask, FLAG_BITRATE, "bitrate");
        appendFlag(sb, mask, FLAG_SR_SUB, "srSub");
        appendFlag(sb, mask, FLAG_1080P_CAP, "cap1080");
        return sb.toString();
    }

    private static void appendFlag(StringBuilder sb, int mask, int bit, String label) {
        if ((mask & bit) != 0) {
            if (sb.length() > 0) sb.append(',');
            sb.append(label);
        }
    }

    private static void refreshBatteryIfNeeded(long now) {
        if (now - sLastBatReadMs < BAT_CACHE_MS) return;
        Application app = AndroidAppHelper.currentApplication();
        if (app == null) return;
        try {
            Intent bat = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bat != null) {
                sLastBatReadMs = now;
                int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                sCachedBatPct = (level >= 0 && scale > 0) ? (level * 100 / scale) : -1;
                int tempDeci = bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
                sCachedTempC = tempDeci > 0 ? (tempDeci / 10.0f) : -1f;
            }
        } catch (Throwable ignored) {
            sLastBatReadMs = now;
        }
    }

    private static void flushAsync(final String content) {
        final Application app = AndroidAppHelper.currentApplication();
        if (app == null) return;
        try {
            IO_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        File ext = app.getExternalFilesDir(null);
                        final File dir = ext != null ? ext : app.getFilesDir();
                        if (dir == null) return;
                        if (!dir.exists()) {
                            //noinspection ResultOfMethodCallIgnored
                            dir.mkdirs();
                        }
                        File out = new File(dir, LOG_FILE_NAME);
                        File tmp = new File(dir, LOG_FILE_NAME + ".tmp");
                        FileOutputStream fos = null;
                        try {
                            fos = new FileOutputStream(tmp, false);
                            fos.write(content.getBytes(StandardCharsets.UTF_8));
                            fos.flush();
                        } finally {
                            if (fos != null) {
                                try {
                                    fos.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        if (!tmp.renameTo(out)) {
                            FileOutputStream fos2 = null;
                            try {
                                fos2 = new FileOutputStream(out, false);
                                fos2.write(content.getBytes(StandardCharsets.UTF_8));
                                fos2.flush();
                            } finally {
                                if (fos2 != null) {
                                    try {
                                        fos2.close();
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                        }
                        if (!sLoggedPath) {
                            sLoggedPath = true;
                            XposedBridge.log(TAG + ": last10 log path = " + out.getAbsolutePath());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String readStringSafe(MediaFormat fmt, String key) {
        if (!fmt.containsKey(key)) return null;
        try {
            return fmt.getString(key);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readIntSafe(MediaFormat fmt, String key) {
        if (!fmt.containsKey(key)) return -1;
        try {
            return fmt.getInteger(key);
        } catch (Throwable ignored) {
            try {
                return Math.round(fmt.getFloat(key));
            } catch (Throwable ignored2) {
                return -1;
            }
        }
    }

    private static float readFloatSafe(MediaFormat fmt, String key) {
        if (!fmt.containsKey(key)) return -1f;
        try {
            return fmt.getFloat(key);
        } catch (Throwable ignored) {
            try {
                return (float) fmt.getInteger(key);
            } catch (Throwable ignored2) {
                return -1f;
            }
        }
    }
}
