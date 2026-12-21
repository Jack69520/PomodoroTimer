package com.skyinit.pomodorotimer.domain.timer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * {@link SessionClock#clampRunningRemainingToSaved} 边界测试：重启后 elapsed 基准失效的保护。
 * Boundary tests for the post-reboot elapsed-base guard.
 */
public class SessionClockTest {

    private static final long MIN = 60_000L;

    /** 开机 2 小时保存、重启后 1 分钟：旧逻辑得出 2h24m；校正后按墙钟推算。 */
    @Test
    public void rebootWithShortUptime_fallsBackToWallClock() {
        long endElapsed = 145 * MIN;          // 保存时 uptime 120m + 剩余 25m
        long nowElapsed = 1 * MIN;            // 重启后
        long savedWall = 1_000_000_000L;
        long nowWall = savedWall + 10 * MIN;  // 保存后真实过去 10 分钟
        long resolved = TimerSessionPolicy.resolveRunningRemaining(
                endElapsed, savedWall + 25 * MIN, nowElapsed, nowWall);
        assertEquals("precondition: the old dual-clock logic is fooled", 144 * MIN, resolved);

        long clamped = SessionClock.clampRunningRemainingToSaved(resolved, 25 * MIN, savedWall, nowWall);
        assertEquals(15 * MIN, clamped);
    }

    @Test
    public void normalCountdown_isUnchanged() {
        assertEquals(10 * MIN, SessionClock.clampRunningRemainingToSaved(10 * MIN, 25 * MIN, 1L, 2L));
    }

    @Test
    public void withinTolerance_isUnchanged() {
        long saved = 25 * MIN;
        long resolved = saved + SessionClock.RUNNING_REMAINING_TOLERANCE_MS;
        assertEquals(resolved, SessionClock.clampRunningRemainingToSaved(resolved, saved, 1L, 2L));
    }

    @Test
    public void unknownSavedRemaining_isUnchanged() {
        assertEquals(144 * MIN, SessionClock.clampRunningRemainingToSaved(144 * MIN, 0L, 1L, 2L));
    }

    @Test
    public void fallback_neverNegative() {
        long savedWall = 1_000L;
        long clamped = SessionClock.clampRunningRemainingToSaved(
                144 * MIN, 25 * MIN, savedWall, savedWall + 60 * MIN);
        assertEquals(0L, clamped);
    }
}
