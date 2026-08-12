# 修复轮询探测间隔会变化的 Bug - 实施计划

## 概述
用户反馈"轮询探测间隔会变化"。经探索确认存在两个真实缺陷：

1. **界面显示间隔"变回"默认值**：`MainActivity.onResume()` 未调用 `updatePollIntervalDisplay()`（此前计划要求新增，实际代码缺失），导致用户设置过间隔（如 30 秒）后，重新打开应用/旋转屏幕时设置行一直显示布局里写死的"当前：10 秒"，看起来间隔自己变了，且与真实轮询值不一致。
2. **实际轮询频率可能翻倍/不稳定**：`probeRunnable` 自调度存在竞态——调整间隔触发 `onStartCommand`（`removeCallbacks + post`）若恰逢 `run()` 正在执行，旧链仍在 `postDelayed` 追加调度，形成两条并行轮询链，探测间隔忽快忽慢。

## 现状分析（已探索确认）
- [MainActivity.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java)：
  - `onResume()`（第 70-81 行）只有 `updateServiceStatus()` / `stopAlertSound()` / 权限对话框刷新，**缺少 `updatePollIntervalDisplay()`**
  - `updatePollIntervalDisplay()`（第 213-220 行）仅在调整间隔对话框的保存回调里被调用
- [activity_main.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/activity_main.xml)：`pollIntervalStatus` 初始文本写死 `"当前：10 秒"`（第 113 行）
- [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java)：
  - `probeRunnable.run()`（第 132-141 行）：读间隔 → `probeCameras()` → `handler.postDelayed(this, interval)` 自调度
  - `onStartCommand()`（第 220-221 行）：`handler.removeCallbacks(probeRunnable); handler.post(probeRunnable);`
  - 竞态窗口：`run()` 执行中（`probeCameras()` 与 `postDelayed` 之间）触发 `onStartCommand` 时，`removeCallbacks` 移不掉正在执行的任务，`post` 排入的新任务与 `run()` 末尾的 `postDelayed` 并存 → 双链
  - 配置读写两侧一致：`PREFS_NAME = "monitor_config"`、`POLL_INTERVAL_KEY = "poll_interval_seconds"`，无其他写入方

## 变更方案

### 1. MainActivity.java（修复显示"变回默认值"）
- `onResume()` 中新增一行：`updatePollIntervalDisplay();`
- 效果：每次回到前台（打开应用、从设置页返回、旋转屏幕）都用真实 SharedPreferences 值刷新设置行显示
- activity_main.xml 无需改动（`pollIntervalStatus` 初始"当前：10 秒"会在 onResume 被即时覆盖）

### 2. CameraMonitorService.java（修复轮询调度竞态，防双链）
- 新增调度方法（幂等：先移除自身所有待执行消息，再排一条）：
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
- `probeRunnable.run()` 末尾由 `handler.postDelayed(this, interval * 1000L)` 改为 `scheduleProbe(interval * 1000L);`
- `onStartCommand()` 保持 `handler.removeCallbacks(probeRunnable); handler.post(probeRunnable);` 不变（配合 `scheduleProbe` 内部去重后天然单链）
- 竞态消除原理：无论 `onStartCommand` 的 `post` 与 `run()` 的 `scheduleProbe` 谁先谁后，`scheduleProbe` 都会先移除已排队的新任务再排一条，最终队列始终只剩一条探测链
- `onDestroy()` 已有 `handler.removeCallbacks(probeRunnable)`，不变

### 3. 验证辅助日志（保留最少）
- `probeRunnable.run()` 开头新增一行 `Log.d(TAG, "轮询探测执行，间隔: " + interval + " 秒");`
- 便于 logcat 核对实际探测频率是否稳定（此前清理日志后成功路径无任何输出，无法验证）

## 假设与决策
- 用户"间隔变化"的两种表现（显示值变回默认 / 实际频率不稳定）都修复，改动互补且互不影响
- 不改变现有交互：间隔仍实时读取、修改即时生效、0=关闭、无需重启服务
- 不额外新增日志（保持用户"精简日志"偏好），仅加上述一行成功路径日志供验证

## 验证步骤
1. `.\gradlew.bat assembleDebug` 构建通过
2. 真机 UI 验证（修复 Bug 1）：设置间隔为 30 秒 → 完全退出并重新打开应用 → 设置行应显示"当前：30 秒"（而非"当前：10 秒"）；旋转屏幕后同样正确
3. logcat 验证（修复 Bug 2）：过滤 `CameraMonitorService`，间隔 10 秒改为 3 秒 → 轮询日志按约 3 秒稳定输出；连续多次快速调整间隔 → 无两条交叉链、无探测翻倍
4. 回归：停止监控后轮询日志消失，无异常
