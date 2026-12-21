package com.skyinit.pomodorotimer.data.repository;

import android.content.Context;

import com.skyinit.pomodorotimer.AppDatabase;
import com.skyinit.pomodorotimer.TestApp;
import com.skyinit.pomodorotimer.data.dao.PomodoroSessionDao;
import com.skyinit.pomodorotimer.data.entity.PomodoroSession;
import com.skyinit.pomodorotimer.data.entity.User;
import com.skyinit.pomodorotimer.domain.timer.SessionEndReason;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.domain.timer.SettleOutcome;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 统计口径（有效专注 / 墙钟结束 / 暂停 / 计划时长，以及统计汇总查询）。
 * 原 StatisticsRepositoryAccountingTest 针对已删除的 {@code record*} 方法；现改为针对
 * 唯一的结算写入路径 {@link SessionSettlementRepository}，覆盖的场景与断言保持一致。
 * <p>
 * Accounting fields and statistics aggregates, now asserted against the single settlement write
 * path (the old test targeted the deleted {@code record*} methods; same scenarios and assertions).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = TestApp.class)
public class SessionSettlementAccountingTest {

    private static final String USER = "stat_acc_user";

    private AppDatabase db;
    private PomodoroSessionDao dao;
    private SessionSettlementRepository repository;

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        db = AppDatabase.getDatabase(context);
        dao = db.pomodoroSessionDao();
        db.userDao().insert(new User(USER, USER, "x"));
        repository = new SessionSettlementRepository(db);
    }

    @Test
    public void complete_writesActiveDurationAndWallEnd() {
        long start = 1_700_000_000_000L;
        long active = 25L * 60L * 1000L;
        long paused = 8L * 60L * 1000L;
        long end = start + active + paused;
        settle(SettleOutcome.COMPLETE, SessionEndReason.NATURAL_COMPLETE,
                start, active, paused, active, end, Collections.singletonList("喝水"));

        PomodoroSession session = onlyRow(start);
        assertTrue(session.completed);
        assertTrue(session.countedInFocusDuration);
        assertEquals(active, session.duration);
        assertEquals(end, session.endTime);
        assertEquals(paused, session.pausedDurationMs);
        assertEquals(active, session.plannedDurationMs);
        assertTrue(session.endTime > start + session.duration);
    }

    @Test
    public void failedCounted_writesIncompleteWithAccounting() {
        long start = 1_700_000_100_000L;
        long active = 15L * 60L * 1000L;
        long paused = 5L * 60L * 1000L;
        long planned = 25L * 60L * 1000L;
        long end = start + active + paused;
        settle(SettleOutcome.SAVE_FAILED_COUNTED, SessionEndReason.PAUSE_TIMEOUT,
                start, active, paused, planned, end, Collections.singletonList("暂停超时"));

        PomodoroSession session = onlyRow(start);
        assertFalse(session.completed);
        assertTrue(session.earlyEnd);
        assertTrue(session.countedInFocusDuration);
        assertEquals(active, session.duration);
        assertEquals(paused, session.pausedDurationMs);
        assertEquals(planned, session.plannedDurationMs);
        assertEquals(end, session.endTime);
    }

    @Test
    public void earlyEnded_countsDuration_notCompleted() {
        long start = 1_700_000_200_000L;
        long active = 18L * 60L * 1000L;
        long end = start + active;
        settle(SettleOutcome.SAVE_EARLY_END, SessionEndReason.USER_ABORT,
                start, active, 0L, 25L * 60L * 1000L, end, null);

        PomodoroSession session = onlyRow(start);
        assertFalse(session.completed);
        assertTrue(session.earlyEnd);
        assertTrue(session.countedInFocusDuration);
        assertEquals(active, session.duration);
        assertEquals(active, dao.getTotalDurationInRangeForUser(USER, start - 1, end + 1));
        assertEquals(0, dao.getCompletedCountInRangeForUser(USER, start - 1, end + 1));
    }

    @Test
    public void failedRecordOnly_notCounted_excludedFromDurationSum() {
        long start = 1_700_000_300_000L;
        long active = 10L * 60L * 1000L;
        long end = start + active;
        settle(SettleOutcome.SAVE_FAILED_RECORD_ONLY, SessionEndReason.PAUSE_TIMEOUT,
                start, active, 0L, 25L * 60L * 1000L, end, Collections.singletonList("暂停超时"));

        PomodoroSession session = onlyRow(start);
        assertFalse(session.countedInFocusDuration);
        assertEquals(0L, dao.getTotalDurationInRangeForUser(USER, start - 1, end + 1));
    }

    private void settle(SettleOutcome outcome, SessionEndReason reason, long start, long active,
                        long paused, long planned, long end, List<String> pauseReasons) {
        int pauseCount = pauseReasons != null ? pauseReasons.size() : 0;
        String headline = pauseCount > 0 ? pauseReasons.get(pauseCount - 1) : null;
        SessionSettlement s = SessionSettlement.builder()
                .session(USER, start)
                .result(outcome, reason)
                .durations(active, paused, planned, end)
                .task(-1, -1, "学习", null)
                .pauses(pauseCount, pauseReasons, headline)
                .build();
        assertEquals(SessionSettlementRepository.Result.INSERTED, repository.settle(s));
    }

    private PomodoroSession onlyRow(long start) {
        android.database.Cursor c = db.getOpenHelper().getReadableDatabase()
                .query("SELECT id FROM pomodoro_sessions WHERE userId=? AND startTime=?",
                        new Object[]{USER, start});
        try {
            assertEquals("exactly one row", 1, c.getCount());
            assertTrue(c.moveToFirst());
            PomodoroSession session = dao.getSessionByIdSync(c.getInt(0));
            assertTrue(session != null);
            return session;
        } finally {
            c.close();
        }
    }
}
