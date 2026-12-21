package com.skyinit.pomodorotimer.service;

import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.AppDatabase;
import com.skyinit.pomodorotimer.TestApp;
import com.skyinit.pomodorotimer.AppContainer;
import com.skyinit.pomodorotimer.data.entity.PomodoroSession;
import com.skyinit.pomodorotimer.data.entity.User;
import com.skyinit.pomodorotimer.data.model.TimerUiState;
import com.skyinit.pomodorotimer.data.repository.AccountManager;
import com.skyinit.pomodorotimer.data.repository.ActiveSessionStore;
import com.skyinit.pomodorotimer.data.repository.FocusDndStore;
import com.skyinit.pomodorotimer.data.repository.SessionSettlementCoordinator;
import com.skyinit.pomodorotimer.data.repository.UserPomodoroSettingsRepository;
import com.skyinit.pomodorotimer.testutil.CommitUnconfirmedContext;
import com.skyinit.pomodorotimer.util.AppExecutors;

import org.robolectric.shadows.ShadowSystemClock;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = TestApp.class)
public class TimerServiceTest {

    private static final String TEST_PASSWORD = "Abcdef1";
    private static final long CALLBACK_TIMEOUT_MS = 10_000L;

    private Context context;
    private TimerService service;

    @Before
    public void setUp() throws InterruptedException {
        context = org.robolectric.RuntimeEnvironment.getApplication();
        ((App) context).initializeAfterConsentSyncForTest();
        ActiveSessionStore.clear(context);
        ensureLoggedIn();

        ServiceController<TimerService> controller = Robolectric.buildService(TimerService.class);
        service = controller.create().get();
    }

