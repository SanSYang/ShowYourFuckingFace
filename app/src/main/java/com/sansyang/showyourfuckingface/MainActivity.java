package com.sansyang.showyourfuckingface;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "MainActivity";
    private static final int REQUEST_PERMISSIONS_CODE = 100;

    private TextView statusText;
    private MaterialButton startButton;
    private MaterialButton stopButton;
    private MaterialButton specialPermissionButton;
    private MaterialButton pollIntervalButton;
    private TextView pollIntervalStatus;
    private MaterialButton monitoredAppsButton;
    private TextView monitoredAppsStatus;
    private MaterialButton detectionLogButton;
    private MaterialButton selfTestButton;
    private SwitchCompat pollSwitch;
    private TextView pollToggleStatus;
    // 开关状态由代码同步时置位，避免 setChecked 触发监听造成死循环
    private boolean switchUpdating;

    // 特殊权限引导对话框
    private AlertDialog specialPermissionDialog;
    private View dialogView;
    private boolean permissionDialogShown;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            int spacing = (int) (16 * getResources().getDisplayMetrics().density);
            v.setPadding(systemBars.left + spacing, systemBars.top + spacing, systemBars.right + spacing, systemBars.bottom + spacing);
            return insets;
        });

        initViews();
        initListeners();
        // 启动时检查特殊权限并弹出引导对话框
        showSpecialPermissionDialogIfNeeded();
        // 启动时自动请求缺失的运行时权限（摄像头、通知）
        checkRuntimePermissionsIfNeeded();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 每次回到前台时刷新服务运行状态
        updateServiceStatus();
        // 刷新轮询间隔显示（用实际保存值，避免重开应用后显示回默认的"当前：10 秒"）
        updatePollIntervalDisplay();
        // 刷新监控应用选择显示
        updateMonitoredAppsDisplay();
        // 打开应用即停止摄像头使用的循环响铃提醒（未播放时无副作用）
        CameraMonitorService.stopAlertSound();
        // 从设置页返回后刷新对话框中的权限状态
        if (specialPermissionDialog != null && specialPermissionDialog.isShowing() && dialogView != null) {
            updateDialogStatuses(dialogView);
        }
    }

    private void initViews() {
        statusText = findViewById(R.id.statusText);
        startButton = findViewById(R.id.startButton);
        stopButton = findViewById(R.id.stopButton);
        specialPermissionButton = findViewById(R.id.specialPermissionButton);
        pollIntervalButton = findViewById(R.id.btnPollInterval);
        pollIntervalStatus = findViewById(R.id.pollIntervalStatus);
        monitoredAppsButton = findViewById(R.id.btnMonitoredApps);
        monitoredAppsStatus = findViewById(R.id.monitoredAppsStatus);
        detectionLogButton = findViewById(R.id.btnDetectionLog);
        selfTestButton = findViewById(R.id.btnSelfTest);
        pollSwitch = findViewById(R.id.switchPoll);
        pollToggleStatus = findViewById(R.id.pollToggleStatus);
    }

    private void initListeners() {
        startButton.setOnClickListener(v -> {
            if (!hasRequiredPermissions()) {
                requestRequiredPermissions();
            } else if (isServiceRunning()) {
                Toast.makeText(this, "监控已在运行中", Toast.LENGTH_SHORT).show();
            } else {
                startMonitorService();
            }
        });
        stopButton.setOnClickListener(v -> stopMonitorService());
        specialPermissionButton.setOnClickListener(v -> showSpecialPermissionDialog());
        pollIntervalButton.setOnClickListener(v -> showPollIntervalDialog());
        monitoredAppsButton.setOnClickListener(v -> showMonitoredAppsDialog());
        detectionLogButton.setOnClickListener(v -> showDetectionLogDialog());
        selfTestButton.setOnClickListener(v -> runSelfTest());
        // 轮询探测总开关：关闭=间隔 0（仅依赖系统回调，更省电），开启=恢复上次间隔
        pollSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (switchUpdating) {
                return;
            }
            if (isChecked) {
                int last = getLastPollIntervalSeconds();
                savePollIntervalSeconds(last > 0 ? last : CameraMonitorService.POLL_ENABLE_DEFAULT_SECONDS);
            } else {
                int cur = getPollIntervalSeconds();
                if (cur > 0) {
                    saveLastPollIntervalSeconds(cur);
                }
                savePollIntervalSeconds(0);
            }
            updatePollIntervalDisplay();
            // 服务运行中则触发 onStartCommand 重新调度轮询（间隔实时读取）
            if (isServiceRunning()) {
                try {
                    startService(new Intent(this, CameraMonitorService.class));
                } catch (Exception e) {
                    Log.e(TAG, "通知服务刷新轮询失败", e);
                }
            }
        });
    }

    /**
     * 特殊权限状态检查：三项均开启才视为完整
     */
    private boolean isSpecialPermissionsComplete() {
        return PermissionUtils.isUsageAccessGranted(this)
                && PermissionUtils.isOverlayPermissionGranted(this)
                && PermissionUtils.isReadLogsGranted(this)
                && PermissionUtils.isIgnoringBatteryOptimizations(this);
    }

    /**
     * 若存在未开启的特殊权限，弹出引导对话框（每次进入界面只自动弹出一次）
     */
    private void showSpecialPermissionDialogIfNeeded() {
        if (permissionDialogShown || isSpecialPermissionsComplete()) {
            return;
        }
        showSpecialPermissionDialog();
    }

    /**
     * 显示特殊权限引导对话框
     */
    private void showSpecialPermissionDialog() {
        permissionDialogShown = true;
        dialogView = getLayoutInflater().inflate(R.layout.dialog_special_permissions, null);

        dialogView.findViewById(R.id.btnUsageStats).setOnClickListener(v ->
                startActivity(PermissionUtils.getUsageAccessSettingsIntent(this)));
        dialogView.findViewById(R.id.btnOverlay).setOnClickListener(v ->
                startActivity(PermissionUtils.getOverlaySettingsIntent(this)));
        dialogView.findViewById(R.id.btnReadLogs).setOnClickListener(v -> showReadLogsHelpDialog());
        dialogView.findViewById(R.id.btnBattery).setOnClickListener(v ->
                startActivity(PermissionUtils.getBatteryOptimizationSettingsIntent(this)));
        dialogView.findViewById(R.id.btnWriteSettings).setOnClickListener(v ->
                startActivity(PermissionUtils.getWriteSettingsSettingsIntent(this)));

        specialPermissionDialog = new MaterialAlertDialogBuilder(this)
                .setTitle("需要特殊权限")
                .setView(dialogView)
                .setNegativeButton("关闭", null)
                .show();
        updateDialogStatuses(dialogView);
    }

    /**
     * 刷新对话框内各项权限的状态显示
     */
    private void updateDialogStatuses(View view) {
        setPermissionRow(view, R.id.usageStatsStatus, R.id.btnUsageStats,
                PermissionUtils.isUsageAccessGranted(this));
        setPermissionRow(view, R.id.overlayStatus, R.id.btnOverlay,
                PermissionUtils.isOverlayPermissionGranted(this));
        setPermissionRow(view, R.id.readLogsStatus, R.id.btnReadLogs,
                PermissionUtils.isReadLogsGranted(this));
        setPermissionRow(view, R.id.batteryStatus, R.id.btnBattery,
                PermissionUtils.isIgnoringBatteryOptimizations(this));
        setPermissionRow(view, R.id.writeSettingsStatus, R.id.btnWriteSettings,
                PermissionUtils.isWriteSettingsGranted(this));
    }

    private void setPermissionRow(View view, int statusId, int buttonId, boolean granted) {
        TextView status = view.findViewById(statusId);
        MaterialButton button = view.findViewById(buttonId);
        if (granted) {
            status.setText("已开启");
            status.setTextColor(MaterialColors.getColor(this,
                    android.R.attr.colorPrimary, Color.GREEN));
            button.setEnabled(false);
        } else {
            status.setText("未开启");
            status.setTextColor(MaterialColors.getColor(this,
                    android.R.attr.colorError, Color.RED));
            button.setEnabled(true);
        }
    }

    /**
     * READ_LOGS 权限说明对话框（signature 级别权限需 adb 授权）
     */
    private void showReadLogsHelpDialog() {
        String adbCommand = "adb shell pm grant " + getPackageName()
                + " android.permission.READ_LOGS";
        new MaterialAlertDialogBuilder(this)
                .setTitle("READ_LOGS 权限说明")
                .setMessage("READ_LOGS 属于系统级（signature）权限，普通安装无法直接授予。\n\n"
                        + "调试阶段可通过 adb 命令授予：\n\n" + adbCommand)
                .setPositiveButton("知道了", null)
                .show();
    }

    /**
     * 读取轮询探测间隔（秒），默认 0（主动轮询关闭，仅依赖系统回调）；0 表示关闭轮询
     */
    private int getPollIntervalSeconds() {
        return getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getInt(CameraMonitorService.POLL_INTERVAL_KEY,
                        CameraMonitorService.POLL_DEFAULT_SECONDS);
    }

    private void savePollIntervalSeconds(int seconds) {
        getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putInt(CameraMonitorService.POLL_INTERVAL_KEY, seconds)
                .apply();
    }

    /**
     * 读取轮询关闭前最后一次使用的间隔（秒），默认 10；重新开启轮询时恢复该值
     */
    private int getLastPollIntervalSeconds() {
        return getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getInt(CameraMonitorService.POLL_INTERVAL_LAST_KEY,
                        CameraMonitorService.POLL_ENABLE_DEFAULT_SECONDS);
    }

    private void saveLastPollIntervalSeconds(int seconds) {
        getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putInt(CameraMonitorService.POLL_INTERVAL_LAST_KEY, seconds)
                .apply();
    }

    /**
     * 刷新设置行的当前间隔显示，并同步轮询开关状态
     */
    private void updatePollIntervalDisplay() {
        int seconds = getPollIntervalSeconds();
        boolean enabled = seconds > 0;
        if (pollIntervalStatus != null) {
            pollIntervalStatus.setText(enabled
                    ? getString(R.string.poll_interval_status_format, seconds)
                    : getString(R.string.poll_interval_off));
        }
        if (pollToggleStatus != null) {
            pollToggleStatus.setText(enabled
                    ? "开启时定时探测摄像头，关闭后仅依赖系统回调（更省电）"
                    : "已关闭，仅依赖系统回调检测（更省电）");
        }
        if (pollSwitch != null) {
            switchUpdating = true;
            pollSwitch.setChecked(enabled);
            switchUpdating = false;
        }
    }

    /**
     * 调整轮询间隔对话框：选择后保存并通知服务即时生效
     */
    private void showPollIntervalDialog() {
        final int[] options = {3, 5, 10, 15, 30};
        final String[] labels = {"3 秒", "5 秒", "10 秒", "15 秒", "30 秒"};
        int current = getPollIntervalSeconds();
        int checked = 0;
        for (int i = 0; i < options.length; i++) {
            if (options[i] == current) {
                checked = i;
                break;
            }
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.poll_interval_dialog_title)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    savePollIntervalSeconds(options[which]);
                    updatePollIntervalDisplay();
                    // 服务运行中则触发 onStartCommand 重新调度轮询（间隔实时读取）
                    if (isServiceRunning()) {
                        try {
                            startService(new Intent(this, CameraMonitorService.class));
                        } catch (Exception e) {
                            Log.e(TAG, "通知服务刷新轮询间隔失败", e);
                        }
                    }
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 读取用户勾选的要监控的应用包名集合
     */
    private Set<String> getMonitoredApps() {
        return getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getStringSet(CameraMonitorService.MONITORED_APPS_KEY, Collections.emptySet());
    }

    private void saveMonitoredApps(Set<String> apps) {
        getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                .edit()
                .putStringSet(CameraMonitorService.MONITORED_APPS_KEY, apps)
                .apply();
    }

    /**
     * 刷新设置行的监控应用数量显示
     */
    private void updateMonitoredAppsDisplay() {
        int count = getMonitoredApps().size();
        if (monitoredAppsStatus != null) {
            monitoredAppsStatus.setText(count > 0
                    ? getString(R.string.monitored_apps_status_format, count)
                    : getString(R.string.monitored_apps_status_none));
        }
    }

    /**
     * 选择要监控的应用对话框：从可启动应用列表中多选，保存后服务实时生效
     */
    private void showMonitoredAppsDialog() {
        // 枚举有桌面入口的可启动应用，无需额外权限（避免 QUERY_ALL_PACKAGES）
        List<ResolveInfo> resolves = getPackageManager().queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        // 包名 -> 显示名，LinkedHashMap 去重保序
        Map<String, String> appMap = new LinkedHashMap<>();
        for (ResolveInfo ri : resolves) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName())) {
                continue; // 排除本应用自身
            }
            // 只选择用户应用：过滤系统预装/系统升级过的应用
            int flags = ri.activityInfo.applicationInfo.flags;
            if ((flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) {
                continue;
            }
            CharSequence label = ri.loadLabel(getPackageManager());
            appMap.put(pkg, label != null ? label.toString() : pkg);
        }
        // 合并已保存但当前无桌面入口的用户应用包名，避免保存项在列表中消失；系统应用不保留
        Set<String> saved = getMonitoredApps();
        for (String pkg : saved) {
            if (appMap.containsKey(pkg) || !isUserApp(pkg)) {
                continue;
            }
            appMap.put(pkg, pkg);
        }
        // 按显示名排序（中文按拼音）
        List<Map.Entry<String, String>> entries = new ArrayList<>(appMap.entrySet());
        entries.sort((a, b) -> Collator.getInstance(Locale.CHINA)
                .compare(a.getValue(), b.getValue()));

        String[] packages = new String[entries.size()];
        String[] names = new String[entries.size()];
        boolean[] checked = new boolean[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            packages[i] = entries.get(i).getKey();
            names[i] = entries.get(i).getValue();
            checked[i] = saved.contains(packages[i]);
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.monitored_apps_dialog_title)
                .setMultiChoiceItems(names, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("保存", (dialog, which) -> {
                    Set<String> selected = new HashSet<>();
                    for (int i = 0; i < packages.length; i++) {
                        if (checked[i]) {
                            selected.add(packages[i]);
                        }
                    }
                    saveMonitoredApps(selected);
                    updateMonitoredAppsDisplay();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 判断是否为用户应用（非系统预装/系统升级过的应用），用于过滤监控选择列表
     */
    private boolean isUserApp(String packageName) {
        try {
            ApplicationInfo info = getPackageManager().getApplicationInfo(packageName, 0);
            return (info.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    @Override
    protected void onDestroy() {
        // 释放对话框，避免窗口泄漏
        if (specialPermissionDialog != null && specialPermissionDialog.isShowing()) {
            specialPermissionDialog.dismiss();
        }
        super.onDestroy();
    }

    /**
     * 检查服务是否在运行
     */
    private boolean isServiceRunning() {
        try {
            ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) {
                return false;
            }
            for (ActivityManager.RunningServiceInfo service : manager.getRunningServices(Integer.MAX_VALUE)) {
                if (CameraMonitorService.class.getName().equals(service.service.getClassName())) {
                    return true;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "isServiceRunning: 查询运行服务失败", e);
        }
        return false;
    }

    /**
     * 更新服务运行状态（状态文本 + 按钮可用性）
     */
    private void updateServiceStatus() {
        boolean running = isServiceRunning();
        String status = running ? "状态: 运行中" : "状态: 未运行";
        if (running) {
            // 追加配置警告，让"检测能力受限"的原因可见
            List<String> warns = new ArrayList<>();
            if (getMonitoredApps().isEmpty()) {
                warns.add("未选择监控应用");
            }
            if (getPollIntervalSeconds() == 0) {
                warns.add("轮询已关闭，检测依赖系统回调");
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                warns.add("未授予通知权限，提醒无法显示");
            }
            if (!warns.isEmpty()) {
                status += "（" + String.join("、", warns) + "）";
            }
        }
        statusText.setText(status);
        startButton.setEnabled(!running);
        stopButton.setEnabled(running);
    }

    private void startMonitorService() {
        if (getMonitoredApps().isEmpty()) {
            Toast.makeText(this, "尚未选择监控应用，不会产生任何提醒", Toast.LENGTH_LONG).show();
        }
        // 识别"哪个应用在用摄像头"依赖使用情况访问权限；未授予时服务会静默空转，
        // 必须引导授权后再启动，避免出现"完全不提醒"却不知原因的情况
        if (!PermissionUtils.isUsageAccessGranted(this)) {
            Toast.makeText(this, "需先授予“使用情况访问权限”，否则无法识别摄像头使用者", Toast.LENGTH_LONG).show();
            try {
                startActivity(PermissionUtils.getUsageAccessSettingsIntent(this));
            } catch (Exception e) {
                Log.e(TAG, "跳转使用情况访问设置失败", e);
            }
            return;
        }
        Intent intent = new Intent(this, CameraMonitorService.class);
        try {
            // Android 8.0+ 必须通过 startForegroundService 启动前台服务
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
            Toast.makeText(this, "已开始监控", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.e(TAG, "startMonitorService: 启动监控失败", e);
            Toast.makeText(this, "启动监控失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        updateServiceStatus();
    }

    private void stopMonitorService() {
        try {
            stopService(new Intent(this, CameraMonitorService.class));
            Toast.makeText(this, "已停止监控", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.e(TAG, "stopMonitorService: 停止监控失败", e);
            Toast.makeText(this, "停止监控失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
        updateServiceStatus();
    }

    /**
     * 查看检测日志：展示监控服务记录的检测链路各环节（探测/回调/识别/提醒），可清空
     */
    private void showDetectionLogDialog() {
        String log = getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                .getString(CameraMonitorService.DETECTION_LOG_KEY, "（暂无检测日志）");
        TextView tv = new TextView(this);
        tv.setText(log);
        tv.setTextSize(13f);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad, pad, pad);
        ScrollView scrollView = new ScrollView(this);
        scrollView.addView(tv);
        new MaterialAlertDialogBuilder(this)
                .setTitle("检测日志")
                .setView(scrollView)
                .setPositiveButton("清空", (dialog, which) -> {
                    getSharedPreferences(CameraMonitorService.PREFS_NAME, MODE_PRIVATE)
                            .edit()
                            .remove(CameraMonitorService.DETECTION_LOG_KEY)
                            .apply();
                    Toast.makeText(this, "已清空检测日志", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 检测自检：记录运行环境信息到检测日志，再向监控服务发送立即探测指令。
     * 环境信息帮助定位"检测链路哪一环失效"（权限/配置/摄像头可见性），
     * 探测结果写入同一日志，可直接确认轮询链路是否存活。
     */
    private void runSelfTest() {
        if (!isServiceRunning()) {
            Toast.makeText(this, "请先开始监控，再进行自检", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            CameraMonitorService.writeDetectionLog(this, buildEnvironmentInfo());
            Intent intent = new Intent(this, CameraMonitorService.class)
                    .setAction(CameraMonitorService.ACTION_SELF_TEST);
            startService(intent);
            Toast.makeText(this, "自检已触发，请稍后查看「检测日志」", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Log.e(TAG, "runSelfTest: 触发自检失败", e);
            Toast.makeText(this, "触发自检失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /**
     * 汇总当前运行环境信息（权限/配置/摄像头可见性/服务状态），供检测日志展示
     */
    private String buildEnvironmentInfo() {
        StringBuilder env = new StringBuilder("自检: 环境信息 -- ");
        env.append("摄像头权限=")
                .append(ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED ? "已授予" : "未授予");
        env.append(", 使用情况访问=")
                .append(PermissionUtils.isUsageAccessGranted(this) ? "已授予" : "未授予");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            env.append(", 通知权限=")
                    .append(ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                            == PackageManager.PERMISSION_GRANTED ? "已授予" : "未授予");
        }
        env.append(", 监控应用=").append(getMonitoredApps().size()).append("个");
        env.append(", 轮询间隔=").append(getPollIntervalSeconds()).append("秒");
        try {
            CameraManager cm = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            String[] ids = cm != null ? cm.getCameraIdList() : null;
            env.append(", 摄像头数量=").append(ids == null ? 0 : ids.length);
        } catch (Exception e) {
            env.append(", 摄像头数量=查询失败");
        }
        env.append(", 服务=").append(isServiceRunning() ? "运行中" : "未运行");
        return env.toString();
    }

    /**
     * 检查必要权限是否都已授予（摄像头 + Android 13+ 的通知权限）
     */
    private boolean hasRequiredPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        return true;
    }

    /**
     * 请求运行时权限
     */
    private void requestRequiredPermissions() {
        List<String> permissions = new ArrayList<>();
        permissions.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        ActivityCompat.requestPermissions(this,
                permissions.toArray(new String[0]), REQUEST_PERMISSIONS_CODE);
    }

    /**
     * 应用启动时自动请求缺失的运行时权限
     */
    private void checkRuntimePermissionsIfNeeded() {
        if (!hasRequiredPermissions()) {
            requestRequiredPermissions();
        }
    }

    /**
     * 权限请求回调
     */
    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_PERMISSIONS_CODE) {
            return;
        }
        boolean allGranted = true;
        for (int result : grantResults) {
            if (result != PackageManager.PERMISSION_GRANTED) {
                allGranted = false;
                break;
            }
        }
        if (allGranted) {
            Toast.makeText(this, "权限已授予，开始监控", Toast.LENGTH_SHORT).show();
            startMonitorService();
        } else {
            Log.w(TAG, "onRequestPermissionsResult: 部分权限被拒绝");
            Toast.makeText(this, "权限被拒绝，无法开始监控", Toast.LENGTH_SHORT).show();
        }
    }
}
