package com.skyinit.pomodorotimer.data.entity;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * 设备级番茄钟工作流与计时偏好快照（非 Room 实体；持久化于 SharedPreferences）。
 * {@link #pomodoroCycleCount} 为运行时周期计数，切号/登出时清零。
 */
public class UserPomodoroSettings {

    public static final int MIN_POMODOROS_BEFORE_LONG_BREAK = 2;
    public static final int DEFAULT_POMODOROS_BEFORE_LONG_BREAK = 4;
    public static final long MIN_LONG_BREAK_MS = 10L * 60L * 1000L;
    public static final long MAX_LONG_BREAK_MS = 15L * 60L * 1000L;
    public static final long DEFAULT_LONG_BREAK_MS = 15L * 60L * 1000L;

    public static final long DEFAULT_STUDY_TIME_MS = 25L * 60L * 1000L;
    public static final long DEFAULT_BREAK_TIME_MS = 5L * 60L * 1000L;
    public static final int DEFAULT_MAX_PAUSE_COUNT = 2;
    public static final int MIN_MAX_PAUSE_COUNT = 1;
    public static final int MAX_MAX_PAUSE_COUNT = 5;

    /** {@link com.skyinit.pomodorotimer.domain.timer.PauseReasonPromptMode#ASK_SKIPPABLE} */
    public static final int DEFAULT_PAUSE_REASON_PROMPT_MODE = 0;

    /** 兼容旧调用；设备级设置下可为空。 */
    @NonNull
    public String userId = "";

    public long defaultStudyTimeMs;
    public long defaultBreakTimeMs;
    public int maxPauseCount;
    /**
     * 暂停原因采集模式：0=询问可跳过，1=必须选原因，2=不询问。
     * @see com.skyinit.pomodorotimer.domain.timer.PauseReasonPromptMode
     */
    public int pauseReasonPromptMode;
    public boolean dndDuringFocusEnabled;
    public boolean autoBlockDuringPomodoro;
    /** 专注/休息期间锁屏全屏显示计时页（默认关）。 */
    public boolean lockScreenFullscreenEnabled;
    public boolean autoStartAfterBreak;
    /**
     * 严格番茄：开启后仅完整番茄计入专注时长与完成数（默认关闭；仅影响后续写入）。
     */
    public boolean strictPomodoro;
    /**
     * 严格模式（退出即停）：用户离开应用（回桌面/切后台/划掉任务）时立即停止本轮计时并发送通知提醒。
     */
    public boolean exitStopEnabled;
    public boolean longBreakEnabled;
    public int pomodorosBeforeLongBreak;
    public long longBreakDurationMs;
    public int pomodoroCycleCount;

    public UserPomodoroSettings() {
        applyDefaults();
    }

    public UserPomodoroSettings(@Nullable String userId) {
        this.userId = userId != null ? userId : "";
        applyDefaults();
    }

    private void applyDefaults() {
        defaultStudyTimeMs = DEFAULT_STUDY_TIME_MS;
        defaultBreakTimeMs = DEFAULT_BREAK_TIME_MS;
        maxPauseCount = DEFAULT_MAX_PAUSE_COUNT;
        pauseReasonPromptMode = DEFAULT_PAUSE_REASON_PROMPT_MODE;
        dndDuringFocusEnabled = false;
        autoBlockDuringPomodoro = false;
        lockScreenFullscreenEnabled = false;
        autoStartAfterBreak = false;
        strictPomodoro = false;
        exitStopEnabled = true;
        longBreakEnabled = false;
        pomodorosBeforeLongBreak = DEFAULT_POMODOROS_BEFORE_LONG_BREAK;
        longBreakDurationMs = DEFAULT_LONG_BREAK_MS;
        pomodoroCycleCount = 0;
    }
}