    /** ACTION_START 要求已登录会话，与正式产品路径一致。 */
    private void ensureLoggedIn() throws InterruptedException {
        AccountManager accountManager = AccountManager.getInstance(context);
        if (accountManager.hasActiveSession()) {
            return;
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        accountManager.register("TimerTester", TEST_PASSWORD, TEST_PASSWORD, null, null,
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

    private void waitForPomodoroSettingsCache() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AppExecutors.getInstance().diskIo(() -> {
            try {
                AppContainer.getInstance(context).getUserPomodoroSettingsRepository().getSettingsSync();
            } catch (Throwable throwable) {
                failure.set(throwable);
            } finally {
                latch.countDown();
            }
        }, throwable -> {
            failure.compareAndSet(null, throwable);
            latch.countDown();
        });
        assertTrue("Timed out waiting for pomodoro settings cache", latch.await(5, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw new AssertionError("Failed to warm pomodoro settings cache", failure.get());
        }
    }

    @Test
    public void start_pause_resume_studySession() {
        deliver(TimerService.ACTION_START);
        assertTrue(service.isRunning());
        assertFalse(service.isPaused());
        assertEquals(0, service.getSessionType());

        deliver(TimerService.ACTION_PAUSE);
        assertFalse(service.isRunning());
        assertTrue(service.isPaused());

        deliver(TimerService.ACTION_RESUME);
        assertTrue(service.isRunning());
        assertFalse(service.isPaused());
    }

    @Test
    public void sessionCompleteViaAlarm_afterStudyExpires() throws Exception {
        waitForPomodoroSettingsCache();
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 60_000L);
        service.onStartCommand(start, 0, 1);
        assertTrue(service.isRunning());
        assertEquals(0, service.getSessionType());

        ActiveSessionStore.clear(context);
        forceTimerExpired(service);

        Intent alarm = serviceIntent(TimerService.ACTION_SESSION_COMPLETE);
        alarm.putExtra(TimerAlarmScheduler.EXTRA_GENERATION, -1);
        service.onStartCommand(alarm, 0, 2);

        // Alarm 兜底完成学习后自动进入休息阶段
        assertTrue(service.isRunning());
        assertEquals(1, service.getSessionType());
        // 进休息后应留下 break active，并清掉 break_started 未读结果
        assertTrue(ActiveSessionStore.hasActiveSession(context));
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(context);
        assertTrue(cp != null && cp.running && cp.sessionType == 1);
        String leftover = ActiveSessionStore.peekLastResult(context);
        assertTrue(leftover == null || leftover.isEmpty());
    }

    @Test
    public void onDestroy_keepsCheckpointWhenRunning() throws Exception {
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 60_000L);
        service.onStartCommand(start, 0, 1);
        assertTrue(service.isRunning());
        assertTrue(ActiveSessionStore.hasActiveSession(context));

        service.onDestroy();
        assertTrue("Checkpoint must survive onDestroy", ActiveSessionStore.hasActiveSession(context));
    }

    /**
     * D1：Service 不删除他人快照（清理由用户可见的恢复流程负责），也不得恢复/结算它。
     * D1: the service neither deletes nor restores/settles a foreign snapshot.
     */
    @Test
    public void evaluateCheckpoint_foreignSnapshot_isKeptAndNotRestored() {
        ActiveSessionStore.save(
                context,
                "foreignUser",
                12345L,
                1,
                SystemClock.elapsedRealtime() + 60_000L,
                60_000L,
                true,
                false,
                0,
                12345L,
                0,
                0L,
                60_000L,
                0L,
                -1,
                -1,
                "",
                "学习",
                "",
                "",
                false,
                false
        );
        assertTrue(ActiveSessionStore.hasActiveSession(context));

        deliver(TimerService.ACTION_EVALUATE_CHECKPOINT);

        assertFalse(service.isRunning());
        assertFalse(service.isPaused());
        ActiveSessionStore.Checkpoint kept = ActiveSessionStore.load(context);
        assertTrue("foreign snapshot must be kept", kept != null);
        assertEquals("foreignUser", kept.userId);
    }

    @Test
    public void pauseWithReason_respectsMaxPauseCount() throws Exception {
        waitForPomodoroSettingsCache();
        int max = AppContainer.getInstance(context).getTimerSettingsRepository().getMaxPauseCount();

        deliver(TimerService.ACTION_START);
        assertTrue(service.isRunning());

        for (int i = 0; i < max; i++) {
            Intent pause = serviceIntent(TimerService.ACTION_PAUSE_WITH_REASON);
            pause.putExtra(TimerService.EXTRA_PAUSE_REASON, "reason-" + i);
            service.onStartCommand(pause, 0, i + 2);
            assertTrue("pause #" + (i + 1) + " should succeed", service.isPaused());
            assertEquals(i + 1, service.getPauseCount());
            assertTrue(service.isCurrentPauseReasonSettled());
            deliver(TimerService.ACTION_RESUME);
            assertTrue(service.isRunning());
        }

        assertFalse(service.canPause());
        assertEquals(0, service.getRemainingPauseCount());

        Intent blocked = serviceIntent(TimerService.ACTION_PAUSE_WITH_REASON);
        blocked.putExtra(TimerService.EXTRA_PAUSE_REASON, "blocked");
        service.onStartCommand(blocked, 0, 100);
        assertTrue("over-limit pause must be rejected", service.isRunning());
        assertFalse(service.isPaused());
        assertEquals(max, service.getPauseCount());
    }

    @Test
    public void pauseFirst_thenAnnotate_doesNotDoubleCount() throws Exception {
        waitForPomodoroSettingsCache();
        deliver(TimerService.ACTION_START);
        long timeBefore = service.getTimeLeft();

        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isPaused());
        assertEquals(1, service.getPauseCount());
        assertFalse(service.isCurrentPauseReasonSettled());
        assertEquals(timeBefore, service.getTimeLeft());

        Intent annotate = serviceIntent(TimerService.ACTION_SET_PAUSE_REASON);
        annotate.putExtra(TimerService.EXTRA_PAUSE_REASON, "被打断");
        service.onStartCommand(annotate, 0, 2);
        assertTrue(service.isPaused());
        assertEquals(1, service.getPauseCount());
        assertTrue(service.isCurrentPauseReasonSettled());

        // second annotate overwrites, still count=1
        Intent annotate2 = serviceIntent(TimerService.ACTION_SET_PAUSE_REASON);
        annotate2.putExtra(TimerService.EXTRA_PAUSE_REASON, "临时有事");
        service.onStartCommand(annotate2, 0, 3);
        assertEquals(1, service.getPauseCount());
        assertTrue(service.isPaused());
    }

