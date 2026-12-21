package com.skyinit.pomodorotimer.data.repository;

import android.content.Context;
import android.content.SharedPreferences;

import com.skyinit.pomodorotimer.AppContainer;
import com.skyinit.pomodorotimer.AppDatabase;
import com.skyinit.pomodorotimer.TestApp;
import com.skyinit.pomodorotimer.data.entity.PomodoroSession;
import com.skyinit.pomodorotimer.data.entity.SessionAppBlockRecord;
import com.skyinit.pomodorotimer.data.entity.SubTask;
import com.skyinit.pomodorotimer.data.entity.TodoItem;
import com.skyinit.pomodorotimer.data.entity.User;
import com.skyinit.pomodorotimer.domain.timer.SessionEndReason;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.domain.timer.SettleOutcome;
import com.skyinit.pomodorotimer.testutil.CommitUnconfirmedContext;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 待写记录（同文件原子交接）+ Room 事务 + 协调器重放。
 * Stage 2: pending settlements, Room transaction and coordinator replay.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = TestApp.class)
public class SessionSettlementPersistenceTest {

    private static final String USER_A = "user-a-0001";
    private static final String USER_B = "user-b-0002";
    private static final long START = 1_700_000_000_000L;

    private Context context;
    private AppDatabase db;
    private SessionSettlementRepository repository;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        ActiveSessionStore.clear(context);
        db = AppDatabase.getDatabase(context);
        db.userDao().insert(new User(USER_A, "Alice", "x"));
        db.userDao().insert(new User(USER_B, "Bob", "x"));
        repository = new SessionSettlementRepository(db);
    }

    // =============================================================== 编解码 / codec

    @Test
    public void codec_roundTrip_preservesEveryField() {
        SessionSettlement s = SessionSettlement.builder()
                .session(USER_A, START)
                .result(SettleOutcome.SAVE_FAILED_COUNTED, SessionEndReason.PAUSE_TIMEOUT)
                .durations(90_000L, 400_000L, 1_500_000L, START + 500_000L)
                .task(7, 9, null, "t1,t2")
                .pauses(2, Arrays.asList("电话", "暂停超时"), "暂停超时")
                .build();
        SessionSettlement d = PendingSettlementCodec.decode(PendingSettlementCodec.encode(s));
        assertNotNull(d);
        assertEquals(s.userId, d.userId);
        assertEquals(s.sessionStartTime, d.sessionStartTime);
        assertEquals(s.outcome, d.outcome);
        assertEquals(s.endReason, d.endReason);
        assertEquals(s.activeDurationMs, d.activeDurationMs);
        assertEquals(s.pausedDurationMs, d.pausedDurationMs);
        assertEquals(s.plannedDurationMs, d.plannedDurationMs);
        assertEquals(s.endTimeMs, d.endTimeMs);
        assertEquals(s.taskId, d.taskId);
        assertEquals(s.subTaskId, d.subTaskId);
        assertNull(d.category);
        assertEquals(s.tags, d.tags);
        assertEquals(s.pauseCount, d.pauseCount);
        assertEquals(s.pauseReasons, d.pauseReasons);
        assertEquals(s.headlinePauseReason, d.headlinePauseReason);
    }

    @Test
    public void codec_unknownVersionOrCorrupt_returnsNull() {
        String good = PendingSettlementCodec.encode(complete(USER_A, START, -1, -1));
        assertNull(PendingSettlementCodec.decode(good.replace("\"v\":1", "\"v\":99")));
        assertNull(PendingSettlementCodec.decode("{not json"));
        assertNull(PendingSettlementCodec.decode(good.replace("\"COMPLETE\"", "\"NOPE\"")));
        // 解码出非法值同样拒绝（不静默修正为默认值）
        assertNull(PendingSettlementCodec.decode(good.replace("\"activeMs\":1500000", "\"activeMs\":-5")));
        assertNull(PendingSettlementCodec.decode(null));
    }

    // =============================================================== 存储 / store

    @Test
    public void clear_keepsPendingSettlements() {
        saveSomeCheckpoint();
        assertTrue(ActiveSessionStore.commitTerminal(context, complete(USER_A, START, -1, -1),
                ActiveSessionStore.RESULT_BREAK_STARTED, START));
        assertTrue(ActiveSessionStore.clear(context));
        assertEquals(1, ActiveSessionStore.loadPendingSettlements(context).size());
        assertEquals("", ActiveSessionStore.peekLastResult(context));
    }

    @Test
    public void save_andMarkSettledResult_keepPendingSettlements() {
        ActiveSessionStore.commitTerminal(context, complete(USER_A, START, -1, -1), null, 0L);
        saveSomeCheckpoint();
        assertTrue(ActiveSessionStore.markSettledResult(context, 5L, ActiveSessionStore.RESULT_COMPLETED));
        assertEquals(1, ActiveSessionStore.loadPendingSettlements(context).size());
        assertEquals(ActiveSessionStore.RESULT_COMPLETED, ActiveSessionStore.peekLastResult(context));
    }

    @Test
    public void commitTerminal_atomicallyReplacesCheckpointWithPendingAndResult() {
        saveSomeCheckpoint();
        assertTrue(ActiveSessionStore.hasActiveSession(context));

        SessionSettlement s = failed(USER_A, START, SettleOutcome.SAVE_FAILED_COUNTED);
        assertTrue(ActiveSessionStore.commitTerminal(
                context, s, ActiveSessionStore.RESULT_FAILED_TIMEOUT, START));

        assertFalse(ActiveSessionStore.hasActiveSession(context));
        assertNull(ActiveSessionStore.load(context));
        assertEquals(ActiveSessionStore.RESULT_FAILED_TIMEOUT, ActiveSessionStore.peekLastResult(context));
        assertEquals(START, ActiveSessionStore.peekLastResultSessionId(context));
        List<ActiveSessionStore.PendingEntry> pending = ActiveSessionStore.loadPendingSettlements(context);
        assertEquals(1, pending.size());
        assertEquals(s.key(), pending.get(0).settlement.key());
    }

    @Test
    public void commitTerminal_discard_writesResultButNoPending() {
        saveSomeCheckpoint();
        assertTrue(ActiveSessionStore.commitTerminal(
                context, null, ActiveSessionStore.RESULT_DISCARDED_SHORT, START));
        assertFalse(ActiveSessionStore.hasActiveSession(context));
        assertTrue(ActiveSessionStore.loadPendingSettlements(context).isEmpty());
        assertEquals(ActiveSessionStore.RESULT_DISCARDED_SHORT, ActiveSessionStore.peekLastResult(context));
    }

    // ---- 持久化未确认（真实语义：内存已改、commit 返回 false）/ unconfirmed persistence ----

    /**
     * 交接未确认：当前进程必须仍看到原快照、看不到新待写记录与新结果；其他用户的待写记录不受影响。
     * Unconfirmed handoff: the process must still see the old checkpoint and none of the new
     * pending record / result; other pending records are untouched.
     */
    @Test
    public void commitTerminal_unconfirmed_rollsBackInMemoryState() {
        assertTrue(ActiveSessionStore.commitTerminal(context, complete(USER_B, START, -1, -1), null, 0L));
        saveSomeCheckpoint();
        CommitUnconfirmedContext unconfirmed = new CommitUnconfirmedContext(context);

        assertFalse(ActiveSessionStore.commitTerminal(unconfirmed, complete(USER_A, START, -1, -1),
                ActiveSessionStore.RESULT_BREAK_STARTED, START));

        assertTrue("the commit really went through the double", unconfirmed.unconfirmedCommitCount() > 0);
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(context);
        assertNotNull("old checkpoint must be visible again", cp);
        assertEquals(USER_A, cp.userId);
        assertEquals(START, cp.sessionStartTime);
        assertTrue(cp.running);
        assertEquals("unconfirmed result must not be visible", "", ActiveSessionStore.peekLastResult(context));
        List<ActiveSessionStore.PendingEntry> pending = ActiveSessionStore.loadPendingSettlements(context);
        assertEquals(1, pending.size());
        assertEquals(USER_B, pending.get(0).settlement.userId);
    }

    /** 同键已有待写记录时，未确认的交接必须恢复原记录，而不是删掉或留下新记录。 */
    @Test
    public void commitTerminal_unconfirmed_restoresPreviousPendingWithSameKey() {
        SessionSettlement original = complete(USER_A, START, -1, -1);
        assertTrue(ActiveSessionStore.commitTerminal(context, original, null, 0L));
        saveSomeCheckpoint();

        assertFalse(ActiveSessionStore.commitTerminal(new CommitUnconfirmedContext(context),
                failed(USER_A, START, SettleOutcome.SAVE_FAILED_COUNTED),
                ActiveSessionStore.RESULT_FAILED_TIMEOUT, START));

        List<ActiveSessionStore.PendingEntry> pending = ActiveSessionStore.loadPendingSettlements(context);
        assertEquals(1, pending.size());
        assertEquals(SettleOutcome.COMPLETE, pending.get(0).settlement.outcome);
        assertTrue(ActiveSessionStore.hasActiveSession(context));
    }

    /** 未确认的交接必须恢复此前的未读结果（值与会话 ID）。 */
    @Test
    public void commitTerminal_unconfirmed_restoresPreviousUnreadResult() {
        assertTrue(ActiveSessionStore.markSettledResult(context, 5L, ActiveSessionStore.RESULT_COMPLETED));

        assertFalse(ActiveSessionStore.commitTerminal(new CommitUnconfirmedContext(context), null,
                ActiveSessionStore.RESULT_DISCARDED_SHORT, 9L));

        assertEquals(ActiveSessionStore.RESULT_COMPLETED, ActiveSessionStore.peekLastResult(context));
        assertEquals(5L, ActiveSessionStore.peekLastResultSessionId(context));
        assertFalse(ActiveSessionStore.hasActiveSession(context));
    }

    @Test
    public void removePendingForUser_onlyRemovesThatUser_evenWithPrefixLikeIds() {
        ActiveSessionStore.commitTerminal(context, complete("u", START, -1, -1), null, 0L);
        ActiveSessionStore.commitTerminal(context, complete("u_1", START, -1, -1), null, 0L);
        ActiveSessionStore.commitTerminal(context, complete(USER_B, START, -1, -1), null, 0L);

        assertEquals(1, ActiveSessionStore.removePendingSettlementsForUser(context, "u"));

        List<ActiveSessionStore.PendingEntry> left = ActiveSessionStore.loadPendingSettlements(context);
        assertEquals(2, left.size());
        for (ActiveSessionStore.PendingEntry e : left) {
            assertFalse("u".equals(e.settlement.userId));
        }
    }

    @Test
    public void undecodablePending_isListedKeptAndSkippedByReplay() {
        prefs().edit().putString("pending_settlement_x_1", "{\"v\":42}").commit();
        SessionSettlementCoordinator coordinator = new SessionSettlementCoordinator(context, repository);

        List<ActiveSessionStore.PendingEntry> entries = ActiveSessionStore.loadPendingSettlements(context);
        assertEquals(1, entries.size());
        assertNull(entries.get(0).settlement);

        assertEquals(0, coordinator.replayPendingSync());
        assertEquals("{\"v\":42}", prefs().getString("pending_settlement_x_1", null));
    }

    // =============================================================== 仓库 / repository

    @Test
    public void complete_insertsCompletedRow_andCountsSimpleTask() {
        int taskId = insertTask(USER_A, TodoItem.TYPE_SIMPLE);
        assertEquals(SessionSettlementRepository.Result.INSERTED,
                repository.settle(complete(USER_A, START, taskId, -1)));

        PomodoroSession row = onlyRow(USER_A, START);
        assertTrue(row.completed);
        assertFalse(row.earlyEnd);
        assertTrue(row.countedInFocusDuration);
        assertEquals(1_500_000L, row.duration);
        assertEquals("tag", row.tags);
        assertEquals("最后原因", row.pauseReason);
        assertEquals(1, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);
    }

    @Test
    public void complete_withSubTask_countsSubTaskOnlyWhenParentOwned() {
        int ownParent = insertTask(USER_A, TodoItem.TYPE_COLLECTION);
        int ownSub = insertSubTask(ownParent);
        int otherParent = insertTask(USER_B, TodoItem.TYPE_COLLECTION);
        int otherSub = insertSubTask(otherParent);

        repository.settle(complete(USER_A, START, ownParent, ownSub));
        repository.settle(complete(USER_A, START + 1, otherParent, otherSub));

        assertEquals(1, db.subTaskDao().getSubTaskByIdSync(ownSub).completedPomodoros);
        assertEquals(0, db.subTaskDao().getSubTaskByIdSync(otherSub).completedPomodoros);
        assertEquals("record kept even without counting", 2, countRows(USER_A));
    }

    @Test
    public void earlyEnd_isCountedInFocus_butNotCompleted_andNoTaskCount() {
        int taskId = insertTask(USER_A, TodoItem.TYPE_SIMPLE);
        SessionSettlement s = SessionSettlement.builder()
                .session(USER_A, START)
                .result(SettleOutcome.SAVE_EARLY_END, SessionEndReason.USER_ABORT)
                .durations(120_000L, 0L, 1_500_000L, START + 120_000L)
                .task(taskId, -1, "学习", "tag")
                .pauses(0, null, null)
                .build();
        repository.settle(s);

        PomodoroSession row = onlyRow(USER_A, START);
        assertFalse(row.completed);
        assertTrue(row.earlyEnd);
        assertTrue(row.countedInFocusDuration);
        assertEquals("tag", row.tags);
        assertEquals(0, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);
    }

    @Test
    public void failedCounted_and_recordOnly_followD5_andFocusFlag() {
        repository.settle(failed(USER_A, START, SettleOutcome.SAVE_FAILED_COUNTED));
        repository.settle(failed(USER_A, START + 1, SettleOutcome.SAVE_FAILED_RECORD_ONLY));

        PomodoroSession counted = onlyRow(USER_A, START);
        assertFalse(counted.completed);
        assertTrue(counted.earlyEnd);
        assertTrue(counted.countedInFocusDuration);
        assertEquals("D5: failure rows keep no subTaskId", -1, counted.subTaskId);
        assertNull("D5: failure rows keep no tags", counted.tags);
        assertEquals("暂停超时", counted.pauseReason);

        PomodoroSession recordOnly = onlyRow(USER_A, START + 1);
        assertFalse(recordOnly.countedInFocusDuration);
    }

    @Test
    public void blockEventCount_isReadInsideTransaction() {
        SessionAppBlockRecord record = new SessionAppBlockRecord();
        record.userId = USER_A;
        record.sessionStartTime = START;
        record.appPackageName = "a.b";
        db.sessionAppBlockRecordDao().insert(record);
        repository.settle(complete(USER_A, START, -1, -1));
        assertEquals(1, onlyRow(USER_A, START).blockEventCount);
    }

    @Test
    public void settleTwice_isIdempotent_oneRow_oneCount() {
        int taskId = insertTask(USER_A, TodoItem.TYPE_SIMPLE);
        SessionSettlement s = complete(USER_A, START, taskId, -1);
        assertEquals(SessionSettlementRepository.Result.INSERTED, repository.settle(s));
        assertEquals(SessionSettlementRepository.Result.ALREADY_SETTLED, repository.settle(s));
        assertEquals(1, countRows(USER_A));
        assertEquals(1, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);
    }

    @Test
    public void existingLegacyTerminalRow_isAlreadySettled_noInsertNoCount() {
        int taskId = insertTask(USER_A, TodoItem.TYPE_SIMPLE);
        PomodoroSession legacy = legacyRow(USER_A, START, false, true);
        db.pomodoroSessionDao().insert(legacy);

        assertEquals(SessionSettlementRepository.Result.ALREADY_SETTLED,
                repository.settle(complete(USER_A, START, taskId, -1)));
        PomodoroSession row = onlyRow(USER_A, START);
        assertTrue("existing earlyEnd=1 row untouched", row.earlyEnd);
        assertFalse(row.completed);
        assertEquals(0, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);
    }

    @Test
    public void legacyPauseSnapshotRow_isReplacedByTerminalRow() {
        db.pomodoroSessionDao().insert(legacyRow(USER_A, START, false, false));
        assertEquals(SessionSettlementRepository.Result.INSERTED,
                repository.settle(complete(USER_A, START, -1, -1)));
        PomodoroSession row = onlyRow(USER_A, START);
        assertTrue(row.completed);
    }

    @Test
    public void differentUsers_sameStartTime_areIndependent() {
        assertEquals(SessionSettlementRepository.Result.INSERTED,
                repository.settle(complete(USER_A, START, -1, -1)));
        assertEquals(SessionSettlementRepository.Result.INSERTED,
                repository.settle(complete(USER_B, START, -1, -1)));
        assertEquals(1, countRows(USER_A));
        assertEquals(1, countRows(USER_B));
    }

    @Test
    public void missingUser_returnsUserMissing_andWritesNothing() {
        assertEquals(SessionSettlementRepository.Result.USER_MISSING,
                repository.settle(complete("ghost", START, -1, -1)));
        assertEquals(0, countRows("ghost"));
    }

    /** 事务中途异常：记录与计数整体回滚，待写记录保留；修复后重放成功并删除记录。 */
    @Test
    public void midTransactionFailure_rollsBackEverything_keepsPending_thenReplaySucceeds() {
        int taskId = insertTask(USER_A, TodoItem.TYPE_SIMPLE);
        SessionSettlementRepository failing = new SessionSettlementRepository(db) {
            @Override
            void incrementTaskCounters(SessionSettlement s) {
                super.incrementTaskCounters(s);
                throw new IllegalStateException("injected failure after insert + count");
            }
        };
        SessionSettlement s = complete(USER_A, START, taskId, -1);
        try {
            failing.settle(s);
            fail("expected injected failure");
        } catch (RuntimeException expected) {
            // ok
        }
        assertEquals("insert rolled back", 0, countRows(USER_A));
        assertEquals("count rolled back", 0, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);

        ActiveSessionStore.commitTerminal(context, s, ActiveSessionStore.RESULT_BREAK_STARTED, START);
        assertEquals(0, new SessionSettlementCoordinator(context, failing).replayPendingSync());
        assertEquals("pending kept after failure", 1,
                ActiveSessionStore.loadPendingSettlements(context).size());

        assertEquals(1, new SessionSettlementCoordinator(context, repository).replayPendingSync());
        assertEquals(1, countRows(USER_A));
        assertEquals(1, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);
        assertTrue(ActiveSessionStore.loadPendingSettlements(context).isEmpty());
    }

    // =============================================================== 协调器 / coordinator

    /** 交接后、事务前进程死亡：用全新的容器/协调器重放，补写一次。 */
    @Test
    public void coldStartReplay_afterDeathBeforeDbWrite_writesOnce() {
        int taskId = insertTask(USER_A, TodoItem.TYPE_SIMPLE);
        // 只做交接 commit（不触发写库），模拟进程在 diskIo 执行前死亡
        assertTrue(ActiveSessionStore.commitTerminal(context, complete(USER_A, START, taskId, -1),
                ActiveSessionStore.RESULT_BREAK_STARTED, START));

        // 不复用旧的内存单例：重建 AppContainer（及其中的仓库与协调器）；prefs 与数据库保留
        AppContainer.resetForTest();
        SessionSettlementCoordinator fresh =
                AppContainer.getInstance(context).getSessionSettlementCoordinator();
        assertEquals(1, fresh.replayPendingSync());
        assertEquals(0, fresh.replayPendingSync());

        assertEquals(1, countRows(USER_A));
        assertEquals(1, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);
        assertTrue(ActiveSessionStore.loadPendingSettlements(context).isEmpty());
    }

    /** 事务提交后、删除记录前进程死亡：重放得到 ALREADY_SETTLED，不重复插入或计数，并删除记录。 */
    @Test
    public void replay_afterDeathBetweenDbCommitAndKeyRemoval_isAlreadySettled() {
        int taskId = insertTask(USER_A, TodoItem.TYPE_SIMPLE);
        SessionSettlement s = complete(USER_A, START, taskId, -1);
        ActiveSessionStore.commitTerminal(context, s, null, 0L);
        repository.settle(s); // 写库成功，但"进程死亡"导致记录未删除

        assertEquals(1, new SessionSettlementCoordinator(context, repository).replayPendingSync());
        assertEquals(1, countRows(USER_A));
        assertEquals(1, db.todoDao().getTodoByIdSync(taskId).completedPomodoros);
        assertTrue(ActiveSessionStore.loadPendingSettlements(context).isEmpty());
    }

    /** 账户切换（clear）后重放：仍按记录中冻结的原用户写入。 */
    @Test
    public void replay_afterAccountSwitchClear_usesFrozenOwner() {
        ActiveSessionStore.commitTerminal(context, complete(USER_A, START, -1, -1), null, 0L);
        ActiveSessionStore.clear(context); // AccountOperationGuard.clearTimerSideEffects 的效果
        new SessionSettlementCoordinator(context, repository).replayPendingSync();
        assertEquals(1, countRows(USER_A));
        assertEquals(0, countRows(USER_B));
    }

    /** 用户已删除：记录被丢弃（有日志），不会无限重试。 */
    @Test
    public void replay_userMissing_dropsRecord() {
        ActiveSessionStore.commitTerminal(context, complete("ghost", START, -1, -1), null, 0L);
        SessionSettlementCoordinator coordinator = new SessionSettlementCoordinator(context, repository);
        assertEquals(1, coordinator.replayPendingSync());
        assertTrue(ActiveSessionStore.loadPendingSettlements(context).isEmpty());
        assertEquals(0, countRows("ghost"));
    }

    // =============================================================== 工具 / helpers

    private static SessionSettlement complete(String user, long start, int taskId, int subTaskId) {
        return SessionSettlement.builder()
                .session(user, start)
                .result(SettleOutcome.COMPLETE, SessionEndReason.NATURAL_COMPLETE)
                .durations(1_500_000L, 0L, 1_500_000L, start + 1_500_000L)
                .task(taskId, subTaskId, "学习", "tag")
                .pauses(1, Arrays.asList("最后原因"), "最后原因")
                .build();
    }

    private static SessionSettlement failed(String user, long start, SettleOutcome outcome) {
        return SessionSettlement.builder()
                .session(user, start)
                .result(outcome, SessionEndReason.PAUSE_TIMEOUT)
                .durations(120_000L, 300_000L, 1_500_000L, start + 420_000L)
                .task(3, 4, "学习", "tag")
                .pauses(1, Arrays.asList("电话", "暂停超时"), "暂停超时")
                .build();
    }

    private static PomodoroSession legacyRow(String user, long start, boolean completed, boolean earlyEnd) {
        PomodoroSession row = new PomodoroSession();
        row.userId = user;
        row.startTime = start;
        row.endTime = start + 1_000L;
        row.duration = 1_000L;
        row.completed = completed;
        row.earlyEnd = earlyEnd;
        return row;
    }

    private void saveSomeCheckpoint() {
        ActiveSessionStore.save(context, USER_A, START, 1, 0L, 60_000L, true, false, 0, START,
                0, 0L, 60_000L, 0L, -1, -1, "", "学习", "", "", false, false);
    }

    private int insertTask(String user, int type) {
        TodoItem item = new TodoItem("task");
        item.userId = user;
        item.taskType = type;
        return (int) db.todoDao().insert(item);
    }

    private int insertSubTask(int parentId) {
        return (int) db.subTaskDao().insert(new SubTask(parentId, "sub", 0));
    }

    private PomodoroSession onlyRow(String user, long start) {
        android.database.Cursor c = db.getOpenHelper().getReadableDatabase().query(
                "SELECT id FROM pomodoro_sessions WHERE userId=? AND startTime=?",
                new Object[]{user, start});
        try {
            assertEquals("exactly one row for " + user + "@" + start, 1, c.getCount());
            assertTrue(c.moveToFirst());
            return db.pomodoroSessionDao().getSessionByIdSync(c.getInt(0));
        } finally {
            c.close();
        }
    }

    private int countRows(String user) {
        android.database.Cursor c = db.getOpenHelper().getReadableDatabase().query(
                "SELECT COUNT(*) FROM pomodoro_sessions WHERE userId=?", new Object[]{user});
        try {
            assertTrue(c.moveToFirst());
            return c.getInt(0);
        } finally {
            c.close();
        }
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences("ActiveSessionPrefs", Context.MODE_PRIVATE);
    }
}
