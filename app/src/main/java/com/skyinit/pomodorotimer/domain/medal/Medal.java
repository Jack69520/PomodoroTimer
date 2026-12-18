package com.skyinit.pomodorotimer.domain.medal;

/**
 * 勋章目录：每枚勋章绑定一个解锁门槛（{@link #target}），具体含义由 {@link MedalEvaluator} 解释。
 * <p>
 * target 的单位随勋章类别而定：完成数为「个」，专注时长为「分钟」，连续天数为「天」，单日完成为「个」，
 * 时段类为布尔型（0/1）。
 */
public enum Medal {
    FIRST_POMODORO(1),
    POMODORO_10(10),
    POMODORO_50(50),
    POMODORO_100(100),
    POMODORO_500(500),
    FOCUS_1_HOUR(60),
    FOCUS_10_HOURS(600),
    FOCUS_100_HOURS(6000),
    STREAK_3(3),
    STREAK_7(7),
    STREAK_30(30),
    DAILY_8(8),
    EARLY_BIRD(1),
    NIGHT_OWL(1);

    public final long target;

    Medal(long target) {
        this.target = target;
    }
}
