# 查找 Bug 并修复高优先级问题 - 实施计划

## 概述
对摄像头监控 App（`com.sansyang.fuckjiakaobaodian`）做全量静态代码审查。共发现 10 处问题，按用户要求**只修复会导致功能失效的高优先级 bug（4 处）**，其余中/低优先级问题仅列出供参考，不修改。

所有高优先级修复均集中在 [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java)，改动相互独立、可分别验证。

---

## 一、完整 Bug 清单（含优先级）

### 高优先级（会导致功能失效，纳入本次修复）

**H1. 轮询调度竞态：调整间隔时可能出现双链，轮询频率翻倍**
- 位置：[CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L132-L141) `probeRunnable.run()` 用 `handler.postDelayed(this, ...)` 自调度；[L220-L221](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L220-L221) `onStartCommand()` 用 `removeCallbacks + post` 重启轮询。
- 根因：`removeCallbacks` 移不掉**正在执行中**的任务。当调整间隔触发 `onStartCommand` 恰逢 `run()` 正在执行（`probeCameras()` 与末尾 `postDelayed` 之间）时，`post` 排入的新任务与 `run()` 末尾的 `postDelayed` 并存，形成两条并行轮询链 → 探测频率翻倍/漂移。
- 佐证：`.trae/documents/fix-poll-interval-stability-plan.md` 中已规划过 `scheduleProbe()` 修复，但当前代码未实现（`run()` 仍直接 `postDelayed`，`scheduleProbe` 方法不存在），`MainActivity.onResume()` 也未调用 `updatePollIntervalDisplay()`（对应同一计划的显示修复也未落地）。

**H2. `probingCameraIds` 集合泄漏：某摄像头 open 异常后永久不再探测**
- 位置：[CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L178-L194) `probeCameras()`。
- 根因：`probingCameraIds.add(cameraId)` 后直接 `openCamera(...)`，若 open 同步抛异常（`CameraAccessException` 摄像头断开、`SecurityException` 权限被撤等），异常被外层 catch 吞掉，**cameraId 永远留在集合里**。`probingCameraIds.contains` 判断使该摄像头从此被跳过 → 该摄像头占用检测永久失效，且本轮循环中断导致后续摄像头也跳过。
- 佐证：[L184-L189](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L184-L189) 循环体无内层 try-catch。

**H3. 关闭轮询（间隔=0）时，Android 12+（API 31+）完全失去检测能力**
- 位置：[CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L132-L141) `probeRunnable`（间隔=0 时不执行任何探测）；[L155-L159](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L155-L159) `onCreate()` 仅注册回调、从不 open 摄像头。
- 根因：Android 12+ 隐私限制——系统只向"自上次开机后打开过摄像头"的应用推送其他应用的 `onCameraUnavailable` 回调。当前"刷新记录"完全依赖轮询 open；用户选择"关闭"（0 秒）后从不 open，无使用记录 → 回调永不触发 → **零检测**，与界面"关闭轮询仅靠实时回调"的暗示不符。

**H4. 冷却去重键使用应用显示名，导致漏报/误去重**
- 位置：[CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L266-L281) `handleCameraInUse()`。
- 根因：去重键是 `appName`（显示名）而非包名。未授予"使用情况访问权限"时 `getForegroundApp()` 返回 null → 显示名恒为"未知应用" → **10 秒内不同应用占用摄像头只提醒一次**（漏报）；即便有权限，两个显示名相同的应用也会被错误去重。

### 中优先级（不影响核心功能，仅列出，本次不修）

