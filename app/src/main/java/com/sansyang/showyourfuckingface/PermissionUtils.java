package com.sansyang.showyourfuckingface;

import android.Manifest;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

/**
 * 特殊权限检查与设置页跳转工具类。
 * 特殊权限（使用情况访问、悬浮窗、READ_LOGS）无法在运行时申请，需要跳转系统设置页手动开启。
 */
public final class PermissionUtils {

    private PermissionUtils() {
    }

    /**
     * 检查"使用情况访问权限"（PACKAGE_USAGE_STATS）是否已开启
     */
    public static boolean isUsageAccessGranted(Context context) {
        AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
        int mode;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mode = appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.getPackageName());
        } else {
            // 低版本系统使用旧 API（29 以下已弃用但可用）
            mode = appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.getPackageName());
        }
        return mode == AppOpsManager.MODE_ALLOWED;
    }

    /**
     * 检查"显示悬浮窗权限"（SYSTEM_ALERT_WINDOW）是否已开启
     */
    public static boolean isOverlayPermissionGranted(Context context) {
        return Settings.canDrawOverlays(context);
    }

    /**
     * 检查 READ_LOGS 权限。
     * 该权限为 signature 级别，普通安装默认无权限，调试期需 adb 授权。
     */
    public static boolean isReadLogsGranted(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 跳转"使用情况访问权限"设置页
     */
    public static Intent getUsageAccessSettingsIntent(Context context) {
        Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
    }

    /**
     * 跳转"显示悬浮窗权限"设置页
     */
    public static Intent getOverlaySettingsIntent(Context context) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
    }

    /**
     * 检查"忽略电池优化"是否已开启（息屏挂机需要，否则 Doze 冻结服务）
     */
    public static boolean isIgnoringBatteryOptimizations(Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    /**
     * 检查"修改系统设置"权限是否已开启（息屏挂机黑屏时压低屏幕亮度需要）
     */
    public static boolean isWriteSettingsGranted(Context context) {
        return Settings.System.canWrite(context);
    }

    /**
     * 跳转"修改系统设置"权限设置页
     */
    public static Intent getWriteSettingsSettingsIntent(Context context) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
    }

    /**
     * 跳转"忽略电池优化"设置页
     * 注意：需要在清单中声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，否则系统忽略该跳转
     */
    public static Intent getBatteryOptimizationSettingsIntent(Context context) {
        Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
    }

    /**
     * 跳转应用详情设置页（用于 READ_LOGS 相关说明引导）
     */
    public static Intent getAppDetailsSettingsIntent(Context context) {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
    }
}
