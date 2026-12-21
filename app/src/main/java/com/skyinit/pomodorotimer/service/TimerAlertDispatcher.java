package com.skyinit.pomodorotimer.service;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.skyinit.pomodorotimer.R;
import com.skyinit.pomodorotimer.data.repository.SettingsManager;
import com.skyinit.pomodorotimer.domain.ringtone.RingtoneAccessPolicy;
import com.skyinit.pomodorotimer.util.AppLog;
import com.skyinit.pomodorotimer.util.LockScreenPresenter;
import com.skyinit.pomodorotimer.util.NotificationPermission;
import com.skyinit.pomodorotimer.util.VibrationHelper;

import java.util.List;

/**
 * 阶段切换提醒：通知渠道创建、渠道铃声同步、提醒通知、MediaPlayer/振动兜底
 * （从 {@link TimerService} 纯搬移，行为不变）。
 * <p>
 * 与结算解耦：提醒失败（无通知权限、铃声不可用）只记日志，不影响计时与记录。
 * 线程：主线程（与原实现一致）。唯一的内部状态是"已同步到渠道的铃声键"，避免重复写渠道。
 * <p>
 * Phase-transition alerts: channels, channel ringtone sync, alert notifications and the
 * MediaPlayer/vibration fallback. Moved verbatim out of TimerService. Alert failures never affect
 * timing or records. Main thread. The only state is the ringtone key already synced to the
 * channel, which avoids rewriting the channel.
 */
final class TimerAlertDispatcher {

    private static final String TAG = "TimerService";
    /** 阶段提醒渠道。Alert channel id. */
    static final String CHANNEL_ID_ALERTS = "TimerAlertChannel";
    /** 阶段切换提醒通知 ID，彼此独立避免覆盖。 */
    private static final int NOTIFICATION_ID_ALERT_BREAK_STARTED = 2;
    private static final int NOTIFICATION_ID_ALERT_STUDY_STARTED = 3;
    private static final int NOTIFICATION_ID_ALERT_BREAK_ENDED = 4;
    private static final int NOTIFICATION_ID_ALERT_STUDY_AUTO_STARTED = 5;
    private static final int NOTIFICATION_ID_ALERT_FAILED = 6;

    private final Context context;
    private final SettingsManager settingsManager;
    private final TimerNotificationFactory notificationFactory;
    /** 上次已同步到提醒渠道的铃声 URI，避免重复写渠道。 */
    private String syncedAlertRingtoneUri = "";

    TimerAlertDispatcher(Context context,
                         SettingsManager settingsManager,
                         TimerNotificationFactory notificationFactory) {
        this.context = context;
        this.settingsManager = settingsManager;
        this.notificationFactory = notificationFactory;
    }

    /**
     * 阶段切换提醒的统一入口：同步渠道铃声 → 发送提醒通知 → MediaPlayer/振动兜底。
     *
     * @param autoStartContext 仅用于 STUDY_STARTED / BREAK_ENDED：
     *                         休息结束后自动开始下一轮时为 true，文案与通知 ID 与手动路径区分。
     * @param isLongBreak      当前是否长休息（决定 BREAK_STARTED 文案）
     */
    void dispatch(SessionAlert alert, boolean autoStartContext, boolean isLongBreak) {
        syncAlertChannelSound();

        boolean silent = "silent".equals(settingsManager.getRingtoneUri());
        NotificationCompat.Builder builder = buildSessionAlertNotification(
                alert, autoStartContext, isLongBreak);
        applyAlertPolicy(builder, silent);

        boolean hasPermission = NotificationPermission.hasNotificationPermission(context);
        boolean inForeground = isAppInForeground();
        boolean useMediaPlayerFallback = !silent && (!hasPermission || inForeground);

        if (useMediaPlayerFallback) {
            builder.setSilent(true);
        }

        int notificationId = resolveAlertNotificationId(alert, autoStartContext);
        if (hasPermission) {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build());
        }

        if (silent) {
            return;
        }

