package com.skyinit.pomodorotimer.util;

import com.skyinit.pomodorotimer.data.entity.BlockedApp;
import com.skyinit.pomodorotimer.domain.appidentity.AppIdentityRulesLoader;
import com.skyinit.pomodorotimer.domain.appidentity.AppProvenance;
import com.skyinit.pomodorotimer.domain.appidentity.AppProvenanceResolver;
import com.skyinit.pomodorotimer.domain.blocking.BlockingPolicyEngine;
import com.skyinit.pomodorotimer.domain.blocking.BlockingRole;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 扫描设备已安装应用并构建 {@link BlockedApp} 列表。
 * 来源身份、屏蔽角色、业务分类三轴解耦写入实体。
 */
public class AppScanner {
    private static final String TAG = "AppScanner";
    /** 系统框架包：完整应用列表几乎总会包含它；国产 ROM 过滤列表时常缺失。 */
    private static final String ANDROID_FRAMEWORK_PACKAGE = "android";

    private final Context context;
    private final PackageManager packageManager;
    private final BlockingPolicyEngine policyEngine;
    private final AppProvenanceResolver provenanceResolver;

    /**
     * 一次 PackageManager 枚举的结果：含过滤后的业务列表与完整性判定。
     * 不完整时禁止把「列表里没有」当成「已卸载」。
     */
    public static final class InstallScanResult {
        public final List<BlockedApp> apps;
        public final int rawInstalledCount;
        public final boolean complete;

        public InstallScanResult(List<BlockedApp> apps, int rawInstalledCount, boolean complete) {
            this.apps = apps != null ? apps : new ArrayList<>();
            this.rawInstalledCount = rawInstalledCount;
            this.complete = complete;
        }
    }

    public AppScanner(Context context, BlockingPolicyEngine policyEngine) {
        this.context = context;
        this.packageManager = context.getPackageManager();
        this.policyEngine = policyEngine;
        this.provenanceResolver = AppIdentityRulesLoader.getInstance().createResolver();
    }

    public List<BlockedApp> scanInstalledApps() {
        return scanInstalledAppsDetailed().apps;
    }

    public InstallScanResult scanInstalledAppsDetailed() {
        List<BlockedApp> apps = new ArrayList<>();
        int rawCount = 0;
        boolean complete = false;

        try {
            List<ApplicationInfo> installedApps =
                    packageManager.getInstalledApplications(PackageManager.GET_META_DATA);
            rawCount = installedApps != null ? installedApps.size() : 0;
            complete = isLikelyCompleteInstalledList(installedApps);

            if (installedApps != null) {
                for (ApplicationInfo appInfo : installedApps) {
                    if (shouldIncludeApp(appInfo)) {
                        apps.add(createBlockedAppFromAppInfo(appInfo));
                    }
                }
            }

            if (complete) {
                AppLog.d(TAG, "Scanned " + apps.size() + " managed apps (raw=" + rawCount + ")");
            } else {
                AppLog.w(TAG, "Incomplete installed-apps list: managed=" + apps.size()
                        + ", raw=" + rawCount
                        + ", queryAll=" + PermissionUtils.hasQueryAllPackagesPermission(context)
                        + ", supportsOemGetInstalledApps="
                        + PermissionUtils.supportsGetInstalledAppsRuntimePermission(context)
                        + ", oemGetInstalledAppsGranted="
                        + PermissionUtils.hasGetInstalledAppsPermission(context));
            }
        } catch (Exception e) {
            AppLog.e(TAG, "Error scanning installed apps", e);
            complete = false;
        }

        return new InstallScanResult(apps, rawCount, complete);
    }

    /**
     * 国产 ROM（荣耀/华为/小米等）在缺少应用列表权限时，常返回不含 {@code android} 的截断列表。
     * AOSP 在已授权 QUERY_ALL_PACKAGES 时通常包含该包。
     */
    static boolean isLikelyCompleteInstalledList(List<ApplicationInfo> installedApps) {
        if (installedApps == null || installedApps.isEmpty()) {
            return false;
        }
        for (ApplicationInfo info : installedApps) {
            if (info != null && ANDROID_FRAMEWORK_PACKAGE.equals(info.packageName)) {
                return true;
            }
        }
        // 无 android 包：列表极可能被 OEM/权限过滤，视为不完整
        return false;
    }

    /** 按包名单独探测是否仍安装；用于清理前二次确认，避免误删。 */
    public boolean isPackageStillInstalled(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        try {
            packageManager.getApplicationInfo(packageName, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Exception e) {
            // 查询异常时偏向保留，避免误删用户配置
            AppLog.w(TAG, "Package presence check failed, keep entry: " + packageName, e);
            return true;
        }
    }

    private boolean shouldIncludeApp(ApplicationInfo appInfo) {
        String packageName = appInfo.packageName;
        if (packageName.equals(context.getPackageName())) {
            return false;
        }

        if ((appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
            return policyEngine.shouldIncludeInManagedList(packageName);
        }

        return true;
    }

    private BlockedApp createBlockedAppFromAppInfo(ApplicationInfo appInfo) {
        String packageName = appInfo.packageName;
        String appName = packageManager.getApplicationLabel(appInfo).toString();
        boolean isSystem = (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        boolean hasLauncher = hasLauncherActivity(packageName);
        AppProvenance provenance = provenanceResolver.resolve(packageName, isSystem, hasLauncher);
        String category = AppCategoryClassifier.classify(packageName, appName, appInfo, provenance);

        BlockedApp blockedApp = new BlockedApp(packageName, appName, category);
        blockedApp.provenance = provenance.toStorage();
        policyEngine.applyDefaultPolicy(blockedApp);
        return blockedApp;
    }

    private boolean hasLauncherActivity(String packageName) {
        try {
            Intent launch = packageManager.getLaunchIntentForPackage(packageName);
            return launch != null;
        } catch (Exception e) {
            return false;
        }
    }

    public static String categorizeApp(String packageName, String appName) {
        return categorizeApp(packageName, appName, null);
    }

    public static String categorizeApp(String packageName, String appName, ApplicationInfo appInfo) {
        return AppCategoryClassifier.classify(packageName, appName, appInfo);
    }

    public static BlockedApp buildBlockedApp(Context context,
                                             String packageName,
                                             BlockingPolicyEngine policyEngine) {
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo appInfo = pm.getApplicationInfo(packageName, PackageManager.GET_META_DATA);
            String appName = pm.getApplicationLabel(appInfo).toString();
            boolean isSystem = (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            boolean hasLauncher = pm.getLaunchIntentForPackage(packageName) != null;
            AppProvenance provenance = AppIdentityRulesLoader.getInstance()
                    .createResolver()
                    .resolve(packageName, isSystem, hasLauncher);
            String category = AppCategoryClassifier.classify(packageName, appName, appInfo, provenance);

            BlockedApp blockedApp = new BlockedApp(packageName, appName, category);
            blockedApp.provenance = provenance.toStorage();
            policyEngine.applyDefaultPolicy(blockedApp);
            return blockedApp;
        } catch (Exception e) {
            BlockedApp blockedApp = new BlockedApp(packageName, packageName, AppCategory.OTHER);
            blockedApp.provenance = AppProvenance.THIRD_PARTY.toStorage();
            blockedApp.blockingRole = BlockingRole.DEFAULT_BLOCK.toStorage();
            blockedApp.isWhitelisted = false;
            blockedApp.isEnabled = true;
            return blockedApp;
        }
    }
}
