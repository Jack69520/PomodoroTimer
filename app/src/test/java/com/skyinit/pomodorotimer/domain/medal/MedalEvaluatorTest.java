package com.skyinit.pomodorotimer.domain.medal;

import org.junit.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MedalEvaluatorTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static MedalSession session(LocalDateTime startLocal, long durationMs,
                                        boolean completed, boolean counted) {
        long start = startLocal.atZone(ZONE).toInstant().toEpochMilli();
        return new MedalSession(start, durationMs, completed, counted);
    }

    private static MedalProgress progressOf(MedalReport report, Medal medal) {
        for (MedalProgress progress : report.medals) {
            if (progress.medal == medal) {
                return progress;
            }
        }
        throw new AssertionError("missing medal " + medal);
    }

    @Test
    public void emptySessions_nothingUnlocked() {
        MedalReport report = MedalEvaluator.evaluate(Collections.emptyList(), ZONE);
        assertEquals(0, report.unlockedCount());
        assertEquals(Medal.values().length, report.totalCount());
        assertEquals(0, report.totalCompleted);
        assertEquals(0L, report.totalFocusDurationMs);
        assertEquals(0, report.longestStreakDays);
        assertEquals(0, report.maxDailyCompleted);
        assertFalse(report.hasEarlyBird);
        assertFalse(report.hasNightOwl);
        for (MedalProgress progress : report.medals) {
            assertFalse(progress.unlocked);
            assertEquals(0L, progress.current);
        }
    }

    @Test
    public void nullSessions_orNullElements_areIgnored() {
        MedalReport report = MedalEvaluator.evaluate(null, ZONE);
        assertEquals(0, report.unlockedCount());

        List<MedalSession> withNull = new ArrayList<>();
        withNull.add(null);
        withNull.add(session(LocalDateTime.of(2026, 1, 1, 10, 0), 25 * 60_000L, true, true));
        MedalReport withOne = MedalEvaluator.evaluate(withNull, ZONE);
        assertEquals(1, withOne.totalCompleted);
        assertTrue(progressOf(withOne, Medal.FIRST_POMODORO).unlocked);
    }

    @Test
    public void completedCount_unlocksCountMedals() {
        List<MedalSession> sessions = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            sessions.add(session(LocalDateTime.of(2026, 1, 1 + i, 10, 0),
                    25 * 60_000L, true, true));
        }
        MedalReport report = MedalEvaluator.evaluate(sessions, ZONE);
        assertEquals(10, report.totalCompleted);
        assertTrue(progressOf(report, Medal.FIRST_POMODORO).unlocked);
        assertTrue(progressOf(report, Medal.POMODORO_10).unlocked);
        assertFalse(progressOf(report, Medal.POMODORO_50).unlocked);
        assertEquals(10L, progressOf(report, Medal.POMODORO_50).current);
        assertEquals(50L, progressOf(report, Medal.POMODORO_50).target);
        assertEquals(1, report.maxDailyCompleted);
    }

    @Test
    public void focusDuration_onlyCountedSessionsCountMinutes() {
        List<MedalSession> sessions = Arrays.asList(
                session(LocalDateTime.of(2026, 1, 1, 10, 0), 30 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 1, 11, 0), 30 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 1, 12, 0), 120 * 60_000L, false, false)
        );
        MedalReport report = MedalEvaluator.evaluate(sessions, ZONE);
        assertEquals(60 * 60_000L, report.totalFocusDurationMs);
        assertTrue(progressOf(report, Medal.FOCUS_1_HOUR).unlocked);
        assertFalse(progressOf(report, Medal.FOCUS_10_HOURS).unlocked);
        assertEquals(60L, progressOf(report, Medal.FOCUS_10_HOURS).current);
        assertEquals(600L, progressOf(report, Medal.FOCUS_10_HOURS).target);
    }

    @Test
    public void longestStreak_threeConsecutiveDays_unlocksStreak3() {
        List<MedalSession> sessions = Arrays.asList(
                session(LocalDateTime.of(2026, 1, 1, 9, 0), 25 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 2, 9, 0), 25 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 3, 9, 0), 25 * 60_000L, true, true)
        );
        MedalReport report = MedalEvaluator.evaluate(sessions, ZONE);
        assertEquals(3, report.longestStreakDays);
        assertTrue(progressOf(report, Medal.STREAK_3).unlocked);
        assertFalse(progressOf(report, Medal.STREAK_7).unlocked);
    }

    @Test
    public void streak_gapResetsRun_longestStillWins() {
        List<MedalSession> sessions = Arrays.asList(
                session(LocalDateTime.of(2026, 1, 1, 9, 0), 25 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 2, 9, 0), 25 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 4, 9, 0), 25 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 5, 9, 0), 25 * 60_000L, true, true),
                session(LocalDateTime.of(2026, 1, 6, 9, 0), 25 * 60_000L, true, true)
        );
        MedalReport report = MedalEvaluator.evaluate(sessions, ZONE);
        assertEquals(3, report.longestStreakDays);
        assertTrue(progressOf(report, Medal.STREAK_3).unlocked);
    }

    @Test
    public void currentStreak_countsTodayOrYesterdayBackwards() {
        LocalDate today = LocalDate.now(ZONE);
        List<MedalSession> sessions = Arrays.asList(
                session(today.minusDays(2).atTime(10, 0), 25 * 60_000L, true, true),
                session(today.minusDays(1).atTime(10, 0), 25 * 60_000L, true, true),
                session(today.atTime(10, 0), 25 * 60_000L, true, true)
        );
        MedalReport report = MedalEvaluator.evaluate(sessions, ZONE);
        assertEquals(3, report.currentStreakDays);

        List<MedalSession> withoutToday = Arrays.asList(
                session(today.minusDays(2).atTime(10, 0), 25 * 60_000L, true, true),
                session(today.minusDays(1).atTime(10, 0), 25 * 60_000L, true, true)
        );
        MedalReport reportYesterday = MedalEvaluator.evaluate(withoutToday, ZONE);
        assertEquals(2, reportYesterday.currentStreakDays);

        List<MedalSession> stale = Collections.singletonList(
                session(today.minusDays(3).atTime(10, 0), 25 * 60_000L, true, true));
        MedalReport reportStale = MedalEvaluator.evaluate(stale, ZONE);
        assertEquals(0, reportStale.currentStreakDays);
        assertEquals(1, reportStale.longestStreakDays);
    }

    @Test
    public void dailyEight_sameLocalDay_unlocks() {
        List<MedalSession> sessions = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            sessions.add(session(LocalDateTime.of(2026, 2, 1, 8 + i, 0),
                    25 * 60_000L, true, true));
        }
        MedalReport report = MedalEvaluator.evaluate(sessions, ZONE);
        assertEquals(8, report.maxDailyCompleted);
        assertTrue(progressOf(report, Medal.DAILY_8).unlocked);
    }

    @Test
    public void dailyEight_splitAcrossDays_doesNotUnlock() {
        List<MedalSession> sessions = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            sessions.add(session(LocalDateTime.of(2026, 2, 1, 8 + i, 0),
                    25 * 60_000L, true, true));
            sessions.add(session(LocalDateTime.of(2026, 2, 2, 8 + i, 0),
                    25 * 60_000L, true, true));
        }
        MedalReport report = MedalEvaluator.evaluate(sessions, ZONE);
        assertEquals(4, report.maxDailyCompleted);
        assertFalse(progressOf(report, Medal.DAILY_8).unlocked);
    }

    @Test
    public void earlyBird_andNightOwl_detectLocalHours() {
        List<MedalSession> morning = Collections.singletonList(
                session(LocalDateTime.of(2026, 3, 1, 6, 30), 25 * 60_000L, true, true));
        MedalReport morningReport = MedalEvaluator.evaluate(morning, ZONE);
        assertTrue(morningReport.hasEarlyBird);
        assertFalse(morningReport.hasNightOwl);
        assertTrue(progressOf(morningReport, Medal.EARLY_BIRD).unlocked);

        List<MedalSession> lateNight = Collections.singletonList(
                session(LocalDateTime.of(2026, 3, 1, 23, 30), 25 * 60_000L, true, true));
        MedalReport lateReport = MedalEvaluator.evaluate(lateNight, ZONE);
        assertFalse(lateReport.hasEarlyBird);
        assertTrue(lateReport.hasNightOwl);
        assertTrue(progressOf(lateReport, Medal.NIGHT_OWL).unlocked);

        List<MedalSession> earlyDawn = Collections.singletonList(
                session(LocalDateTime.of(2026, 3, 1, 4, 0), 25 * 60_000L, true, true));
        assertTrue(MedalEvaluator.evaluate(earlyDawn, ZONE).hasNightOwl);

        List<MedalSession> noon = Collections.singletonList(
                session(LocalDateTime.of(2026, 3, 1, 12, 0), 25 * 60_000L, true, true));
        MedalReport noonReport = MedalEvaluator.evaluate(noon, ZONE);
        assertFalse(noonReport.hasEarlyBird);
        assertFalse(noonReport.hasNightOwl);
    }

    @Test
    public void earlyBird_requiresCountedSession() {
        List<MedalSession> uncounted = Collections.singletonList(
                session(LocalDateTime.of(2026, 3, 1, 6, 0), 25 * 60_000L, true, false));
        MedalReport report = MedalEvaluator.evaluate(uncounted, ZONE);
        assertEquals(1, report.totalCompleted);
        assertFalse(report.hasEarlyBird);
        assertFalse(progressOf(report, Medal.EARLY_BIRD).unlocked);
    }
}
