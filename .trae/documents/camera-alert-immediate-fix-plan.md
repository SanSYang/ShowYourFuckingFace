# 修复"前台应用打开摄像头退出后才通知" - 实施计划

## 概述
用户反馈：前台应用打开摄像头时没有立即收到提醒，而是等摄像头应用退出（释放摄像头）后才通知。根因：Android 12+ 的摄像头状态推送机制不可靠——系统仅向"最近使用过摄像头"的应用推送其他应用的摄像头状态变化，且部分 ROM 对推送有延迟；当前实现只依赖 `AvailabilityCallback`，推送失效或延迟时检测就失效。方案（按用户选择）：**保留实时回调 + 增加可自定义秒数的轮询探测兜底**。

## 现状分析（已探索确认）
- [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java)：
  - `availabilityCallback`（第 80 行）只重写了单参数 `onCameraUnavailable(String)`，依赖系统默认转发（API 33+ 双参数版本默认转发到单参数，但直接重写双参数更保险）
  - `primeCameraUsage()`（第 120 行）：仅服务启动时 open 一次摄像头建立"最近使用"记录——**一次性，无法长期维持推送有效性**
  - 检测完全依赖系统推送：摄像头被占用时系统若未推送（无使用记录/记录失效/ROM 延迟），则收不到事件；摄像头释放时系统"补发"事件 → 表现为"退出后才通知"
  - `handleCameraInUse()` 已有 10 秒冷却去重，多入口触发不会重复提醒
- [MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java)：主界面有"特殊权限设置"按钮区，可扩展设置行
- [activity_main.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/activity_main.xml)：底部注意事项卡片，可加设置行

## 变更方案

### 1. CameraMonitorService.java（核心）
**1a. 重写双参数回调（API 33+ 保障，避免依赖默认转发行为差异）**
- `availabilityCallback` 中新增：
  ```java
  @Override
  public void onCameraUnavailable(@NonNull String cameraId, int reason) {
      handleCameraInUse(cameraId);
  }
  ```
  （系统只调用一次回调，单/双参数不会重复触发；注释说明）

**1b. 删除 `primeCameraUsage()`**——其"刷新最近使用记录"作用由轮询天然覆盖（每次探测都会 open 摄像头）

**1c. 新增可配置轮询探测**
- 常量：`POLL_INTERVAL_KEY = "poll_interval_seconds"`、`PREFS_NAME = "monitor_config"`、`POLL_DEFAULT_SECONDS = 10`
- 新字段：
  - `private final Set<String> probingCameraIds = new HashSet<>();`（防重入：异步 open 未返回前跳过该摄像头）
  - `private final CameraDevice.StateCallback probeCallback`（探测回调）：
    - `onOpened(camera)` → `camera.getId()` 移除 probing → `camera.close()`（空闲）
    - `onDisconnected(camera)` → 移除 → `camera.close()`
    - `onError(camera, error)` → 移除 → `camera.close()`；若 `error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE` → `handleCameraInUse(camera.getId())`
  - `private final Runnable probeRunnable`：
    - 每次执行：读取 `poll_interval_seconds`（SharedPreferences）；若 >0 则 `probeCameras()`（遍历 `getCameraIdList()`，跳过 `probingCameraIds` 中的，逐个 `openCamera(id, probeCallback, handler)`）；末尾 `handler.postDelayed(this, interval * 1000L)`——**间隔实时读取，修改设置即时生效**
  - 首次执行立即探测（启动即建立"最近使用"记录），后续按间隔循环
- `onStartCommand()` 中（startForeground 之后）：`handler.removeCallbacks(probeRunnable); handler.post(probeRunnable);`
- `onDestroy()` 中：`handler.removeCallbacks(probeRunnable);`（quitSafely 一并清理）
- 轮询间隔 0 = 关闭轮询（仅实时回调）
- 说明：轮询每次 open 都会刷新系统"最近使用摄像头"记录，**反向增强 availability 回调的有效性**

### 2. MainActivity.java（间隔设置）
- 新增 SharedPreferences 读写（与服务同文件名 `monitor_config`）：
  - `getPollIntervalSeconds()`（默认 10）
  - `savePollIntervalSeconds(int)`
- 新增"调整轮询间隔"对话框（`MaterialAlertDialogBuilder` 单选）：选项 关闭 / 3 / 5 / 10 / 15 / 30 秒，当前值预选中，选择后保存并刷新界面显示
- `onResume()` 中刷新设置行显示文本（"当前：10 秒 / 已关闭"）

### 3. activity_main.xml
- 底部注意事项卡片内、特殊权限按钮上方新增设置行（横向布局，与现有风格一致）：
  - 左侧文本："轮询探测间隔" + 说明小字（检测兜底频率，间隔越短越及时但更耗电）
  - 右侧按钮："调整"（id `btnPollInterval`）

### 4. strings.xml
- 新增轮询间隔相关文案（设置行标题、调整按钮、对话框选项、当前值显示格式）

## 假设与决策
- 轮询间隔默认 10 秒（平衡可靠性与功耗/绿点闪烁）；用户可随时调整或关闭
- 轮询间隔存储在 SharedPreferences（`monitor_config`），服务每次轮询读取，修改即时生效、无需重启服务
- 轮询探测 open 空闲摄像头后立即 close，不干扰其他应用（摄像头被占用时 open 直接失败）
- 绿点闪烁：轮询开启时系统隐私指示器会周期性短暂出现（间隔越短越频繁），已在 UI 说明
- 保留 availability 回调作为首选即时检测通道（回调正常时零轮询副作用仍能实时）

## 验证步骤
1. `.\gradlew.bat assembleDebug` 构建通过
2. 真机：启动监控 → 打开相机类 App → 应**立即**收到提醒并响铃（回调通道）
3. 模拟回调失效场景（或观察轮询日志）：logcat 过滤 `CameraMonitorService` 可见 `probeCameras` 周期性执行；轮询探测到占用时同样触发提醒
4. 调整间隔：主界面修改为 3 秒 / 15 秒 / 关闭，logcat 观察轮询频率即时变化；改为关闭后仅剩回调检测
5. 摄像头持续占用期间：只收到一次提醒（10 秒冷却去重正常）
6. 停止监控：轮询停止，无残留日志/异常
