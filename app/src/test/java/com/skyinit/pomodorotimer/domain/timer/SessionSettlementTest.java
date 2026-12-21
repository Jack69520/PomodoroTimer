package com.skyinit.pomodorotimer.domain.timer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/** {@link SessionSettlement} 校验：非法数据必须抛异常，绝不静默变成默认值。 */
public class SessionSettlementTest {

    private static SessionSettlement.Builder valid() {
        return SessionSettlement.builder()
                .session("u1", 1_000L)
                .result(SettleOutcome.COMPLETE, SessionEndReason.NATURAL_COMPLETE)
                .durations(60_000L, 0L, 60_000L, 61_000L)
                .task(-1, -1, "学习", "")
                .pauses(0, new ArrayList<>(), null);
    }

    @Test
    public void validBuilds() {
        SessionSettlement s = valid().build();
        assertEquals("u1@1000", s.key());
    }

    @Test
    public void rejectsMissingIdentity() {
        assertRejected(valid().session("", 1_000L));
        assertRejected(valid().session(null, 1_000L));
        assertRejected(valid().session("u1", 0L));
    }

    @Test
    public void rejectsNonPersistableOutcome() {
        for (SettleOutcome outcome : SettleOutcome.values()) {
            if (!outcome.shouldPersist()) {
                assertRejected(valid().result(outcome, SessionEndReason.USER_ABORT));
            }
        }
        assertRejected(valid().result(null, SessionEndReason.USER_ABORT));
        assertRejected(valid().result(SettleOutcome.COMPLETE, null));
    }

    @Test
    public void rejectsNegativeOrMissingValues() {
        assertRejected(valid().durations(-1L, 0L, 0L, 1L));
        assertRejected(valid().durations(0L, -1L, 0L, 1L));
        assertRejected(valid().durations(0L, 0L, -1L, 1L));
        assertRejected(valid().durations(0L, 0L, 0L, 0L));
        assertRejected(valid().pauses(-1, null, null));
        assertRejected(valid().pauses(1, Arrays.asList("a", null), null));
    }

    @Test
    public void reasonsAreDefensivelyCopiedAndImmutable() {
        List<String> reasons = new ArrayList<>(Arrays.asList("a"));
        SessionSettlement s = valid().pauses(1, reasons, "a").build();
        reasons.add("b");
        assertEquals(1, s.pauseReasons.size());
        try {
            s.pauseReasons.add("c");
            fail("must be unmodifiable");
        } catch (UnsupportedOperationException expected) {
            // ok
        }
    }

    private static void assertRejected(SessionSettlement.Builder builder) {
        try {
            builder.build();
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
