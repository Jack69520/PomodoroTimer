package com.skyinit.pomodorotimer.util;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

/**
 * 设置页系统权限检测与跳转。
 * <ul>
 *   <li>运行时权限：优先系统授权弹窗；永久拒绝等无法再弹框时，Intent 到应用详情/权限相关设置页兜底。</li>
 *   <li>特殊权限（精确闹钟 / 电池优化 / 使用情况 / 悬浮窗，以及 API 33 以下通知）：走对应系统授权页或弹窗。</li>
 * </ul>
 */
public final class SettingsPermissionHelper {

    public enum Kind {
        NOTIFICATION,
        /** API 32 及以下：统一的存储/媒体访问 */
        MEDIA_FILES,
        /** API 33+：音乐与音频 */
        MUSIC_AUDIO,
        /** API 33+：照片（本应用声明 READ_MEDIA_IMAGES） */
        PHOTOS_VIDEOS,
        CAMERA,
        EXACT_ALARM,
        /** 忽略电池优化（Doze / 后台限制） */
        BATTERY_OPTIMIZATION,
        /** 应用屏蔽：使用情况访问 */
        USAGE_STATS_BLOCKING,
        /** 应用屏蔽：悬浮窗 */
        OVERLAY_BLOCKING,
        /** 厂商应用列表权限，仅用于应用屏蔽。 / OEM app-list permission, used only for app blocking. */
        GET_INSTALLED_APPS,
        /** Android 应用可见性权限，仅用于应用屏蔽。 / Android package visibility, used only for app blocking. */
        QUERY_ALL_PACKAGES
    }

    private SettingsPermissionHelper() {
    }

    /**
     * 厂商权限只在 PackageManager 能查到该权限定义时披露，不按品牌、清单声明或授权结果猜测。
     * QUERY_ALL_PACKAGES 则始终披露，包括不需要它的 Android 版本。
     * Disclose the OEM row only when PackageManager reports the permission definition; do not
     * infer support from the brand, the app manifest, or the grant. Always disclose QUERY_ALL_PACKAGES,
     * even on Android versions that do not require it.
     */
    public static boolean isApplicable(@NonNull Context context, @NonNull Kind kind) {
        return kind == Kind.GET_INSTALLED_APPS
                ? PermissionUtils.supportsGetInstalledAppsRuntimePermission(context)
                : isApplicable(kind);
    }

    /**
     * 仅供不依赖 ROM 权限定义的调用点（如铃声选择）；权限披露页须用带 Context 的版本。
     * For callers that need only SDK-based rules (e.g. ringtone selection). The disclosure screen
     * must use the overload that takes a Context.
     */
    public static boolean isApplicable(@NonNull Kind kind) {
        switch (kind) {
            case NOTIFICATION:
                return true;
            case MEDIA_FILES:
                return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU;
            case MUSIC_AUDIO:
            case PHOTOS_VIDEOS:
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU;
            case CAMERA:
                return true;
            case EXACT_ALARM:
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
            case BATTERY_OPTIMIZATION:
                // minSdk 28，Doze 白名单 API 自 23 起可用
                return true;
            case USAGE_STATS_BLOCKING:
            case OVERLAY_BLOCKING:
            case QUERY_ALL_PACKAGES:
                return true;
            default:
                return false;
        }
    }

    /**
     * 此处的「需授权」指该权限在当前版本上适用，不意味着用户必须手动授权。
     * Android 11 以前没有 QUERY_ALL_PACKAGES；保留披露行但标为「无需授权」。
     * “Required” here means the permission applies, not that the user must grant it manually.
     * QUERY_ALL_PACKAGES did not exist before Android 11; keep the row and show “Not required.”
     */
    public static boolean isAuthorizationRequired(@NonNull Kind kind) {
        return kind != Kind.QUERY_ALL_PACKAGES || Build.VERSION.SDK_INT >= Build.VERSION_CODES.R;
    }

