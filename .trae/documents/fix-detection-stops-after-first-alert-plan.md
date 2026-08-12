# 修复"检测触发一遍后就不检测" - 实施计划

## 概述
用户反馈:摄像头监控在触发一次提醒后,**整个监控像死掉**——之后任何应用再使用摄像头,都没有通知、没有响铃、没有检测。经分析,该症状与最近新增的**系统应用白名单**、**24 小时查询窗口**以及**响铃播放器的跨线程竞争**直接相关。本次修复三处根因,全部集中在 [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java)。

## 现状分析（根因）

### RC1（主因）：系统应用白名单把"过期归因"当成了摄像头使用者,过滤掉所有后续提醒
- [getForegroundApp()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L497-L543) 返回的是**最近 24 小时内**最近使用过的非本应用,**可能是几小时前的过期应用**。
- [handleCameraInUse()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L317-L338) 中白名单判断(第 319-323 行)只看包名是否系统应用,**不判断该归因是否"当前前台"**。
- 后果:一旦"最近使用"的应用恰好是某个系统应用(如设置、系统相机、系统 UI),此后**每一次**摄像头检测都会被归因到它并被白名单过滤 → 所有提醒永久消失,表现就是"触发一遍后整个监控像死掉"。
- 佐证:用户上次要求加白名单后立即出现该症状,时间吻合。

### RC2（次因）：24 小时查询窗口本身不可靠
- [L504-L505](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L504-L505) `queryUsageStats(INTERVAL_DAILY, now - 24h, now)`:**INTERVAL_DAILY 要求起止时间落在同一天内**,`now - 24h` 跨过零点时查询会返回空列表或异常 → 归因彻底失败。即使不跨日,24h 窗口也必然返回大量过期应用,加剧 RC1 的误判。

### RC3（次因）：响铃播放器跨线程竞争,可能在监控线程抛未捕获异常致检测线程永久死亡
- `sAlertTonePlayer`([L83](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L83)) 被**主线程**(MainActivity.onResume 调 [stopAlertSound()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L421-L433)、onStartCommand)与**监控线程**([startAlertSound()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L396-L416))**并发访问,无同步**。
- [L411](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L411) `setOnPreparedListener(MediaPlayer::start)` 的回调在**监控线程**执行且**未包 try-catch**:若 prepareAsync 完成前播放器已被主线程 release,回调 `start()` 抛 `IllegalStateException` → **监控 HandlerThread 的 Looper 退出** → availability 回调与轮询探测全部永久停止 → "整个监控像死掉"。
- 另未设置 OnErrorListener,prepare 失败时播放器滞留 error 状态,后续重复报错。

## 变更方案（全部在 CameraMonitorService.java）

### F1:白名单加"当前前台"新鲜度门槛（修 RC1）
- 新增字段:
  ```java
  /** 白名单生效的前台新鲜度阈值：识别出的应用须在最近 60 秒内活跃才视为"当前前台" */
  private static final long WHITELIST_RECENCY_MS = 60_000;
  /** 最近一次识别到前台应用的时间（配合白名单新鲜度判断） */
  private long lastForegroundTime;
  ```
- [getForegroundApp()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L497-L543):在方法开头 `lastForegroundTime = 0;`,找到 `mostRecent` 时记录 `lastForegroundTime = mostRecent.getLastTimeUsed();`。
- [handleCameraInUse()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L317-L338):把 `now` 上移到方法开头,白名单判断改为:
  ```java
  long now = System.currentTimeMillis();
  String packageName = getForegroundApp();
  // 系统应用白名单仅在"确认当前前台"时生效：识别结果须在最近 60 秒内活跃，
  // 避免将几小时前用过的系统应用误判为摄像头使用者，导致所有提醒被过滤（监控像死掉）
  if (packageName != null && isSystemApp(packageName)
          && now - lastForegroundTime <= WHITELIST_RECENCY_MS) {
      Log.i(TAG, "系统应用当前使用摄像头，已忽略: " + packageName);
      return;
  }
  ```
- 效果:只有系统应用**确实正在前台**(60 秒内活跃)时才过滤;过期的系统应用归因不再吞掉提醒。用户此前"系统相机等前台使用时不要打扰"的需求保留。

