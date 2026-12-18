package com.skyinit.pomodorotimer.ui.common;

import com.skyinit.pomodorotimer.domain.medal.Medal;

/**
 * 勋章 UI 共享映射：勋章 → 徽章图标（emoji）。
 */
public final class MedalUi {

    private MedalUi() {
    }

    public static String iconFor(Medal medal) {
        if (medal == null) {
            return "🏅";
        }
        switch (medal) {
            case FIRST_POMODORO:
            case POMODORO_10:
            case POMODORO_50:
            case POMODORO_100:
            case POMODORO_500:
                return "🍅";
            case FOCUS_1_HOUR:
            case FOCUS_10_HOURS:
            case FOCUS_100_HOURS:
                return "⏱️";
            case STREAK_3:
            case STREAK_7:
            case STREAK_30:
                return "🔥";
            case DAILY_8:
                return "⚡";
            case EARLY_BIRD:
                return "🌅";
            case NIGHT_OWL:
                return "🌙";
            default:
                return "🏅";
        }
    }
}
