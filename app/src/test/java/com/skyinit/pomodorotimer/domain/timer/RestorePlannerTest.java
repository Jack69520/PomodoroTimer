package com.skyinit.pomodorotimer.domain.timer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * {@link RestorePlanner} 决策表测试：重点覆盖"账户未就绪不删除"与"每个快照只产生一个计划"。
 * Decision-table tests; focus on "never delete while the account is not ready" and "one plan per
 * snapshot".
 */
public class RestorePlannerTest {

    private static final long TIMEOUT = TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS;

    private static RestorePlanner.Builder ownedRunning(long remainingMs) {
        return RestorePlanner.Input.builder()
                .snapshotPresent(true)
                .account(true, "u1")
                .snapshotUser("u1")
                .generations(-1, 7)
                .phase(true, false, false)
                .clocks(remainingMs, 0L, TIMEOUT);
    }

    @Test
    public void noSnapshot_returnsNoSnapshot() {
        assertEquals(RestorePlan.NO_SNAPSHOT, RestorePlanner.plan(null));
        assertEquals(RestorePlan.NO_SNAPSHOT,
                RestorePlanner.plan(RestorePlanner.Input.builder().snapshotPresent(false).build()));
    }

    /** 根因回归：冷启动账户未恢复时 activeUserId 为 null，必须推迟而不是当作他人快照。 */
    @Test
    public void accountNotReady_nullUser_defersInsteadOfForeign() {
        RestorePlanner.Input input = ownedRunning(60_000L).account(false, null).build();
        assertEquals(RestorePlan.DEFER_ACCOUNT_NOT_READY, RestorePlanner.plan(input));
    }

    @Test
    public void accountNotReady_evenWhenExpired_defers() {
        RestorePlanner.Input input = ownedRunning(0L).account(false, null).build();
        assertEquals(RestorePlan.DEFER_ACCOUNT_NOT_READY, RestorePlanner.plan(input));
    }

    @Test
    public void accountReady_guest_isForeignIgnored() {
        RestorePlanner.Input input = ownedRunning(60_000L).account(true, null).build();
        assertEquals(RestorePlan.FOREIGN_IGNORED, RestorePlanner.plan(input));
    }

    @Test
    public void otherUser_isForeignIgnored_evenIfExpired() {
        RestorePlanner.Input input = ownedRunning(0L).account(true, "u2").build();
        assertEquals(RestorePlan.FOREIGN_IGNORED, RestorePlanner.plan(input));
    }

    @Test
    public void emptySnapshotOwner_isForeignIgnored() {
        RestorePlanner.Input input = ownedRunning(60_000L).snapshotUser("").build();
        assertEquals(RestorePlan.FOREIGN_IGNORED, RestorePlanner.plan(input));
    }

    @Test
    public void staleAlarmGeneration_isIgnored() {
        RestorePlanner.Input input = ownedRunning(0L).generations(6, 7).build();
        assertEquals(RestorePlan.STALE_ALARM, RestorePlanner.plan(input));
    }

    @Test
    public void matchingAlarmGeneration_isEvaluated() {
        RestorePlanner.Input input = ownedRunning(0L).generations(7, 7).build();
        assertEquals(RestorePlan.COMPLETE_EXPIRED, RestorePlanner.plan(input));
    }

    @Test
    public void running_notExpired_resumes() {
        assertEquals(RestorePlan.RESUME_RUNNING, RestorePlanner.plan(ownedRunning(1L).build()));
    }

    @Test
    public void running_expired_completesOnce() {
        assertEquals(RestorePlan.COMPLETE_EXPIRED, RestorePlanner.plan(ownedRunning(0L).build()));
    }

    @Test
    public void paused_withinTimeout_resumesPaused() {
        RestorePlanner.Input input = ownedRunning(0L)
                .phase(false, true, false)
                .clocks(30_000L, TIMEOUT - 1L, TIMEOUT)
                .build();
        assertEquals(RestorePlan.RESUME_PAUSED, RestorePlanner.plan(input));
    }

    @Test
    public void paused_atTimeoutBoundary_timesOut() {
        RestorePlanner.Input input = ownedRunning(0L)
                .phase(false, true, false)
                .clocks(30_000L, TIMEOUT, TIMEOUT)
                .build();
        assertEquals(RestorePlan.PAUSE_TIMEOUT, RestorePlanner.plan(input));
    }

    @Test
    public void paused_nonPositiveTimeout_usesDefault() {
        RestorePlanner.Input input = ownedRunning(0L)
                .phase(false, true, false)
                .clocks(30_000L, TIMEOUT - 1L, 0L)
                .build();
        assertEquals(RestorePlan.RESUME_PAUSED, RestorePlanner.plan(input));
    }

    @Test
    public void awaitingChoice_takesPriorityOverClocks() {
        RestorePlanner.Input input = ownedRunning(0L).phase(false, false, true).build();
        assertEquals(RestorePlan.RESUME_AWAITING_CHOICE, RestorePlanner.plan(input));
    }

    @Test
    public void ownedButNoPhase_isInvalid() {
        RestorePlanner.Input input = ownedRunning(0L).phase(false, false, false).build();
        assertEquals(RestorePlan.INVALID, RestorePlanner.plan(input));
    }

    /** INVALID 允许清理，因此必须排在归属判断之后：他人/未就绪的残留快照绝不能被判为 INVALID。 */
    @Test
    public void unrecognisedPhase_withUnknownOwner_isNeverInvalid() {
        RestorePlanner.Builder base = ownedRunning(0L).phase(false, false, false);
        assertEquals(RestorePlan.DEFER_ACCOUNT_NOT_READY,
                RestorePlanner.plan(base.account(false, null).build()));
        assertEquals(RestorePlan.FOREIGN_IGNORED,
                RestorePlanner.plan(base.account(true, "u2").build()));
    }
}
