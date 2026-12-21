package com.skyinit.pomodorotimer.domain.timer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 结果码唯一映射与冷启动弹窗白名单。 */
public class RecoveryResultCodesTest {

    @Test
    public void toKind_mapsEveryPersistedCode() {
        assertEquals(RecoveryDecision.ResultKind.COMPLETED, RecoveryResultCodes.toKind("completed"));
        assertEquals(RecoveryDecision.ResultKind.FAILED_TIMEOUT, RecoveryResultCodes.toKind("failed_timeout"));
        assertEquals(RecoveryDecision.ResultKind.BREAK_STARTED, RecoveryResultCodes.toKind("break_started"));
        assertEquals(RecoveryDecision.ResultKind.EARLY_ENDED, RecoveryResultCodes.toKind("early_ended"));
        assertEquals(RecoveryDecision.ResultKind.DISCARDED_SHORT, RecoveryResultCodes.toKind("discarded_short"));
    }

    @Test
    public void toKind_unknownEmptyNull_areNone() {
        assertEquals(RecoveryDecision.ResultKind.NONE, RecoveryResultCodes.toKind(null));
        assertEquals(RecoveryDecision.ResultKind.NONE, RecoveryResultCodes.toKind(""));
        assertEquals(RecoveryDecision.ResultKind.NONE, RecoveryResultCodes.toKind("discarded_strict"));
        assertEquals(RecoveryDecision.ResultKind.NONE, RecoveryResultCodes.toKind("COMPLETED"));
        assertEquals(RecoveryDecision.ResultKind.NONE, RecoveryResultCodes.toKind("garbage"));
    }

    @Test
    public void presentable_everyRecognisedKind_butNotNone() {
        assertTrue(RecoveryResultCodes.isPresentable(RecoveryDecision.ResultKind.COMPLETED));
        assertTrue(RecoveryResultCodes.isPresentable(RecoveryDecision.ResultKind.FAILED_TIMEOUT));
        assertTrue(RecoveryResultCodes.isPresentable(RecoveryDecision.ResultKind.BREAK_STARTED));
        assertTrue(RecoveryResultCodes.isPresentable(RecoveryDecision.ResultKind.EARLY_ENDED));
        assertTrue(RecoveryResultCodes.isPresentable(RecoveryDecision.ResultKind.DISCARDED_SHORT));
        assertFalse(RecoveryResultCodes.isPresentable(RecoveryDecision.ResultKind.NONE));
        assertFalse(RecoveryResultCodes.isPresentable(null));
    }

    @Test
    public void policy_coldStartWithoutCheckpoint_showsEveryRecognisedResult() {
        String[] shown = {"completed", "failed_timeout", "break_started", "early_ended", "discarded_short"};
        for (String code : shown) {
            RecoveryDecision d = decideColdStart(code);
            assertEquals(code, RecoveryDecision.Kind.SHOW_RESULT, d.kind);
            assertEquals(code, RecoveryResultCodes.toKind(code), d.resultKind);
            assertEquals(code, 77L, d.sessionId);
        }
        String[] silent = {"discarded_strict", "x"};
        for (String code : silent) {
            assertEquals(code, RecoveryDecision.Kind.NONE, decideColdStart(code).kind);
        }
    }

    private static RecoveryDecision decideColdStart(String lastResult) {
        return SessionRecoveryPolicy.decide("user-1", lastResult, 77L,
                false, "", false, false, false, 0L, 0L,
                TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS, 0L);
    }
}
