# 计划：项目改名为 "Show Your Fucking Face"（含包名）

## 一、摘要

将应用从 `Fuckjiakaobaodian` 全面改名为 **Show Your Fucking Face**：
- 应用显示名（桌面图标名）：`Fuckjiakaobaodian` → `Show Your Fucking Face`
- Gradle 工程名：`Fuckjiakaobaodian` → `ShowYourFuckingFace`（工程名不带空格，避免影响 Gradle 构建路径/IDE）
- 包名 / applicationId / namespace：`com.sansyang.fuckjiakaobaodian` → `com.sansyang.showyourfuckingface`（保留作者前缀 sansyang）

用户已确认"连包名一起改"。**注意：包名变更后为全新应用，旧版需卸载重装，已勾选的监控应用、轮询设置、检测日志等本地数据全部清空。**

## 二、现状分析

包名相关位置（已探索确认）：

| 位置 | 当前值 | 说明 |
|---|---|---|
| [strings.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/values/strings.xml#L3) `app_name` | `Fuckjiakaobaodian` | 桌面显示名 |
| [settings.gradle.kts](file:///d:/learning/Fuckjiakaobaodian/settings.gradle.kts#L25) `rootProject.name` | `Fuckjiakaobaodian` | 工程名 |
| [app/build.gradle.kts](file:///d:/learning/Fuckjiakaobaodian/app/build.gradle.kts#L6) `namespace` | `com.sansyang.fuckjiakaobaodian` | 代码包名 |
| [app/build.gradle.kts](file:///d:/learning/Fuckjiakaobaodian/app/build.gradle.kts#L10) `applicationId` | `com.sansyang.fuckjiakaobaodian` | 应用 ID |
| 5 个 java 文件 `package` 声明 | `com.sansyang.fuckjiakaobaodian` | main 3 个 + test 1 + androidTest 1 |
| [CameraMonitorService.java](file:///d:/learning/Fuckjiakaobaodian/app/src/main/java/com/sansyang/fuckjiakaobaodian/CameraMonitorService.java#L66-L72) 4 个 ACTION 常量 | `com.sansyang.fuckjiakaobaodian.action.XXX` | 自定义指令字符串（同步更新保持统一） |
| [ExampleInstrumentedTest.java](file:///d:/learning/Fuckjiakaobaodian/app/src/androidTest/java/com/sansyang/fuckjiakaobaodian/ExampleInstrumentedTest.java#L24) 断言 | `getPackageName()` 旧包名 | 需同步更新 |
| AndroidManifest.xml | 无硬编码包名（类名用相对名 `.MainActivity`） | 无需改 |

不需要改：AndroidManifest.xml、SharedPreferences 键名（`monitor_config` 与包名无关）、keystore 签名别名（`fuckjiakaobaodian`，与包名无关）。

## 三、改动清单

### 1. 移动 java 源码目录（含 test/androidTest）
```
git mv app/src/main/java/com/sansyang/fuckjiakaobaodian app/src/main/java/com/sansyang/showyourfuckingface
git mv app/src/test/java/com/sansyang/fuckjiakaobaodian app/src/test/java/com/sansyang/showyourfuckingface
git mv app/src/androidTest/java/com/sansyang/fuckjiakaobaodian app/src/androidTest/java/com/sansyang/showyourfuckingface
```
（若项目非 git 仓库则用 PowerShell `Move-Item` 等价操作）

### 2. 修改文件内容

| 文件 | 改动 |
|---|---|
| [strings.xml](file:///d:/learning/Fuckjiakaobaodian/app/src/main/res/values/strings.xml#L3) | `app_name` → `Show Your Fucking Face` |
| [settings.gradle.kts](file:///d:/learning/Fuckjiakaobaodian/settings.gradle.kts#L25) | `rootProject.name = "ShowYourFuckingFace"` |
| [app/build.gradle.kts](file:///d:/learning/Fuckjiakaobaodian/app/build.gradle.kts#L6-L10) | `namespace` / `applicationId` → `com.sansyang.showyourfuckingface` |
| MainActivity.java / CameraMonitorService.java / PermissionUtils.java | `package com.sansyang.fuckjiakaobaodian;` → `package com.sansyang.showyourfuckingface;` |
| CameraMonitorService.java L66-L72 | 4 个 ACTION 常量前缀改 `com.sansyang.showyourfuckingface.action.XXX` |
| ExampleUnitTest.java | package 声明同步改 |
| ExampleInstrumentedTest.java | package 声明 + L24 `getPackageName()` 断言同步改 |

### 3. 文档（保持描述准确）
- [PROJECT_STRUCTURE.md](file:///d:/learning/Fuckjiakaobaodian/PROJECT_STRUCTURE.md)：包名引用更新为新包名
- `.trae/documents/` 历史计划文档**不改**（历史记录）
- `.idea/workspace.xml` IDE 缓存**不改**（自动重建）

## 四、假设与决策

- 新包名定为 `com.sansyang.showyourfuckingface`（沿用作者前缀 sansyang 的风格）
- 工程名用无空格 `ShowYourFuckingFace`，显示名用带空格 `Show Your Fucking Face`（显示名有空格是用户原始意图）
- ACTION 指令字符串随包名同步更新（同一应用内自消费，无外部依赖，安全）
- keystore 签名别名不改（`assembleDebug` 使用 debug 签名，release 未启用）

## 五、验证步骤

1. 运行 `.\gradlew.bat assembleDebug` 构建通过
2. 运行 `.\gradlew.bat testDebugUnitTest` 单元测试通过（验证 ExampleUnitTest 编译）
3. 可选：`.\gradlew.bat assembleAndroidTest` 验证 androidTest 编译
4. 卸载旧版应用 → 安装新 APK → 桌面图标名显示 "Show Your Fucking Face"
5. 重新勾选监控应用、设置轮询间隔，验证检测、提醒、息屏挂机功能正常
6. 查看检测日志确认服务正常启动
