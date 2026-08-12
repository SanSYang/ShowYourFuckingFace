package com.sansyang.showyourfuckingface;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 摄像头监控前台服务。
 * 通过 CameraManager 注册 AvailabilityCallback 监听摄像头状态：
 * 当摄像头被其他应用占用时，检测当前前台应用并发送高优先级通知提醒。
 */
public class CameraMonitorService extends Service {

    private static final String TAG = "CameraMonitorService";

    /** 停止循环响铃提醒的指令 Action */
    public static final String ACTION_STOP_ALERT = "com.sansyang.showyourfuckingface.action.STOP_ALERT";
    /** 立即自检指令 Action：触发一次探测并记录结果，便于在主界面查看检测链路是否正常 */
    public static final String ACTION_SELF_TEST = "com.sansyang.showyourfuckingface.action.SELF_TEST";
    /** 息屏挂机指令 Action：在当前界面之上启动全局黑屏覆盖层 */
    public static final String ACTION_BLACK_HANGUP = "com.sansyang.showyourfuckingface.action.BLACK_HANGUP";
    /** 退出息屏挂机指令 Action：移除全局黑屏覆盖层 */
    public static final String ACTION_EXIT_BLACK_HANGUP = "com.sansyang.showyourfuckingface.action.EXIT_BLACK_HANGUP";

    /** 检测日志保存键（有序，按换行分隔的字符串） */
    public static final String DETECTION_LOG_KEY = "detection_log";
    /** 检测日志保留的最大行数 */
    private static final int DETECTION_LOG_MAX = 60;

    private static final String SERVICE_CHANNEL_ID = "camera_monitor_channel";
    private static final String ALERT_CHANNEL_ID = "CameraMonitorChannel";
    private static final int SERVICE_NOTIFICATION_ID = 1001;
    private static final int ALERT_NOTIFICATION_ID_BASE = 1002;

    /** 轮询间隔配置（秒）存放的 SharedPreferences 名称与键 */
    public static final String PREFS_NAME = "monitor_config";
    public static final String POLL_INTERVAL_KEY = "poll_interval_seconds";
    /** 默认轮询间隔（秒），0 表示默认关闭主动轮询（仅依赖系统回调，更省电） */
    public static final int POLL_DEFAULT_SECONDS = 0;
    /** 打开轮询开关时的默认间隔（秒）：从未配置过间隔时使用 */
    public static final int POLL_ENABLE_DEFAULT_SECONDS = 10;
    /** 轮询被关闭前最后一次使用的间隔（秒），重新开启轮询时恢复该值 */
    public static final String POLL_INTERVAL_LAST_KEY = "poll_interval_last_seconds";
    /** 用户勾选的要监控的应用包名集合键 */
    public static final String MONITORED_APPS_KEY = "monitored_apps";

    /** 摄像头使用提醒的振动模式：立即振动，停顿，再次振动 */
    private static final long[] ALERT_VIBRATION_PATTERN = {0, 500, 200, 500};

    /** 识别前台应用失败后的重试延迟（毫秒）：等待前台切换事件写入 */
    private static final long IDENTIFY_RETRY_DELAY_MS = 1_500;
    /** 识别重试的最小间隔（毫秒）：防止事件持续时重试风暴 */
    private static final long IDENTIFY_RETRY_INTERVAL_MS = 2_500;
    /** 预热建立摄像头使用记录的重试：最多 3 次，间隔 5 秒 */
    private static final int PRIME_MAX_RETRIES = 3;
    private static final long PRIME_RETRY_DELAY_MS = 5_000;
    /** 探测 open 无回调的确认超时：超过该时长仍无回调判定摄像头被占用/忙，触发检测 */
    private static final long PROBE_TIMEOUT_MS = 5_000;
    /** 摄像头占用期间加速探测的间隔（毫秒）：尽快发现释放以便及时停止提醒 */
    private static final long FAST_PROBE_MS = 2_000;

    private CameraManager cameraManager;
    private NotificationManager notificationManager;
    private HandlerThread handlerThread;
    private Handler handler;
    // 息屏挂机：持有部分唤醒锁，避免 CPU 休眠导致摄像头回调延迟
    private PowerManager.WakeLock wakeLock;

    // 提醒是否处于激活状态：摄像头被监控应用占用期间保持提醒，占用全部释放后自动停止
    private boolean alertActive;
    // 是否已成功建立"最近使用摄像头"记录（Android 12+ 回调推送的前提）
    private boolean cameraUseRecordEstablished;
    // 预热重试计数
    private int primeRetryCount;
    // 诊断提醒节流：同类可修复问题 60 秒内最多提醒一次
    private static final long DIAG_COOLDOWN_MS = 60_000;
    private long lastDiagUsageAccessTime;
    private long lastDiagEmptySetTime;
    // 识别前台应用失败的重试节流时间戳
    private long lastIdentifyRetryTime;
    // 动态通知 ID：每次提醒递增，避免覆盖之前的通知
    private int alertIdCounter = ALERT_NOTIFICATION_ID_BASE;
    // 已发出的提醒通知 ID 列表，停止响铃时统一取消
    private final List<Integer> activeAlertIds = new ArrayList<>();

    // 循环响铃播放器（静态，方便 MainActivity 在服务外直接调用停止）
    private static MediaPlayer sAlertTonePlayer;
    // 播放器锁：sAlertTonePlayer 被主线程（停止）与监控线程（启动）并发访问，需串行化
    private static final Object sPlayerLock = new Object();

    // 查询"前台切换事件"的方法引用：SDK 37 起 queryUsageEvents 重命名为 queryEvents，
    // 反射按运行时实际方法名解析，兼容新旧系统
    private static final Method QUERY_EVENTS_METHOD = resolveQueryEventsMethod();

    private static Method resolveQueryEventsMethod() {
        try {
            return UsageStatsManager.class.getMethod("queryEvents", long.class, long.class);
        } catch (NoSuchMethodException ignored) {
        }
        try {
            return UsageStatsManager.class.getMethod("queryUsageEvents", long.class, long.class);
        } catch (NoSuchMethodException ignored) {
        }
        return null;
    }

