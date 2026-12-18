package com.skyinit.pomodorotimer.domain.medal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 勋章评估结果：汇总指标 + 每枚勋章的进度（按 {@link Medal#values()} 顺序）。
 */
public final class MedalReport {

    public final int totalCompleted;
    public final long totalFocusDurationMs;
    public final int longestStreakDays;
    public final int currentStreakDays;
    public final int maxDailyCompleted;
    public final boolean hasEarlyBird;
    public final boolean hasNightOwl;
    public final List<MedalProgress> medals;

    public MedalReport(int totalCompleted,
                       long totalFocusDurationMs,
                       int longestStreakDays,
                       int currentStreakDays,
                       int maxDailyCompleted,
                       boolean hasEarlyBird,
                       boolean hasNightOwl,
                       List<MedalProgress> medals) {
        this.totalCompleted = Math.max(0, totalCompleted);
        this.totalFocusDurationMs = Math.max(0L, totalFocusDurationMs);
        this.longestStreakDays = Math.max(0, longestStreakDays);
        this.currentStreakDays = Math.max(0, currentStreakDays);
        this.maxDailyCompleted = Math.max(0, maxDailyCompleted);
        this.hasEarlyBird = hasEarlyBird;
        this.hasNightOwl = hasNightOwl;
        this.medals = Collections.unmodifiableList(new ArrayList<>(medals));
    }

    public int unlockedCount() {
        int count = 0;
        for (MedalProgress progress : medals) {
            if (progress.unlocked) {
                count++;
            }
        }
        return count;
    }

    public int totalCount() {
        return medals.size();
    }

    public static MedalReport empty() {
        List<MedalProgress> list = new ArrayList<>(Medal.values().length);
        for (Medal medal : Medal.values()) {
            list.add(new MedalProgress(medal, 0L, medal.target, false));
        }
        return new MedalReport(0, 0L, 0, 0, 0, false, false, list);
    }
}