- **M1. 间隔显示不刷新**：[MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L70-L81) `onResume()` 未调用 `updatePollIntervalDisplay()`（[L213-L220](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L213-L220)），[activity_main.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/activity_main.xml#L113) 写死"当前：10 秒" → 设置 30 秒后重开应用显示仍为 10 秒。
- **M2. 启动/停止后状态显示滞后**：[MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L294-L320) `startMonitorService()`/`stopMonitorService()` 后立即 `updateServiceStatus()`，而 `getRunningServices` 异步更新 → 短暂显示"未运行"、按钮状态未及时切换。
- **M3. 启动时两个对话框叠加**：[MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L64-L67) `showSpecialPermissionDialogIfNeeded()` 与 `checkRuntimePermissionsIfNeeded()` 同时触发，App 对话框与系统权限对话框重叠。
- **M4. 空权限回调数组误启动**：[MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L370-L379) `grantResults` 为空数组时 `allGranted` 恒为 true → 自动启动服务。
- **M5. `getForegroundApp()` 兜底分支死代码**：[CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L449-L457) `Build.VERSION.SDK_INT < LOLLIPOP(21)` 分支在 minSdk 24 下永不执行。
- **M6. WakeLock 无限期持有**：[CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L214-L217) `wakeLock.acquire()` 无超时，若服务异常卡住会持续耗电（息屏挂机设计使然，可考虑 `acquire(timeout)` 兜底）。

---

## 二、变更方案（仅高优先级，全部在 CameraMonitorService.java）

### 修复 H1：幂等调度 `scheduleProbe()`，消除双链竞态

新增方法（放在 `probeRunnable` 之后）：

```java
/**
 * 调度下一次探测。先移除队列中残留的自身消息再排入，保证任意时刻只有一条探测链，
 * 避免 onStartCommand 与 run() 并发时出现双链导致间隔翻倍/漂移。
 */
private void scheduleProbe(long delayMs) {
    handler.removeCallbacks(probeRunnable);
    handler.postDelayed(probeRunnable, delayMs);
}
```

改动点：
- [L138](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L138) `probeRunnable.run()` 末尾 `handler.postDelayed(this, interval * 1000L);` → `scheduleProbe(interval * 1000L);`
- [L220-L221](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L220-L221) `onStartCommand()` 保持 `handler.removeCallbacks(probeRunnable); handler.post(probeRunnable);` 不变（配合 `scheduleProbe` 内部去重后天然单链）。

原理：无论 `onStartCommand` 的 `post` 与 `run()` 的 `scheduleProbe` 谁先谁后，`scheduleProbe` 都会先移除已排队的新任务再排一条，队列始终只剩一条探测链。

### 修复 H2：`probeCameras()` 内层 try-catch，异常时移除 probing 标记

[L184-L189](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L184-L189) 循环体改为：

```java
for (String cameraId : cameraIds) {
    if (probingCameraIds.contains(cameraId)) {
        continue;
    }
    probingCameraIds.add(cameraId);
    try {
        cameraManager.openCamera(cameraId, probeCallback, handler);
    } catch (Exception e) {
        // open 同步异常（摄像头断开/权限被撤等）：移除标记，避免该摄像头永久不再探测
        probingCameraIds.remove(cameraId);
        Log.w(TAG, "probeCameras: open 摄像头失败: " + cameraId, e);
    }
}
```

外层 `try-catch`（[L191-L193](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L191-L193)）保留，用于 `getCameraIdList()` 等整体性异常；单个摄像头失败不再中断整轮循环。

### 修复 H3：服务启动时主动 open 一次摄像头，建立"最近使用"记录

新增方法（放在 `probeCameras()` 附近）：

```java
/**
 * 服务启动时主动打开一次摄像头再立即关闭，建立"最近使用摄像头"记录。
 * Android 12+（API 31+）仅向"自上次开机后打开过摄像头"的应用推送摄像头状态回调，
 * 该操作保证即使关闭轮询，availability 回调依然有效。
 */
private void primeCameraUsage() {
    try {
        String[] ids = cameraManager.getCameraIdList();
        if (ids == null || ids.length == 0) {
            return;
        }
        cameraManager.openCamera(ids[0], new CameraDevice.StateCallback() {
            @Override
            public void onOpened(@NonNull CameraDevice camera) {
                camera.close();
            }

            @Override
            public void onDisconnected(@NonNull CameraDevice camera) {
                camera.close();
            }

            @Override
            public void onError(@NonNull CameraDevice camera, int error) {
                camera.close();
            }
        }, handler);
    } catch (Exception e) {
        Log.w(TAG, "primeCameraUsage: 建立摄像头使用记录失败", e);
    }
}
```

改动点：
- [L156](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L156) `onCreate()` 中 `registerAvailabilityCallback(...)` **之前**调用 `primeCameraUsage()`。
- 与轮询并存时无副作用（轮询每次探测同样刷新记录，prime 只多一次 open/close，被 `probingCameraIds` 机制天然避免与轮询重入——prime 不经过 `probingCameraIds`，但 open 回调与轮询回调都是 `handler` 线程串行执行，且 prime 在轮询启动前完成）。

### 修复 H4：冷却去重键改用包名

[L266-L281](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L266-L281) `handleCameraInUse()` 改为：

```java
private void handleCameraInUse(String cameraId) {
    String packageName = getForegroundApp();
    String appName = packageName != null ? getAppName(packageName) : getString(R.string.unknown_app);
    Log.w(TAG, "摄像头被占用: " + cameraId + ", 前台应用: " + appName);

    // 冷却期内同一应用不重复提醒，避免通知轰炸；键用包名而非显示名，避免不同应用被错误去重
    long now = System.currentTimeMillis();
    String key = packageName != null ? packageName : getString(R.string.unknown_app);
    if (key.equals(lastAlertKey) && now - lastAlertTime < ALERT_COOLDOWN_MS) {
        return;
    }
    lastAlertKey = key;
    lastAlertTime = now;

    sendAlertNotification(appName, cameraId);
    startAlertSound();
}
```

说明：有使用情况访问权限时按包名精确去重；无权限时键回退为"未知应用"，保持现有 10 秒防轰炸行为不变。

---

## 三、假设与决策

- 本次只改 [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java) 一个文件，MainActivity / 布局 / 资源均不动（M1-M6 不纳入本次修复，仅记录）。
- H3 的 prime 只 open 一次，会产生短暂隐私指示灯（绿点）闪烁，属正常副作用（此前计划已接受）。
- H4 无权限场景维持"10 秒最多一次提醒"的防轰炸行为，不引入重复轰炸。
- 轮询关闭（间隔=0）的语义修正为：关闭周期探测，但仍保留启动时的一次 prime，保证回调通道可用。

## 四、验证步骤

1. `.\gradlew.bat assembleDebug` 构建通过。
2. **H1 验证**：真机启动监控 → logcat 过滤 `CameraMonitorService`，间隔 10 秒改 3 秒 → 轮询按约 3 秒稳定输出、无交叉双链；连续快速多次调整间隔 → 探测频率无翻倍。
3. **H2 验证**：正常使用后确认所有摄像头探测日志持续出现（模拟：日志观察 open 失败后下一轮该摄像头仍被探测，而非永久跳过）。
4. **H3 验证**：Android 12+ 真机，轮询设为"关闭" → 用其他应用打开摄像头 → 仍应立即收到提醒（修复前零检测）。
5. **H4 验证**：授予"使用情况访问权限"，10 秒内先后用两个不同应用开摄像头 → 各收到一次提醒；无权限时同一应用 10 秒内仅一次（防轰炸不受影响）。
6. 回归：停止监控 → 轮询日志消失、WakeLock 释放、通知清理，无异常。