    /**
     * 摄像头状态回调。
     * 系统推送依赖"自上次开机后打开过摄像头"的使用记录；轮询探测（probeCameras）
     * 每次 open 会刷新该记录，同时兜底捕获回调漏推/延迟的情况。
     */
    private final CameraManager.AvailabilityCallback availabilityCallback =
            new CameraManager.AvailabilityCallback() {

                @Override
                public void onCameraUnavailable(@NonNull String cameraId) {
                    // 过滤自身轮询探测导致的"不可用"事件：系统回调是全局状态，
                    // 自己 open 摄像头也会触发，需避免误判为"其他应用占用"。
                    // 仅当自身探测"正在打开"该摄像头时才算自身导致；探测完成
                    // （onOpened/onError/异常）即移除标记。相比时间窗判断，不会把
                    // 探测完成后的真实占用事件误过滤。
                    if (probingCameraIds.contains(cameraId)) {
                        return;
                    }
                    Log.i(TAG, "系统回调: 摄像头不可用: " + cameraId);
                    appendDetectionLog("系统回调: 摄像头 " + cameraId + " 不可用");
                    cameraOccupied.put(cameraId, true);
                    handleCameraInUse(cameraId);
                }

                @Override
                public void onCameraAvailable(@NonNull String cameraId) {
                    // 摄像头已释放：更新占用状态，所有摄像头都释放后自动停止提醒
                    cameraOccupied.put(cameraId, false);
                    stopAlertIfReleased();
                }
            };

    // 轮询探测：异步 open 未返回前跳过该摄像头，防止重入；同时用于过滤自身探测触发的系统回调
    private final Set<String> probingCameraIds = new HashSet<>();
    // 各摄像头最近探测状态（true=被占用）：仅记录状态变化，避免空闲日志刷屏
    private final Map<String, Boolean> cameraOccupied = new HashMap<>();
    // 自检等显式探测的摄像头：探测回调异步返回，需按摄像头记录 verbose 标记，
    // 以便回调发生时即使摄像头空闲也输出日志（默认轮询只记录状态变化）
    private final Set<String> verboseProbeIds = new HashSet<>();
    // 息屏挂机黑屏覆盖层（全局悬浮窗，叠加在用户当前任意应用之上，下层应用不受影响）
    private View blackOverlay;
    // 息屏挂机时保存的原屏幕亮度（-1 表示未保存），退出黑屏时恢复
    private int originalBrightness = -1;
    // 息屏挂机时保存的原亮度模式（自动/手动），退出黑屏时恢复
    private int originalBrightnessMode = -1;
    // 识别摄像头使用者时排除的包名：桌面 launcher 与系统 UI 不可能是摄像头占用者。
    // 摄像头被后台应用占用的场景下，前台事件流的最后一条常是桌面，排除后可回溯到
    // 占用发生前最近的非桌面前台应用，避免漏报（惰性初始化，仅监控线程访问）
    private Set<String> excludedIdentificationPackages;

    /**
     * 监控线程未捕获异常处理：线程静默死亡是"检测完全失效却无提示"的头号隐患。
     * 捕获后写入检测日志、发诊断通知，并自动重建线程与监听，避免永久失效。
     */
    private final Thread.UncaughtExceptionHandler threadCrashHandler = (thread, throwable) -> {
        Log.e(TAG, "监控线程异常终止", throwable);
        appendDetectionLog("监控线程异常终止, 正在自动恢复: " + throwable);
        sendDiagnosticNotification("监控异常已自动恢复",
                "监控线程发生异常，已自动重启监控。可在应用内查看“检测日志”了解详情。");
        restartMonitoring();
    };