### F2:修复查询窗口为"当日零点~现在"（修 RC2）
- 新增 import `java.util.Calendar`。
- [getForegroundApp()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L504-L505) 的查询范围由 `now - 24h` 改为当日零点:
  ```java
  Calendar calendar = Calendar.getInstance();
  calendar.set(Calendar.HOUR_OF_DAY, 0);
  calendar.set(Calendar.MINUTE, 0);
  calendar.set(Calendar.SECOND, 0);
  calendar.set(Calendar.MILLISECOND, 0);
  long dayStart = calendar.getTimeInMillis();
  List<UsageStats> stats = usm.queryUsageStats(
          UsageStatsManager.INTERVAL_DAILY, dayStart, now);
  ```
- 理由:起止同一天,规避 INTERVAL_DAILY 跨日返回空的问题;同时仍覆盖"长时间停留前台"的应用(此前 60 秒窗口漏掉的场景)。过期应用由 F1 的新鲜度门槛兜底,不会误过滤。

### F3:加固响铃播放器,杜绝监控线程被拖死（修 RC3）
- 新增静态锁对象(字段区):
  ```java
  /** 播放器锁：sAlertTonePlayer 被主线程（停止）与监控线程（启动）并发访问，需串行化 */
  private static final Object sPlayerLock = new Object();
  ```
- [startAlertSound()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L396-L416):方法体包在 `synchronized (sPlayerLock) { ... }` 内;OnPreparedListener 改为带 try-catch 的 lambda,并新增 OnErrorListener:
  ```java
  sAlertTonePlayer.setOnPreparedListener(mp -> {
      try {
          if (!mp.isPlaying()) {
              mp.start();
          }
      } catch (Exception e) {
          Log.e(TAG, "startAlertSound: 播放循环提醒音失败", e);
          stopAlertSound();
      }
  });
  sAlertTonePlayer.setOnErrorListener((mp, what, extra) -> {
      Log.e(TAG, "startAlertSound: prepare 错误 what=" + what + " extra=" + extra);
      stopAlertSound();
      return true;
  });
  ```
- [stopAlertSound()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L421-L433):方法体包在 `synchronized (sPlayerLock) { ... }` 内(Java 内置锁可重入,startAlertSound 内调用 stopAlertSound 不会死锁)。
- 效果:无论播放器在哪个线程被释放/创建,媒体回调异常都被捕获并自愈,绝不会让监控线程崩溃;即使 prepare 失败也会释放播放器,下次可重新尝试。

## 假设与决策
- 白名单保留,但**只在确认系统应用是当前前台(60 秒内活跃)时才过滤**——符合用户"保留白名单"的选择,同时消除误过滤。
- 前台识别仍使用"最近使用时间"启发式(系统限制下最可靠),新鲜度阈值 60 秒为经验值;过期归因时提醒照常发出(名字可能不准,但不再吞提醒)。
- 不调整 10 秒冷却(与本次症状无直接关系)。
- 本次只改 [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java),MainActivity / 布局 / 资源不动。

## 验证步骤
1. `.\gradlew.bat assembleDebug` 构建通过。
2. **RC1 回归**:授予使用情况访问权限后,先使用一次系统应用(如打开设置/系统相机退出),再用任意第三方应用开摄像头 → 应正常提醒(修复前被误过滤)。
3. **白名单保留验证**:当前前台打开系统相机并保持 → 使用摄像头不提醒(白名单仍生效);切回第三方应用开摄像头 → 正常提醒。
4. **RC2 回归**:跨零点后(或手动改系统时间到 00:05)启动监控,开第三方应用摄像头 → 能正常识别并提醒(修复前查询可能返回空)。
5. **RC3 回归**:触发提醒 → 响铃过程中立即打开监控 App(触发 stopAlertSound)→ 再让其他应用开摄像头 → 仍能再次检测提醒(修复前监控线程可能已死);logcat 无未捕获异常、监控线程存活。
6. 持续占用场景:第三方应用持续占用摄像头 → 每 10 秒一次提醒(冷却正常),停止监控后日志消失。
