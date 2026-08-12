# Show Your Fucking Face

一个安卓摄像头使用监控工具：实时监听摄像头是否被其他应用占用，识别占用者并发出高优先级提醒（横幅通知 + 振动 + 循环响铃），防止应用在你不知情时偷开摄像头。

> 包名：`com.sansyang.showyourfuckingface` ｜ minSdk 24（Android 7.0）｜ targetSdk / compileSdk 37

## 功能特性

- **摄像头占用检测**：前台服务通过 `CameraManager.AvailabilityCallback` 系统回调 + 主动轮询探测双重链路检测摄像头占用，任一链路失效都有兜底
- **占用者识别**：基于使用情况统计（`UsageStatsManager`）识别当前前台应用，自动排除桌面/系统 UI/本应用自身，后台占用也能回溯归因
- **监控白名单**：可勾选要监控的用户应用，仅当占用者是勾选中的应用时才提醒
- **强提醒**：高优先级横幅通知 + 振动 + 循环响铃，摄像头释放后自动停止；也可通过通知按钮或打开应用手动停止
- **可调轮询间隔**：3 / 5 / 10 / 15 / 30 秒可选，关闭轮询则仅依赖系统回调（更省电）；占用期间自动加速到 2 秒探测以尽快停止提醒
- **息屏挂机黑屏**：悬浮窗全屏黑屏覆盖 + 屏幕亮度压到最低（防烧屏）+ 部分唤醒锁保持监控，点击屏幕任意位置退出，下层应用不被中断
- **检测日志**：应用内记录检测链路各环节（预热/回调/探测/识别/提醒），无需 adb 即可定位问题，最多保留 60 行
- **自检功能**：一键记录当前环境信息并立即探测，确认检测链路是否存活
- **异常自愈**：监控线程异常终止时自动重建线程并恢复监听，避免"服务在运行但永远检测不到"
- **诊断提醒**：权限缺失、未选择监控应用等可修复问题会在 60 秒内最多提醒一次

## 使用说明

1. 安装并打开应用，首次启动会自动请求摄像头、通知运行时权限
2. 按引导开启特殊权限：
   - **使用情况访问权限**（识别摄像头使用者，必需）
   - 显示悬浮窗权限（息屏挂机黑屏必需）
   - 忽略电池优化（息屏挂机防 Doze 冻结）
   - 修改系统设置权限（黑屏时亮度压到最低）
   - READ_LOGS（可选，系统级权限，调试用，需 adb 授予）
3. 在「监控应用」中勾选要监控的应用
4. 按需设置轮询间隔，点击「开始监控」
5. 当被监控应用占用摄像头时，会收到横幅提醒 + 振动 + 循环响铃

> READ_LOGS 属于 signature 级别权限，普通安装无法授予，调试阶段可执行：
> `adb shell pm grant com.sansyang.showyourfuckingface android.permission.READ_LOGS`

## 权限说明

| 权限 | 用途 |
|---|---|
| CAMERA | 探测/预热摄像头占用状态 |
| FOREGROUND_SERVICE / FOREGROUND_SERVICE_CAMERA | 相机类型前台服务（Android 14+ 必需） |
| POST_NOTIFICATIONS | 发送提醒通知（Android 13+） |
| PACKAGE_USAGE_STATS | 识别占用摄像头的应用（需手动授权） |
| SYSTEM_ALERT_WINDOW | 息屏挂机黑屏覆盖层（需手动授权） |
| WRITE_SETTINGS | 黑屏时调整屏幕亮度（需手动授权） |
| WAKE_LOCK | 息屏挂机时保持 CPU 唤醒 |
| REQUEST_IGNORE_BATTERY_OPTIMIZATIONS | 请求加入电池优化白名单 |
| READ_LOGS | 读取系统日志（signature 级，需 adb 授权） |

## 项目结构

```
app/src/main/java/com/sansyang/showyourfuckingface/
├── MainActivity.java          # 主界面：权限检查/请求、服务启停、轮询与监控应用设置、日志/自检
├── CameraMonitorService.java  # 摄像头监控前台服务：系统回调 + 轮询探测 + 占用识别 + 提醒 + 息屏挂机
└── PermissionUtils.java       # 特殊权限工具类：状态检查 + 设置页 Intent

app/src/main/res/
├── layout/                    # activity_main.xml、dialog_special_permissions.xml
├── drawable/ mipmap-*/        # 自适应应用图标
├── values/                    # 颜色、字符串、主题
└── xml/                       # 备份与数据提取规则
```

详细结构说明见 [PROJECT_STRUCTURE.md](PROJECT_STRUCTURE.md)。

## 构建

- Android Studio（配 JDK 11+）
- 依赖：AGP 9.3.1、Material 1.14.0、AppCompat 1.7.1、ConstraintLayout 2.2.2、activity-ktx 1.13.0

```bash
# 构建 Debug APK
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

## 注意事项

- 摄像头占用检测依赖系统回调，模拟器无真实摄像头，**必须在真机上测试**
- Android 12+（API 31+）仅向"自上次开机后打开过摄像头"的应用推送摄像头状态回调，本应用启动时会自动预热建立该记录；关闭轮询时依赖此机制
- 提醒渠道首次创建后修改重要性/振动设置需卸载重装才生效（渠道 ID 曾变更过，旧版本升级建议卸载重装）
- 服务被系统杀死时依赖 `START_STICKY` 重建；建议在系统设置中允许后台运行、关闭电池优化

## 常见问题

| 问题 | 解决方案 |
|---|---|
| 摄像头被占用检测不到 | 检查"使用情况访问权限"是否授予；确认服务仍在运行；查看「检测日志」定位失效环节 |
| 通知不显示 | Android 13+ 检查通知权限；确认提醒渠道未被手动关闭 |
| 无横幅/振动 | 确认提醒渠道重要性为 HIGH 且振动开启 |
| 启动报权限异常 | 检查运行时权限与清单 uses-permission 是否齐全 |
| 服务被系统杀死 | 关闭电池优化、锁定后台；START_STICKY 仅保证时机允许时重建 |
