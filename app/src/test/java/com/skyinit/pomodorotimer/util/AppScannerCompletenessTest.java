package com.skyinit.pomodorotimer.util;

import android.content.pm.ApplicationInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 覆盖「截断应用列表 ≠ 已卸载」的完整性判定，防止误清理用户屏蔽配置。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = android.app.Application.class)
public class AppScannerCompletenessTest {

    @Test
    public void emptyOrNullList_isIncomplete() {
        assertFalse(AppScanner.isLikelyCompleteInstalledList(null));
        assertFalse(AppScanner.isLikelyCompleteInstalledList(Collections.emptyList()));
    }

    @Test
    public void listWithoutAndroidFramework_isIncomplete() {
        List<ApplicationInfo> apps = new ArrayList<>();
        apps.add(info("com.skyinit.pomodorotimer"));
        apps.add(info("com.android.settings"));
        assertFalse(AppScanner.isLikelyCompleteInstalledList(apps));
    }

    @Test
    public void listContainingAndroidFramework_isComplete() {
        List<ApplicationInfo> apps = new ArrayList<>();
        apps.add(info("com.tencent.mm"));
        apps.add(info("android"));
        apps.add(info("com.android.systemui"));
        assertTrue(AppScanner.isLikelyCompleteInstalledList(apps));
    }

    private static ApplicationInfo info(String packageName) {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = packageName;
        return info;
    }
}
