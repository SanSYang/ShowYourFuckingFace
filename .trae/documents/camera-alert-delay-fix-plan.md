# 修复"摄像头已关闭才收到提醒"延迟问题 - 实施计划

## 概述
用户反馈：摄像头被占用时提醒来得太慢，**摄像头都关了才收到通知**。核心根因是 Android 12（API 31）起的隐私行为变更：**系统只向"自上次开机后打开过摄像头"的应用推送其他应用的摄像头状态变化回调**。本应用从未真正打开过摄像头，因此在 API 31+ 设备上收不到（或延迟收到）`onCameraUnavailable`。同时，响铃播放用的 `MediaPlayer.prepare()` 是阻塞调用，可能在回调线程上造成后续摄像头事件积压，加剧"反应慢"。

## 现状分析（已探索确认）
- [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java)：
  - `onCreate()`（第 85 行）：初始化 CameraManager/通知渠道/HandlerThread 后直接 `registerAvailabilityCallback`，**从未打开过摄像头**
  - `availabilityCallback.onCameraUnavailable()` → `handleCameraInUse()`：`getForegroundApp()`（UsageStats 同步查询）→ `sendAlertNotification()` → `startAlertSound()`（同线程）
  - `startAlertSound()`（第 216 行）：`MediaPlayer.prepare()` 为阻塞调用，执行于回调 HandlerThread；多个摄像头事件连续到达时会排队等待
  - minSdk 24、targetSdk 37；CAMERA 权限已声明，MainActivity 授予后才启动服务
- 官方 CameraManager 文档（Android 12 / API 31 行为变更）：注册 AvailabilityCallback 的应用**仅在自上次开机后打开过摄像头、或当前正在使用摄像头时**，才会收到其他应用使用摄像头的状态变化回调；无使用记录的应用收不到回调。该限制仅影响 API 31+ 设备。

## 根因结论
1. **主因（"收不到/迟收"）**：应用无摄像头使用记录 → API 31+ 系统不推送 `onCameraUnavailable`。服务在注册回调前从未 openCamera，违反"最近使用摄像头"前提。
2. **次因（"反应慢"）**：`MediaPlayer.prepare()` 阻塞回调 HandlerThread，摄像头占用/释放事件密集时（如前后摄切换）处理队列积压，通知与响铃被拖延。

## 变更方案

### 1. CameraMonitorService.java
**修复 A：服务启动时主动打开一次摄像头再立即关闭，建立"最近使用摄像头"记录（API 31+ 关键）**
- 新增方法 `private void primeCameraUsage()`：
  - 仅 `Build.VERSION.SDK_INT >= Build.VERSION_CODES.S` 时执行（低版本无此限制）
  - `cameraManager.getCameraIdList()` 取第一个可用 ID，`openCamera(id, callback, handler)`（回调线程用现有 handler，不阻塞主线程）
  - `CameraDevice.StateCallback` 三个回调中均执行 `camera.close()`（onOpened 立即关闭；onDisconnected/onError 释放，尤其摄像头正被占用时的 `ERROR_CAMERA_IN_USE` 场景）
  - 整体 try-catch（`CameraAccessException`、`SecurityException`、无摄像头等），失败仅记录日志、不影响后续注册
- `onCreate()` 中在 `registerAvailabilityCallback` **之前**调用 `primeCameraUsage()`

**修复 B：响铃播放改为异步 prepare，避免阻塞回调线程**
- `startAlertSound()`：`prepare()` → `prepareAsync()`，并 `setOnPreparedListener(mp -> mp.start())`
- 已在播放则直接 return 的判断保留；`setLooping(true)`、AudioAttributes 不变

### 2. 无需改动的文件
- MainActivity、AndroidManifest、strings.xml 均不涉及（CAMERA 权限已在启动服务前授予）

## 假设与决策
- 打开摄像头一次会触发系统隐私指示灯（绿点）短暂闪烁，属正常副作用，可接受
- 设备重启后"最近使用"记录失效，服务每次启动都执行 primeCameraUsage()，天然覆盖
- 不改变既有的"响铃直到用户点击通知或打开应用才停止"行为
- 若摄像头正被其他应用占用导致 open 失败，仅记录日志，不影响 availability 回调注册（回调注册本身不依赖 open 成功）
- 低版本（API < 31）设备不受影响，primeCameraUsage 直接跳过

## 验证步骤
1. `.\gradlew.bat assembleDebug` 构建通过
2. **真机（Android 12+，关键）**：启动监控 → 打开相机类 App（拍照/录像/扫码）→ 应**立即**收到提醒通知并开始响铃，无需先等摄像头关闭
3. **对比验证**：logcat 过滤 `CameraMonitorService`，确认 `onCameraUnavailable` 触发时间与通知出现时间基本同步（差距毫秒~亚秒级）
4. 关闭相机 App → 不再产生新的重复提醒（10 秒冷却内仅一次）
5. 前后摄像头切换场景：两次占用各收到一次提醒，无积压延迟
6. 低版本设备（API < 31）回归：检测行为与修复前一致
