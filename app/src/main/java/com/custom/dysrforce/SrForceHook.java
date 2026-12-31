package com.custom.dysrforce;

import java.lang.ref.SoftReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.json.JSONArray;
import org.json.JSONObject;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * DySrForce v4.2 - Unit-Safe, Low-Overhead Clarity + 30fps Eco SR Module (Douyin 40.6.0)
 *
 * Key upgrades over v4.1:
 *  1. Unit-safe battery & thermal patching:
 *     - patchBatteryThreshold() distinguishes decimal ratio (0..1 -> 0.20) vs percentage
 *       (1..100 -> 20) while leaving ambiguous integer 0/1 on generic keys untouched ([NOTE]).
 *     - patchMaxTemp() distinguishes Celsius (15..65 -> 38) vs 0.1 C (200..650 -> 380)
 *       and ignores <=0 / 100 / out-of-range sentinels ([NOTE]).
 *  2. Unlimited bitrate guard: raiseMaxBitrate() only raises positive ceilings (0 < cur < max)
 *     and preserves <= 0 ("unlimited") with [NOTE].
 *  3. Expanded KevaImpl hook coverage: adds getLong and all *JustDisk variants (12 method names),
 *     Long override branch, String branch for LOCK_DISABLE_DYNAMIC_OFF, param.args null guard,
 *     and explicit [WARN] if hooked method count == 0.
 *  4. Recursive gear patching & precise repo classification:
 *     - patchGearSettings() runs recursively inside nested JSON objects (and logs standalone
 *       root gear_set if nested), without touching default_gear_name.
 *     - classifyRepo() replaces substring "live" with explicit live-repo boundaries so repos
 *       like delivery/alive/keepalive are never skipped.
 *  5. Split log dedupe sets: LOGGED_CRIT (200) isolates overrides/warnings/[GEAR_RAW]/[SR_CFG]/
 *     [BITRATE_SEL] from LOGGED_DIAG (200) so diagnostic spam cannot drop critical logs.
 *  6. Hot-path power & memory optimizations:
 *     - Zero-alloc toLowerFast(), looksLikeJsonObject(), and bounded REPO_CLASS_CACHE (256).
 *     - Non-JSON strings skip cacheKey allocation & map locks; >256K-char JSON uses a separate
 *       8-entry SoftReference cache; cached[1] hit prevents double-parse when get* calls *JustDisk.
 *     - Tightened defaults: MAX_TEMP_C = 38, MIN_BATTERY = 0.20, MIN_BATTERY_PCT = 20.
 *     - DEBUG_LOG = false exits early on non-mutation non-String reads and skips maybeNativeSelect.
 */
public class SrForceHook implements IXposedHookLoadPackage {
    private static final String TARGET_PKG = "com.ss.android.ugc.aweme";
    private static final String TAG = "SRHookV4";

    // Switch to false and rebuild once verification is complete (lowest daily-use overhead).
    private static final boolean DEBUG_LOG = false;
    // Rolling last-10 video session recorder (XposedBridge.log + dysrforce_last10.txt)
    private static final boolean ENABLE_LAST10_LOG = true;

    // Clarity (#1) vs ~2W eco power (#2) switches
    private static final boolean ENABLE_1080P_SR = false; // Cap at 1080p.
    private static final int MAX_BITRATE_BPS = 20000000;              // 20 Mbps SR ceiling (does not force downloading 20 Mbps).
    private static final int MAX_FPS = 30;                            // Strict 30fps cap for SR (60fps skips SR).
    private static final int MAX_TEMP_C = 38;                         // Tightened eco thermal gate (31-38 C stays enabled).
    private static final double MIN_BATTERY = 0.20;                   // 20% eco battery floor (decimal ratio).
    private static final int MIN_BATTERY_PCT = 20;                    // 20% eco battery floor (integer percentage).
    private static final boolean DISABLE_AD_SR = true;                // Keep ad & splash ad SR off.
    private static final boolean DISABLE_FIRST_N_SKIP = false;        // Keep native cold-start skip (1).
    private static final boolean DISABLE_DECODE_TIME_FILTER = true;   // Prevent filtering out high-bitrate gears.
    private static final boolean PREFER_DEFINITION_GEAR_GROUP = true; // Avoid adapt_540/normal_540/normal_480.
    private static final boolean DISABLE_VC2DEC_SIMP_DOWNGRADE = true;// 17 -> 0; set false first in A/B if ByteVC2 soft-decode power rises.
    private static final boolean DISABLE_DECODE_TIME_BVC2 = true;   // Remove reward_calculator ByteVC2 decode-time penalty (set false in A/B if power rises).
    private static final boolean PATCH_SHARPE_STRATEGY = false;

    // Advanced overrides: leave -1 / false until exact enum values are confirmed from logs/binary.
    private static final boolean LOCK_DISABLE_DYNAMIC_OFF = false;
    private static final int OVERRIDE_SR_SCALE_TYPE = -1;             // -1 = keep native (observed: 1; exact enum unverified).
    private static final int OVERRIDE_SR_ALG_TYPE = -1;               // -1 = keep native (observed: 22; exact enum unverified).
    private static final int OVERRIDE_MULTI_SHARP_LEVEL = -1;         // -1 = keep native (exact enum unverified).

    private static final int MAX_CRIT_LOG_ENTRIES = 200;
    private static final int MAX_DIAG_LOG_ENTRIES = 200;
    private static final int LOG_CHUNK_SIZE = 420;
    private static final int LOG_MAX_CHUNKS = 12;
    private static final int MAX_RECURSION_DEPTH = 8;
    private static final int MAX_CACHE_ENTRIES = 32;
    private static final int MAX_LARGE_CACHE_ENTRIES = 2;
    private static final int LARGE_JSON_THRESHOLD = 256 * 1024;
    private static final int MAX_REPO_CLASS_CACHE = 256;

    private static final int REPO_UNKNOWN = 0;
    private static final int REPO_NORMAL = 1;
    private static final int REPO_LARGE_TARGET = 2;
    private static final int REPO_EXCLUDED = 3;

    private static final String[] REPO_NAME_FIELDS = {"mName", "mRepoName", "name"};
    private static final String[] HOOK_METHODS = {
            "getBoolean", "getBooleanJustDisk",
            "getInt", "getIntJustDisk",
            "getLong", "getLongJustDisk",
            "getFloat", "getFloatJustDisk",
            "getDouble", "getDoubleJustDisk",
            "getString", "getStringJustDisk"
    };

