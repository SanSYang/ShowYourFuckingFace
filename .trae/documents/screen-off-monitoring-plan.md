# 支持息屏挂机（屏幕关闭时持续监控）- 实施计划

## 概述
需求：屏幕关闭（息屏）后，摄像头监控服务仍持续运行并及时检测摄像头占用。息屏后 Android 会让 CPU 深度休眠、后台服务进入 Doze 冻结，导致摄像头 availability 回调被延迟甚至服务被杀。方案：① 服务持有 `PARTIAL_WAKE_LOCK` 保持 CPU 唤醒（核心）；② 引导用户将应用加入"忽略电池优化"白名单（Doze 保护）；③ 复用现有特殊权限引导对话框新增"电池优化"引导行。

## 现状分析（已探索确认）
- [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java)：
  - `onCreate()`（第 85 行）初始化监听，`onStartCommand()`（第 145 行）startForeground 后返回 START_STICKY，`onDestroy()` 清理回调/线程/通知——**无任何 WakeLock，息屏后 CPU 休眠会延迟回调处理**
  - 摄像头回调跑在独立 HandlerThread，息屏后线程仍调度但依赖 CPU 唤醒
- [AndroidManifest.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/AndroidManifest.xml)：现有权限不含 WAKE_LOCK 与 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
- [PermissionUtils.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/PermissionUtils.java)：已有特殊权限检查（使用情况访问/悬浮窗/READ_LOGS）与设置页 Intent 模式，可扩展电池优化
- [MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L105-L168)：`showSpecialPermissionDialog()` + `updateDialogStatuses()` + `setPermissionRow()` 统一管理对话框各行状态，新增一行即可复用
- [dialog_special_permissions.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/dialog_special_permissions.xml)：三行权限行（标题/状态/按钮）同构，新增"电池优化"行照抄结构

## 变更方案

### 1. AndroidManifest.xml
- 新增权限（放在悬浮窗权限之后）：
  - `<uses-permission android:name="android.permission.WAKE_LOCK" />`
  - `<uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />`
  - 说明：REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 必须在清单声明，否则 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 跳转会静默失败

### 2. CameraMonitorService.java（核心：WakeLock）
- 新增 import：`android.os.PowerManager`
- 新增字段：`private PowerManager.WakeLock wakeLock;`
- `onCreate()` 末尾：`wakeLock = ((PowerManager) getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CameraMonitorService::WakeLock");`
- `onStartCommand()` 中 startForeground 之后：`if (wakeLock != null && !wakeLock.isHeld()) { wakeLock.acquire(); }`（幂等：重复启动/START_STICKY 重建不重复获取）
- `onDestroy()` 中（现有清理之后）：`if (wakeLock != null && wakeLock.isHeld()) { wakeLock.release(); }`
- 获取/释放各保留一条 Log.i 关键生命周期日志（息屏挂机调试必需，非冗余流程日志）

### 3. PermissionUtils.java
- 新增 `isIgnoringBatteryOptimizations(Context)`：`((PowerManager) context.getSystemService(Context.POWER_SERVICE)).isIgnoringBatteryOptimizations(context.getPackageName())`
- 新增 `getBatteryOptimizationSettingsIntent(Context)`：`Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)` + `setData(Uri.parse("package:" + context.getPackageName()))`

### 4. dialog_special_permissions.xml
- 新增"电池优化"行（照抄现有行结构，marginTop 16dp）：
  - 标题 TextView："电池优化"
  - 状态 TextView：`@+id/batteryStatus`（默认"未开启"）
  - 按钮 MaterialButton：`@+id/btnBattery`，文本"去设置"
- 顶部说明文字追加一句：息屏挂机需关闭电池优化，部分厂商 ROM 还需在系统设置中开启"自启动/后台运行"

### 5. MainActivity.java
- `isSpecialPermissionsComplete()`：追加 `&& PermissionUtils.isIgnoringBatteryOptimizations(this)`
- `showSpecialPermissionDialog()`：追加 `dialogView.findViewById(R.id.btnBattery).setOnClickListener(v -> startActivity(PermissionUtils.getBatteryOptimizationSettingsIntent(this)));`
- `updateDialogStatuses()`：追加 `setPermissionRow(view, R.id.batteryStatus, R.id.btnBattery, PermissionUtils.isIgnoringBatteryOptimizations(this));`

## 假设与决策
- 使用 `PARTIAL_WAKE_LOCK`（不点亮屏幕），息屏期间保持 CPU 运行，事件及时处理；锁在服务运行期间持续持有
- 不做屏幕唤醒/全屏提醒（用户仅要求"息屏挂机"，未要求息屏时亮屏提醒）
- 电池优化引导复用现有特殊权限对话框模式，与使用情况/悬浮窗/READ_LOGS 并列
- 厂商 ROM（MIUI/EMUI/ColorOS 等）的自启动/后台运行权限无法程序化请求，仅在引导说明中提示用户手动开启
- READ_LOGS 仍计入"是否自动弹窗"判断，维持现有行为不变

## 验证步骤
1. `.\gradlew.bat assembleDebug` 构建通过
2. 真机验证 WakeLock：启动监控 → 息屏 → `adb shell dumpsys power | findstr "CameraMonitorService"` 确认锁已持有；logcat 过滤 `CameraMonitorService` 看到 acquire/release 日志
3. 真机验证息屏检测：启动监控 → 息屏 → `adb shell am start -a android.media.action.IMAGE_CAPTURE`（或打开相机类应用）→ 应立即收到提醒通知并响铃（对比修复前息屏可能无响应）
4. 验证电池优化引导：未开启时启动应用应弹出对话框且含"电池优化"行，点击"去设置"跳转系统设置；授权后返回状态刷新为"已开启"
5. 停止监控 → 确认 WakeLock 释放（dumpsys 中锁消失、logcat 有 release 日志）
