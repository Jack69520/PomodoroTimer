package com.skyinit.pomodorotimer.service;

import android.app.AlarmManager;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.AppContainer;
import com.skyinit.pomodorotimer.AppDatabase;
import com.skyinit.pomodorotimer.TestApp;
import com.skyinit.pomodorotimer.data.entity.PomodoroSession;
import com.skyinit.pomodorotimer.data.entity.User;
import com.skyinit.pomodorotimer.data.entity.UserPomodoroSettings;
import com.skyinit.pomodorotimer.data.repository.AccountManager;
import com.skyinit.pomodorotimer.data.repository.ActiveSessionStore;
import com.skyinit.pomodorotimer.data.repository.UserPomodoroSettingsRepository;
import com.skyinit.pomodorotimer.domain.timer.SessionEndReason;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.domain.timer.SettleOutcome;
import com.skyinit.pomodorotimer.domain.timer.TimerSessionPolicy;
import com.skyinit.pomodorotimer.util.AppExecutors;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowSystemClock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 回归：进程被杀后冷启动恢复与结算。
 * <p>
 * "进程死亡"的模拟方式：服务 A 正常运行后走 {@code onDestroy}（与系统回收时一致：保存快照、保留 Alarm），
 * 然后重置 {@link App} 初始化标记与 {@link AccountManager} 单例，使内存账户回到 null；
 * 再以全新的服务 B 接收空启动或 Alarm，复现真实冷启动时"账户尚未恢复"的竞态。
 * <p>
 * Stage-1 regressions for cold-start restore after process death. Death is simulated by
 * destroying service A (checkpoint saved, alarms kept) and resetting App init state plus the
 * AccountManager singleton, then delivering the trigger to a fresh service B.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = TestApp.class)
public class TimerServiceColdStartTest {

    private static final String TEST_PASSWORD = "Abcdef1";
    private static final long CALLBACK_TIMEOUT_MS = 10_000L;
    private static final long PAUSE_TIMEOUT_MS = TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS;
    /** 主线程 tick 与 elapsed 取整带来的误差。Rounding slack from ticks. */
    private static final long CLOCK_SLACK_MS = 2_000L;

    private App app;

    @Before
    public void setUp() throws InterruptedException {
        app = (App) org.robolectric.RuntimeEnvironment.getApplication();
        app.initializeAfterConsentSyncForTest();
        ActiveSessionStore.clear(app);
        ensureLoggedIn();
        warmPomodoroSettings();
        setStrictPomodoro(false);
    }

    // ------------------------------------------------------------------ 根因：未就绪门禁

    /** 根因回归：账户未恢复时收到空启动，不得删除快照或取消 Alarm；初始化完成后恢复计时。 */
    @Test
    public void notReady_emptyStart_keepsCheckpointAndAlarms_thenResumesRunning() throws Exception {
        String owner = startStudyAndDie(25 * 60_000L, 5 * 60_000L, false);
        assertFalse("precondition: account not restored yet",
                AccountManager.getInstance(app).hasActiveSession());
        assertFalse(scheduledAlarmsEmpty());

        ShadowSystemClock.advanceBy(1, TimeUnit.MINUTES);
        TimerService b = newService();
        b.onStartCommand(null, 0, 1);

        // 门禁排队期间：快照与 Alarm 原样保留，服务不进入任何会话
        assertTrue(ActiveSessionStore.hasActiveSession(app));
        assertFalse(scheduledAlarmsEmpty());
        assertFalse(b.isRunning());
        assertFalse(b.isPaused());

        awaitAppDataReady();

        assertEquals(owner, AccountManager.getInstance(app).getCurrentUserId());
        assertTrue("session must be restored after init", b.isRunning());
        assertEquals(0, b.getSessionType());
        long expected = 19 * 60_000L;
        assertTrue("remaining=" + b.getTimeLeft(),
                Math.abs(b.getTimeLeft() - expected) <= CLOCK_SLACK_MS);
    }

    /** 账户未就绪时收到 SESSION_COMPLETE：排队，就绪后完成一次并进入休息。 */
    @Test
    public void notReady_sessionCompleteAlarm_isDeferredThenCompletesOnce() throws Exception {
        startStudyAndDie(60_000L, 10_000L, false);
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        assertNotNull(cp);
        int before = countSessions();

        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        TimerService b = newService();
        b.onStartCommand(alarmIntent(TimerService.ACTION_SESSION_COMPLETE, cp.generation), 0, 1);
        assertTrue(ActiveSessionStore.hasActiveSession(app));
        assertFalse(b.isRunning());

        awaitAppDataReady();
        drainDiskIo();

        assertBreakStartedAfterCompletion(b, before);
    }

