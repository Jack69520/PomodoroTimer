package com.skyinit.pomodorotimer.util;

import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import androidx.annotation.Nullable;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.AppContainer;
import com.skyinit.pomodorotimer.data.model.TimerUiState;
import com.skyinit.pomodorotimer.service.TimerService;
import com.skyinit.pomodorotimer.service.TimerServiceLauncher;

/**
 * 严格模式（退出即停）：当本应用所有 Activity 均不可见、屏幕亮着且未锁屏时，
 * 视为用户离开应用（回桌面/切换应用/退出），通知 {@link TimerService} 停止本轮计时。
 * 息屏与锁屏不算离开——锁屏计时页属于正常后台计时场景。
 */
public final class ExitStopWatcher implements Application.ActivityLifecycleCallbacks {

    private static final String TAG = "ExitStopWatcher";
    /** 等待 Activity 切换稳定后再判定，避免页间跳转的瞬时空档误触发。 */
    private static final long CHECK_DELAY_MS = 500L;

    private static ExitStopWatcher instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable checkRunnable = this::checkExited;
    private App app;
    private int startedCount;

    private ExitStopWatcher() {
    }

    public static synchronized void install(App app) {
        if (instance == null) {
            instance = new ExitStopWatcher();
            instance.app = app;
            app.registerActivityLifecycleCallbacks(instance);
        }
    }

    @Override
    public void onActivityStarted(Activity activity) {
        startedCount++;
        handler.removeCallbacks(checkRunnable);
    }

    @Override
    public void onActivityStopped(Activity activity) {
        if (startedCount > 0) {
            startedCount--;
        }
        if (startedCount == 0) {
            handler.removeCallbacks(checkRunnable);
            handler.postDelayed(checkRunnable, CHECK_DELAY_MS);
        }
    }

    private void checkExited() {
        if (startedCount > 0 || app == null || !app.isUserDataInitialized()) {
            return;
        }
        PowerManager powerManager = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        if (powerManager != null && !powerManager.isInteractive()) {
            return;
        }
        KeyguardManager keyguardManager =
                (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
        if (keyguardManager != null && keyguardManager.isKeyguardLocked()) {
            return;
        }
        try {
            AppContainer container = AppContainer.getInstance(app);
            if (!container.getTimerSettingsRepository().isExitStopEnabled()) {
                return;
            }
            TimerUiState state = container.getTimerStateRepository().getCurrentState();
            if (state == null || (!state.running && !state.paused)) {
                return;
            }
            TimerServiceLauncher.deliverAction(app, TimerService.ACTION_EXIT_STOP);
            AppLog.i(TAG, "User left app with active session, dispatched exit-stop");
        } catch (Exception e) {
            AppLog.w(TAG, "Failed to dispatch exit-stop", e);
        }
    }

    @Override
    public void onActivityCreated(Activity activity, @Nullable Bundle savedInstanceState) {
    }

    @Override
    public void onActivityResumed(Activity activity) {
    }

    @Override
    public void onActivityPaused(Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
    }
}