        if (useMediaPlayerFallback) {
            playAlarm();
            VibrationHelper.vibrateAlert(context);
        }
    }

    /** 创建进行中与提醒两个通知渠道。Create the ongoing and alert channels. */
    void createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) {
                return;
            }

            NotificationChannel ongoingChannel = new NotificationChannel(
                    TimerNotificationFactory.CHANNEL_ID_ONGOING,
                    context.getString(R.string.timer_channel_ongoing_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            ongoingChannel.setDescription(context.getString(R.string.timer_channel_ongoing_description));
            ongoingChannel.enableVibration(false);
            ongoingChannel.setSound(null, null);
            ongoingChannel.setShowBadge(false);
            ongoingChannel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            manager.createNotificationChannel(ongoingChannel);

            NotificationChannel alertChannel = new NotificationChannel(
                    CHANNEL_ID_ALERTS,
                    context.getString(R.string.timer_channel_alert_name),
                    NotificationManager.IMPORTANCE_HIGH
            );
            alertChannel.setDescription(context.getString(R.string.timer_channel_alert_description));
            alertChannel.enableVibration(true);
            alertChannel.setShowBadge(true);
            alertChannel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            manager.createNotificationChannel(alertChannel);
            syncedAlertRingtoneUri = "";
        }
    }

    /** 将用户设置的铃声同步到提醒通知渠道（Android 8+ 由渠道控制声音）。 */
    void syncAlertChannelSound() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }

        String ringtonePref = settingsManager.getRingtoneUri();
        String syncKey = RingtoneAccessPolicy.effectiveSyncKey(context, ringtonePref);
        if (syncKey.equals(syncedAlertRingtoneUri)) {
            return;
        }

        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }

        NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID_ALERTS);
        if (channel == null) {
            createNotificationChannels();
            channel = manager.getNotificationChannel(CHANNEL_ID_ALERTS);
            if (channel == null) {
                return;
            }
        }

        if ("silent".equals(ringtonePref)) {
            channel.setSound(null, null);
            channel.enableVibration(false);
        } else {
            Uri uri = resolveRingtoneUri();
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            channel.setSound(uri, attrs);
            channel.enableVibration(true);
        }
        manager.createNotificationChannel(channel);
        syncedAlertRingtoneUri = syncKey;
    }

    /** 取消全部阶段提醒与锁屏拉起通知。Cancel every alert and the lock-screen notification. */
    static void cancelAllAlertNotifications(NotificationManagerCompat manager) {
        manager.cancel(NOTIFICATION_ID_ALERT_BREAK_STARTED);
        manager.cancel(NOTIFICATION_ID_ALERT_STUDY_STARTED);
        manager.cancel(NOTIFICATION_ID_ALERT_BREAK_ENDED);
        manager.cancel(NOTIFICATION_ID_ALERT_STUDY_AUTO_STARTED);
        manager.cancel(NOTIFICATION_ID_ALERT_FAILED);
        manager.cancel(LockScreenPresenter.NOTIFICATION_ID_LOCK_PRESENT);
    }

    private void playAlarm() {
        try {
            Uri uri = resolveRingtoneUri();
            if (uri == null) {
                return;
            }

            Context audioContext = getAudioAttributionContext();
            MediaPlayer player = MediaPlayer.create(audioContext, uri);
            if (player == null) {
                // 自定义 URI 失效等极端情况：当次回退系统默认，不改 prefs
                Uri fallback = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
                if (fallback != null && !fallback.equals(uri)) {
                    player = MediaPlayer.create(audioContext, fallback);
                }
                if (player == null) {
                    return;
                }
            }
            player.setOnCompletionListener(MediaPlayer::release);
            player.setOnErrorListener((mp, what, extra) -> {
                mp.release();
                return true;
            });
            player.start();
        } catch (Exception e) {
            AppLog.e(TAG, "Error playing alarm", e);
        }
    }

    /**
     * 有效可播 URI（R1：自定义无权限时回退系统默认，不改 prefs）。
     * 须在 Service 提醒路径串行调用。
     */
    @Nullable
    private Uri resolveRingtoneUri() {
        return RingtoneAccessPolicy.resolveEffectiveSoundUri(context, settingsManager.getRingtoneUri());
    }

    private Context getAudioAttributionContext() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return context.createAttributionContext("timerAlarm");
        }
        return context;
    }

    private void applyAlertPolicy(NotificationCompat.Builder builder, boolean silent) {
        builder.setOnlyAlertOnce(false);
        if (silent) {
            builder.setSilent(true);
        }
    }

    private int resolveAlertNotificationId(SessionAlert alert, boolean autoStartContext) {
        switch (alert) {
            case BREAK_STARTED:
                return NOTIFICATION_ID_ALERT_BREAK_STARTED;
            case STUDY_STARTED:
                return autoStartContext
                        ? NOTIFICATION_ID_ALERT_STUDY_AUTO_STARTED
                        : NOTIFICATION_ID_ALERT_STUDY_STARTED;
            case BREAK_ENDED:
                return NOTIFICATION_ID_ALERT_BREAK_ENDED;
            case SESSION_FAILED:
            default:
                return NOTIFICATION_ID_ALERT_FAILED;
        }
    }

    private NotificationCompat.Builder buildSessionAlertNotification(
            SessionAlert alert, boolean autoStartContext, boolean isLongBreak) {
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL_ID_ALERTS)
                .setSmallIcon(R.drawable.ic_timer)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);

        switch (alert) {
            case STUDY_STARTED:
                builder.setContentTitle(autoStartContext
                        ? context.getString(R.string.timer_notification_study_auto_started_title)
                        : context.getString(R.string.timer_notification_study_started_title));
                builder.setContentText(autoStartContext
                        ? context.getString(R.string.timer_notification_break_end_auto)
                        : context.getString(R.string.timer_notification_study_started_message));
                builder.setCategory(NotificationCompat.CATEGORY_ALARM);
                builder.setContentIntent(notificationFactory.timerActivity(false));
                break;
            case BREAK_STARTED:
                builder.setContentTitle(isLongBreak
                        ? context.getString(R.string.timer_notification_study_complete_long_break_title)
                        : context.getString(R.string.timer_notification_study_complete_break_title));
                builder.setContentText(isLongBreak
                        ? context.getString(R.string.timer_notification_long_break_text)
                        : context.getString(R.string.timer_notification_short_break_text));
                builder.setCategory(NotificationCompat.CATEGORY_ALARM);
                builder.setContentIntent(notificationFactory.timerActivity(false));
                break;
            case BREAK_ENDED:
                builder.setContentTitle(context.getString(R.string.timer_notification_break_end_title));
                builder.setContentText(autoStartContext
                        ? context.getString(R.string.timer_notification_break_end_auto_lead)
                        : context.getString(R.string.timer_notification_break_end_message));
                builder.setCategory(NotificationCompat.CATEGORY_REMINDER);
                builder.setContentIntent(notificationFactory.timerActivity(true));
                if (!autoStartContext) {
                    builder.addAction(
                            R.drawable.ic_study,
                            context.getString(R.string.timer_notification_action_start_next),
                            notificationFactory.serviceAction(TimerService.ACTION_START, 12));
                    builder.addAction(
                            R.drawable.ic_stop,
                            context.getString(R.string.timer_end_session),
                            notificationFactory.serviceAction(TimerService.ACTION_RESET, 13));
                }
                break;
            case SESSION_FAILED:
                builder.setContentTitle(context.getString(R.string.timer_notification_fail_title));
                builder.setContentText(context.getString(R.string.timer_notification_fail_message));
                builder.setCategory(NotificationCompat.CATEGORY_REMINDER);
                break;
            default:
                break;
        }
        return builder;
    }

    private boolean isAppInForeground() {
        ActivityManager activityManager =
                (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (activityManager == null) {
            return false;
        }
        List<ActivityManager.RunningAppProcessInfo> processes = activityManager.getRunningAppProcesses();
        if (processes == null) {
            return false;
        }
        String packageName = context.getPackageName();
        for (ActivityManager.RunningAppProcessInfo info : processes) {
            if (packageName.equals(info.processName)
                    && info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                return true;
            }
        }
        return false;
    }
}
