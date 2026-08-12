# 摄像头使用监控 - 项目文件结构说明

> 包名：`com.sansyang.showyourfuckingface` | minSdk 24 | targetSdk/compileSdk 37

## 1. Java 源文件

```
app/src/main/java/com/sansyang/showyourfuckingface/
├── MainActivity.java              # 主界面：权限检查/请求、服务启停控制、特殊权限引导对话框
├── CameraMonitorService.java      # 摄像头监控前台服务：CameraManager 监听 + 前台应用检测 + 提醒通知
└── PermissionUtils.java           # 特殊权限工具类：状态检查 + 设置页 Intent

app/src/test/java/com/sansyang/showyourfuckingface/
└── ExampleUnitTest.java           # JVM 单元测试模板

app/src/androidTest/java/com/sansyang/showyourfuckingface/
└── ExampleInstrumentedTest.java   # 仪器化测试模板
```

## 2. 资源文件

```
app/src/main/res/
├── layout/
│   ├── activity_main.xml              # 主界面布局（标题/状态/提示/按钮/注意事项）
│   └── dialog_special_permissions.xml # 特殊权限引导对话框布局
├── drawable/
│   ├── ic_launcher_background.xml     # 自适应图标背景（深蓝）
│   └── ic_launcher_foreground.xml     # 自适应图标前景（白色摄像头）
├── mipmap-anydpi-v26/
│   ├── ic_launcher.xml                # 自适应图标（API 26+）
│   └── ic_launcher_round.xml          # 圆形自适应图标
├── mipmap-{m,h,xh,xxh,xxxh}dpi/       # 旧版本（API<26）webp 图标
├── values/
│   ├── colors.xml                     # 颜色
│   ├── strings.xml                    # 字符串（通知/权限文案）
│   └── themes.xml                     # Material3 主题
├── values-night/themes.xml            # 夜间主题
└── xml/
    ├── backup_rules.xml               # 备份规则
    └── data_extraction_rules.xml      # 数据提取规则
```

## 3. Gradle 依赖配置

版本目录 `gradle/libs.versions.toml`：

- AGP 9.3.1
- Material 1.14.0
- AppCompat 1.7.1
- activity-ktx 1.13.0
- constraintlayout 2.2.2
- JUnit 4.13.2（测试）
- Espresso 3.7.0（测试）

`app/build.gradle.kts` 关键配置：

| 项 | 值 |
|---|---|
| namespace / applicationId | `com.sansyang.showyourfuckingface` |
| compileSdk | 37 |
| minSdk / targetSdk | 24 / 37 |
| 依赖 | appcompat, material, constraintlayout, activity-ktx（junit/espresso 仅测试） |

## 4. 签名和构建配置

当前：`build.gradle.kts` 中 buildTypes 只有 release（未配置 signingConfig，默认 debug 签名）。

建议的 release 签名配置（需在 `app/build.gradle.kts` 添加）：

```kotlin
android {
    signingConfigs {
        create("release") {
            storeFile = file("release.jks")
            storePassword = "******"
            keyAlias = "fuckjiakaobaodian"
            keyPassword = "******"
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}
```

注意事项：

- 密钥库文件（.jks）严禁提交到 git，密码建议从 `local.properties` 或环境变量读取
- `keepRules/rules.keep` 已存在，若开启混淆需确认 CameraMonitorService 等组件不被混淆破坏
- 导出 AAB：`assembleRelease` 后使用 bundletool 或 Android Studio → Build > Build App Bundle

## 5. 测试建议

| 测试项 | 方式 |
|---|---|
| 服务启停 | 真机点击"开始监控"→ 状态变"运行中"、通知出现；"停止监控"→ 恢复"未运行" |
| 摄像头检测 | 用其他 App（如相机/微信扫一扫）打开摄像头，验证收到 ⚠️ 提醒通知（含振动） |
| 前台应用识别 | 需先授权"使用情况访问权限"，验证通知内容显示正确的应用名 |
| 权限场景 | 拒绝摄像头权限→提示；从设置页授予特殊权限返回→对话框状态实时刷新 |
| 异常场景 | 无摄像头设备模拟器（uses-feature required=false 应可安装）；运行时杀服务验证 START_STICKY |
| 单元测试 | 可补 `PermissionUtils` 状态判断、`CameraMonitorService` 通知构建逻辑的 JUnit 测试 |

测试注意事项：

- 摄像头占用检测依赖系统回调，必须在真机上测（模拟器无真实摄像头）
- Android 14+ 需验证相机类型前台服务的启动（FOREGROUND_SERVICE_CAMERA 权限）
- READ_LOGS 需 adb 授权才能生效

## 6. 常见问题解决方案

| 问题 | 解决方案 |
|---|---|
| `ForegroundServiceTypeNotAllowedException` | 确认已声明 FOREGROUND_SERVICE_CAMERA + foregroundServiceType="camera"，且从前台启动 |
| 摄像头被占用检测不到 | 检查"使用情况访问权限"是否授予（否则 getForegroundApp 返回 null）；确认服务未被杀 |
| 通知不显示 | Android 13+ 检查 POST_NOTIFICATIONS；确认通知渠道未被用户手动关闭 |
| 无横幅/振动提醒 | 检查渠道重要性（须 HIGH）与振动设置；渠道首次创建后修改需卸载重装才生效 |
| 启动报权限拒绝 | 检查运行时权限（CAMERA、POST_NOTIFICATIONS）+ 清单 uses-permission 是否齐全 |
| 服务被系统杀死 | 引导用户关闭电池优化/锁定后台；START_STICKY 只能保证重建时机允许时 |
| 安装失败（旧版本升级） | 通知渠道 ID 变更过（camera_alert_channel → CameraMonitorChannel），建议卸载重装或引导清理渠道 |
| 旋转后对话框消失 | 已通过 configChanges 处理；若后续移除该配置需恢复对话框状态 |