    @Test
    public void resumeWithQuickReason_settlesAndResumes() throws Exception {
        waitForPomodoroSettingsCache();
        deliver(TimerService.ACTION_START);
        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isPaused());
        assertFalse(service.isCurrentPauseReasonSettled());

        deliver(TimerService.ACTION_RESUME_WITH_QUICK_REASON);
        assertTrue(service.isRunning());
        assertFalse(service.isPaused());
        assertEquals(1, service.getPauseCount());
    }

    @Test
    public void pauseWithReason_whenAlreadyPaused_onlyAnnotates() throws Exception {
        waitForPomodoroSettingsCache();
        deliver(TimerService.ACTION_START);
        deliver(TimerService.ACTION_PAUSE);
        assertEquals(1, service.getPauseCount());

        Intent withReason = serviceIntent(TimerService.ACTION_PAUSE_WITH_REASON);
        withReason.putExtra(TimerService.EXTRA_PAUSE_REASON, "其他");
        service.onStartCommand(withReason, 0, 3);
        assertTrue(service.isPaused());
        assertEquals(1, service.getPauseCount());
        assertTrue(service.isCurrentPauseReasonSettled());
    }

    @Test
    public void pause_publishesTimeoutRemainingAndFreezesStudyTime() throws Exception {
        waitForPomodoroSettingsCache();
        deliver(TimerService.ACTION_START);
        long studyLeft = service.getTimeLeft();

        deliver(TimerService.ACTION_PAUSE);
        ShadowLooper.idleMainLooper();

        assertTrue(service.isPaused());
        assertEquals(studyLeft, service.getTimeLeft());
        assertFalse(service.isCurrentPauseReasonSettled());
        assertEquals(1, service.getPauseCount());

        TimerUiState state = AppContainer.getInstance(context).getTimerStateRepository().getCurrentState();
        assertTrue(state != null && state.paused);
        assertFalse(state.pauseReasonSettled);
        assertEquals(1, state.pauseCount);
        // 失败倒计时应接近 5 分钟（允许少量调度误差）
        assertTrue("pauseTimeoutRemainingMs=" + state.pauseTimeoutRemainingMs,
                state.pauseTimeoutRemainingMs > 4L * 60L * 1000L);
        assertTrue(state.pauseTimeoutRemainingMs <= 5L * 60L * 1000L);
    }

    @Test
    public void notificationPause_respectsMaxPauseCount() throws Exception {
        waitForPomodoroSettingsCache();
        int max = AppContainer.getInstance(context).getTimerSettingsRepository().getMaxPauseCount();

        deliver(TimerService.ACTION_START);
        for (int i = 0; i < max; i++) {
            deliver(TimerService.ACTION_PAUSE);
            assertTrue(service.isPaused());
            deliver(TimerService.ACTION_RESUME);
        }

        assertFalse(service.canPause());
        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isRunning());
        assertEquals(max, service.getPauseCount());
    }

    @Test
    public void actionStart_whilePaused_doesNotResetPauseCount() throws Exception {
        waitForPomodoroSettingsCache();

        deliver(TimerService.ACTION_START);
        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isPaused());
        assertEquals(1, service.getPauseCount());
        long timeLeftBefore = service.getTimeLeft();

        deliver(TimerService.ACTION_START);

        assertTrue("should remain paused", service.isPaused());
        assertEquals(1, service.getPauseCount());
        assertEquals(timeLeftBefore, service.getTimeLeft());
    }

    @Test
    public void reset_stopsRunningStudySession() {
        deliver(TimerService.ACTION_START);
        assertTrue(service.isRunning());

        deliver(TimerService.ACTION_RESET);
        assertFalse(service.isRunning());
        assertFalse(service.isPaused());
        assertEquals(0, service.getSessionType());
    }

    @Test
    public void dnd_pauseRestores_resumeReenables_breakDoesNotOwn() throws Exception {
        waitForPomodoroSettingsCache();
        enableDndPreference(true);
        grantDndPolicyAccess(NotificationManager.INTERRUPTION_FILTER_ALL);

        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 60_000L);
        service.onStartCommand(start, 0, 1);
        assertTrue(service.isRunning());
        assertTrue(FocusDndStore.isOwned(context));
        assertEquals(NotificationManager.INTERRUPTION_FILTER_NONE,
                nm().getCurrentInterruptionFilter());

        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isPaused());
        assertFalse(FocusDndStore.isOwned(context));
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL,
                nm().getCurrentInterruptionFilter());

        deliver(TimerService.ACTION_RESUME);
        assertTrue(service.isRunning());
        assertTrue(FocusDndStore.isOwned(context));
        assertEquals(NotificationManager.INTERRUPTION_FILTER_NONE,
                nm().getCurrentInterruptionFilter());

        ActiveSessionStore.clear(context);
        forceTimerExpired(service);
        Intent alarm = serviceIntent(TimerService.ACTION_SESSION_COMPLETE);
        alarm.putExtra(TimerAlarmScheduler.EXTRA_GENERATION, -1);
        service.onStartCommand(alarm, 0, 2);

        assertTrue(service.isRunning());
        assertEquals(1, service.getSessionType());
        assertFalse("break must not keep DND ownership", FocusDndStore.isOwned(context));
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL,
                nm().getCurrentInterruptionFilter());
    }

    @Test
    public void dnd_resumeAfterPreferenceOff_doesNotReenable() throws Exception {
        waitForPomodoroSettingsCache();
        enableDndPreference(true);
        grantDndPolicyAccess(NotificationManager.INTERRUPTION_FILTER_ALL);

        deliver(TimerService.ACTION_START);
        assertTrue(FocusDndStore.isOwned(context));

        deliver(TimerService.ACTION_PAUSE);
        assertFalse(FocusDndStore.isOwned(context));

        enableDndPreference(false);
        deliver(TimerService.ACTION_RESUME);
        assertTrue(service.isRunning());
        assertFalse(FocusDndStore.isOwned(context));
        assertEquals(NotificationManager.INTERRUPTION_FILTER_ALL,
                nm().getCurrentInterruptionFilter());
    }

    @Test
    public void dnd_restorePausedCheckpoint_releasesOrphanOwnership() throws Exception {
        waitForPomodoroSettingsCache();
        enableDndPreference(true);
        grantDndPolicyAccess(NotificationManager.INTERRUPTION_FILTER_PRIORITY);

        // 模拟旧版暂停未 restore：磁盘仍 owned，系统仍为 NONE，checkpoint 为 paused
        FocusDndStore.saveOwnership(
                context,
                NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                NotificationManager.INTERRUPTION_FILTER_NONE);
        nm().setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE);

        String userId = AccountManager.getInstance(context).getCurrentUserId();
        long now = SystemClock.elapsedRealtime();
        ActiveSessionStore.save(
                context,
                userId,
                9_001L,
                1,
                now + 60_000L,
                45_000L,
                false,
                true,
                0,
                System.currentTimeMillis(),
                1,
                now - 1_000L,
                60_000L,
                0L,
                -1,
                -1,
                "",
                "学习",
                "",
                "",
                false,
                false
        );

        ServiceController<TimerService> controller = Robolectric.buildService(TimerService.class);
        TimerService restored = controller.create().get();
        restored.onStartCommand(serviceIntent(TimerService.ACTION_EVALUATE_CHECKPOINT), 0, 1);
        ShadowLooper.idleMainLooper();

        assertTrue(restored.isPaused());
        assertFalse(FocusDndStore.isOwned(context));
        assertEquals(NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                nm().getCurrentInterruptionFilter());
    }

    @Test
    public void completeAfterPause_recordsActiveDurationNotWallSpan() throws Exception {
        waitForPomodoroSettingsCache();
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 60_000L);
        service.onStartCommand(start, 0, 1);
        assertTrue(service.isRunning());
        long planned = 60_000L;

        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isPaused());
        ShadowSystemClock.advanceBy(30, TimeUnit.SECONDS);

        deliver(TimerService.ACTION_RESUME_WITH_QUICK_REASON);
        assertTrue(service.isRunning());

        forceTimerExpired(service);
        Field left = TimerService.class.getDeclaredField("timeLeftInMillis");
        left.setAccessible(true);
        left.setLong(service, 0L);
        deliver(TimerService.ACTION_SESSION_COMPLETE);
        ShadowLooper.idleMainLooper();
        drainDiskIo();

        PomodoroSession session = latestSessionForActiveUser();
        assertTrue(session.completed);
        assertEquals(planned, session.plannedDurationMs);
        assertEquals(planned, session.duration);
        // ShadowSystemClock 主要推进 elapsedRealtime；暂停累计应反映暂停段
        assertTrue("pausedDurationMs=" + session.pausedDurationMs,
                session.pausedDurationMs >= 25_000L);
        assertTrue(session.endTime >= session.startTime);
    }

    @Test
    public void pauseTimeout_recordsActiveFocusExcludingPause() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(false);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 180_000L);
        service.onStartCommand(start, 0, 1);
        assertTrue(service.isRunning());

        // 先消耗约 90s 专注（≥60s 门槛，超时才会落库）
        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();

        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isPaused());
        long remainingAtPause = service.getTimeLeft();
        assertTrue(remainingAtPause > 0L && remainingAtPause < 180_000L);

        // 暂停超时（5 分钟）
        ShadowSystemClock.advanceBy(5, TimeUnit.MINUTES);
        deliver(TimerService.ACTION_PAUSE_TIMEOUT);
        ShadowLooper.idleMainLooper();
        drainDiskIo();

        PomodoroSession session = latestSessionForActiveUser();
        assertFalse(session.completed);
        assertTrue(session.earlyEnd);
        assertTrue(session.countedInFocusDuration);
        long expectedActive = 180_000L - remainingAtPause;
        assertEquals(expectedActive, session.duration);
        assertTrue(session.pausedDurationMs >= 4L * 60L * 1000L);
        assertEquals(180_000L, session.plannedDurationMs);
    }

    @Test
    public void pauseTimeout_under60s_doesNotRecord() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(false);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 120_000L);
        service.onStartCommand(start, 0, 1);
        ShadowSystemClock.advanceBy(20, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
        deliver(TimerService.ACTION_PAUSE);
        int before = countSessionsForActiveUser();
        ShadowSystemClock.advanceBy(5, TimeUnit.MINUTES);
        deliver(TimerService.ACTION_PAUSE_TIMEOUT);
        ShadowLooper.idleMainLooper();
        drainDiskIo();
        assertEquals(before, countSessionsForActiveUser());
        assertEquals(ActiveSessionStore.RESULT_DISCARDED_SHORT,
                ActiveSessionStore.peekLastResult(context));
    }

    @Test
    public void forceFail_doesNotRecordSession() throws Exception {
        waitForPomodoroSettingsCache();
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 60_000L);
        service.onStartCommand(start, 0, 1);
        int before = countSessionsForActiveUser();
        deliver(TimerService.ACTION_FORCE_FAIL);
        ShadowLooper.idleMainLooper();
        drainDiskIo();
        assertEquals(before, countSessionsForActiveUser());
    }

    @Test
    public void reset_afterEligibleFocus_savesEarlyEnd_notCompleted() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(false);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 10 * 60_000L);
        service.onStartCommand(start, 0, 1);
        assertTrue(service.isRunning());

        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
        assertTrue(service.getActiveFocusDurationMs() >= 60_000L);

        int before = countSessionsForActiveUser();
        deliver(TimerService.ACTION_RESET);
        ShadowLooper.idleMainLooper();
        drainDiskIo();

        assertEquals(before + 1, countSessionsForActiveUser());
        PomodoroSession session = latestSessionForActiveUser();
        assertFalse(session.completed);
        assertTrue(session.earlyEnd);
        assertTrue(session.countedInFocusDuration);
        assertTrue(session.duration >= 60_000L);
        assertNoUnreadResult();
    }

    /**
     * 用户主动重置不留未读结算（用户结束/重置与未读结算通知解耦，结果码由 UI 层本地计算）。
     * A user reset leaves no unread result (decoupled; the UI computes it locally).
     */
    private void assertNoUnreadResult() {
        String result = ActiveSessionStore.peekLastResult(context);
        assertTrue("unexpected unread result: " + result, result == null || result.isEmpty());
    }

    @Test
    public void reset_under60s_doesNotRecord() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(false);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 10 * 60_000L);
        service.onStartCommand(start, 0, 1);

        ShadowSystemClock.advanceBy(30, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
        int before = countSessionsForActiveUser();
        deliver(TimerService.ACTION_RESET);
        ShadowLooper.idleMainLooper();
        drainDiskIo();
        assertEquals(before, countSessionsForActiveUser());
        assertNoUnreadResult();
    }

    @Test
    public void reset_strict_doesNotRecordEvenIfEligible() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(true);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 10 * 60_000L);
        service.onStartCommand(start, 0, 1);
        ShadowSystemClock.advanceBy(2, TimeUnit.MINUTES);
        ShadowLooper.idleMainLooper();
        int before = countSessionsForActiveUser();
        deliver(TimerService.ACTION_RESET);
        ShadowLooper.idleMainLooper();
        drainDiskIo();
        assertEquals(before, countSessionsForActiveUser());
        assertNoUnreadResult();
    }

    @Test
    public void accountSwitch_doesNotRecord() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(false);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 10 * 60_000L);
        service.onStartCommand(start, 0, 1);
        ShadowSystemClock.advanceBy(2, TimeUnit.MINUTES);
        ShadowLooper.idleMainLooper();
        int before = countSessionsForActiveUser();
        deliver(TimerService.ACTION_ACCOUNT_SWITCH_RESET);
        ShadowLooper.idleMainLooper();
        drainDiskIo();
        assertEquals(before, countSessionsForActiveUser());
    }

    /**
     * 交接 commit 未确认（真实语义：内存已改、返回 false）时，当前进程仍看到旧学习快照、看不到待写记录
     * 和"已进入休息"结果，不进入休息、不写记录；恢复正常后由 tick 自动重试，只结算一次并进入休息。
     * An unconfirmed handoff (memory applied, commit false) leaves the old study checkpoint visible,
     * exposes neither the pending record nor the BREAK_STARTED result, starts no break and writes
     * nothing; once storage recovers the tick retries and settles exactly once.
     */
    @Test
    public void handoffCommitFails_keepsStudySnapshot_noBreak_thenRetrySettlesOnce() throws Exception {
        waitForPomodoroSettingsCache();
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 60_000L);
        service.onStartCommand(start, 0, 1);
        int before = countSessionsForActiveUser();

        CommitUnconfirmedContext unconfirmed = new CommitUnconfirmedContext(context);
        SessionSettlementCoordinator real = swapCoordinator(new SessionSettlementCoordinator(
                unconfirmed, AppContainer.getInstance(context).getSessionSettlementRepository()));
        forceTimerExpired(service);
        Intent alarm = serviceIntent(TimerService.ACTION_SESSION_COMPLETE);
        alarm.putExtra(TimerAlarmScheduler.EXTRA_GENERATION, -1);
        service.onStartCommand(alarm, 0, 2);
        drainDiskIo();

        assertTrue("handoff went through the double", unconfirmed.unconfirmedCommitCount() > 0);
        assertEquals("must not enter break", 0, service.getSessionType());
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(context);
        assertTrue("old study snapshot must remain", cp != null && cp.sessionType == 0);
        assertTrue(ActiveSessionStore.loadPendingSettlements(context).isEmpty());
        assertNoUnreadResult();
        assertEquals(before, countSessionsForActiveUser());

        swapCoordinator(real);
        ShadowSystemClock.advanceBy(6, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
        drainDiskIo();

        assertTrue(service.isRunning());
        assertEquals("break started after successful retry", 1, service.getSessionType());
        assertEquals(before + 1, countSessionsForActiveUser());
        assertTrue(latestSessionForActiveUser().completed);
        assertTrue("pending cleared after DB write",
                ActiveSessionStore.loadPendingSettlements(context).isEmpty());
    }

    /**
     * 用户结束时交接未确认：放弃本次重置、会话继续，且不得残留"提前结束"待写记录——否则它可能随之后
     * 任意一次成功写盘落盘，进程死后被补写，导致这轮之后的真实结果被判为已结算。
     * Unconfirmed handoff on user stop: the reset is aborted and NO early-end pending record may
     * linger (it could be flushed by a later write and replayed after death, shadowing the real
     * outcome of this round).
     */
    @Test
    public void resetHandoffUnconfirmed_sessionContinues_noPhantomPending() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(false);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 10 * 60_000L);
        service.onStartCommand(start, 0, 1);
        ShadowSystemClock.advanceBy(90, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
        int before = countSessionsForActiveUser();

        SessionSettlementCoordinator real = swapCoordinator(new SessionSettlementCoordinator(
                new CommitUnconfirmedContext(context),
                AppContainer.getInstance(context).getSessionSettlementRepository()));
        deliver(TimerService.ACTION_RESET);
        ShadowLooper.idleMainLooper();
        drainDiskIo();

        assertTrue("reset aborted, session continues", service.isRunning());
        assertTrue(ActiveSessionStore.hasActiveSession(context));
        assertTrue("no phantom pending record", ActiveSessionStore.loadPendingSettlements(context).isEmpty());
        assertNoUnreadResult();
        assertEquals(before, countSessionsForActiveUser());

        swapCoordinator(real);
        deliver(TimerService.ACTION_RESET);
        ShadowLooper.idleMainLooper();
        drainDiskIo();
        assertFalse(service.isRunning());
        assertEquals(before + 1, countSessionsForActiveUser());
        assertTrue(latestSessionForActiveUser().earlyEnd);
    }

    /**
     * 暂停超时交接未确认：保持暂停、快照仍在、不出现未读结果（否则界面会先弹一次，重试成功再弹一次）；
     * 重试成功后结果只写入一次。
     * Unconfirmed handoff on pause timeout: stay paused, keep the checkpoint, expose no result
     * (otherwise the UI would show it once now and again after the retry); the retry writes it once.
     */
    @Test
    public void pauseTimeoutHandoffUnconfirmed_staysPaused_noResult_thenRetryOnce() throws Exception {
        waitForPomodoroSettingsCache();
        setStrictPomodoro(false);
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 120_000L);
        service.onStartCommand(start, 0, 1);
        ShadowSystemClock.advanceBy(20, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
        deliver(TimerService.ACTION_PAUSE);
        assertTrue(service.isPaused());

        SessionSettlementCoordinator real = swapCoordinator(new SessionSettlementCoordinator(
                new CommitUnconfirmedContext(context),
                AppContainer.getInstance(context).getSessionSettlementRepository()));
        ShadowSystemClock.advanceBy(5, TimeUnit.MINUTES);
        deliver(TimerService.ACTION_PAUSE_TIMEOUT);
        ShadowLooper.idleMainLooper();

        assertTrue("still paused after unconfirmed handoff", service.isPaused());
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(context);
        assertTrue("paused checkpoint must remain", cp != null && cp.paused);
        assertNoUnreadResult();

        swapCoordinator(real);
        ShadowSystemClock.advanceBy(6, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
        drainDiskIo();

        assertFalse(service.isPaused());
        assertFalse(ActiveSessionStore.hasActiveSession(context));
        assertEquals(ActiveSessionStore.RESULT_DISCARDED_SHORT, ActiveSessionStore.peekLastResult(context));
    }

    /** 结算写库成功后待写记录被删除；Service 销毁不影响 diskIo 上的写入。 */
    @Test
    public void completion_writesThroughPending_andClearsIt_evenIfServiceDestroyed() throws Exception {
        waitForPomodoroSettingsCache();
        Intent start = serviceIntent(TimerService.ACTION_START);
        start.putExtra(TimerService.EXTRA_STUDY_DURATION_MS, 60_000L);
        service.onStartCommand(start, 0, 1);
        int before = countSessionsForActiveUser();

        forceTimerExpired(service);
        Intent alarm = serviceIntent(TimerService.ACTION_SESSION_COMPLETE);
        alarm.putExtra(TimerAlarmScheduler.EXTRA_GENERATION, -1);
        service.onStartCommand(alarm, 0, 2);
        service.onDestroy(); // 写库任务已投递到 diskIo，与 Service 生命周期无关
        drainDiskIo();

        assertEquals(before + 1, countSessionsForActiveUser());
        assertTrue(ActiveSessionStore.loadPendingSettlements(context).isEmpty());
    }

    private SessionSettlementCoordinator swapCoordinator(SessionSettlementCoordinator replacement)
            throws Exception {
        Field field = TimerService.class.getDeclaredField("settlementCoordinator");
        field.setAccessible(true);
        SessionSettlementCoordinator previous = (SessionSettlementCoordinator) field.get(service);
        field.set(service, replacement);
        return previous;
    }

    private void setStrictPomodoro(boolean enabled) {
        UserPomodoroSettingsRepository repo =
                AppContainer.getInstance(context).getUserPomodoroSettingsRepository();
        com.skyinit.pomodorotimer.data.entity.UserPomodoroSettings s = repo.getSettingsSync();
        s.strictPomodoro = enabled;
        repo.updateSettingsSync(s);
    }

    private void drainDiskIo() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AppExecutors.getInstance().diskIo(latch::countDown);
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        ShadowLooper.idleMainLooper();
    }

    private PomodoroSession latestSessionForActiveUser() {
        String userId = AccountManager.getInstance(context).getCurrentUserId();
        android.database.Cursor c = AppDatabase.getDatabase(context).getOpenHelper()
                .getReadableDatabase()
                .query("SELECT id FROM pomodoro_sessions WHERE userId=? ORDER BY id DESC LIMIT 1",
                        new String[]{userId});
        assertTrue(c.moveToFirst());
        int id = c.getInt(0);
        c.close();
        return AppDatabase.getDatabase(context).pomodoroSessionDao().getSessionByIdSync(id);
    }

    private int countSessionsForActiveUser() {
        String userId = AccountManager.getInstance(context).getCurrentUserId();
        android.database.Cursor c = AppDatabase.getDatabase(context).getOpenHelper()
                .getReadableDatabase()
                .query("SELECT COUNT(*) FROM pomodoro_sessions WHERE userId=?",
                        new String[]{userId});
        assertTrue(c.moveToFirst());
        int count = c.getInt(0);
        c.close();
        return count;
    }

    private void enableDndPreference(boolean enabled) {
        AppContainer.getInstance(context).getTimerSettingsRepository()
                .setDndDuringFocusEnabled(enabled);
    }

    private void grantDndPolicyAccess(int initialFilter) {
        NotificationManager manager = nm();
        Shadows.shadowOf(manager).setNotificationPolicyAccessGranted(true);
        manager.setInterruptionFilter(initialFilter);
        FocusDndStore.clear(context);
    }

    private NotificationManager nm() {
        return context.getSystemService(NotificationManager.class);
    }

    /** 将内存中的计时终点设为已过期，用于 Alarm 兜底路径测试。 */
    private void forceTimerExpired(TimerService service) throws Exception {
        Field endField = TimerService.class.getDeclaredField("timerEndElapsedRealtime");
        endField.setAccessible(true);
        endField.setLong(service, SystemClock.elapsedRealtime() - 1L);
    }

    private void deliver(String action) {
        service.onStartCommand(serviceIntent(action), 0, 1);
    }

    private Intent serviceIntent(String action) {
        Intent intent = new Intent(context, TimerService.class);
        intent.setAction(action);
        return intent;
    }
}
