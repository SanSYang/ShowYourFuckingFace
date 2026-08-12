# 检测到摄像头使用时循环响铃提醒 - 实施计划

## 概述
当前摄像头使用提醒（`CameraMonitorChannel`，IMPORTANCE_HIGH + 振动）仅弹出一条横幅通知，没有声音/没有持续提醒。用户希望在**检测到摄像头被占用时，通过系统"通知音量"持续循环播放提醒音，直到用户点击通知或打开应用才停止**。

## 现状分析（已探索确认）
- [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java)：
  - `handleCameraInUse()`（第 141 行）检测摄像头占用 → 冷却去重 → `sendAlertNotification()`（第 160 行）
  - `sendAlertNotification()` 构建 HIGH 优先级通知，`setAutoCancel(true)`，无声音，振动模式 `{0,500,200,500}`（`ALERT_VIBRATION_PATTERN`）
  - `createNotificationChannels()`（第 192 行）创建提醒渠道：IMPORTANCE_HIGH + `enableVibration(true)` + `setVibrationPattern(...)`，**未显式设置声音**（系统默认会播放一次默认提示音）
  - 服务运行在独立 HandlerThread 上处理回调，`onDestroy` 清理监听
- [MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java)：`onResume()` 刷新服务状态
- [strings.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/values/strings.xml)：已有 `camera_alert_title` / `camera_alert_text` 等
- 通知点击的 PendingIntent 已指向 MainActivity

## 关键设计决策
1. **用 MediaPlayer 循环播放**：通知系统本身不支持循环播放。改为在服务中用 `MediaPlayer.setLooping(true)` 播放系统默认通知铃声。
2. **音量走"通知音量"**：MediaPlayer 使用 `AudioAttributes`（`USAGE_NOTIFICATION` + `CONTENT_TYPE_SONIFICATION`），播放通道为 STREAM_NOTIFICATION，跟随系统通知音量滑块，且受勿扰模式约束——符合"系统走通知音量"。
3. **关闭渠道自带的一次性提示音**：渠道上显式 `setSound(null, null)`，避免系统默认提示音与循环播放"双音"叠加。
4. **停止条件**：点击通知（跳 MainActivity）或"停止响铃"操作按钮（ACTION_STOP_ALERT 指令）或打开应用（MainActivity.onResume 直接调用静态 stop）。提醒通知 `setAutoCancel(false)`，用户不处理则持续响铃。
5. **静态播放器字段**：`sAlertTonePlayer` 设为 static，MainActivity 无需启动服务即可调用 `CameraMonitorService.stopAlertSound()` 停止（未播放时为空操作，安全）。
6. **重复检测保护**：`startAlertSound()` 中若已在播放则直接返回；10 秒冷却逻辑保持不变。

## 变更方案

### 1. CameraMonitorService.java
- 新增常量 `public static final String ACTION_STOP_ALERT = "com.sansyang.fuckjiakaobaodian.action.STOP_ALERT";`
- 新增静态字段 `private static MediaPlayer sAlertTonePlayer;`（避免 Activity 启动服务即可停止）
- 新增实例字段 `private final List<Integer> activeAlertIds = new ArrayList<>();`（记录提醒通知 ID，停止时统一取消）
- 新增 `private void startAlertSound()`：
  - 已在播放则 return
  - `RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)` 作为铃声源
  - `setAudioAttributes(USAGE_NOTIFICATION / CONTENT_TYPE_SONIFICATION)`、`setLooping(true)`、`prepare()` + `start()`
  - 全程 try-catch + Log
- 新增 `public static void stopAlertSound()`：
  - 播放中则 `stop()` + `release()`，置 null，Log
  - try-catch
- 新增私有 `cancelAlertNotifications()`：遍历 `activeAlertIds` 逐个 `notificationManager.cancel(id)`，清空列表
- `handleCameraInUse()`：去重后依次调用 `sendAlertNotification(...)` 与 `startAlertSound()`
- `sendAlertNotification()`：
  - `setAutoCancel(false)`（持续提醒，须用户处理）
  - 新增"停止响铃"action：`PendingIntent.getService(this, 0, new Intent(this, CameraMonitorService.class).setAction(ACTION_STOP_ALERT), PendingIntent.FLAG_IMMUTABLE)`，文案用新字符串 `camera_alert_stop_action`
  - 通知 ID 加入 `activeAlertIds`
- `onStartCommand()`：开头判断 `ACTION_STOP_ALERT.equals(intent.getAction())` → `stopAlertSound()` + `cancelAlertNotifications()` 后 return `START_STICKY`（不重复 startForeground）
- `onDestroy()`：追加 `stopAlertSound()` + `cancelAlertNotifications()`
- `createNotificationChannels()`：提醒渠道追加 `alertChannel.setSound(null, null);`（关掉系统默认一次性提示音，由 MediaPlayer 负责音频）

### 2. MainActivity.java
- `onResume()` 中 `updateServiceStatus()` 之后追加 `CameraMonitorService.stopAlertSound();`（打开应用即停止循环响铃；未播放时无副作用）

### 3. strings.xml
- 新增 `<string name="camera_alert_stop_action">停止响铃</string>`

## 假设
- 铃声使用系统默认通知铃声（不引入自定义音频资源）
- 不设置勿扰/免打扰穿透，铃声行为完全遵守系统通知音量与勿扰规则
- 摄像头释放（onCameraAvailable）不自动停止响铃，仅按用户要求"点击通知或打开应用"停止

## 验证步骤
1. `.\gradlew.bat assembleDebug` 构建通过
2. 真机安装：启动监控 → 用其他应用打开摄像头 → 应听到循环重复的通知铃声（音量跟随系统通知音量滑块），出现带"停止响铃"按钮的提醒通知
3. 点击通知 → 跳转主界面 → 铃声停止、通知消失
4. 或点击通知上的"停止响铃" → 铃声立即停止
5. 或直接打开应用 → 铃声停止
6. 重复触发（关/开摄像头，同一应用 10 秒冷却外）→ 铃声再次循环播放
7. 停止监控服务 → `onDestroy` 清理，铃声不再播放