    /**
     * 权限已注册或未授予，都不代表可动态申请。仅当系统将应用列表权限定义为 dangerous 时，
     * 才提供授权入口；标准 Android 的 QUERY_ALL_PACKAGES 通常在安装时授予。
     * Registration or denial alone does not make an app-list permission requestable. Offer an
     * action only if the system defines it as dangerous; standard Android grants QUERY_ALL_PACKAGES at install time.
     */
    public static boolean canRequestPermission(@NonNull Context context, @NonNull Kind kind) {
        switch (kind) {
            case GET_INSTALLED_APPS:
            case QUERY_ALL_PACKAGES:
                return getRuntimePermission(context, kind) != null;
            default:
                return true;
        }
    }

    public static boolean isGranted(@NonNull Context context, @NonNull Kind kind) {
        if (kind != Kind.GET_INSTALLED_APPS && !isApplicable(kind)) {
            return true;
        }
        switch (kind) {
            case NOTIFICATION:
                return NotificationPermission.hasNotificationPermission(context);
            case MEDIA_FILES:
                return hasRuntimePermission(context, Manifest.permission.READ_EXTERNAL_STORAGE);
            case MUSIC_AUDIO:
                return hasRuntimePermission(context, Manifest.permission.READ_MEDIA_AUDIO);
            case PHOTOS_VIDEOS:
                return hasRuntimePermission(context, Manifest.permission.READ_MEDIA_IMAGES);
            case CAMERA:
                return hasRuntimePermission(context, Manifest.permission.CAMERA);
            case EXACT_ALARM:
                return ExactAlarmPermissionHelper.canScheduleExactAlarms(context);
            case BATTERY_OPTIMIZATION:
                return isIgnoringBatteryOptimizations(context);
            case USAGE_STATS_BLOCKING:
                return PermissionUtils.hasUsageStatsPermission(context);
            case OVERLAY_BLOCKING:
                return PermissionUtils.hasOverlayPermission(context);
            case GET_INSTALLED_APPS:
                // 直接按 OEM 权限名检查；功能层 helper 对不支持的设备返回 true，含义是「不需要」，并非授权。
                // Check the OEM grant directly. The feature helper returns true on unsupported devices to mean “not needed.”
                return hasRuntimePermission(context, PermissionUtils.PERMISSION_GET_INSTALLED_APPS);
            case QUERY_ALL_PACKAGES:
                // 只读 Android 权限自身的系统授权，不参考 OEM 权限、功能合并结果或扫描到的列表。
                // Read only the Android permission's own grant, never the OEM grant, combined feature gate, or scan result.
                return isAuthorizationRequired(kind)
                        && PermissionUtils.hasQueryAllPackagesPermission(context);
            default:
                return false;
        }
    }

    /**
     * 返回可传给 {@code requestPermissions} 的完整权限名。两个应用列表权限分别查系统保护级别，
     * 不能用一个权限名申请另一个，也不能因清单已声明就假定可弹框。
     * Return the full name to pass to {@code requestPermissions}. Probe each app-list permission's
     * protection level independently; neither a manifest entry nor the other permission makes it requestable.
     */
    @Nullable
    public static String getRuntimePermission(@NonNull Context context, @NonNull Kind kind) {
        switch (kind) {
            case GET_INSTALLED_APPS:
                return PermissionUtils.isRuntimePermission(context, PermissionUtils.PERMISSION_GET_INSTALLED_APPS)
                        ? PermissionUtils.PERMISSION_GET_INSTALLED_APPS : null;
            case QUERY_ALL_PACKAGES:
                return isAuthorizationRequired(kind)
                        && PermissionUtils.isRuntimePermission(context, Manifest.permission.QUERY_ALL_PACKAGES)
                        ? Manifest.permission.QUERY_ALL_PACKAGES : null;
            default:
                return getRuntimePermission(kind);
        }
    }

    @Nullable
    public static String getRuntimePermission(@NonNull Kind kind) {
        if (!isApplicable(kind)) {
            return null;
        }
        switch (kind) {
            case NOTIFICATION:
                return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        ? Manifest.permission.POST_NOTIFICATIONS
                        : null;
            case MEDIA_FILES:
                return Manifest.permission.READ_EXTERNAL_STORAGE;
            case MUSIC_AUDIO:
                return Manifest.permission.READ_MEDIA_AUDIO;
            case PHOTOS_VIDEOS:
                return Manifest.permission.READ_MEDIA_IMAGES;
            case CAMERA:
                return Manifest.permission.CAMERA;
            default:
                return null;
        }
    }