    /** 账户未就绪时收到 PAUSE_TIMEOUT：排队，就绪后按暂停前有效专注时长写入一条失败记录。 */
    @Test
    public void notReady_pauseTimeoutAlarm_isDeferredThenSettlesOnce() throws Exception {
        startStudyAndDie(3 * 60_000L, 2 * 60_000L, true);
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        assertNotNull(cp);
        assertTrue(cp.paused);
        int before = countSessions();

        ShadowSystemClock.advanceBy(PAUSE_TIMEOUT_MS + 60_000L, TimeUnit.MILLISECONDS);
        TimerService b = newService();
        b.onStartCommand(alarmIntent(TimerService.ACTION_PAUSE_TIMEOUT, cp.generation), 0, 1);
        assertTrue(ActiveSessionStore.hasActiveSession(app));

        awaitAppDataReady();
        drainDiskIo();

        assertTimeoutSettledOnce(b, before, 2 * 60_000L);
    }

    // ------------------------------------------------------------------ P0-2：到期运行态

    /** 运行态已到期、仅靠空启动恢复：完成学习一次并直接进入休息（D4）。 */
    @Test
    public void expiredRunning_emptyStart_completesOnceAndStartsBreak() throws Exception {
        startStudyAndDie(60_000L, 10_000L, false);
        int before = countSessions();

        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        TimerService b = newService();
        b.onStartCommand(null, 0, 1);
        awaitAppDataReady();
        drainDiskIo();

        assertBreakStartedAfterCompletion(b, before);

        // 重复的 Alarm / 空启动不得再次结算
        b.onStartCommand(alarmIntent(TimerService.ACTION_SESSION_COMPLETE, -1), 0, 2);
        b.onStartCommand(null, 0, 3);
        drainDiskIo();
        assertEquals(before + 1, countSessions());
        assertEquals(1, b.getSessionType());
    }

    // ------------------------------------------------------------------ P0-1：暂停超时

    /** 已就绪进程中仅凭空启动发现暂停超时：同样只结算一次。 */
    @Test
    public void pausedTimedOut_emptyStart_settlesOnce() throws Exception {
        startStudyAndDie(3 * 60_000L, 2 * 60_000L, true);
        awaitAppDataReady();
        int before = countSessions();

        ShadowSystemClock.advanceBy(PAUSE_TIMEOUT_MS + 60_000L, TimeUnit.MILLISECONDS);
        TimerService b = newService();
        b.onStartCommand(null, 0, 1);
        drainDiskIo();

        assertTimeoutSettledOnce(b, before, 2 * 60_000L);
    }

    /** 同代际重复 Alarm（Alarm + 空启动 + 再次 Alarm）只结算一次。 */
    @Test
    public void pausedTimedOut_duplicateTriggers_settleOnce() throws Exception {
        startStudyAndDie(3 * 60_000L, 2 * 60_000L, true);
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        assertNotNull(cp);
        awaitAppDataReady();
        int before = countSessions();

        ShadowSystemClock.advanceBy(PAUSE_TIMEOUT_MS + 60_000L, TimeUnit.MILLISECONDS);
        TimerService b = newService();
        b.onStartCommand(alarmIntent(TimerService.ACTION_PAUSE_TIMEOUT, cp.generation), 0, 1);
        b.onStartCommand(null, 0, 2);
        b.onStartCommand(alarmIntent(TimerService.ACTION_PAUSE_TIMEOUT, cp.generation), 0, 3);
        drainDiskIo();

        assertTimeoutSettledOnce(b, before, 2 * 60_000L);
    }

    /** 暂停前有效专注不足 60 秒：超时只结束会话，不写记录。 */
    @Test
    public void pausedTimedOut_under60s_doesNotRecord() throws Exception {
        startStudyAndDie(3 * 60_000L, 30_000L, true);
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        assertNotNull(cp);
        awaitAppDataReady();
        int before = countSessions();

        ShadowSystemClock.advanceBy(PAUSE_TIMEOUT_MS + 60_000L, TimeUnit.MILLISECONDS);
        TimerService b = newService();
        b.onStartCommand(alarmIntent(TimerService.ACTION_PAUSE_TIMEOUT, cp.generation), 0, 1);
        drainDiskIo();

        assertEquals(before, countSessions());
        assertFalse(b.isPaused());
        assertFalse(b.isRunning());
        assertFalse(ActiveSessionStore.hasActiveSession(app));
    }

