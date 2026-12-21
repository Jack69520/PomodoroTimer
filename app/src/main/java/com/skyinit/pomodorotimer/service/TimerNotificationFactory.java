package com.skyinit.pomodorotimer.service;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.app.NotificationCompat;

import com.skyinit.pomodorotimer.MainActivity;
import com.skyinit.pomodorotimer.R;
import com.skyinit.pomodorotimer.ui.home.TimerActivity;

/**
 * 计时前台通知与 PendingIntent 的构造（从 {@link TimerService} 纯搬移，行为不变）。
 * <p>
 * 只负责"根据给定状态构造对象"，不读取也不修改计时状态：调用方把当时的状态作为参数传入，
 * 因此本类没有线程或生命周期上的隐含依赖。线程：主线程（与原实现一致）。
 * <p>
 * Builds the ongoing/idle foreground notifications and PendingIntents. Moved verbatim out of
 * TimerService. It never reads or mutates timer state; the caller passes the state in, so the
 * class has no hidden threading or lifecycle coupling. Main thread, as before.
 */
final class TimerNotificationFactory {

    /** 前台进行中计时通知渠道（静默）。Ongoing (silent) channel id. */
    static final String CHANNEL_ID_ONGOING = "TimerChannelOngoing";

    private final Context context;

    TimerNotificationFactory(Context context) {
        this.context = context;
    }

    /** 服务已启动但无活跃计时时的占位通知（满足 startForeground 时限）。 */
    Notification buildIdle() {
        return baseBuilder()
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(R.string.timer_notification_ready))
                .setOngoing(false)
                .build();
    }

    /**
     * 进行中计时通知。
     *
     * @param pauseRemainingMs 暂停剩余可用时长（仅暂停态使用）/ remaining pause allowance
     */
    Notification buildOngoing(int sessionType,
                              boolean isLongBreak,
                              boolean isRunning,
                              boolean isPaused,
                              long timeLeftMs,
                              long pauseRemainingMs,
                              boolean canPause) {
        Intent intent = new Intent(context, TimerActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }

        PendingIntent pendingIntent = PendingIntent.getActivity(context, 0, intent, flags);

        String title;
        if (sessionType == 0) {
            title = context.getString(R.string.timer_notification_title_study);
        } else if (isLongBreak) {
            title = context.getString(R.string.timer_notification_title_long_break);
        } else {
            title = context.getString(R.string.timer_notification_title_break);
        }
        String timerText = formatCountdown(timeLeftMs);
        NotificationCompat.Builder builder = baseBuilder()
                .setContentTitle(title)
                .setContentIntent(pendingIntent)
                .setOngoing(isRunning || isPaused)
                .setAutoCancel(false)
                .setSilent(true);

        if (isRunning) {
            // contentText 显式展示剩余时间；Chronometer 作为锁屏平滑倒计时的补充
            long endWallClock = System.currentTimeMillis() + timeLeftMs;
            builder.setUsesChronometer(true);
            builder.setChronometerCountDown(true);
            builder.setShowWhen(true);
            builder.setWhen(endWallClock);
            builder.setContentText(context.getString(R.string.timer_notification_remaining, timerText));
        } else if (isPaused) {
            builder.setUsesChronometer(false);
            builder.setShowWhen(false);
            builder.setContentText(context.getString(
                    R.string.timer_notification_paused_dual,
                    timerText,
                    formatCountdown(pauseRemainingMs)));
        } else {
            builder.setContentText(sessionType == 0
                    ? context.getString(R.string.timer_notification_study_time, timerText)
                    : context.getString(R.string.timer_notification_break_time, timerText));
        }
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

        if (sessionType == 0 && (isRunning || isPaused)) {
            if (isRunning && canPause) {
                builder.addAction(R.drawable.ic_pause,
                        context.getString(R.string.pause_button),
                        serviceAction(TimerService.ACTION_PAUSE, 20));
            } else if (isPaused) {
                builder.addAction(R.drawable.ic_resume,
                        context.getString(R.string.resume_button),
                        serviceAction(TimerService.ACTION_RESUME, 21));
            }
            builder.addAction(R.drawable.ic_stop,
                    context.getString(R.string.stop_button),
                    serviceAction(TimerService.ACTION_RESET, 22));
        }

        return builder.build();
    }

    /** 投递到 {@link TimerService} 的通知按钮 PendingIntent。Service action PendingIntent. */
    PendingIntent serviceAction(String action, int requestCode) {
        Intent intent = new Intent(context, TimerService.class);
        intent.setAction(action);
        return PendingIntent.getService(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    /** 打开计时页的 PendingIntent。PendingIntent that opens the timer screen. */
    PendingIntent timerActivity(boolean postBreak) {
        Intent openTimer = new Intent(context, TimerActivity.class);
        openTimer.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (postBreak) {
            openTimer.putExtra(TimerService.EXTRA_POST_BREAK, true);
        }
        int openFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            openFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(context, postBreak ? 10 : 11, openTimer, openFlags);
    }

    /** mm:ss 倒计时文本。Countdown text in mm:ss. */
    static String formatCountdown(long millis) {
        long totalSeconds = Math.max(0L, millis / 1000L);
        int minutes = (int) (totalSeconds / 60);
        int seconds = (int) (totalSeconds % 60);
        return String.format("%02d:%02d", minutes, seconds);
    }

    private NotificationCompat.Builder baseBuilder() {
        Intent intent = new Intent(context, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(context, 0, intent, flags);
        return new NotificationCompat.Builder(context, CHANNEL_ID_ONGOING)
                .setSmallIcon(R.drawable.ic_timer)
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false);
    }
}
