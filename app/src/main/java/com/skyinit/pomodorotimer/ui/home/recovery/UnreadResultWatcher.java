package com.skyinit.pomodorotimer.ui.home.recovery;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import com.skyinit.pomodorotimer.data.repository.ActiveSessionStore;

/**
 * 在宿主界面可见（RESUMED）期间触发"未读结果检查"：进入 RESUMED 时检查一次，
 * 期间 {@code last_result} 每次变化再检查一次；离开 RESUMED 即停止。
 * <p>
 * 为什么用 post 延后：Service 在主线程里"写结果 → 立即开始下一阶段并清除结果"（如进入休息）是
 * 同一个任务内完成的，SharedPreferences 在主线程 commit 时会同步回调监听器。延后到下一轮消息
 * 再读，看到的就是这一串转换结束后的最终值，不会把一闪而过的中间结果弹出来。
 * 多次变化合并为一次检查。
 * <p>
 * 只有 RESUMED 的宿主会触发，因此同一时刻至多一个界面展示结果；结果展示即被消费，不会重复。
 * <p>
 * Triggers unread-result checks while the host is resumed: once on resume and again on every
 * {@code last_result} change, until pause. Checks are posted (and coalesced) so they read the final
 * value after a synchronous main-thread transition such as "write result, start break, clear
 * result". Only a resumed host checks, so at most one screen shows a result, and showing consumes it.
 */
final class UnreadResultWatcher implements DefaultLifecycleObserver {

    private final Context appContext;
    private final Runnable onCheck;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable checkTask = this::runCheck;
    @Nullable
    private ActiveSessionStore.LastResultSubscription subscription;
    private boolean resumed;

    UnreadResultWatcher(@NonNull Context context, @NonNull Runnable onCheck) {
        this.appContext = context.getApplicationContext();
        this.onCheck = onCheck;
    }

    @Override
    public void onResume(@NonNull LifecycleOwner owner) {
        resumed = true;
        if (subscription == null) {
            subscription = ActiveSessionStore.observeLastResult(appContext, this::requestCheck);
        }
        requestCheck();
    }

    @Override
    public void onPause(@NonNull LifecycleOwner owner) {
        stop();
    }

    @Override
    public void onDestroy(@NonNull LifecycleOwner owner) {
        stop();
        owner.getLifecycle().removeObserver(this);
    }

    private void stop() {
        resumed = false;
        mainHandler.removeCallbacks(checkTask);
        if (subscription != null) {
            subscription.cancel();
            subscription = null;
        }
    }

    private void requestCheck() {
        mainHandler.removeCallbacks(checkTask);
        mainHandler.post(checkTask);
    }

    private void runCheck() {
        if (resumed) {
            onCheck.run();
        }
    }
}