    /** 暂停未超时：恢复为暂停态，不结算。 */
    @Test
    public void pausedWithinTimeout_emptyStart_resumesPaused() throws Exception {
        startStudyAndDie(3 * 60_000L, 2 * 60_000L, true);
        awaitAppDataReady();
        int before = countSessions();

        ShadowSystemClock.advanceBy(PAUSE_TIMEOUT_MS / 2, TimeUnit.MILLISECONDS);
        TimerService b = newService();
        b.onStartCommand(null, 0, 1);
        drainDiskIo();

        assertTrue(b.isPaused());
        assertFalse(b.isRunning());
        assertEquals(before, countSessions());
        assertTrue(ActiveSessionStore.hasActiveSession(app));
    }

    // ------------------------------------------------------------------ 代际与归属

    /** 过期代际的 Alarm 不得结算当前快照，也不得删除它。 */
    @Test
    public void staleGenerationAlarm_isIgnoredAndCheckpointKept() throws Exception {
        startStudyAndDie(60_000L, 10_000L, false);
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        assertNotNull(cp);
        awaitAppDataReady();
        int before = countSessions();

        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        TimerService b = newService();
        b.onStartCommand(alarmIntent(TimerService.ACTION_SESSION_COMPLETE, cp.generation + 1), 0, 1);
        drainDiskIo();

        assertFalse(b.isRunning());
        assertEquals(before, countSessions());
        ActiveSessionStore.Checkpoint kept = ActiveSessionStore.load(app);
        assertNotNull(kept);
        assertEquals(cp.generation, kept.generation);
    }

    /** 初始化完成后发现他人快照：不恢复、不结算、不删除（D1）。 */
    @Test
    public void foreignSnapshotAfterInit_isKeptAndNotSettled() throws Exception {
        startStudyAndDie(60_000L, 10_000L, false);
        awaitAppDataReady();
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        assertNotNull(cp);
        // 把快照改写为另一账户所有（其余字段保持不变）
        rewriteOwner(cp, "someoneElse");
        int before = countSessions();

        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        TimerService b = newService();
        b.onStartCommand(alarmIntent(TimerService.ACTION_SESSION_COMPLETE, cp.generation), 0, 1);
        b.onStartCommand(null, 0, 2);
        drainDiskIo();

        assertFalse(b.isRunning());
        assertEquals(before, countSessions());
        ActiveSessionStore.Checkpoint kept = ActiveSessionStore.load(app);
        assertNotNull(kept);
        assertEquals("someoneElse", kept.userId);
    }

    /** 门禁排队期间服务被销毁：迟到的初始化回调不得操作已销毁实例，快照保留给下次启动。 */
    @Test
    public void destroyedWhileDeferred_lateInitDoesNothing() throws Exception {
        startStudyAndDie(60_000L, 10_000L, false);
        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        int before;
        ServiceController<TimerService> controller = Robolectric.buildService(TimerService.class);
        TimerService b = controller.create().get();
        b.onStartCommand(null, 0, 1);
        controller.destroy();

        awaitAppDataReady();
        drainDiskIo();
        before = countSessions();

        assertFalse(b.isRunning());
        assertTrue(ActiveSessionStore.hasActiveSession(app));
        assertFalse("alarms of the on-disk session must survive", scheduledAlarmsEmpty());

        // 下一个实例接手并正常结算
        TimerService c = newService();
        c.onStartCommand(null, 0, 1);
        drainDiskIo();
        assertBreakStartedAfterCompletion(c, before);
    }

    // ------------------------------------------------------------------ 待写记录重放