    /**
     * 轮询探测回调：open 成功=摄像头空闲；ERROR_CAMERA_IN_USE / ERROR_MAX_CAMERAS_IN_USE=被占用
     */
    private final CameraDevice.StateCallback probeCallback = new CameraDevice.StateCallback() {

        @Override
        public void onOpened(@NonNull CameraDevice camera) {
            probingCameraIds.remove(camera.getId());
            boolean verbose = verboseProbeIds.remove(camera.getId());
            Boolean state = cameraOccupied.get(camera.getId());
            if (state == null) {
                // 首次探测到该摄像头：记录初始状态并输出日志，证明探测链路存活且能看到摄像头
                cameraOccupied.put(camera.getId(), false);
                appendDetectionLog("探测: 摄像头 " + camera.getId() + " 空闲(首次)");
            } else if (Boolean.TRUE.equals(state)) {
                cameraOccupied.put(camera.getId(), false);
                appendDetectionLog("探测: 摄像头 " + camera.getId() + " 已空闲(恢复)");
            } else if (verbose) {
                appendDetectionLog("探测: 摄像头 " + camera.getId() + " 空闲");
            }
            camera.close();
            // 该摄像头已释放：所有摄像头都释放时自动停止提醒
            stopAlertIfReleased();
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice camera) {
            probingCameraIds.remove(camera.getId());
            verboseProbeIds.remove(camera.getId());
            camera.close();
        }

        @Override
        public void onError(@NonNull CameraDevice camera, int error) {
            probingCameraIds.remove(camera.getId());
            boolean verbose = verboseProbeIds.remove(camera.getId());
            camera.close();
            if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
                    || error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE) {
                Log.w(TAG, "探测: " + camera.getId() + " 被占用, 触发提醒");
                if (!Boolean.TRUE.equals(cameraOccupied.get(camera.getId()))) {
                    cameraOccupied.put(camera.getId(), true);
                    appendDetectionLog("探测: 摄像头 " + camera.getId() + " 被占用");
                } else if (verbose) {
                    appendDetectionLog("探测: 摄像头 " + camera.getId() + " 仍被占用");
                }
                handleCameraInUse(camera.getId());
            }
        }
    };

    /**
     * 轮询探测任务：每次执行实时读取配置间隔，>0 时探测并继续调度（修改设置即时生效）
     */
    private final Runnable probeRunnable = new Runnable() {
        @Override
        public void run() {
            int interval = getPollIntervalSeconds();
            if (interval > 0) {
                probeCameras();
                scheduleProbe(interval * 1000L);
            }
        }
    };

    /**
     * 调度下一次探测。先移除队列中残留的自身消息再排入，保证任意时刻只有一条探测链，
     * 避免 onStartCommand 与 run() 并发时出现双链导致间隔翻倍/漂移。
     */
    private void scheduleProbe(long delayMs) {
        handler.removeCallbacks(probeRunnable);
        handler.postDelayed(probeRunnable, delayMs);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createNotificationChannels();

        // 独立线程处理摄像头状态回调，避免阻塞主线程。
        // 设置未捕获异常处理器：任何回调异常都导致线程静默死亡（检测完全失效），
        // 必须捕获并自动恢复，否则"服务在运行但永远检测不到"会持续出现
        handlerThread = new HandlerThread("CameraMonitorThread");
        handlerThread.setUncaughtExceptionHandler(threadCrashHandler);
        handlerThread.start();
        handler = new Handler(handlerThread.getLooper());

        // 先建立"最近使用摄像头"记录（Android 12+ 回调推送的前提），再注册监听
        primeCameraUsage();

        try {
            cameraManager.registerAvailabilityCallback(availabilityCallback, handler);
            appendDetectionLog("系统回调已注册");
        } catch (Exception e) {
            Log.e(TAG, "注册摄像头状态监听失败", e);
            appendDetectionLog("注册系统回调失败: " + e);
        }

        appendDetectionLog("服务启动, 已勾选 " + getMonitoredApps().size()
                + " 个监控应用, 轮询间隔 " + getPollIntervalSeconds() + " 秒");

        // 创建部分唤醒锁（不在 onCreate 获取，待服务真正启动后获取）
        wakeLock = ((PowerManager) getSystemService(Context.POWER_SERVICE))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CameraMonitorService::WakeLock");
    }

    /**
     * 读取轮询间隔配置（秒）；0 表示关闭轮询
     */
    private int getPollIntervalSeconds() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        return prefs.getInt(POLL_INTERVAL_KEY, POLL_DEFAULT_SECONDS);
    }

    /**
     * 读取用户勾选的要监控的应用包名集合
     */
    private Set<String> getMonitoredApps() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getStringSet(MONITORED_APPS_KEY, Collections.emptySet());
    }

    /**
     * 轮询探测：对每个摄像头 open 一次。空闲则 onOpened 后 close；被占用则触发提醒。
     * 每次 open 同时会刷新系统"最近使用摄像头"记录，增强 availability 回调的有效性。
     */
    private void probeCameras() {
        probeCameras(false);
    }

    private void probeCameras(boolean verboseLog) {
        try {
            String[] cameraIds = cameraManager.getCameraIdList();
            if (cameraIds == null) {
                return;
            }
            for (String cameraId : cameraIds) {
                if (probingCameraIds.contains(cameraId)) {
                    continue;
                }
                probingCameraIds.add(cameraId);
                // 自检等显式探测时标记该摄像头，回调返回时空闲也会输出日志
                if (verboseLog) {
                    verboseProbeIds.add(cameraId);
                }
                try {
                    cameraManager.openCamera(cameraId, probeCallback, handler);
                    // 超时确认：open 发出后 PROBE_TIMEOUT_MS 内无任何回调
                    // （onOpened/onError/onDisconnected）。部分 ROM 上摄像头被占用时
                    // open 不会立即回调 IN_USE，而是挂起直到占用者释放——若此时仅静默
                    // 清理标记，占用信号会被 open 排队机制吞掉导致完全漏报。
                    // 因此超时判定为"占用/忙"并触发检测；回调正常返回时标记已被移除，
                    // 本任务无副作用（摄像头空闲时 open 秒回 onOpened，不会走到这里）。
                    final String probeId = cameraId;
                    handler.postDelayed(() -> {
                        if (probingCameraIds.remove(probeId)) {
                            verboseProbeIds.remove(probeId);
                            if (!Boolean.TRUE.equals(cameraOccupied.get(probeId))) {
                                cameraOccupied.put(probeId, true);
                                appendDetectionLog("探测: 摄像头 " + probeId + " open 无回调, 判定占用中");
                                handleCameraInUse(probeId);
                            }
                        }
                    }, PROBE_TIMEOUT_MS);
                } catch (CameraAccessException e) {
                    // open 同步异常：摄像头被占用会同步抛 CAMERA_IN_USE，必须视为检测事件；
                    // 同时移除标记，避免该摄像头永久不再探测
                    probingCameraIds.remove(cameraId);
                    boolean verbose = verboseProbeIds.remove(cameraId);
                    if (e.getReason() == CameraAccessException.CAMERA_IN_USE
                            || e.getReason() == CameraAccessException.MAX_CAMERAS_IN_USE) {
                        Log.w(TAG, "探测: " + cameraId + " 被占用(同步异常), 触发提醒");
                        if (!Boolean.TRUE.equals(cameraOccupied.get(cameraId))) {
                            cameraOccupied.put(cameraId, true);
                            appendDetectionLog("探测: 摄像头 " + cameraId + " 被占用(同步异常)");
                        } else if (verbose) {
                            appendDetectionLog("探测: 摄像头 " + cameraId + " 仍被占用");
                        }
                        handleCameraInUse(cameraId);
                    } else {
                        Log.w(TAG, "probeCameras: open 摄像头失败: " + cameraId
                                + ", reason=" + e.getReason());
                        appendDetectionLog("探测: 摄像头 " + cameraId + " 打开失败 reason=" + e.getReason());
                    }
                } catch (Exception e) {
                    // 其他同步异常（摄像头断开/权限被撤等）：移除标记，避免该摄像头永久不再探测
                    probingCameraIds.remove(cameraId);
                    verboseProbeIds.remove(cameraId);
                    Log.w(TAG, "probeCameras: open 摄像头失败: " + cameraId, e);
                    appendDetectionLog("探测: 摄像头 " + cameraId + " 打开异常: " + e.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "probeCameras: 探测摄像头失败", e);
            appendDetectionLog("探测失败: " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    /**
     * 服务启动时主动打开一次摄像头再立即关闭，建立"最近使用摄像头"记录。
     * Android 12+（API 31+）仅向"自上次开机后打开过摄像头"的应用推送摄像头状态回调，
     * 该操作保证即使关闭轮询，availability 回调依然有效。
     * 若启动瞬间摄像头被占用导致 open 失败，会延迟重试（最多 3 次）确保记录建立。
     */
    private void primeCameraUsage() {
        try {
            String[] ids = cameraManager.getCameraIdList();
            if (ids == null || ids.length == 0) {
                appendDetectionLog("预热: 未发现任何摄像头");
                return;
            }
            cameraManager.openCamera(ids[0], new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    cameraUseRecordEstablished = true;
                    appendDetectionLog("预热: 已建立摄像头使用记录(成功打开后关闭)");
                    camera.close();
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    camera.close();
                    // 启动瞬间摄像头已被其他应用占用：同样是检测事件，立即提醒
                    if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE
                            || error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE) {
                        appendDetectionLog("预热: 摄像头 " + camera.getId() + " 已被占用");
                        handleCameraInUse(camera.getId());
                    } else {
                        appendDetectionLog("预热: 打开摄像头失败 error=" + error);
                    }
                    schedulePrimeRetry();
                }
            }, handler);
        } catch (CameraAccessException e) {
            // 启动瞬间摄像头已被占用会同步抛 CAMERA_IN_USE：视为检测事件
            if (e.getReason() == CameraAccessException.CAMERA_IN_USE
                    || e.getReason() == CameraAccessException.MAX_CAMERAS_IN_USE) {
                try {
                    String[] ids = cameraManager.getCameraIdList();
                    if (ids != null && ids.length > 0) {
                        appendDetectionLog("预热: 摄像头 " + ids[0] + " 已被占用");
                        handleCameraInUse(ids[0]);
                    }
                } catch (CameraAccessException ignored) {
                }
            } else {
                appendDetectionLog("预热: 打开摄像头失败 reason=" + e.getReason());
            }
            Log.w(TAG, "primeCameraUsage: 建立摄像头使用记录失败", e);
            schedulePrimeRetry();
        } catch (Exception e) {
            Log.w(TAG, "primeCameraUsage: 建立摄像头使用记录失败", e);
            appendDetectionLog("预热: 建立使用记录异常 " + e.getClass().getSimpleName());
            schedulePrimeRetry();
        }
    }

    /**
     * 预热失败后延迟重试：最多 PRIME_MAX_RETRIES 次，5 秒一次。
     * 轮询探测每次成功 open 也会刷新该记录，此重试仅为启动瞬间摄像头被占用时的兜底。
     */
    private void schedulePrimeRetry() {
        if (cameraUseRecordEstablished || primeRetryCount >= PRIME_MAX_RETRIES) {
            return;
        }
        primeRetryCount++;
        final int attempt = primeRetryCount;
        if (handler != null) {
            handler.postDelayed(() -> {
                if (!cameraUseRecordEstablished) {
                    appendDetectionLog("预热: 第 " + attempt + " 次重试建立使用记录");
                    primeCameraUsage();
                }
            }, PRIME_RETRY_DELAY_MS);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 处理"停止响铃"指令：停止循环提醒并取消提醒通知
        if (intent != null && ACTION_STOP_ALERT.equals(intent.getAction())) {
            stopAlertSound();
            cancelAlertNotifications();
            return START_STICKY;
        }
        // 自检指令：立即执行一次探测并记录结果，便于在主界面确认检测链路是否存活
        if (intent != null && ACTION_SELF_TEST.equals(intent.getAction())) {
            handler.post(() -> {
                appendDetectionLog("自检: 收到指令, 立即探测一次");
                probeCameras(true);
                appendDetectionLog("自检: 探测执行完毕, 请查看上方探测结果");
            });
            return START_STICKY;
        }
        // 息屏挂机指令：启动黑屏覆盖层（已激活时幂等忽略）。
        // 处理动作后不提前返回，继续走到末尾统一刷新常驻通知（按钮随挂机状态切换）
        if (intent != null && ACTION_BLACK_HANGUP.equals(intent.getAction())) {
            if (blackOverlay == null) {
                addBlackOverlay();
            }
        }
        if (intent != null && ACTION_EXIT_BLACK_HANGUP.equals(intent.getAction())) {
            removeBlackOverlay();
        }

        // 刷新常驻通知（按挂机状态构建"息屏挂机"/"退出挂机"按钮）
        refreshServiceNotification();

        // 息屏挂机：获取部分唤醒锁保持 CPU 运行（幂等，重复启动不重复获取）
        if (wakeLock != null && !wakeLock.isHeld()) {
            wakeLock.acquire();
            Log.i(TAG, "已获取 WakeLock，息屏期间保持监控");
        }

        // 启动轮询探测（间隔实时读取；重复启动先移除旧任务避免叠加）
        handler.removeCallbacks(probeRunnable);
        handler.post(probeRunnable);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /**
     * 添加全屏黑屏覆盖层（悬浮窗）：叠加在当前界面之上，下层应用不被中断。
     * 保持屏幕常亮全黑（防烧屏），点击屏幕任意位置退出。
     */
    private void addBlackOverlay() {
        if (blackOverlay != null) {
            return;
        }
        if (!PermissionUtils.isOverlayPermissionGranted(this)) {
            appendDetectionLog("息屏挂机: 未开启悬浮窗权限, 无法黑屏");
            sendDiagnosticNotification("息屏挂机需要悬浮窗权限",
                    "请开启“显示悬浮窗权限”，再使用息屏挂机");
            // 直接跳转悬浮窗权限设置页，明确引导用户开启
            try {
                Intent overlaySettings = PermissionUtils.getOverlaySettingsIntent(this);
                overlaySettings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(overlaySettings);
            } catch (Exception e) {
                Log.w(TAG, "息屏挂机: 跳转悬浮窗设置失败", e);
            }
            return;
        }
        try {
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            FrameLayout view = new FrameLayout(this);
            view.setBackgroundColor(0xFF000000);
            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    type,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.OPAQUE);
            // 点击屏幕任意位置退出黑屏
            view.setOnTouchListener((v, event) -> {
                if (event.getAction() == MotionEvent.ACTION_UP) {
                    removeBlackOverlay();
                    refreshServiceNotification(); // 通知按钮恢复为"息屏挂机"
                }
                return true; // 消费触摸，防止透传到下层应用
            });
            wm.addView(view, params);
            blackOverlay = view;
            appendDetectionLog("息屏挂机: 黑屏覆盖已开启");
            // 亮度兜底：把屏幕亮度压到最低，盖不住的 SurfaceView 画面（视频/相机预览）也几乎不可见
            dimScreenToBlack();
        } catch (Exception e) {
            Log.w(TAG, "息屏挂机: 添加黑屏覆盖失败", e);
            appendDetectionLog("息屏挂机: 黑屏覆盖失败 " + e.getClass().getSimpleName());
            sendDiagnosticNotification("息屏挂机黑屏失败",
                    "添加黑屏覆盖层异常: " + e.getClass().getSimpleName()
                            + (e.getMessage() != null ? " " + e.getMessage() : ""));
        }
    }

    /**
     * 移除黑屏覆盖层（幂等），恢复原界面显示
     */
    private void removeBlackOverlay() {
        if (blackOverlay == null) {
            return;
        }
        try {
            ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).removeView(blackOverlay);
        } catch (Exception e) {
            Log.w(TAG, "息屏挂机: 移除黑屏覆盖失败", e);
        }
        blackOverlay = null;
        appendDetectionLog("息屏挂机: 黑屏覆盖已退出");
        // 恢复原屏幕亮度
        restoreBrightness();
    }

    /**
     * 把屏幕亮度压到最低（黑屏亮度兜底）。
     * 需要"修改系统设置"权限：无权限时写日志并引导一次授权。
     */
    private void dimScreenToBlack() {
        if (!Settings.System.canWrite(this)) {
            appendDetectionLog("息屏挂机: 未授权修改系统设置, 亮度兜底未生效");
            sendDiagnosticNotification("息屏挂机亮度兜底需授权",
                    "黑屏已开启。如需把屏幕亮度压到最低（防烧屏更强），请授权“修改系统设置”权限。");
            // 跳转"修改系统设置"权限页引导授权
            try {
                Intent wsIntent = PermissionUtils.getWriteSettingsSettingsIntent(this);
                wsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(wsIntent);
            } catch (Exception e) {
                Log.w(TAG, "息屏挂机: 跳转修改系统设置失败", e);
            }
            return;
        }
        try {
            originalBrightnessMode = Settings.System.getInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            // 需先切到手动亮度模式，否则直接设置亮度值可能不生效
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            int cur = Settings.System.getInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, -1);
            if (cur > 0) {
                originalBrightness = cur;
            }
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, 1);
            appendDetectionLog("息屏挂机: 屏幕亮度已压到最低");
        } catch (Exception e) {
            Log.w(TAG, "息屏挂机: 降低亮度失败", e);
            appendDetectionLog("息屏挂机: 降低亮度失败 " + e.getClass().getSimpleName());
        }
    }

    /**
     * 恢复息屏挂机前的屏幕亮度与亮度模式（幂等）
     */
    private void restoreBrightness() {
        if (originalBrightness < 0) {
            return;
        }
        try {
            Settings.System.putInt(getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, originalBrightness);
            if (originalBrightnessMode >= 0) {
                Settings.System.putInt(getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS_MODE, originalBrightnessMode);
            }
            appendDetectionLog("息屏挂机: 屏幕亮度已恢复");
        } catch (Exception e) {
            Log.w(TAG, "息屏挂机: 恢复亮度失败", e);
        }
        originalBrightness = -1;
        originalBrightnessMode = -1;
    }

    /**
     * 刷新常驻通知：按挂机状态构建"息屏挂机"/"退出挂机"按钮
     */
    private void refreshServiceNotification() {
        Notification notification = buildServiceNotification();
        // Android 14+ 相机类型前台服务需在启动时指定类型
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(SERVICE_NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        } else {
            startForeground(SERVICE_NOTIFICATION_ID, notification);
        }
    }

    @Override
    public void onDestroy() {
        // 注销摄像头状态监听
        if (cameraManager != null) {
            try {
                cameraManager.unregisterAvailabilityCallback(availabilityCallback);
            } catch (Exception e) {
                Log.e(TAG, "注销摄像头状态监听失败", e);
            }
        }
        // 停止轮询探测
        if (handler != null) {
            handler.removeCallbacks(probeRunnable);
        }
        // 释放工作线程
        if (handlerThread != null) {
            handlerThread.quitSafely();
        }
        // 移除息屏挂机黑屏覆盖层，避免服务停止后残留悬浮窗
        removeBlackOverlay();
        // 兜底恢复屏幕亮度（若服务被杀时黑屏仍在）
        restoreBrightness();
        // 停止循环响铃并取消提醒通知
        stopAlertSound();
        cancelAlertNotifications();
        // 清除本应用的所有通知（含前台服务常驻通知）
        if (notificationManager != null) {
            notificationManager.cancelAll();
        }
        // 释放唤醒锁，避免泄漏
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            Log.i(TAG, "已释放 WakeLock");
        }
        super.onDestroy();
    }

    /**
     * 摄像头被占用时的处理：获取前台应用并发送提醒通知
     */
    private void handleCameraInUse(String cameraId) {
        // 该摄像头确实处于被占用状态（无论是否识别出使用者），供释放检测使用
        cameraOccupied.put(cameraId, true);
        // 占用期间加速探测：每 2 秒探测一次，尽快发现摄像头释放并及时停止提醒
        scheduleProbe(FAST_PROBE_MS);
        long now = System.currentTimeMillis();
        String packageName = getForegroundApp();
        // 手动指定监控应用：仅当摄像头使用者是已勾选的应用时才提醒；
        // 未勾选任何应用、识别不出包名或不在勾选列表中的情况一律跳过
        Set<String> monitoredApps = getMonitoredApps();

        if (monitoredApps.isEmpty()) {
            Log.i(TAG, "摄像头被占用，但未勾选任何监控应用，已跳过: " + cameraId);
            appendDetectionLog("摄像头被占用但未勾选监控应用, 跳过");
            sendEmptySetHintIfNeeded(now);
            return;
        }
        if (packageName == null) {
            Log.i(TAG, "摄像头被占用，但无法识别使用者，已跳过: " + cameraId
                    + ", 使用情况访问权限=" + PermissionUtils.isUsageAccessGranted(this));
            if (PermissionUtils.isUsageAccessGranted(this)) {
                // 已授权但暂未识别出：前台切换事件可能尚未写入，短延迟重试一次消除漏报
                if (now - lastIdentifyRetryTime >= IDENTIFY_RETRY_INTERVAL_MS) {
                    lastIdentifyRetryTime = now;
                    final String camId = cameraId;
                    if (handler != null) {
                        handler.postDelayed(() -> handleCameraInUse(camId), IDENTIFY_RETRY_DELAY_MS);
                    }
                    Log.i(TAG, "识别失败, " + (IDENTIFY_RETRY_DELAY_MS / 1000) + "s 后重试: " + cameraId);
                    appendDetectionLog("无法识别摄像头使用者, 1.5s 后重试");
                }
            } else {
                // 权限未授予时提示（该原因可修复）；后台/息屏使用识别不出属系统限制，不打扰
                appendDetectionLog("未授予使用情况访问权限, 无法识别摄像头使用者");
                sendUsageAccessHintIfNeeded(now);
            }
            return;
        }
        if (!monitoredApps.contains(packageName)) {
            Log.i(TAG, "摄像头被占用，但使用者不在监控列表中，已跳过: " + packageName);
            appendDetectionLog("识别到 " + packageName + ", 不在监控列表, 跳过");
            return;
        }
        String appName = getAppName(packageName);
        Log.w(TAG, "摄像头被占用: " + cameraId + ", 前台应用: " + appName);
        startAlert(appName, cameraId);
    }

    /**
     * 开始提醒（幂等）：监控应用占用摄像头期间只提醒一次并保持，
     * 摄像头全部释放后由 stopAlertIfReleased 自动停止。无冷却期：
     * 应用释放摄像头后再次占用，会立即再次提醒。
     */
    private void startAlert(String appName, String cameraId) {
        if (alertActive) {
            appendDetectionLog("检测到 " + appName + " 继续使用摄像头, 提醒保持中");
            return;
        }
        alertActive = true;
        appendDetectionLog("检测到 " + appName + " 使用摄像头, 已发送提醒");
        sendAlertNotification(appName, cameraId);
        startAlertSound();
    }

    /**
     * 所有摄像头均已释放时停止提醒（停止响铃 + 取消提醒通知）。
     * 由探测空闲回调与系统 onCameraAvailable 回调触发。
     */
    private void stopAlertIfReleased() {
        for (Boolean occupied : cameraOccupied.values()) {
            if (Boolean.TRUE.equals(occupied)) {
                return;
            }
        }
        if (alertActive) {
            alertActive = false;
            stopAlertSound();
            cancelAlertNotifications();
            appendDetectionLog("摄像头占用已释放, 停止提醒");
        }
    }

    /**
     * 使用情况访问权限缺失时的诊断提醒（60 秒内最多一次）
     */
    private void sendUsageAccessHintIfNeeded(long now) {
        if (now - lastDiagUsageAccessTime < DIAG_COOLDOWN_MS) {
            return;
        }
        lastDiagUsageAccessTime = now;
        sendDiagnosticNotification("监控需要授权",
                "未授予“使用情况访问权限”，无法识别哪个应用在使用摄像头，请到设置中开启");
    }

    /**
     * 未勾选任何监控应用时的诊断提醒（60 秒内最多一次）
     */
    private void sendEmptySetHintIfNeeded(long now) {
        if (now - lastDiagEmptySetTime < DIAG_COOLDOWN_MS) {
            return;
        }
        lastDiagEmptySetTime = now;
        sendDiagnosticNotification("监控需要配置",
                "尚未勾选要监控的应用，请在“监控应用”中选择要检测的应用");
    }

    /**
     * 发送诊断提醒通知（用于提示可修复的配置/授权问题）
     */
    private void sendDiagnosticNotification(String title, String text) {
        if (notificationManager == null) {
            return;
        }
        try {
            Notification notification = new NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .build();
            notificationManager.notify(++alertIdCounter, notification);
        } catch (Exception e) {
            Log.e(TAG, "发送诊断提醒失败", e);
        }
    }

    /**
     * 发送高优先级提醒通知（Android 8.0+ 由 HIGH 重要级别渠道实现横幅提醒）
     */
    private void sendAlertNotification(String appName, String cameraId) {
        if (notificationManager == null) {
            return;
        }
        // 点击通知回到主界面（打开应用即停止响铃）
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE);

        // 通知上的"停止响铃"操作：向服务发送停止指令
        Intent stopIntent = new Intent(this, CameraMonitorService.class);
        stopIntent.setAction(ACTION_STOP_ALERT);
        PendingIntent stopPendingIntent = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE);

        int notificationId = alertIdCounter++;
        Notification notification = new NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(getString(R.string.camera_alert_title))
                .setContentText(getString(R.string.camera_alert_text, appName, cameraId))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVibrate(ALERT_VIBRATION_PATTERN)
                .setContentIntent(pendingIntent)
                .addAction(0, getString(R.string.camera_alert_stop_action), stopPendingIntent)
                // 不自动取消：用户须点击通知或打开应用才停止提醒
                .setAutoCancel(false)
                .build();
        // 动态通知 ID：每次提醒递增，避免覆盖之前的提醒
        try {
            notificationManager.notify(notificationId, notification);
            activeAlertIds.add(notificationId);
        } catch (Exception e) {
            Log.e(TAG, "发送摄像头使用提醒失败", e);
        }
    }

    /**
     * 开始循环响铃提醒（音量跟随系统"通知音量"，受勿扰模式约束）
     */
    private void startAlertSound() {
        synchronized (sPlayerLock) {
            try {
                if (sAlertTonePlayer != null && sAlertTonePlayer.isPlaying()) {
                    return;
                }
                stopAlertSound();
                Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                sAlertTonePlayer = new MediaPlayer();
                sAlertTonePlayer.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
                sAlertTonePlayer.setDataSource(this, uri);
                sAlertTonePlayer.setLooping(true);
                // 异步 prepare：阻塞调用会拖慢摄像头回调线程，造成后续事件积压。
                // 回调可能在播放器已被主线程释放后触发，必须捕获异常防止监控线程崩溃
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
                sAlertTonePlayer.prepareAsync();
            } catch (Exception e) {
                Log.e(TAG, "startAlertSound: 播放循环提醒音失败", e);
            }
        }
    }

    /**
     * 停止循环响铃提醒（静态方法，供 MainActivity 在打开应用时直接调用）
     */
    public static void stopAlertSound() {
        synchronized (sPlayerLock) {
            try {
                if (sAlertTonePlayer != null) {
                    if (sAlertTonePlayer.isPlaying()) {
                        sAlertTonePlayer.stop();
                    }
                    sAlertTonePlayer.release();
                    sAlertTonePlayer = null;
                }
            } catch (Exception e) {
                Log.e(TAG, "stopAlertSound: 停止响铃失败", e);
            }
        }
    }

    /**
     * 取消所有已发出的提醒通知
     */
    private void cancelAlertNotifications() {
        if (notificationManager == null) {
            return;
        }
        for (int id : activeAlertIds) {
            try {
                notificationManager.cancel(id);
            } catch (Exception ignored) {
            }
        }
        activeAlertIds.clear();
    }

    /**
     * 创建通知渠道（Android 8.0+ 必须）
     */
    private void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // 前台服务常驻通知：低重要级别，不打扰
            NotificationChannel serviceChannel = new NotificationChannel(
                    SERVICE_CHANNEL_ID,
                    getString(R.string.camera_monitor_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            serviceChannel.setDescription(getString(R.string.camera_monitor_channel_desc));

            // 摄像头使用提醒：高重要级别，支持横幅/声音/振动提醒
            NotificationChannel alertChannel = new NotificationChannel(
                    ALERT_CHANNEL_ID,
                    getString(R.string.camera_alert_channel_name),
                    NotificationManager.IMPORTANCE_HIGH);
            alertChannel.setDescription(getString(R.string.camera_alert_channel_desc));
            alertChannel.enableVibration(true);
            alertChannel.setVibrationPattern(ALERT_VIBRATION_PATTERN);
            // 关闭渠道自带的一次性提示音：循环响铃由 MediaPlayer 播放，避免双音叠加
            alertChannel.setSound(null, null);

            notificationManager.createNotificationChannel(serviceChannel);
            notificationManager.createNotificationChannel(alertChannel);
        }
    }

    /**
     * 服务启动时显示的常驻通知
     */
    private Notification buildServiceNotification() {
        // "息屏挂机"/"退出挂机"操作：通过服务指令启停全局黑屏覆盖层（悬浮窗），
        // 黑屏叠加在当前界面之上，下层视频/应用不被中断，点击屏幕退出后回到原界面
        boolean hangingUp = blackOverlay != null;
        String actionLabel = getString(hangingUp
                ? R.string.black_screen_exit_action
                : R.string.black_screen_hang_up_action);
        Intent overlayIntent = new Intent(this, CameraMonitorService.class);
        overlayIntent.setAction(hangingUp ? ACTION_EXIT_BLACK_HANGUP : ACTION_BLACK_HANGUP);
        PendingIntent overlayPendingIntent = PendingIntent.getService(
                this, 3, overlayIntent, PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, SERVICE_CHANNEL_ID)
                .setContentTitle(getString(R.string.camera_monitor_notification_title))
                .setContentText(getString(R.string.camera_monitor_notification_text))
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(0, actionLabel, overlayPendingIntent)
                .build();
    }

    /**
     * 获取摄像头使用者的候选应用包名。
     * 优先用实时事件流取"最后一个非桌面前台切换事件"（排除桌面/系统 UI/本应用自身）：
     * 摄像头被后台应用占用、前台停在桌面时，可回溯到占用发生前最近的非桌面应用，
     * 避免误归因到桌面导致漏报；事件流无结果时依次兜底 15 分钟聚合、当日聚合
     * （部分 ROM 的事件流/短窗口查询可能返回空，当日整段查询覆盖面最广）。
     */

    /**
     * 识别时排除的包名集合（惰性构建）：当前桌面 launcher + 系统 UI + 常见桌面包名。
     * 摄像头占用者不可能是桌面/系统 UI，排除后可回溯最近的非桌面应用作为占用者候选。
     */
    private Set<String> getExcludedIdentificationPackages() {
        if (excludedIdentificationPackages == null) {
            Set<String> set = new HashSet<>();
            set.add("android");
            set.add("com.android.systemui");
            set.add("com.android.settings");
            // 当前生效的桌面 launcher（HOME intent 查询；对 launcher 有包可见性豁免）
            try {
                Intent homeIntent = new Intent(Intent.ACTION_MAIN);
                homeIntent.addCategory(Intent.CATEGORY_HOME);
                List<ResolveInfo> homes = getPackageManager()
                        .queryIntentActivities(homeIntent, 0);
                for (ResolveInfo ri : homes) {
                    if (ri != null && ri.activityInfo != null) {
                        set.add(ri.activityInfo.packageName);
                    }
                }
            } catch (Exception ignored) {
            }
            // 常见桌面包名兜底：个别 ROM 查询失败/返回异常时仍能排除
            set.add("com.android.launcher");
            set.add("com.android.launcher2");
            set.add("com.android.launcher3");
            set.add("com.google.android.apps.nexuslauncher");
            set.add("com.miui.home");
            set.add("com.huawei.android.launcher");
            set.add("com.oppo.launcher");
            set.add("com.vivo.launcher");
            set.add("com.oneplus.launcher");
            excludedIdentificationPackages = set;
        }
        return excludedIdentificationPackages;
    }

    /**
     * 该包名是否应在识别摄像头使用者时排除：本应用自身、桌面 launcher、系统 UI。
     */
    private boolean isExcludedForIdentification(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.equals(getPackageName())) {
            return true;
        }
        return getExcludedIdentificationPackages().contains(pkg);
    }

    private String getForegroundApp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            UsageStatsManager usm = (UsageStatsManager) getSystemService(Context.USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            try {
                // 从当日零点起查询事件流，覆盖"长时间停留前台"的应用
                Calendar calendar = Calendar.getInstance();
                calendar.set(Calendar.HOUR_OF_DAY, 0);
                calendar.set(Calendar.MINUTE, 0);
                calendar.set(Calendar.SECOND, 0);
                calendar.set(Calendar.MILLISECOND, 0);
                long dayStart = calendar.getTimeInMillis();
                if (now <= dayStart) {
                    // 系统时间异常（如被回拨）时兜底，避免查询区间非法
                    dayStart = now - 60_000L;
                }
                // 1) 事件流：最后一个前台切换事件 = 当前前台应用（实时，无聚合滞后）
                String eventApp = getLastForegroundEventApp(usm, dayStart, now);
                if (eventApp != null) {
                    return eventApp;
                }
                // 2) 兜底：最近 15 分钟聚合统计中最晚使用（短窗口，避免陈旧归因）
                List<UsageStats> stats = usm.queryUsageStats(
                        UsageStatsManager.INTERVAL_BEST, now - 15 * 60_000L, now);
                UsageStats mostRecent = pickMostRecent(stats);
                if (mostRecent != null) {
                    Log.i(TAG, "识别前台应用: " + mostRecent.getPackageName() + " (来自15分钟聚合)");
                    return mostRecent.getPackageName();
                }
                // 3) 兜底：当日整段查询中最晚使用。事件流与短窗口均查不到多为 ROM 兼容
                //    性问题，当日窗口覆盖面最广，保证摄像头使用者仍能被识别出来
                List<UsageStats> dayStats = usm.queryUsageStats(
                        UsageStatsManager.INTERVAL_BEST, dayStart, now);
                UsageStats dayMost = pickMostRecent(dayStats);
                if (dayMost != null) {
                    Log.i(TAG, "识别前台应用: " + dayMost.getPackageName() + " (来自当日兜底)");
                    return dayMost.getPackageName();
                }
                if (!PermissionUtils.isUsageAccessGranted(this)) {
                    Log.w(TAG, "getForegroundApp: 未授予使用情况访问权限，无法识别前台应用");
                } else {
                    // 已授权却查不到数据：多为 ROM 统计兼容性问题，输出细节便于定位
                    Log.w(TAG, "getForegroundApp: 已授权但查询不到任何使用记录"
                            + ", 15分钟统计数=" + (stats == null ? 0 : stats.size())
                            + ", 当日统计数=" + (dayStats == null ? 0 : dayStats.size()));
                }
            } catch (Exception e) {
                Log.w(TAG, "getForegroundApp: 查询使用统计失败", e);
            }
        }
        // 兜底：仅低版本系统有效（Android 5.0+ getRunningTasks 只能看到自己的任务）
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                if (tasks != null && !tasks.isEmpty() && tasks.get(0).topActivity != null) {
                    return tasks.get(0).topActivity.getPackageName();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "获取前台应用失败", e);
        }
        return null;
    }

    /**
     * 从使用事件流中取"最后一个前台切换事件"对应的应用包名（排除本应用自身）。
     * 事件流实时性优于聚合统计，可避免摄像头事件触发时聚合数据尚未刷新导致的漏报。
     */
    private String getLastForegroundEventApp(UsageStatsManager usm, long begin, long end) {
        UsageEvents events = null;
        if (QUERY_EVENTS_METHOD != null) {
            try {
                events = (UsageEvents) QUERY_EVENTS_METHOD.invoke(usm, begin, end);
            } catch (IllegalAccessException | InvocationTargetException e) {
                Log.w(TAG, "getLastForegroundEventApp: 查询前台切换事件失败", e);
            }
        }
        if (events == null) {
            return null;
        }
        String lastApp = null;
        long lastTime = 0;
        UsageEvents.Event event = new UsageEvents.Event();
        while (events.hasNextEvent()) {
            events.getNextEvent(event);
            int type = event.getEventType();
            // API 21+ MOVE_TO_FOREGROUND；API 29+ ACTIVITY_RESUMED（MOVE_TO_FOREGROUND 已弃用）
            if (type != UsageEvents.Event.MOVE_TO_FOREGROUND
                    && type != UsageEvents.Event.ACTIVITY_RESUMED) {
                continue;
            }
            String pkg = event.getPackageName();
            // 排除本应用自身、桌面 launcher 与系统 UI：摄像头占用者不可能是这些，
            // 当占用者是后台应用（前台停在桌面）时，可回溯到占用发生前最近的非桌面应用
            if (isExcludedForIdentification(pkg)) {
                continue;
            }
            if (event.getTimeStamp() > lastTime) {
                lastTime = event.getTimeStamp();
                lastApp = pkg;
            }
        }
        if (lastApp != null) {
            Log.i(TAG, "识别前台应用: " + lastApp + " (来自事件流)");
        }
        return lastApp;
    }

    /**
     * 从使用统计中选出最近使用（排除本应用自身）的应用
     */
    private UsageStats pickMostRecent(List<UsageStats> stats) {
        if (stats == null) {
            return null;
        }
        UsageStats mostRecent = null;
        for (UsageStats s : stats) {
            // 排除本应用自身、桌面 launcher 与系统 UI，选出最近使用的其他应用
            if (isExcludedForIdentification(s.getPackageName())) {
                continue;
            }
            if (s.getLastTimeUsed() > 0
                    && (mostRecent == null
                    || s.getLastTimeUsed() > mostRecent.getLastTimeUsed())) {
                mostRecent = s;
            }
        }
        return mostRecent;
    }

    /**
     * 将包名解析为应用显示名称
     */
    private String getAppName(String packageName) {
        try {
            PackageManager pm = getPackageManager();
            return (String) pm.getApplicationLabel(
                    pm.getApplicationInfo(packageName, 0));
        } catch (PackageManager.NameNotFoundException e) {
            return packageName;
        }
    }

    /**
     * 写入应用内检测日志（带时间戳，保留最近 DETECTION_LOG_MAX 行）。
     * 供无 adb 环境下在主界面查看检测链路各环节的实际行为，定位"检测不到"的原因。
     */
    private void appendDetectionLog(String message) {
        writeDetectionLog(this, message);
        Log.i(TAG, message);
    }

    /**
     * 供外部（如主界面自检）写入检测日志的静态方法。
     * 与实例方法共用同一写入逻辑，保证格式与上限一致。
     */
    public static void writeDetectionLog(Context context, String message) {
        try {
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            String time = new SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                    .format(new Date());
            String line = time + " " + message;
            String existing = prefs.getString(DETECTION_LOG_KEY, "");
            String joined = existing.isEmpty() ? line : existing + "\n" + line;
            String[] lines = joined.split("\n", -1);
            if (lines.length > DETECTION_LOG_MAX) {
                StringBuilder sb = new StringBuilder();
                for (int i = lines.length - DETECTION_LOG_MAX; i < lines.length; i++) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(lines[i]);
                }
                joined = sb.toString();
            }
            prefs.edit().putString(DETECTION_LOG_KEY, joined).apply();
        } catch (Exception e) {
            Log.w(TAG, "writeDetectionLog 失败", e);
        }
    }

    /**
     * 监控线程异常后的自动恢复：重建线程、重注册回调、重排轮询。
     * 被 threadCrashHandler 调用（线程已死，旧 looper 不可复用）。
     */
    private void restartMonitoring() {
        try {
            if (handlerThread != null) {
                try {
                    handlerThread.quit();
                } catch (Exception ignored) {
                }
            }
            handlerThread = new HandlerThread("CameraMonitorThread");
            handlerThread.setUncaughtExceptionHandler(threadCrashHandler);
            handlerThread.start();
            handler = new Handler(handlerThread.getLooper());
            try {
                cameraManager.unregisterAvailabilityCallback(availabilityCallback);
            } catch (Exception ignored) {
            }
            cameraManager.registerAvailabilityCallback(availabilityCallback, handler);
            handler.post(probeRunnable);
            appendDetectionLog("监控线程已重建并恢复运行");
        } catch (Exception e) {
            Log.e(TAG, "自动恢复监控失败", e);
            appendDetectionLog("自动恢复监控失败: " + e);
        }
    }
}
