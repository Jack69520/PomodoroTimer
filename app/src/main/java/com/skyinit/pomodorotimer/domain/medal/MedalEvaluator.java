package com.skyinit.pomodorotimer.domain.medal;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 勋章评估纯策略：从当前档案的全部会话记录推导汇总指标与各勋章解锁进度。
 * <ul>
 *     <li>完成数 / 单日最多完成：统计 {@code completed} 的会话；</li>
 *     <li>累计专注时长、活跃日（连续天数）、早起/夜猫：统计 {@code countedInFocusDuration} 的会话；</li>
 *     <li>日期与小时按本地时区划分。</li>
 * </ul>
 */
public final class MedalEvaluator {

    /** 早起鸟：本地时间 5:00–7:00 开始专注。 */
    public static final int EARLY_BIRD_START_HOUR = 5;
    public static final int EARLY_BIRD_END_HOUR = 7;
    /** 夜猫子：本地时间 23:00–次日 5:00 开始专注。 */
    public static final int NIGHT_OWL_START_HOUR = 23;
    public static final int NIGHT_OWL_END_HOUR = 5;

    private MedalEvaluator() {
    }

    public static MedalReport evaluate(List<MedalSession> sessions) {
        return evaluate(sessions, ZoneId.systemDefault());
    }

    public static MedalReport evaluate(List<MedalSession> sessions, ZoneId zone) {
        List<MedalSession> safeSessions = sessions != null ? sessions : Collections.<MedalSession>emptyList();
        ZoneId safeZone = zone != null ? zone : ZoneId.systemDefault();

        int totalCompleted = 0;
        long totalFocusMs = 0L;
        Map<Long, Integer> completedByDay = new HashMap<>();
        Set<Long> activeDays = new TreeSet<>();
        boolean hasEarlyBird = false;
        boolean hasNightOwl = false;

        for (MedalSession session : safeSessions) {
            if (session == null) {
                continue;
            }
            Instant instant = Instant.ofEpochMilli(session.startTime);
            LocalDate localDate = instant.atZone(safeZone).toLocalDate();
            long epochDay = localDate.toEpochDay();

            if (session.completed) {
                totalCompleted++;
                Integer previous = completedByDay.get(epochDay);
                completedByDay.put(epochDay, previous == null ? 1 : previous + 1);
            }
            if (session.countedInFocusDuration) {
                totalFocusMs += Math.max(0L, session.durationMs);
                activeDays.add(epochDay);
                int hour = instant.atZone(safeZone).getHour();
                if (hour >= EARLY_BIRD_START_HOUR && hour < EARLY_BIRD_END_HOUR) {
                    hasEarlyBird = true;
                }
                if (hour >= NIGHT_OWL_START_HOUR || hour < NIGHT_OWL_END_HOUR) {
                    hasNightOwl = true;
                }
            }
        }

        int maxDailyCompleted = 0;
        for (int count : completedByDay.values()) {
            maxDailyCompleted = Math.max(maxDailyCompleted, count);
        }

        int longestStreak = 0;
        int run = 0;
        long previousDay = Long.MIN_VALUE;
        for (long day : activeDays) {
            if (previousDay != Long.MIN_VALUE && day == previousDay + 1) {
                run++;
            } else {
                run = 1;
            }
            longestStreak = Math.max(longestStreak, run);
            previousDay = day;
        }

        long today = LocalDate.now(safeZone).toEpochDay();
        long cursor = activeDays.contains(today) ? today : today - 1;
        int currentStreak = 0;
        while (activeDays.contains(cursor)) {
            currentStreak++;
            cursor--;
        }

        long totalFocusMinutes = totalFocusMs / 60_000L;
        List<MedalProgress> progressList = new ArrayList<>(Medal.values().length);
        for (Medal medal : Medal.values()) {
            long rawCurrent;
            switch (medal) {
                case FIRST_POMODORO:
                case POMODORO_10:
                case POMODORO_50:
                case POMODORO_100:
                case POMODORO_500:
                    rawCurrent = totalCompleted;
                    break;
                case FOCUS_1_HOUR:
                case FOCUS_10_HOURS:
                case FOCUS_100_HOURS:
                    rawCurrent = totalFocusMinutes;
                    break;
                case STREAK_3:
                case STREAK_7:
                case STREAK_30:
                    rawCurrent = longestStreak;
                    break;
                case DAILY_8:
                    rawCurrent = maxDailyCompleted;
                    break;
                case EARLY_BIRD:
                    rawCurrent = hasEarlyBird ? 1L : 0L;
                    break;
                case NIGHT_OWL:
                    rawCurrent = hasNightOwl ? 1L : 0L;
                    break;
                default:
                    rawCurrent = 0L;
                    break;
            }
            long clamped = Math.min(Math.max(0L, rawCurrent), medal.target);
            progressList.add(new MedalProgress(medal, clamped, medal.target, rawCurrent >= medal.target));
        }

        return new MedalReport(
                totalCompleted,
                totalFocusMs,
                longestStreak,
                currentStreak,
                maxDailyCompleted,
                hasEarlyBird,
                hasNightOwl,
                progressList);
    }
}