    /**
     * 交接已 commit、写库前进程死亡：新进程中 Service 通过门禁后重放，补写一次；不复用旧容器与 Service。
     * Handoff committed, process died before the DB write: after the gate a fresh service replays it.
     */
    @Test
    public void pendingFromDeadProcess_isReplayedOnceAfterGate() throws Exception {
        String owner = AccountManager.getInstance(app).getCurrentUserId();
        int before = countSessions();
        long start = System.currentTimeMillis() - 30 * 60_000L;
        assertTrue(ActiveSessionStore.commitTerminal(app,
                SessionSettlement.builder()
                        .session(owner, start)
                        .result(SettleOutcome.COMPLETE, SessionEndReason.NATURAL_COMPLETE)
                        .durations(25 * 60_000L, 0L, 25 * 60_000L, start + 25 * 60_000L)
                        .task(-1, -1, "学习", "")
                        .pauses(0, null, null)
                        .build(),
                ActiveSessionStore.RESULT_BREAK_STARTED, start));
        drainDiskIo();
        assertEquals("nothing written before replay", before, countSessions());

        simulateProcessDeath();
        AppContainer.resetForTest();
        TimerService b = newService();
        b.onStartCommand(null, 0, 1);
        awaitAppDataReady();
        drainDiskIo();
        drainDiskIo();

        assertEquals(before + 1, countSessions());
        assertTrue(ActiveSessionStore.loadPendingSettlements(app).isEmpty());

        // 再次通过门禁/再次初始化回调不会重复写入
        b.onStartCommand(null, 0, 2);
        AppContainer.getInstance(app).getSessionSettlementCoordinator().requestReplay();
        drainDiskIo();
        assertEquals(before + 1, countSessions());
    }

    // ------------------------------------------------------------------ 断言

    private void assertBreakStartedAfterCompletion(TimerService b, int before) throws Exception {
        assertEquals("exactly one study record", before + 1, countSessions());
        PomodoroSession session = latestSession();
        assertTrue(session.completed);
        assertTrue("break starts immediately (D4)", b.isRunning());
        assertEquals(1, b.getSessionType());
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        assertNotNull(cp);
        assertEquals(1, cp.sessionType);
    }

    private void assertTimeoutSettledOnce(TimerService b, int before, long expectedFocusMs) {
        assertEquals("exactly one failed record", before + 1, countSessions());
        PomodoroSession session = latestSession();
        assertFalse(session.completed);
        assertTrue("duration=" + session.duration,
                Math.abs(session.duration - expectedFocusMs) <= CLOCK_SLACK_MS);
        assertFalse(b.isPaused());
        assertFalse(b.isRunning());
        assertFalse(ActiveSessionStore.hasActiveSession(app));
    }

    // ------------------------------------------------------------------ 场景构造

    /**
     * 服务 A 开始学习、运行 {@code runMs}（可选暂停）后被销毁，再模拟进程死亡。
     *
     * @return 会话归属账户
     */
    private String startStudyAndDie(long plannedMs, long runMs, boolean pauseBeforeDeath)
            throws Exception {
        String owner = AccountManager.getInstance(app).getCurrentUserId();
        ServiceController<TimerService> controller = Robolectric.buildService(TimerService.class);
        TimerService a = controller.create().get();
        Intent start = intent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, plannedMs);
        a.onStartCommand(start, 0, 1);
        assertTrue(a.isRunning());

        ShadowSystemClock.advanceBy(runMs, TimeUnit.MILLISECONDS);
        if (pauseBeforeDeath) {
            a.onStartCommand(intent(TimerService.ACTION_PAUSE), 0, 2);
            assertTrue(a.isPaused());
        }
        // 不 idle 主线程：模拟进程被回收前 Handler 没有机会处理到期 tick
        controller.destroy();
        assertTrue(ActiveSessionStore.hasActiveSession(app));
        drainDiskIo();