    private static final Set<String> LOGGED_CRIT =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> LOGGED_DIAG =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final ConcurrentHashMap<String, Integer> REPO_CLASS_CACHE =
            new ConcurrentHashMap<String, Integer>();

    // Bounded LRU cache for JSON <= 256K chars: "repo\0key" -> {orig, patched}
    private static final Map<String, String[]> PATCH_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, String[]>(MAX_CACHE_ENTRIES + 4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String[]> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            });

    // Separate SoftReference LRU cache for JSON > 256K chars to avoid pinning huge double copies
    private static final Map<String, SoftReference<String[]>> LARGE_PATCH_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<String, SoftReference<String[]>>(MAX_LARGE_CACHE_ENTRIES + 4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SoftReference<String[]>> eldest) {
                    return size() > MAX_LARGE_CACHE_ENTRIES;
                }
            });

    private static volatile Field sNameField;
    private static volatile boolean sNameFieldChecked = false;

    private static String toLowerFast(String s) {
        if (s == null) return "";
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                char[] chars = s.toCharArray();
                for (int j = i; j < len; j++) {
                    char cj = chars[j];
                    if (cj >= 'A' && cj <= 'Z') {
                        chars[j] = (char) (cj + 32);
                    }
                }
                return new String(chars);
            }
        }
        return s;
    }

    private static boolean looksLikeJsonObject(String s) {
        int start = 0;
        int end = s.length() - 1;
        while (start <= end && s.charAt(start) <= ' ') start++;
        while (end >= start && s.charAt(end) <= ' ') end--;
        return end - start >= 15 && s.charAt(start) == '{' && s.charAt(end) == '}';
    }

    private static final int MAX_ERR_LOG_ENTRIES = 20;
    private static final Set<String> LOGGED_ERR =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<Class<?>> HOOKED_KEVA_CLASSES =
            Collections.newSetFromMap(new WeakHashMap<Class<?>, Boolean>());

    private static void logErrOnce(String id, String msg) {
        if (LOGGED_ERR.size() >= MAX_ERR_LOG_ENTRIES) return;
        if (LOGGED_ERR.add(id)) {
            XposedBridge.log(TAG + " " + msg);
        }
    }

    private static void logCritOnce(String id, String msg) {
        if (!DEBUG_LOG || LOGGED_CRIT.size() >= MAX_CRIT_LOG_ENTRIES) return;
        if (LOGGED_CRIT.add(id)) {
            XposedBridge.log(TAG + " " + msg);
        }
    }

    private static void logDiagOnce(String id, String msg) {
        if (!DEBUG_LOG || LOGGED_DIAG.size() >= MAX_DIAG_LOG_ENTRIES) return;
        if (LOGGED_DIAG.add(id)) {
            XposedBridge.log(TAG + " " + msg);
        }
    }

    private static void logChunkedCrit(String id, String prefix, String content) {
        if (!DEBUG_LOG || content == null || LOGGED_CRIT.size() >= MAX_CRIT_LOG_ENTRIES) return;
        if (!LOGGED_CRIT.add(id)) return;
        int len = content.length();
        int chunks = Math.min(LOG_MAX_CHUNKS, (len + LOG_CHUNK_SIZE - 1) / LOG_CHUNK_SIZE);
        for (int i = 0; i < chunks; i++) {
            int start = i * LOG_CHUNK_SIZE;
            int end = Math.min(len, start + LOG_CHUNK_SIZE);
            String suffix = (i == chunks - 1 && end < len) ? "...(trunc)" : "";
            XposedBridge.log(TAG + " " + prefix + "[" + (i + 1) + "/" + chunks + "] "
                    + content.substring(start, end) + suffix);
        }
    }

    private static String getRepoName(Object kevaInstance) {
        if (kevaInstance == null) return null;
        if (!sNameFieldChecked) {
            synchronized (SrForceHook.class) {
                if (!sNameFieldChecked) {
                    Field found = null;
                    for (String candidate : REPO_NAME_FIELDS) {
                        Class<?> cls = kevaInstance.getClass();
                        while (cls != null && cls != Object.class) {
                            try {
                                Field f = cls.getDeclaredField(candidate);
                                if (f.getType() == String.class
                                        && !Modifier.isStatic(f.getModifiers())) {
                                    f.setAccessible(true);
                                    found = f;
                                    break;
                                }
                            } catch (Throwable ignored) {
                            }
                            cls = cls.getSuperclass();
                        }
                        if (found != null) break;
                    }
                    sNameField = found;
                    sNameFieldChecked = true;
                    if (found == null) {
                        // Always emit once even when DEBUG_LOG=false so obfuscation breaks are visible.
                        XposedBridge.log(TAG + " [WARN] KevaImpl repo name field not found on "
                                + kevaInstance.getClass().getName()
                                + " (enable_sr flips blocked; relying on key filters)");
                    } else {
                        logCritOnce("info:repo_field",
                                "[INFO] Using KevaImpl repo name field: " + found.getName());
                    }
                }
            }
        }
        if (sNameField == null) return null;
        try {
            Object val = sNameField.get(kevaInstance);
            return val instanceof String ? (String) val : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isLiveRepoName(String r) {
        return "live".equals(r)
                || r.startsWith("live_") || r.startsWith("live.") || r.startsWith("live-")
                || r.endsWith("_live") || r.endsWith(".live") || r.endsWith("-live")
                || r.contains("_live_") || r.contains(".live.") || r.contains("-live-")
                || r.contains("ttlive")
                || r.contains("livesdk")
                || r.contains("live_sdk")
                || r.contains("live_room")
                || r.contains("liveroom")
                || r.contains("live_player")
                || r.contains("liveplayer")
                || r.contains("webcast");
    }

    private static int classifyRepo(String repoName) {
        if (repoName == null || repoName.isEmpty()) return REPO_UNKNOWN;
        Integer cached = REPO_CLASS_CACHE.get(repoName);
        if (cached != null) return cached;

        String r = toLowerFast(repoName);
        int cls;
        if (isLiveRepoName(r)
                || r.contains("vesdk")
                || r.contains("ve_record")
                || r.contains("record")
                || r.contains("groupon")
                || r.contains("effect_config")
                || r.contains("studio_")
                || r.contains("camera")
                || r.contains("commerce")
                || r.contains("lynx")
                || r.contains("ad_sdk")
                || r.contains("music")) {
            cls = REPO_EXCLUDED;
        } else if (r.contains("settings_json")
                || r.contains("keva_player_setting_center")
                || r.contains("bitrate_manager_sp_rate_setting")
                || r.contains("key_settings_full_data")
                || r.contains("settings_big_key_keva")
                || r.contains("unregistered_config")) {
            cls = REPO_LARGE_TARGET;
        } else {
            cls = REPO_NORMAL;
        }

        if (REPO_CLASS_CACHE.size() < MAX_REPO_CLASS_CACHE) {
            REPO_CLASS_CACHE.put(repoName, cls);
        }
        return cls;
    }

    private static boolean isAdKey(String lk) {
        return "ad".equals(lk)
                || lk.startsWith("ad_")
                || lk.endsWith("_ad")
                || lk.contains("_ad_")
                || lk.contains("splash_ad")
                || lk.contains("feed_ad")
                || lk.contains("commerce_ad");
    }

    private static boolean isSharpeKey(String lk) {
        return lk.contains("sharpe_strategy")
                || lk.contains("sharpen_strategy")
                || lk.contains("sharpen_config");
    }

    private static boolean isNoiseLargeKey(String lk) {
        return lk.startsWith("effect_config_")
                || lk.startsWith("tools_record_")
                || lk.startsWith("studio_ai_")
                || lk.startsWith("groupon_tab_")
                || lk.startsWith("poi_detail_")
                || lk.startsWith("ugc_foot_")
                || lk.startsWith("ugc_karaoke_")
                || lk.startsWith("im_media_")
                || lk.startsWith("eccs_imsdk_")
                || lk.startsWith("social_activity_")
                || lk.startsWith("edit_cover_")
                || lk.startsWith("mgl_opt_");
    }

    private static boolean isExcludedKey(String lowerKey) {
        return lowerKey.startsWith("live_")
                || lowerKey.contains("_live")
                || lowerKey.contains("live_sdk")
                || lowerKey.contains("ttlive")
                || lowerKey.contains("ve_record")
                || lowerKey.contains("vesdk")
                || lowerKey.contains("hdr")
                || lowerKey.contains("super_frame")
                || lowerKey.contains("memc")
                || lowerKey.contains("frame_interp")
                || lowerKey.contains("audio_")
                || lowerKey.contains("upload_")
                || lowerKey.contains("publish_");
    }

    private static boolean isMutationKey(String lowerKey) {
        return "enable_sr".equals(lowerKey)
                || "enable_player_bmf_sr".equals(lowerKey)
                || "cold_boot_bmf_plugin_degrade".equals(lowerKey)
                || "player_sr_dynamic_control".equals(lowerKey)
                || "is_enable_dynamic_turn_on_off_super_resolution".equals(lowerKey)
                || "bmf_sr_scale_type".equals(lowerKey)
                || "sr_scale_type".equals(lowerKey)
                || "sr_alg_type".equals(lowerKey)
                || "permit_720_down_grate_540".equals(lowerKey)
                || "player_option_vc2dec_simp_downgrade".equals(lowerKey)
                || "playerkit_default_multi_sharp_level".equals(lowerKey)
                || "bitrate_manager_sp_rate_setting".equals(lowerKey);
    }

    private static boolean shouldInspectKey(int repoClass, String lowerKey, boolean isMut) {
        if (isMut || repoClass == REPO_LARGE_TARGET) return true;
        return lowerKey.contains("super_res")
                || lowerKey.contains("bmf_sr")
                || lowerKey.contains("sr_max_")
                || lowerKey.contains("sr_fps")
                || lowerKey.contains("sr_check_")
                || lowerKey.contains("sr_scale")
                || lowerKey.contains("sr_alg")
                || lowerKey.contains("sr_model")
                || lowerKey.contains("sharp")
                || lowerKey.contains("vc2dec")
                || lowerKey.contains("bitrate")
                || lowerKey.contains("gear")
                || lowerKey.contains("down_grate")
                || lowerKey.contains("decode_time_filter")
                || lowerKey.contains("min_resolution")
                || lowerKey.contains("default_quality")
                || lowerKey.contains("device_score")
                || lowerKey.contains("overall_score")
                || lowerKey.contains("vod_strategy")
                || lowerKey.contains("rate_setting")
                || lowerKey.contains("vc2_lower_render")
                || lowerKey.contains("decode_time_bvc2")
                || lowerKey.contains("266_sr");
    }

    /**
     * Preserves original JSON type when flipping a boolean or 0/1 integer flag.
     */
    private static boolean setFlag(JSONObject obj, String key, boolean target) throws Exception {
        if (obj == null || !obj.has(key)) return false;
        Object raw = obj.opt(key);
        if (raw instanceof Boolean) {
            if ((Boolean) raw != target) {
                obj.put(key, target);
                return true;
            }
        } else if (raw instanceof Number) {
            int cur = ((Number) raw).intValue();
            int want = target ? 1 : 0;
            if ((target && cur == 0) || (!target && cur != 0)) {
                obj.put(key, want);
                return true;
            }
        }
        return false;
    }

    /**
     * Unit-safe battery floor patching:
     *  - Float/Double 0..1 -> MIN_BATTERY (0.20); (1..100] -> (double) MIN_BATTERY_PCT (20.0).
     *  - Integer/Long 1..100 -> MIN_BATTERY_PCT (20), except ambiguous integer 0/1 on generic keys
     *    (kept untouched with [NOTE] so a ratio "1" meaning 100% is never flipped into 20.0).
     */
    private static boolean patchBatteryThreshold(JSONObject obj, String key, String path) throws Exception {
        if (obj == null || !obj.has(key)) return false;
        Object raw = obj.opt(key);
        if (!(raw instanceof Number)) return false;
        double val = ((Number) raw).doubleValue();
        if (Double.isNaN(val) || Double.isInfinite(val)) return false;
        if (val < 0.0 || val > 100.0) {
            logCritOnce("note:bat:" + path + ":" + key + ":" + raw,
                    "[NOTE] keeping out-of-range battery threshold " + path + "." + key + "=" + raw);
            return false;
        }

        boolean isFloat = (raw instanceof Double || raw instanceof Float);
        if (isFloat) {
            if (val <= 1.0) {
                if (Math.abs(val - MIN_BATTERY) > 0.0001) {
                    obj.put(key, MIN_BATTERY);
                    if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_BAT);
                    return true;
                }
            } else {
                double pctTarget = (double) MIN_BATTERY_PCT;
                if (Math.abs(val - pctTarget) > 0.0001) {
                    obj.put(key, pctTarget);
                    if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_BAT);
                    return true;
                }
            }
            return false;
        }

        // Integer / Long / Short / Byte
        long iv = ((Number) raw).longValue();
        if ("min_battery_level".equals(key)) {
            if (iv != MIN_BATTERY_PCT) {
                obj.put(key, MIN_BATTERY_PCT);
                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_BAT);
                return true;
            }
            return false;
        }
        if (iv <= 1L) {
            logCritOnce("note:bat_ambig:" + path + ":" + key + ":" + raw,
                    "[NOTE] keeping ambiguous integer battery threshold " + path + "." + key + "=" + raw);
            return false;
        }
        if (iv != MIN_BATTERY_PCT) {
            obj.put(key, MIN_BATTERY_PCT);
            if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_BAT);
            return true;
        }
        return false;
    }

    /**
     * Unit-safe thermal threshold patching:
     *  - 15..65 -> Celsius (MAX_TEMP_C = 38)
     *  - 200..650 -> deci-Celsius (MAX_TEMP_C * 10 = 380)
     *  - Out-of-range sentinels (<=0, 100, >650) stay untouched with [NOTE].
     */
    private static boolean patchMaxTemp(JSONObject obj, String key, String path) throws Exception {
        if (obj == null || !obj.has(key)) return false;
        Object raw = obj.opt(key);
        if (!(raw instanceof Number)) return false;
        double cur = ((Number) raw).doubleValue();
        if (Double.isNaN(cur) || Double.isInfinite(cur)) return false;

        boolean isFloat = (raw instanceof Double || raw instanceof Float);
        if (cur >= 15.0 && cur <= 65.0) {
            double target = (double) MAX_TEMP_C;
            if (Math.abs(cur - target) > 0.0001) {
                obj.put(key, isFloat ? (Object) target : (Object) MAX_TEMP_C);
                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_TEMP);
                return true;
            }
            return false;
        }
        if (cur >= 200.0 && cur <= 650.0) {
            int targetDeci = MAX_TEMP_C * 10;
            double target = (double) targetDeci;
            if (Math.abs(cur - target) > 0.0001) {
                obj.put(key, isFloat ? (Object) target : (Object) targetDeci);
                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_TEMP);
                return true;
            }
            return false;
        }
        logCritOnce("note:tmp:" + path + ":" + key + ":" + raw,
                "[NOTE] keeping sentinel/unknown-unit temp " + path + "." + key + "=" + raw);
        return false;
    }

    /**
     * Raises positive bitrate caps only; keeps <= 0 ("unlimited") intact with [NOTE].
     */
    private static boolean raiseMaxBitrate(JSONObject obj, String key, String path) throws Exception {
        if (obj == null || !obj.has(key)) return false;
        Object raw = obj.opt(key);
        if (!(raw instanceof Number)) return false;
        double cur = ((Number) raw).doubleValue();
        if (Double.isNaN(cur) || Double.isInfinite(cur)) return false;
        if (cur <= 0.0) {
            logCritOnce("note:mb:" + path + ":" + key + ":" + raw,
                    "[NOTE] keeping unlimited/non-positive " + path + "." + key + "=" + raw);
            return false;
        }
        if (cur < 10000.0) {
            logCritOnce("note:mb_low:" + path + ":" + key + ":" + raw,
                    "[NOTE] unexpectedly low bitrate unit? " + path + "." + key + "=" + raw);
        }
        if (cur < (double) MAX_BITRATE_BPS) {
            boolean isFloat = (raw instanceof Double || raw instanceof Float);
            obj.put(key, isFloat ? (Object) ((double) MAX_BITRATE_BPS) : (Object) MAX_BITRATE_BPS);
            if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_BITRATE);
            return true;
        }
        return false;
    }

    private static boolean patchCommonCheck(JSONObject common, String path) throws Exception {
        if (common == null) return false;
        boolean changed = false;
        changed |= patchMaxTemp(common, "max_battery_temperature", path);
        changed |= patchMaxTemp(common, "max_battery_temperature_charging", path);
        changed |= patchBatteryThreshold(common, "min_battery", path);
        if (common.has("min_device_score")
                && common.optDouble("min_device_score", -2) > -2) {
            common.put("min_device_score", -2);
            if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_SUB);
            changed = true;
        }
        if (DISABLE_FIRST_N_SKIP && common.has("forbid_first_n_videos")
                && common.optInt("forbid_first_n_videos", 0) > 0) {
            common.put("forbid_first_n_videos", 0);
            if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_BOOL);
            changed = true;
        }
        return changed;
    }

    private static boolean enforceMaxFps(JSONObject obj) throws Exception {
        if (obj == null || !obj.has("max_fps")) return false;
        Object raw = obj.opt("max_fps");
        if (raw instanceof Number && ((Number) raw).intValue() != MAX_FPS) {
            obj.put("max_fps", MAX_FPS);
            if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_SUB);
            return true;
        }
        return false;
    }

    private static boolean patchPlayerCheckConfig(JSONObject root, String path) throws Exception {
        boolean changed = false;

        if (root.has("bitrate_1080_check")) {
            JSONObject b1080 = root.optJSONObject("bitrate_1080_check");
            if (b1080 != null) {
                boolean b1080Changed = setFlag(b1080, "enable_sr", ENABLE_1080P_SR);
                if (ENABLE_LAST10_LOG && b1080Changed && ENABLE_1080P_SR) {
                    VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_1080P_SR);
                } else if (ENABLE_LAST10_LOG && b1080Changed) {
                    VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_1080P_CAP);
                }
                changed |= b1080Changed;
                if (ENABLE_1080P_SR) {
                    String p = path + ".bitrate_1080_check";
                    changed |= raiseMaxBitrate(b1080, "max_bitrate", p);
                    changed |= enforceMaxFps(b1080);
                    changed |= patchCommonCheck(b1080, p);
                    changed |= patchCommonCheck(b1080.optJSONObject("common_check"), p + ".common_check");
                }
            }
        }

        if (root.has("bitrate_check")) {
            JSONObject bCheck = root.optJSONObject("bitrate_check");
            if (bCheck != null) {
                String p = path + ".bitrate_check";
                boolean bCheckChanged = setFlag(bCheck, "enable_sr", true);
                if (ENABLE_LAST10_LOG && bCheckChanged) {
                    VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_BOOL);
                }
                changed |= bCheckChanged;
                changed |= raiseMaxBitrate(bCheck, "max_bitrate", p);
                changed |= enforceMaxFps(bCheck);
                changed |= setFlag(bCheck, "allow_hdr_video", false);
                changed |= patchCommonCheck(bCheck, p);
                changed |= patchCommonCheck(bCheck.optJSONObject("common_check"), p + ".common_check");
            }
        }

        changed |= patchCommonCheck(root.optJSONObject("common_check"), path + ".common_check");
        return changed;
    }

    private static boolean patchStrategyV2(JSONObject strat, String path) throws Exception {
        boolean changed = false;
        boolean stratFlagChanged = false;
        changed |= patchBatteryThreshold(strat, "battery_percent_threshold", path);
        if (DISABLE_FIRST_N_SKIP && strat.has("close_sr_for_first_n_videos")
                && strat.optInt("close_sr_for_first_n_videos", 0) > 0) {
            strat.put("close_sr_for_first_n_videos", 0);
            stratFlagChanged = true;
        }
        if (DISABLE_AD_SR) {
            stratFlagChanged |= setFlag(strat, "ad_sr", false);
        }
        stratFlagChanged |= setFlag(strat, "splash_ad_sr", false);
        stratFlagChanged |= setFlag(strat, "dash_sr", true);
        stratFlagChanged |= setFlag(strat, "enable_266_sr", true);
        if (ENABLE_LAST10_LOG && stratFlagChanged) {
            VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_BOOL);
        }
        return changed || stratFlagChanged;
    }

    private static boolean patchDecodeTimeFilter(JSONObject filterObj) throws Exception {
        if (filterObj == null) return false;
        if (DISABLE_DECODE_TIME_FILTER) {
            boolean c = setFlag(filterObj, "enable", false);
            if (ENABLE_LAST10_LOG && c) {
                VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_DECODE_FILTER);
            }
            return c;
        }
        return false;
    }

    private static boolean patchGearSettings(String repoName, String path, JSONObject gearObj) throws Exception {
        logChunkedCrit("gear:" + path, "[GEAR_RAW] " + repoName + "/" + path, gearObj.toString());
        if (!PREFER_DEFINITION_GEAR_GROUP) return false;

        boolean changed = false;
        if (gearObj.has("definition_gear_group") && gearObj.has("default_gear_group")) {
            JSONObject defGroup = gearObj.optJSONObject("definition_gear_group");
            if (defGroup != null) {
                JSONArray arr = defGroup.optJSONArray("gear_group");
                boolean has720 = false;
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        String g = arr.optString(i, "");
                        if (g.contains("720") || g.contains("1080")) {
                            has720 = true;
                            break;
                        }
                    }
                }
                String curDefault = gearObj.optString("default_gear_group", "");
                if (has720 && "adaptive_gear_group".equals(curDefault)) {
                    gearObj.put("default_gear_group", "definition_gear_group");
                    if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_GEAR);
                    changed = true;
                }
            }
        }
        return changed;
    }

    private static boolean patchNestedTargets(String repoName, String key, JSONObject obj, int depth,
                                              boolean wantCheck, boolean wantStrat,
                                              boolean wantDownGrate, boolean wantDecodeFilter,
                                              boolean wantSrSub, boolean wantVc2Simp,
                                              boolean wantGear) throws Exception {
        if (obj == null || depth > MAX_RECURSION_DEPTH) return false;
        boolean changed = false;

        if (wantCheck && (obj.has("bitrate_check") || obj.has("bitrate_1080_check"))) {
            changed |= patchPlayerCheckConfig(obj, key);
        }
        if (wantStrat && (obj.has("close_sr_for_first_n_videos")
                || (obj.has("battery_percent_threshold")
                && (obj.has("ad_sr") || obj.has("splash_ad_sr")
                || obj.has("dash_sr") || obj.has("enable_266_sr"))))) {
            changed |= patchStrategyV2(obj, key);
        }
        if (wantDownGrate && obj.has("permit_720_down_grate_540")) {
            boolean dg = setFlag(obj, "permit_720_down_grate_540", false);
            if (ENABLE_LAST10_LOG && dg) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_DOWN_GRATE);
            changed |= dg;
        }
        if (wantDecodeFilter) {
            if (DISABLE_DECODE_TIME_BVC2 && obj.has("enable_decode_time_bvc2")) {
                boolean bvcDt = setFlag(obj, "enable_decode_time_bvc2", false);
                if (ENABLE_LAST10_LOG && bvcDt) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_DECODE_FILTER);
                changed |= bvcDt;
            }
            if (obj.has("decode_time_filter")) {
                changed |= patchDecodeTimeFilter(obj.optJSONObject("decode_time_filter"));
            }
            if (obj.has("decode_time_threshold") && obj.has("bitrate_range")) {
                changed |= patchDecodeTimeFilter(obj);
            }
        }
        if (wantVc2Simp && !obj.has("libra_key") && obj.has("player_option_vc2dec_simp_downgrade")) {
            Object val = obj.opt("player_option_vc2dec_simp_downgrade");
            if (val instanceof Number && ((Number) val).doubleValue() != 0.0) {
                obj.put("player_option_vc2dec_simp_downgrade", 0);
                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_VC2DEC);
                changed = true;
            }
        }
        if (wantGear && obj.has("default_gear_group")
                && (obj.has("definition_gear_group") || obj.has("adaptive_gear_group"))) {
            changed |= patchGearSettings(repoName, key, obj);
        }
        if (wantSrSub && (obj.has("sr_scale_type") || obj.has("sr_alg_type"))) {
            logChunkedCrit("srsub:" + key + ":" + depth,
                    "[SR_CFG] " + repoName + "/" + key, obj.toString());
            changed |= patchBatteryThreshold(obj, "min_battery_level", key);
            changed |= patchBatteryThreshold(obj, "min_battery", key);
            changed |= patchMaxTemp(obj, "max_battery_temperature", key);
            changed |= patchMaxTemp(obj, "max_battery_temperature_charging", key);
            if (OVERRIDE_SR_SCALE_TYPE >= 0 && obj.has("sr_scale_type")
                    && obj.optInt("sr_scale_type", OVERRIDE_SR_SCALE_TYPE) != OVERRIDE_SR_SCALE_TYPE) {
                obj.put("sr_scale_type", OVERRIDE_SR_SCALE_TYPE);
                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_SUB);
                changed = true;
            }
            if (OVERRIDE_SR_ALG_TYPE >= 0 && obj.has("sr_alg_type")
                    && obj.optInt("sr_alg_type", OVERRIDE_SR_ALG_TYPE) != OVERRIDE_SR_ALG_TYPE) {
                obj.put("sr_alg_type", OVERRIDE_SR_ALG_TYPE);
                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_SUB);
                changed = true;
            }
        }

        if (depth >= MAX_RECURSION_DEPTH) return changed;

        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            String k = it.next();
            String lk = toLowerFast(k);
            if (isExcludedKey(lk) || isAdKey(lk)) continue;
            if (!PATCH_SHARPE_STRATEGY && isSharpeKey(lk)) continue;
            if (isNoiseLargeKey(lk)) continue;
            Object child = obj.opt(k);
            if (child instanceof JSONObject) {
                changed |= patchNestedTargets(repoName, key + "." + k, (JSONObject) child, depth + 1,
                        wantCheck, wantStrat, wantDownGrate, wantDecodeFilter, wantSrSub, wantVc2Simp, wantGear);
            }
        }
        return changed;
    }

    private static String[] getCachedPair(String cacheKey, boolean isLarge) {
        if (isLarge) {
            SoftReference<String[]> ref = LARGE_PATCH_CACHE.get(cacheKey);
            return ref != null ? ref.get() : null;
        }
        return PATCH_CACHE.get(cacheKey);
    }

    private static void putCachedPair(String cacheKey, String orig, String out, boolean isLarge) {
        String[] pair = new String[]{orig, out};
        if (isLarge) {
            LARGE_PATCH_CACHE.put(cacheKey, new SoftReference<String[]>(pair));
        } else {
            PATCH_CACHE.put(cacheKey, pair);
        }
    }

    private static String patchJsonIfNeeded(String repoName, String key, String orig) {
        // Zero-alloc early exit for empty, short, or non-JSON strings before cacheKey/lock.
        if (orig == null || orig.length() < 16 || orig.indexOf('{') < 0 || !looksLikeJsonObject(orig)) {
            return orig;
        }
        if (!PATCH_SHARPE_STRATEGY && key != null
                && isSharpeKey(toLowerFast(key))) {
            return orig;
        }

        boolean isLarge = orig.length() > LARGE_JSON_THRESHOLD;
        String cacheKey = (repoName == null ? "" : repoName) + "\0" + key;
        String[] cached = getCachedPair(cacheKey, isLarge);
        if (cached != null) {
            if (cached[0] == orig || cached[0].equals(orig)) {
                if (ENABLE_LAST10_LOG && cached[1] != cached[0]) {
                    VideoLogRecorder.markOverrideHit();
                }
                return cached[1];
            }
            // If outer get* delegates to *JustDisk and receives the already-patched string,
            // return it immediately without clobbering {orig -> out} in the cache.
            if (cached[1] != cached[0] && (cached[1] == orig || cached[1].equals(orig))) {
                return orig;
            }
        }

        boolean maybeCheck = orig.contains("\"bitrate_check\"")
                || orig.contains("\"bitrate_1080_check\"");
        boolean maybeStrat = orig.contains("\"super_resolution_strategy_v2\"")
                || orig.contains("\"close_sr_for_first_n_videos\"")
                || orig.contains("\"splash_ad_sr\"");
        boolean maybeDecodeFilter = (DISABLE_DECODE_TIME_FILTER
                && (orig.contains("\"decode_time_filter\"")
                || (orig.contains("\"decode_time_threshold\"") && orig.contains("\"bitrate_range\""))))
                || (DISABLE_DECODE_TIME_BVC2 && orig.contains("\"enable_decode_time_bvc2\""));
        boolean maybeDownGrate = orig.contains("\"permit_720_down_grate_540\"");
        boolean maybeGear = (PREFER_DEFINITION_GEAR_GROUP || DEBUG_LOG)
                && orig.contains("\"default_gear_group\"")
                && (orig.contains("\"definition_gear_group\"") || orig.contains("\"adaptive_gear_group\""));
        boolean maybeSrSub = orig.contains("\"sr_scale_type\"")
                || orig.contains("\"sr_alg_type\"");
        boolean maybeNativeSelect = DEBUG_LOG && !isLarge
                && (orig.contains("\"curve_select_param\"") || orig.contains("\"basic_curve\""));
        boolean maybeVc2Simp = DISABLE_VC2DEC_SIMP_DOWNGRADE
                && orig.contains("\"player_option_vc2dec_simp_downgrade\"");

        if (!maybeCheck && !maybeStrat && !maybeDecodeFilter && !maybeDownGrate
                && !maybeGear && !maybeSrSub && !maybeNativeSelect && !maybeVc2Simp) {
            return orig;
        }

        String trimmed = orig.trim();
        try {
            JSONObject root = new JSONObject(trimmed);
            boolean changed = false;

            if (maybeCheck || maybeStrat || maybeDownGrate || maybeDecodeFilter
                    || maybeSrSub || maybeVc2Simp || maybeGear) {
                changed |= patchNestedTargets(repoName, key, root, 0,
                        maybeCheck, maybeStrat, maybeDownGrate, maybeDecodeFilter,
                        maybeSrSub, maybeVc2Simp, maybeGear);
            }

            if (maybeGear && DEBUG_LOG && root.has("gear_set") && !root.has("default_gear_group")) {
                JSONObject gearSet = root.optJSONObject("gear_set");
                if (gearSet != null) {
                    logChunkedCrit("gearset:" + key,
                            "[GEAR_RAW] " + repoName + "/" + key + ".gear_set", gearSet.toString());
                }
            }

            if (maybeNativeSelect) {
                logChunkedCrit("sel:" + key, "[BITRATE_SEL] " + repoName + "/" + key, root.toString());
            }

            String out = changed ? root.toString() : orig;
            putCachedPair(cacheKey, orig, out, isLarge);
            return out;
        } catch (Throwable t) {
            logErrOnce("err:" + key, "[JSON_ERR] " + key + ": " + t.getMessage());
            return orig;
        }
    }

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName) || !TARGET_PKG.equals(lpparam.processName)) {
            return;
        }

        if (ENABLE_LAST10_LOG) {
            VideoLogRecorder.setEnabled(true);
            VideoLogRecorder.install(MAX_FPS, MAX_TEMP_C, MIN_BATTERY_PCT, ENABLE_1080P_SR);
        }

        Class<?> kevaImpl = XposedHelpers.findClassIfExists(
                "com.bytedance.keva.KevaImpl", lpparam.classLoader);
        if (kevaImpl == null) {
            XposedBridge.log(TAG + " [WARN] KevaImpl not found (obfuscated?)");
            return;
        }
        synchronized (HOOKED_KEVA_CLASSES) {
            if (!HOOKED_KEVA_CLASSES.add(kevaImpl)) {
                return;
            }
        }

        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param == null || param.hasThrowable() || param.args == null || param.args.length < 1
                        || !(param.args[0] instanceof String)) {
                    return;
                }
                Object res = param.getResult();
                if (res == null) return;

                String key = (String) param.args[0];
                String lowerKey = toLowerFast(key);
                boolean isMut = isMutationKey(lowerKey);

                // In daily-use mode (DEBUG_LOG=false), skip reflection & repo lookup for non-mutation primitives.
                if (!DEBUG_LOG && !isMut && !(res instanceof String)) return;
                if (isExcludedKey(lowerKey)) return;

                if (!DEBUG_LOG && !isMut && res instanceof String) {
                    String s = (String) res;
                    if (s.length() < 16 || s.indexOf('{') < 0) return;
                }

                String repoName = getRepoName(param.thisObject);
                int repoClass = classifyRepo(repoName);
                if (repoClass == REPO_EXCLUDED) return;
                if (!shouldInspectKey(repoClass, lowerKey, isMut)) return;

                boolean largeOrUnknown = (repoClass == REPO_UNKNOWN || repoClass == REPO_LARGE_TARGET);

                if (res instanceof Boolean) {
                    boolean orig = (Boolean) res;
                    boolean target = orig;
                    if (("enable_sr".equals(lowerKey) || "enable_player_bmf_sr".equals(lowerKey))
                            && repoClass != REPO_UNKNOWN) {
                        target = true;
                    } else if ("cold_boot_bmf_plugin_degrade".equals(lowerKey)
                            || "permit_720_down_grate_540".equals(lowerKey)) {
                        target = false;
                    } else if (LOCK_DISABLE_DYNAMIC_OFF
                            && "is_enable_dynamic_turn_on_off_super_resolution".equals(lowerKey)) {
                        target = false;
                    }
                    if (target != orig) {
                        param.setResult(target);
                        if (ENABLE_LAST10_LOG) {
                            VideoLogRecorder.markPatch("permit_720_down_grate_540".equals(lowerKey)
                                    ? VideoLogRecorder.FLAG_DOWN_GRATE
                                    : VideoLogRecorder.FLAG_SR_BOOL);
                        }
                        logCritOnce("bo:" + key, "[BOOL_OVR] " + repoName + "/" + key + ": " + orig + " -> " + target);
                    } else if (DEBUG_LOG && (isMut || !largeOrUnknown)) {
                        logDiagOnce("b:" + key, "[BOOL] " + repoName + "/" + key + " = " + orig);
                    }
                } else if (res instanceof Integer) {
                    int orig = (Integer) res;
                    int target = orig;
                    if ("cold_boot_bmf_plugin_degrade".equals(lowerKey)) {
                        target = 0;
                    } else if (DISABLE_VC2DEC_SIMP_DOWNGRADE
                            && "player_option_vc2dec_simp_downgrade".equals(lowerKey)) {
                        target = 0;
                    } else if (LOCK_DISABLE_DYNAMIC_OFF && "player_sr_dynamic_control".equals(lowerKey)) {
                        target = 0;
                    } else if (OVERRIDE_SR_SCALE_TYPE >= 0
                            && ("bmf_sr_scale_type".equals(lowerKey) || "sr_scale_type".equals(lowerKey))) {
                        target = OVERRIDE_SR_SCALE_TYPE;
                    } else if (OVERRIDE_SR_ALG_TYPE >= 0 && "sr_alg_type".equals(lowerKey)) {
                        target = OVERRIDE_SR_ALG_TYPE;
                    } else if (OVERRIDE_MULTI_SHARP_LEVEL >= 0
                            && "playerkit_default_multi_sharp_level".equals(lowerKey)) {
                        target = OVERRIDE_MULTI_SHARP_LEVEL;
                    }
                    if (target != orig) {
                        param.setResult(target);
                        if (ENABLE_LAST10_LOG) {
                            int fl = "player_option_vc2dec_simp_downgrade".equals(lowerKey)
                                    ? VideoLogRecorder.FLAG_VC2DEC
                                    : ("cold_boot_bmf_plugin_degrade".equals(lowerKey)
                                    ? VideoLogRecorder.FLAG_SR_BOOL
                                    : VideoLogRecorder.FLAG_SR_SUB);
                            VideoLogRecorder.markPatch(fl);
                        }
                        logCritOnce("io:" + key, "[INT_OVR] " + repoName + "/" + key + ": " + orig + " -> " + target);
                    } else if (DEBUG_LOG && (isMut || !largeOrUnknown)) {
                        logDiagOnce("i:" + key, "[INT] " + repoName + "/" + key + " = " + orig);
                    }
                } else if (res instanceof Long) {
                    long orig = (Long) res;
                    long target = orig;
                    if ("cold_boot_bmf_plugin_degrade".equals(lowerKey)) {
                        target = 0L;
                    } else if (DISABLE_VC2DEC_SIMP_DOWNGRADE
                            && "player_option_vc2dec_simp_downgrade".equals(lowerKey)) {
                        target = 0L;
                    } else if (LOCK_DISABLE_DYNAMIC_OFF && "player_sr_dynamic_control".equals(lowerKey)) {
                        target = 0L;
                    } else if (OVERRIDE_SR_SCALE_TYPE >= 0
                            && ("bmf_sr_scale_type".equals(lowerKey) || "sr_scale_type".equals(lowerKey))) {
                        target = (long) OVERRIDE_SR_SCALE_TYPE;
                    } else if (OVERRIDE_SR_ALG_TYPE >= 0 && "sr_alg_type".equals(lowerKey)) {
                        target = (long) OVERRIDE_SR_ALG_TYPE;
                    } else if (OVERRIDE_MULTI_SHARP_LEVEL >= 0
                            && "playerkit_default_multi_sharp_level".equals(lowerKey)) {
                        target = (long) OVERRIDE_MULTI_SHARP_LEVEL;
                    }
                    if (target != orig) {
                        param.setResult(target);
                        if (ENABLE_LAST10_LOG) {
                            int fl = "player_option_vc2dec_simp_downgrade".equals(lowerKey)
                                    ? VideoLogRecorder.FLAG_VC2DEC
                                    : ("cold_boot_bmf_plugin_degrade".equals(lowerKey)
                                    ? VideoLogRecorder.FLAG_SR_BOOL
                                    : VideoLogRecorder.FLAG_SR_SUB);
                            VideoLogRecorder.markPatch(fl);
                        }
                        logCritOnce("lo:" + key, "[LONG_OVR] " + repoName + "/" + key + ": " + orig + " -> " + target);
                    } else if (DEBUG_LOG && (isMut || !largeOrUnknown)) {
                        logDiagOnce("l:" + key, "[LONG] " + repoName + "/" + key + " = " + orig);
                    }
                } else if (res instanceof Float) {
                    if (DEBUG_LOG && (!largeOrUnknown || isMut)) {
                        logDiagOnce("f:" + key, "[FLT] " + repoName + "/" + key + " = " + res);
                    }
                } else if (res instanceof Double) {
                    if (DEBUG_LOG && (!largeOrUnknown || isMut)) {
                        logDiagOnce("d:" + key, "[DBL] " + repoName + "/" + key + " = " + res);
                    }
                } else if (res instanceof String) {
                    String orig = (String) res;
                    if (LOCK_DISABLE_DYNAMIC_OFF
                            && "is_enable_dynamic_turn_on_off_super_resolution".equals(lowerKey)
                            && "true".equalsIgnoreCase(orig.trim())) {
                        param.setResult("false");
                        if (ENABLE_LAST10_LOG) {
                            VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_BOOL);
                        }
                        logCritOnce("so:" + key, "[STR_OVR] " + repoName + "/" + key + ": " + orig + " -> false");
                        return;
                    }
                    if (isMut) {
                        if (DISABLE_VC2DEC_SIMP_DOWNGRADE && "player_option_vc2dec_simp_downgrade".equals(lowerKey)) {
                            String t = orig.trim();
                            if (!t.isEmpty() && !"0".equals(t) && !"--KEVA_EMPTY_OBJECT--".equals(t)) {
                                try {
                                    double dv = Double.parseDouble(t);
                                    if (dv != 0.0 && !Double.isNaN(dv) && !Double.isInfinite(dv)) {
                                        param.setResult("0");
                                        if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_VC2DEC);
                                        logCritOnce("so:" + key, "[STR_OVR] " + repoName + "/" + key + ": " + orig + " -> 0");
                                        return;
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        } else if (OVERRIDE_SR_SCALE_TYPE >= 0
                                && ("bmf_sr_scale_type".equals(lowerKey) || "sr_scale_type".equals(lowerKey))) {
                            String targetStr = String.valueOf(OVERRIDE_SR_SCALE_TYPE);
                            if (!targetStr.equals(orig.trim())) {
                                param.setResult(targetStr);
                                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_SUB);
                                logCritOnce("so:" + key, "[STR_OVR] " + repoName + "/" + key + ": " + orig + " -> " + targetStr);
                                return;
                            }
                        } else if (OVERRIDE_SR_ALG_TYPE >= 0 && "sr_alg_type".equals(lowerKey)) {
                            String targetStr = String.valueOf(OVERRIDE_SR_ALG_TYPE);
                            if (!targetStr.equals(orig.trim())) {
                                param.setResult(targetStr);
                                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_SUB);
                                logCritOnce("so:" + key, "[STR_OVR] " + repoName + "/" + key + ": " + orig + " -> " + targetStr);
                                return;
                            }
                        } else if (OVERRIDE_MULTI_SHARP_LEVEL >= 0
                                && "playerkit_default_multi_sharp_level".equals(lowerKey)) {
                            String targetStr = String.valueOf(OVERRIDE_MULTI_SHARP_LEVEL);
                            if (!targetStr.equals(orig.trim())) {
                                param.setResult(targetStr);
                                if (ENABLE_LAST10_LOG) VideoLogRecorder.markPatch(VideoLogRecorder.FLAG_SR_SUB);
                                logCritOnce("so:" + key, "[STR_OVR] " + repoName + "/" + key + ": " + orig + " -> " + targetStr);
                                return;
                            }
                        }
                    }
                    String patched = patchJsonIfNeeded(repoName, key, orig);
                    if (patched != orig && !patched.equals(orig)) {
                        param.setResult(patched);
                        String preview = patched.length() > 420 ? patched.substring(0, 420) + "..." : patched;
                        logCritOnce("so:" + key, "[STR_OVR] " + repoName + "/" + key + " -> " + preview);
                    } else if (DEBUG_LOG && (isMut || (!largeOrUnknown && lowerKey.contains("sr")))) {
                        String preview = orig.length() > 260 ? orig.substring(0, 260) + "..." : orig;
                        logDiagOnce("s:" + key, "[STR] " + repoName + "/" + key + " = " + preview);
                    }
                }
            }
        };

        int count = 0;
        for (String method : HOOK_METHODS) {
            try {
                count += XposedBridge.hookAllMethods(kevaImpl, method, hook).size();
            } catch (Throwable t) {
                XposedBridge.log(TAG + " [WARN] failed hooking " + method + ": " + t.getMessage());
            }
        }
        if (count == 0) {
            XposedBridge.log(TAG + " [WARN] hooked 0 KevaImpl methods! Methods may be obfuscated.");
        } else {
            XposedBridge.log(TAG + " v4.4: hooked " + count
                    + " KevaImpl methods (1080pSR=" + ENABLE_1080P_SR
                    + ", sharpe=" + PATCH_SHARPE_STRATEGY
                    + ", maxFps=" + MAX_FPS
                    + ", maxTemp=" + MAX_TEMP_C + "C"
                    + ", minBat=" + MIN_BATTERY_PCT + "%)");
        }
    }
}
