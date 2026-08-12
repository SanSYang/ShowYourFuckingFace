# 去除系统应用白名单,改为用户手动指定监控应用

## 概述
移除 [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java) 中自动的系统应用白名单逻辑,改为在设置页新增"监控应用"行,由用户从可启动的应用列表中勾选要检测的应用。**未勾选任何应用时不产生任何提醒**;勾选后,仅当勾选的应用使用摄像头时才提醒,其他应用(含系统应用、未知应用)一律忽略。应用列表通过桌面入口(launcher)枚举,无需新增权限。

## 现状分析
- [handleCameraInUse()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L325-L348):目前含系统应用白名单判断(`isSystemApp` + 60 秒新鲜度门槛),识别为"最近前台"的系统应用时直接跳过。
- [isSystemApp()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L350-L360):按 `FLAG_SYSTEM | FLAG_UPDATED_SYSTEM_APP` 判断,将被本次变更整体删除。
- 相关残留字段/常量:[WHITELIST_RECENCY_MS](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L69)、[lastForegroundTime](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L82)(赋值于 [L527](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L527)、[L557](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L557)),仅供白名单门槛使用,一并删除。
- `ApplicationInfo` import([L14](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L14))**保留**(getAppName 在 [L590](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L590) 仍使用)。
- 主界面已有"轮询探测间隔"设置行(布局 [activity_main.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/activity_main.xml#L86-L134),逻辑 [MainActivity](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java) 中 `get/save/update/showPollInterval` 系列),"监控应用"行完全仿照该模式。
- minSdk=24、Java 11,`Map.putIfAbsent`、lambda、Collator 均可直接使用;launcher 枚举 `queryIntentActivities` 无需 QUERY_ALL_PACKAGES。

## 变更方案

### 1. CameraMonitorService.java
1. **新增常量**([L60](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L60) 后):
   ```java
   public static final String MONITORED_APPS_KEY = "monitored_apps";
   ```
2. **新增方法**(放在 getPollIntervalSeconds 附近):读取已勾选应用包名集合:
   ```java
   private Set<String> getMonitoredApps() {
       return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
               .getStringSet(MONITORED_APPS_KEY, Collections.emptySet());
   }
   ```
   (需补 import `java.util.Collections`、`java.util.Set`;已有 `java.util.Set` import,确认后补 Collections)
3. **handleCameraInUse()**:删除白名单判断块([L328-L334](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L328-L334)),改为:
   ```java
   long now = System.currentTimeMillis();
   String packageName = getForegroundApp();
   // 手动指定监控应用：仅当摄像头使用者是已勾选的应用时才提醒；
   // 未勾选任何应用、识别不出包名或不在勾选列表中的情况一律跳过
   Set<String> monitoredApps = getMonitoredApps();
   if (monitoredApps.isEmpty() || packageName == null || !monitoredApps.contains(packageName)) {
       Log.i(TAG, "摄像头被占用，但使用者不在监控列表中，已跳过: " + packageName);
       return;
   }
   String appName = getAppName(packageName);
   ```
   此处 packageName 已被保证非空且在列表中,`unknown_app` 分支不再可达,`appName` 直接取应用名;后续冷却/通知/响铃逻辑不变。
4. **删除** [isSystemApp()](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L350-L360)、常量 `WHITELIST_RECENCY_MS`、字段 `lastForegroundTime` 及其在 getForegroundApp 中的两处赋值([L527](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L527)、[L557](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L557))。getForegroundApp 其余(当日零点窗口)逻辑保留。

### 2. MainActivity.java
1. **新增 import**:`android.content.Intent`、`android.content.pm.ResolveInfo`、`java.util.HashSet`、`java.util.LinkedHashMap`、`java.util.Map`、`java.util.Set`、`java.text.Collator`、`java.util.Locale`。
2. **新增字段**([L43](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L43) 附近):
   ```java
   private MaterialButton monitoredAppsButton;
   private TextView monitoredAppsStatus;
   ```
3. **initViews()**([L85-L92](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L85-L92)):绑定 `R.id.btnMonitoredApps`、`R.id.monitoredAppsStatus`。
4. **initListeners()**([L94-L107](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L94-L107)):新增 `monitoredAppsButton.setOnClickListener(v -> showMonitoredAppsDialog());`。
5. **onResume()**([L71-L83](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L71-L83)):新增 `updateMonitoredAppsDisplay();`(与 updatePollIntervalDisplay 并列)。
6. **新增方法**(置于 showPollIntervalDialog 之后):
   - `getMonitoredApps()`:读 `getStringSet(MONITORED_APPS_KEY, Collections.emptySet())`。
   - `saveMonitoredApps(Set<String> apps)`:写 `putStringSet`。
   - `updateMonitoredAppsDisplay()`:计数>0 显示"已选择 %d 个应用",否则"未选择(不监控任何应用)"。
   - `showMonitoredAppsDialog()`:流程见下。
7. **startMonitorService()**([L296-L311](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/MainActivity.java#L296-L311)):启动前若 `getMonitoredApps().isEmpty()`,Toast 提示"尚未选择监控应用,不会产生任何提醒"。

**showMonitoredAppsDialog() 实现要点**:
- `getPackageManager().queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)` 枚举可启动应用;`ri.loadLabel(getPackageManager())` 取显示名;跳过本应用自身。
- 用 `LinkedHashMap<包名, 显示名>` 去重保序;把已保存但当前无桌面入口的包名合并进来(避免保存项丢失)。
- 按 `Collator.getInstance(Locale.CHINA)` 对显示名排序。
- `MaterialAlertDialogBuilder` + `setMultiChoiceItems(names, checked, ...)` 多选;确定后收集勾选包名 → `saveMonitoredApps` → `updateMonitoredAppsDisplay()`。服务无需重启,每次事件实时读 prefs 即时生效。

### 3. activity_main.xml
1. [L38](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/activity_main.xml#L38) 顶部提示文案改为:"当检测到已勾选的应用使用摄像头时,将自动发送通知提醒"。
2. [L134](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/activity_main.xml#L134) 轮询间隔行之后、Space 之前,新增"监控应用"行(完全复刻轮询行结构):
   - 左列:标题"监控应用"(15sp bold)、状态 `@+id/monitoredAppsStatus`(13sp)、说明"仅当勾选的应用使用摄像头时才提醒"(12sp)。
   - 右列:按钮 `@+id/btnMonitoredApps`("选择",13sp,cornerRadius 8dp)。
3. 注意事项卡([L164-L171](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/layout/activity_main.xml#L164-L171))新增一条:"4. 需先在「监控应用」中勾选要检测的应用,否则不会产生任何提醒。"

### 4. strings.xml
新增:
```xml
<string name="monitored_apps_title">监控应用</string>
<string name="monitored_apps_status_format">已选择 %1$d 个应用</string>
<string name="monitored_apps_status_none">未选择（不监控任何应用）</string>
<string name="monitored_apps_desc">仅当勾选的应用使用摄像头时才提醒</string>
<string name="monitored_apps_button">选择</string>
<string name="monitored_apps_dialog_title">选择要监控的应用</string>
```

### 5. AndroidManifest.xml
**不改动**——launcher 枚举不需要新增权限。

## 假设与决策
- 语义为**严格白名单**(用户已确认):未勾选任何应用 → 不监控、不提醒;勾选后仅勾选应用提醒。
- 识别不出包名(未知应用)时一律跳过——无法与勾选集合匹配,符合"只监控勾选应用"语义。
- 不做新鲜度/前台门槛:直接按包名匹配,避免再次出现"该提醒却没提醒"的漏报;过期归因可能造成个别误报,由 10 秒冷却兜底。
- 应用列表仅含可启动应用(有桌面入口);被勾选但已无桌面入口的应用会以包名形式保留在列表中。

## 验证步骤
1. `.\gradlew.bat assembleDebug` 构建通过。
2. 未勾选任何应用:启动监控,任意应用(含系统相机、第三方)使用摄像头 → 不提醒,启动时有"尚未选择"Toast。
3. 勾选一个应用(如微信):微信用摄像头 → 提醒;系统相机用摄像头 → 不提醒。
4. 勾选多个应用:每个勾选应用使用摄像头均提醒(冷却内除外),未勾选应用不提醒。
5. 服务运行中修改勾选 → 下次摄像头事件立即按新选择生效(无需重启服务)。
6. 重启应用 → 显示"已选择 N 个应用"保留;清空全部勾选 → 显示"未选择(不监控任何应用)"且不再提醒。