        simulateProcessDeath();
        return owner;
    }

    /** 内存账户与初始化标记回到冷启动初值；磁盘数据（DB/prefs/快照/Alarm）不变。 */
    private void simulateProcessDeath() {
        App.resetUserDataStateForTest();
        AccountManager.resetForTest();
    }

    private TimerService newService() {
        return Robolectric.buildService(TimerService.class).create().get();
    }

    private void rewriteOwner(ActiveSessionStore.Checkpoint cp, String userId) {
        app.getSharedPreferences("ActiveSessionPrefs", Context.MODE_PRIVATE)
                .edit()
                .putString("user_id", userId)
                .commit();
        ActiveSessionStore.Checkpoint reloaded = ActiveSessionStore.load(app);
        assertNotNull(reloaded);
        assertEquals("rewrite must hit the real owner key", userId, reloaded.userId);
        assertEquals(cp.generation, reloaded.generation);
    }

    private Intent intent(String action) {
        Intent intent = new Intent(app, TimerService.class);
        intent.setAction(action);
        return intent;
    }

    private Intent alarmIntent(String action, int generation) {
        Intent intent = intent(action);
        intent.putExtra(TimerAlarmScheduler.EXTRA_GENERATION, generation);
        return intent;
    }

    private boolean scheduledAlarmsEmpty() {
        AlarmManager am = app.getSystemService(AlarmManager.class);
        return Shadows.shadowOf(am).getScheduledAlarms().isEmpty();
    }

    // ------------------------------------------------------------------ 同步工具

    /** 等待异步初始化完成并让排队命令在主线程排空。 */
    private void awaitAppDataReady() throws InterruptedException {
        app.initializeAfterConsent(null);
        long deadline = System.currentTimeMillis() + CALLBACK_TIMEOUT_MS;
        while (!app.isUserDataInitialized()) {
            if (System.currentTimeMillis() > deadline) {
                fail("Timed out waiting for app data initialisation");
            }
            drainDiskIo();
        }
        // 初始化成功回调再 post 一次排队回调，多 idle 几轮确保执行完毕
        for (int i = 0; i < 3; i++) {
            ShadowLooper.idleMainLooper();
        }
    }

    private void drainDiskIo() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AppExecutors.getInstance().diskIo(latch::countDown);
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        ShadowLooper.idleMainLooper();
    }

    private void ensureLoggedIn() throws InterruptedException {
        AccountManager accountManager = AccountManager.getInstance(app);
        if (accountManager.hasActiveSession()) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        accountManager.register("ColdStartTester", TEST_PASSWORD, TEST_PASSWORD, null, null,
                new AccountManager.RegisterCallback() {
                    @Override
                    public void onSuccess(User user) {
                        latch.countDown();
                    }

                    @Override
                    public void onError(String message) {
                        error.set(message);
                        latch.countDown();
                    }
                });
        long deadline = SystemClock.elapsedRealtime() + CALLBACK_TIMEOUT_MS;
        while (latch.getCount() > 0 && SystemClock.elapsedRealtime() < deadline) {
            ShadowLooper.idleMainLooper();
            latch.await(50, TimeUnit.MILLISECONDS);
        }
        if (latch.getCount() > 0) {
            fail("Timed out registering test user");
        }
        if (error.get() != null) {
            fail("Register failed: " + error.get());
        }
        assertTrue(accountManager.hasActiveSession());
    }

    private void warmPomodoroSettings() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AppExecutors.getInstance().diskIo(() -> {
            try {
                AppContainer.getInstance(app).getUserPomodoroSettingsRepository().getSettingsSync();
            } finally {
                latch.countDown();
            }
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS));
    }

    private void setStrictPomodoro(boolean enabled) {
        UserPomodoroSettingsRepository repo =
                AppContainer.getInstance(app).getUserPomodoroSettingsRepository();
        UserPomodoroSettings s = repo.getSettingsSync();
        s.strictPomodoro = enabled;
        repo.updateSettingsSync(s);
    }

    private PomodoroSession latestSession() {
        String userId = ownerId();
        android.database.Cursor c = AppDatabase.getDatabase(app).getOpenHelper()
                .getReadableDatabase()
                .query("SELECT id FROM pomodoro_sessions WHERE userId=? ORDER BY id DESC LIMIT 1",
                        new String[]{userId});
        assertTrue(c.moveToFirst());
        int id = c.getInt(0);
        c.close();
        return AppDatabase.getDatabase(app).pomodoroSessionDao().getSessionByIdSync(id);
    }

    private int countSessions() {
        String userId = ownerId();
        android.database.Cursor c = AppDatabase.getDatabase(app).getOpenHelper()
                .getReadableDatabase()
                .query("SELECT COUNT(*) FROM pomodoro_sessions WHERE userId=?",
                        new String[]{userId});
        assertTrue(c.moveToFirst());
        int count = c.getInt(0);
        c.close();
        return count;
    }

    /** 冷启动后内存账户可能尚为 null；统计查询按 prefs 中持久化的账户 ID。 */
    private String ownerId() {
        String id = AccountManager.getInstance(app).getCurrentUserId();
        if (id != null && !id.isEmpty()) {
            return id;
        }
        return app.getSharedPreferences("account_prefs", Context.MODE_PRIVATE)
                .getString("current_user_id", "");
    }
}
