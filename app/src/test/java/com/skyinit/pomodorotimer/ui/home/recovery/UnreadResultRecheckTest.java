package com.skyinit.pomodorotimer.ui.home.recovery;

import android.app.Application;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.TestApp;
import com.skyinit.pomodorotimer.data.entity.User;
import com.skyinit.pomodorotimer.data.repository.AccountManager;
import com.skyinit.pomodorotimer.data.repository.ActiveSessionStore;
import com.skyinit.pomodorotimer.domain.timer.RecoveryDecision;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 未读结果"只展示一次"：可见时检查、展示即消费、不重复（重复弹窗修复）。
 * Unread results are shown exactly once: checked while visible, consumed when shown.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = TestApp.class)
public class UnreadResultRecheckTest {

    private Application app;
    private AccountManager accountManager;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        accountManager = AccountManager.getInstance(app);
    }

    // ------------------------------------------------------------------ ViewModel

    @Test
    public void recheck_showsOnce_consumes_andNeverRepeats() throws InterruptedException {
        register("Recheck");
        writeResult(ActiveSessionStore.RESULT_DISCARDED_SHORT, 42L);

        SessionRecoveryViewModel vm = passiveVm();
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);

        SessionRecoveryUiState s = vm.getUiState().getValue();
        assertEquals(SessionRecoveryUiState.Phase.RESULT, s.phase);
        assertEquals(RecoveryDecision.ResultKind.DISCARDED_SHORT, s.resultKind);
        assertEquals(42L, s.sessionId);
        assertEquals(SessionRecoveryEffect.SHOW_RESULT_DIALOG, vm.getEffect().getValue());
        assertEquals("consumed when shown", "", ActiveSessionStore.peekLastResult(app));

        vm.consumeEffect();
        vm.dispatch(SessionRecoveryIntent.DISMISS);
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);
        assertEquals(SessionRecoveryUiState.Phase.IDLE, vm.getUiState().getValue().phase);
        assertNull(vm.getEffect().getValue());

        // 模拟之后重新进入主界面：启动评估也不会再弹。Re-entering the main screen: no repeat.
        SessionRecoveryViewModel later = newVm();
        later.dispatch(SessionRecoveryIntent.EVALUATE_STARTUP);
        assertEquals(SessionRecoveryUiState.Phase.IDLE, later.getUiState().getValue().phase);
    }

    @Test
    public void recheck_whileResultDialogShowing_keepsNewResultForLater() throws InterruptedException {
        register("Busy");
        writeResult(ActiveSessionStore.RESULT_FAILED_TIMEOUT, 1L);
        SessionRecoveryViewModel vm = passiveVm();
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);
        vm.consumeEffect();

        writeResult(ActiveSessionStore.RESULT_DISCARDED_SHORT, 2L);
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);
        assertEquals(RecoveryDecision.ResultKind.FAILED_TIMEOUT, vm.getUiState().getValue().resultKind);
        assertEquals("not consumed while busy",
                ActiveSessionStore.RESULT_DISCARDED_SHORT, ActiveSessionStore.peekLastResult(app));

        vm.dispatch(SessionRecoveryIntent.DISMISS);
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);
        assertEquals(RecoveryDecision.ResultKind.DISCARDED_SHORT, vm.getUiState().getValue().resultKind);
    }

    @Test
    public void recheck_withActiveSnapshot_doesNothing() throws InterruptedException {
        String user = register("Active");
        ActiveSessionStore.save(app, user, 1_000L, 1, 0L, 60_000L, true, false, 0, 1_000L,
                0, 0L, 60_000L, 0L, -1, -1, "", "学习", "", "", false, false);
        // save 会清除结果；手动补写模拟交接过渡态。save clears the result; re-add for the transition.
        app.getSharedPreferences("ActiveSessionPrefs", 0).edit()
                .putString("last_result", ActiveSessionStore.RESULT_BREAK_STARTED).commit();

        SessionRecoveryViewModel vm = passiveVm();
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);
        assertEquals(SessionRecoveryUiState.Phase.IDLE, vm.getUiState().getValue().phase);
        assertEquals(ActiveSessionStore.RESULT_BREAK_STARTED, ActiveSessionStore.peekLastResult(app));
    }

    @Test
    public void recheck_beforeStartupEvaluation_isIgnored() throws InterruptedException {
        register("Early");
        writeResult(ActiveSessionStore.RESULT_COMPLETED, 3L);
        SessionRecoveryViewModel vm = newVm(); // 启动评估尚未进行。Startup not evaluated yet.
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);
        assertEquals(SessionRecoveryUiState.Phase.IDLE, vm.getUiState().getValue().phase);
        assertEquals(ActiveSessionStore.RESULT_COMPLETED, ActiveSessionStore.peekLastResult(app));
    }

    @Test
    public void recheck_guest_consumesSilently() {
        writeResult(ActiveSessionStore.RESULT_FAILED_TIMEOUT, 4L);
        SessionRecoveryViewModel vm = passiveVm();
        vm.dispatch(SessionRecoveryIntent.RECHECK_UNREAD);
        assertEquals(SessionRecoveryUiState.Phase.IDLE, vm.getUiState().getValue().phase);
        assertNull(vm.getEffect().getValue());
        assertEquals("", ActiveSessionStore.peekLastResult(app));
    }

    // ------------------------------------------------------------------ Watcher

    @Test
    public void watcher_checksOnlyWhileResumed_andCoalescesTransitions() {
        AtomicInteger checks = new AtomicInteger();
        TestOwner owner = new TestOwner();
        owner.registry.addObserver(new UnreadResultWatcher(app, checks::incrementAndGet));

        owner.registry.setCurrentState(Lifecycle.State.STARTED);
        ShadowLooper.idleMainLooper();
        assertEquals("not resumed yet", 0, checks.get());

        owner.registry.setCurrentState(Lifecycle.State.RESUMED);
        ShadowLooper.idleMainLooper();
        assertEquals("check on resume", 1, checks.get());

        writeResult(ActiveSessionStore.RESULT_FAILED_TIMEOUT, 5L);
        ShadowLooper.idleMainLooper();
        assertEquals("check on result change", 2, checks.get());

        // 同一任务内"写结果 → 清除"（如进入休息）合并为一次检查。Same-task write+clear: one check.
        writeResult(ActiveSessionStore.RESULT_BREAK_STARTED, 6L);
        ActiveSessionStore.consumeLastResult(app);
        ShadowLooper.idleMainLooper();
        assertEquals(3, checks.get());

        owner.registry.setCurrentState(Lifecycle.State.STARTED); // onPause
        writeResult(ActiveSessionStore.RESULT_FAILED_TIMEOUT, 7L);
        ShadowLooper.idleMainLooper();
        assertEquals("no checks after pause", 3, checks.get());

        owner.registry.setCurrentState(Lifecycle.State.DESTROYED);
        writeResult(ActiveSessionStore.RESULT_COMPLETED, 8L);
        ShadowLooper.idleMainLooper();
        assertEquals(3, checks.get());
    }

    // ------------------------------------------------------------------ helpers

    private SessionRecoveryViewModel newVm() {
        return new SessionRecoveryViewModel(app,
                ((App) app).getContainer().getTimerStateRepository(), accountManager);
    }

    private SessionRecoveryViewModel passiveVm() {
        SessionRecoveryViewModel vm = newVm();
        vm.markStartupHandledElsewhere();
        return vm;
    }

    private void writeResult(String code, long sessionId) {
        assertTrue(ActiveSessionStore.markSettledResult(app, sessionId, code));
    }

    private String register(String nickname) throws InterruptedException {
        AtomicReference<User> result = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        accountManager.register(nickname, "Abcdef1", "Abcdef1", null, null,
                new AccountManager.RegisterCallback() {
                    @Override
                    public void onSuccess(User user) {
                        result.set(user);
                        latch.countDown();
                    }

                    @Override
                    public void onError(String message) {
                        error.set(message);
                        latch.countDown();
                    }
                });
        long deadline = System.currentTimeMillis() + 10_000L;
        while (latch.getCount() > 0 && System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(20L);
        }
        ShadowLooper.idleMainLooper();
        if (latch.getCount() > 0 || error.get() != null) {
            fail("Register failed: " + error.get());
        }
        return result.get().userId;
    }

    private static final class TestOwner implements LifecycleOwner {
        final LifecycleRegistry registry = new LifecycleRegistry(this);

        @NonNull
        @Override
        public Lifecycle getLifecycle() {
            return registry;
        }
    }
}
