# DySrForce v4.2 (hq30-eco 候选验证版)

针对抖音 `com.ss.android.ugc.aweme` 40.6.0，基于 v4.1 逐行审计并完成全部 v4.2 修复与省电减耗优化：

## 一、核心修复（相对 v4.1）
1. **电量与温度量纲安全**：
   - `patchBatteryThreshold()` 自动区分小数比例（`0..1 -> 0.20`）与百分比（`1..100 -> 20`）；对 `min_battery` / `battery_percent_threshold` 上模糊的整数 `0` / `1` 及异常值（`< 0`、`> 100`）保留原值并输出 `[NOTE]`，防止把 `1.0` 误改成 `20.0` 废掉超分。
   - `patchMaxTemp()` 自动区分摄氏度（`15..65°C -> 38`）与 `0.1°C`（`200..650 -> 380`）；对 `<= 0`、`100` 等“无限制”哨兵或异常单位保留原值并输出 `[NOTE]`。
2. **`max_bitrate` 非正数“不限速”保护**：`raiseMaxBitrate()` 仅抬高正数上限（`0 < cur < 20000000`），遇到 `-1` / `0` 保留原值并输出 `[NOTE]`；低于 `10000`（疑似 kbps）时额外提示 `[NOTE]`。
3. **补全 KevaImpl 读取覆盖与空指针保护**：补挂 `getLong` 及全部 `*JustDisk` 变体（共 12 个方法名），新增 `Long` 分支、`param.args == null` 保护及 `count == 0` 时的 `[WARN]`；同时补上 `LOCK_DISABLE_DYNAMIC_OFF` 的 `String` `"true"` 分支。
4. **嵌套档位修补与直播误判修复**：
   - `patchGearSettings()` 并入递归扫描（兼容嵌套对象），并在外层 `root` 含独立 `gear_set` 时补打 `[GEAR_RAW]`，不碰 `default_gear_name`。
   - `classifyRepo()` 收紧直播匹配规则，仅拦截明确直播仓库（`live`、`live_*`、`*_live`、`ttlive`、`livesdk`、`live_room`、`live_player`、`webcast` 等），不再误伤 `delivery`、`alive`、`keepalive`。
5. **关键日志与诊断日志分离**：拆为 `LOGGED_CRIT`（上限 200）与 `LOGGED_DIAG`（上限 200），防止只读日志把 `[GEAR_RAW]` / `[SR_CFG]` / `[BITRATE_SEL]` / `[STR_OVR]` 顶掉；`logChunkedCrit` 维持 `12 × 420 = 5040` 字符防截断。

## 二、省电与热点路径优化
- **默认阈值收紧**：`MAX_TEMP_C = 38`、`MIN_BATTERY = 0.20`、`MIN_BATTERY_PCT = 20`，严格 `MAX_FPS = 30`。
- **零分配热点路径**：新增 `toLowerFast()`、`looksLikeJsonObject()` 与 `REPO_CLASS_CACHE`（上限 256）；非 JSON 字符串提前跳过 `cacheKey` 拼接与缓存锁。
- **大小 JSON 分级缓存 + 防嵌套重写**：`<= 256 KB` 走 32 条强引用 LRU，`> 256 KB` 走 8 条 `SoftReference` 独立缓存；命中已改写输出 `cached[1]` 时直接 O(1) 返回，防止 `get*` 内部调用 `get*JustDisk` 时覆盖缓存造成重复解析。
- **`DEBUG_LOG = false` 早退**：非变更且非字符串读取直接早退，跳过反射取仓库名、`maybeNativeSelect` 扫描及所有诊断日志。

## 三、默认开关（`SrForceHook.java`）
- `DEBUG_LOG = true`（验证完出日常版务必改为 `false` 重编译）
- `ENABLE_1080P_SR = true`
- `MAX_BITRATE_BPS = 20000000`
- `MAX_FPS = 30`
- `MAX_TEMP_C = 38`
- `MIN_BATTERY = 0.20` / `MIN_BATTERY_PCT = 20`
- `DISABLE_AD_SR = true`
- `DISABLE_FIRST_N_SKIP = false`
- `DISABLE_DECODE_TIME_FILTER = true`
- `PREFER_DEFINITION_GEAR_GROUP = true`
- `DISABLE_VC2DEC_SIMP_DOWNGRADE = true`（17 → 0）
- `LOCK_DISABLE_DYNAMIC_OFF = false`
- `OVERRIDE_SR_SCALE_TYPE = -1` / `OVERRIDE_SR_ALG_TYPE = -1` / `OVERRIDE_MULTI_SHARP_LEVEL = -1`

## 四、上机验证重点（日志标签：`SRHookV4`）
1. `hooked N KevaImpl methods`（确认 `> 0`，且无 `[WARN] KevaImpl repo name field not found`）
2. `[GEAR_RAW]`（确认完整 `gear_set` 与 `"normal"` 实际码率，核实有无 1080p 档位）
3. `[STR_OVR]` / `[INT_OVR]` / `[LONG_OVR]` / `[NOTE]` / `[SR_CFG]` / `[BITRATE_SEL]`
4. Scene 4 序贯 A/B 功耗对照（固定收藏 1080p 30fps 视频，按 `vc2dec` → `1080p SR` 顺序裁剪）

> 注：本工程打包前已完成 XML 校验、Java 8 语法/括号/字面量静态检查及 Python 行为仿真测试；尚未在含 `javac`/Gradle/Android SDK 的环境中执行真实编译与真机实跑。

---

## 五、v4.2-last10 新增：最近 10 条视频滚动日志（`VideoLogRecorder.java`）
- **独立总开关**：`SrForceHook.java` 中 `ENABLE_LAST10_LOG = true`（验证完毕后与 `DEBUG_LOG` 一并改为 `false` 重编译）。
- **记录方式**：异步原子覆写 `dysrforce_last10.txt`（默认位于 `/sdcard/Android/data/com.ss.android.ugc.aweme/files/dysrforce_last10.txt`，不可用时回退至应用私有 `files/` 目录），并同步单行输出 `SRHookV4 [LAST10]` 到 Xposed 日志。
- **采集维度**：通过无混淆风险的 `MediaCodec.configure` + 粘性电池广播（5s 节流缓存）+ Keva 补丁位图联动，记录最多 10 条视频的编码格式、原始分辨率、帧率、实时电量/温度、已命中补丁标签及门槛判定。
- **边界说明**：仅记录触发 `MediaCodec.configure` 的视频会话；ByteVC2 软解或复用解码器不会新增条目，且日志判定的是“配置注入 + 门槛通过”，不等价于底层 BMF 着色器最终像素输出。
