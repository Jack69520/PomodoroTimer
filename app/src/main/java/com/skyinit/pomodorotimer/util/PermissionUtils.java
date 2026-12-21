package com.skyinit.pomodorotimer.util;

import com.skyinit.pomodorotimer.R;
import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import java.util.ArrayList;

public class PermissionUtils {
    private static final String TAG = "PermissionUtils";

    /**
     * 国内 ROM（荣耀/华为/小米/OPPO/vivo 等）按 TTAF 要求增加的「读取应用列表」运行时权限。
     * 原生 Android / 多数海外 ROM 上通常不存在该权限定义，无需申请。
     */
    public static final String PERMISSION_GET_INSTALLED_APPS =
            "com.android.permission.GET_INSTALLED_APPS";
    
    /**
     * 检查是否有应用使用统计权限
     */
    public static boolean hasUsageStatsPermission(Context context) {
        try {
            AppOpsManager appOps = (AppOpsManager) context.getSystemService(Context.APP_OPS_SERVICE);
            int mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, 
                android.os.Process.myUid(), context.getPackageName());
            return mode == AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            Log.e(TAG, "Error checking usage stats permission", e);
            return false;
        }
    }
    
    /**
     * 请求应用使用统计权限
     */
    public static void requestUsageStatsPermission(Activity activity, int requestCode) {
        try {
            Intent intent = new Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS);
            activity.startActivityForResult(intent, requestCode);
        } catch (Exception e) {
            Log.e(TAG, "Error requesting usage stats permission", e);
        }
    }
    
    /**
     * 检查是否有悬浮窗权限
     */
    public static boolean hasOverlayPermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return Settings.canDrawOverlays(context);
        }
        return true;
    }
    
    /**
     * 请求悬浮窗权限
     */
    public static void requestOverlayPermission(Activity activity, int requestCode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
            intent.setData(Uri.parse("package:" + activity.getPackageName()));
            activity.startActivityForResult(intent, requestCode);
        }
    }
    
    /**
     * Android 11+ 按完整权限名向系统检查 QUERY_ALL_PACKAGES；低版本的 true 表示功能无需此权限，
     * 不是授权记录。权限披露页必须单独将低版本标为「无需授权」。
     * On Android 11+, check the grant for the full QUERY_ALL_PACKAGES permission name. On older
     * versions, true means the feature does not require this permission, not that it was granted.
     * The disclosure screen must show “Not required” separately.
     */
    public static boolean hasQueryAllPackagesPermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return context.checkSelfPermission(android.Manifest.permission.QUERY_ALL_PACKAGES) 
                == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    /**
     * 既有方法名保留：它只检查系统是否注册了 OEM 权限，不检查是否已授予或可在运行时申请。
     * 原生 Android 等未注册该权限的系统返回 false。权限声明存在于应用清单不等于系统已注册它。
     * Despite its historical name, this method checks only whether the OS defines the OEM permission,
     * not whether it was granted or can be requested at runtime. A manifest declaration is not an OS definition.
     */
    public static boolean supportsGetInstalledAppsRuntimePermission(Context context) {
        return getPermissionInfoOrNull(context, PERMISSION_GET_INSTALLED_APPS) != null;
    }

    /**
     * 是否已具备 OEM 应用列表权限。
     * 系统不支持该权限时视为已满足，直接依赖 {@link #hasQueryAllPackagesPermission}。
     */
    public static boolean hasGetInstalledAppsPermission(Context context) {
        if (!supportsGetInstalledAppsRuntimePermission(context)) {
            return true;
        }
        return context.checkSelfPermission(PERMISSION_GET_INSTALLED_APPS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 系统支持 GET_INSTALLED_APPS 且尚未授予 → 需要动态申请。
     * 不支持的系统返回 false，无需申请。
     */
    public static boolean needsGetInstalledAppsPermissionRequest(Context context) {
        return supportsGetInstalledAppsRuntimePermission(context)
                && context.checkSelfPermission(PERMISSION_GET_INSTALLED_APPS)
                != PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 应用屏蔽的合并前置条件，将系统不要求的权限视为已满足。不得用于权限页的逐项授权状态。
     * Combined prerequisite for app blocking. Permissions not required by the OS count as satisfied;
     * do not use this result as the grant status of either permission on the disclosure screen.
     */
    public static boolean hasInstalledAppsVisibilityPermission(Context context) {
        return hasQueryAllPackagesPermission(context) && hasGetInstalledAppsPermission(context);
    }

    /** 是否存在可通过 {@link Activity#requestPermissions} 补齐的应用列表可见性权限。 */
    public static boolean needsInstalledAppsVisibilityPermissionRequest(Context context) {
        return needsGetInstalledAppsPermissionRequest(context)
                || needsQueryAllPackagesRuntimeRequest(context);
    }
    
    /**
     * 请求应用列表可见性权限。
     * <ol>
     *   <li>判断系统是否支持 {@code GET_INSTALLED_APPS}；支持且未授予 → 加入申请</li>
     *   <li>不支持（原生 Android 等）→ 不申请该权限，仅依赖 {@code QUERY_ALL_PACKAGES}</li>
     *   <li>{@code QUERY_ALL_PACKAGES} 仅在本机将其实现为 dangerous 且未授予时才动态申请</li>
     * </ol>
     * @return true 表示已发起 {@code requestPermissions}；false 表示无需或无法通过运行时弹窗申请
     */
    public static boolean requestInstalledAppsVisibilityPermission(Activity activity, int requestCode) {
        ArrayList<String> permissions = new ArrayList<>(2);

        // 规则：支持且未授予 → 必须动态申请；不支持则跳过
        if (needsGetInstalledAppsPermissionRequest(activity)) {
            permissions.add(PERMISSION_GET_INSTALLED_APPS);
        }

        // 官方权限：仅当本机将其作为可运行时申请的 dangerous 权限且未授予时才申请
        if (needsQueryAllPackagesRuntimeRequest(activity)) {
            permissions.add(android.Manifest.permission.QUERY_ALL_PACKAGES);
        }

        if (permissions.isEmpty()) {
            return false;
        }
        Log.i(TAG, "Requesting installed-apps visibility permissions: " + permissions);
        activity.requestPermissions(permissions.toArray(new String[0]), requestCode);
        return true;
    }

    private static boolean needsQueryAllPackagesRuntimeRequest(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return false;
        }
        if (hasQueryAllPackagesPermission(context)) {
            return false;
        }
        return isRuntimePermission(context, android.Manifest.permission.QUERY_ALL_PACKAGES);
    }

    /**
     * 读取系统权限定义中的基础保护级别，仅用于判断能否走运行时弹窗；查询不到定义时不尝试弹窗。
     * 不能用该结果判断本应用是否已获授权，也无需枚举已安装应用。
     * Read the system definition's base protection level only to decide if a runtime prompt is
     * available. With no definition, do not prompt. This checks neither the current grant nor the app list.
     */
    static boolean isRuntimePermission(Context context, String permission) {
        PermissionInfo info = getPermissionInfoOrNull(context, permission);
        return info != null && isDangerousPermission(info);
    }

    private static PermissionInfo getPermissionInfoOrNull(Context context, String permission) {
        try {
            return context.getPackageManager().getPermissionInfo(permission, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        } catch (Exception e) {
            Log.w(TAG, "Failed to probe permission: " + permission, e);
            return null;
        }
    }

    private static boolean isDangerousPermission(PermissionInfo info) {
        int level;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            level = info.getProtection();
        } else {
            level = info.protectionLevel & PermissionInfo.PROTECTION_MASK_BASE;
        }
        return level == PermissionInfo.PROTECTION_DANGEROUS;
    }
    
    /**
     * 检查所有应用屏蔽相关权限
     */
    public static boolean hasAllAppBlockingPermissions(Context context) {
        return hasUsageStatsPermission(context) && 
               hasOverlayPermission(context) && 
               hasInstalledAppsVisibilityPermission(context);
    }
    
    /**
     * 获取缺失的权限描述
     */
    public static String getMissingPermissionDescription(Context context) {
        StringBuilder description = new StringBuilder();
        
        if (!hasUsageStatsPermission(context)) {
            description.append(context.getString(R.string.blocking_permission_usage_stats));
        }
        
        if (!hasOverlayPermission(context)) {
            description.append(context.getString(R.string.blocking_permission_overlay));
        }
        
        if (!hasInstalledAppsVisibilityPermission(context)) {
            description.append(context.getString(R.string.blocking_permission_query_apps));
        }
        
        return description.toString();
    }
}