    /**
     * 打开与该权限相关的系统设置页。无法精确定位时回退到应用详情页。
     *
     * @return true 表示已成功发起跳转
     */
    public static boolean openPermissionSettings(@NonNull Activity activity, @NonNull Kind kind) {
        if (kind == Kind.BATTERY_OPTIMIZATION) {
            return openBatteryOptimizationSettings(activity);
        }
        try {
            Intent intent = createSettingsIntent(activity, kind);
            activity.startActivity(intent);
            return true;
        } catch (Exception primary) {
            try {
                activity.startActivity(createAppDetailsIntent(activity));
                return true;
            } catch (Exception fallback) {
                return false;
            }
        }
    }

    /**
     * 电池优化：优先系统「忽略电池优化」快速授权弹窗；失败则打开电池优化列表，再兜底应用详情。
     */
    private static boolean openBatteryOptimizationSettings(@NonNull Activity activity) {
        try {
            Intent request = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            request.setData(Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(request);
            return true;
        } catch (Exception ignored) {
            // 部分机型或永久拒绝后不再支持快速弹窗
        }
        try {
            activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            return true;
        } catch (Exception ignored) {
            // continue
        }
        try {
            activity.startActivity(createAppDetailsIntent(activity));
            return true;
        } catch (Exception fallback) {
            return false;
        }
    }

    @NonNull
    public static Intent createSettingsIntent(@NonNull Context context, @NonNull Kind kind) {
        switch (kind) {
            case EXACT_ALARM:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Intent exact = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
                    exact.setData(Uri.parse("package:" + context.getPackageName()));
                    return exact;
                }
                break;
            case BATTERY_OPTIMIZATION:
                Intent battery = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                battery.setData(Uri.parse("package:" + context.getPackageName()));
                return battery;
            case USAGE_STATS_BLOCKING:
                return new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            case OVERLAY_BLOCKING:
                Intent overlay = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
                overlay.setData(Uri.parse("package:" + context.getPackageName()));
                return overlay;
            case NOTIFICATION:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent notification = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                    notification.putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
                    return notification;
                }
                break;
            default:
                break;
        }
        return createAppDetailsIntent(context);
    }

    @NonNull
    public static Intent createAppDetailsIntent(@NonNull Context context) {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.parse("package:" + context.getPackageName()));
        return intent;
    }

    /**
     * 是否应直接打开设置页（用户曾拒绝且系统不再弹出授权框）。
     * <p>
     * 判定依赖 {@link #wasRequestedBefore}：须在真正 {@code requestPermissions} /
     * {@code launch} 系统授权框之后再 {@link #markRequested}，否则首次点击会被误判为永久拒绝。
     */
    public static boolean shouldOpenSettingsDirectly(
            @NonNull Activity activity,
            @NonNull Kind kind) {
        String permission = getRuntimePermission(activity, kind);
        if (permission == null) {
            return true;
        }
        if (isGranted(activity, kind)) {
            return false;
        }
        // 从未请求过：应先弹系统对话框
        // 已拒绝且不再显示 rationale：视为永久拒绝，直接进设置
        boolean showRationale = ActivityCompat.shouldShowRequestPermissionRationale(activity, permission);
        return !showRationale && wasRequestedBefore(activity, permission);
    }

    /**
     * 标记已向系统发起过运行时授权请求。仅在即将 launch 系统授权框时调用。
     */
    public static void markRequested(@NonNull Context context, @NonNull String permission) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(keyRequested(permission), true)
                .apply();
    }

    public static boolean wasRequestedBefore(@NonNull Context context, @NonNull String permission) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(keyRequested(permission), false);
    }

    public static boolean isIgnoringBatteryOptimizations(@NonNull Context context) {
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    private static boolean hasRuntimePermission(@NonNull Context context, @NonNull String permission) {
        return ContextCompat.checkSelfPermission(context, permission)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static final String PREFS = "settings_permission_prefs";

    private static String keyRequested(String permission) {
        return "requested_" + permission;
    }
}
