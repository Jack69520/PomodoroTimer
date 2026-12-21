package com.skyinit.pomodorotimer.ui.home.recovery;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.Observer;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.AppContainer;
import com.skyinit.pomodorotimer.data.model.TimerUiState;
import com.skyinit.pomodorotimer.data.repository.AccountManager;
import com.skyinit.pomodorotimer.data.repository.ActiveSessionStore;
import com.skyinit.pomodorotimer.data.repository.TimerStateRepository;
import com.skyinit.pomodorotimer.domain.timer.RecoveryDecision;
import com.skyinit.pomodorotimer.domain.timer.RecoveryResultCodes;
import com.skyinit.pomodorotimer.domain.timer.SessionRecoveryPolicy;
import com.skyinit.pomodorotimer.domain.timer.TimerSessionPolicy;
import com.skyinit.pomodorotimer.service.TimerService;
import com.skyinit.pomodorotimer.service.TimerServiceLauncher;

/**
 * 启动时会话检测与恢复（MVI）。
 * <p>
 * 未到期：等 Service 真正进入活跃态后再强制打开计时页；已到期：展示结果弹窗。
 */
public class SessionRecoveryViewModel extends AndroidViewModel {

    private static final long RESTORE_TIMEOUT_MS = 3_000L;
    private static final long SETTLE_POLL_INTERVAL_MS = 200L;
    private static final int SETTLE_POLL_MAX = 15;

    private final MutableLiveData<SessionRecoveryUiState> uiState =
            new MutableLiveData<>(SessionRecoveryUiState.idle());
    private final MutableLiveData<SessionRecoveryEffect> effect = new MutableLiveData<>();

    private final TimerStateRepository timerStateRepository;
    private final AccountManager accountManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean terminalReached;
    private boolean evaluationInFlight;
    private boolean awaitingService;
    private boolean hasForcedOpened;
    private boolean controllerBound;
    private long forcedOpenSessionId;
    private int settleRetryCount;
    @Nullable
    private Observer<TimerUiState> restoreObserver;
    @Nullable
    private Runnable restoreTimeoutRunnable;
    @Nullable
    private Runnable settlePollRunnable;

    public SessionRecoveryViewModel(@NonNull Application application) {
        super(application);
        AppContainer container = ((App) application).getContainer();
        this.timerStateRepository = container.getTimerStateRepository();
        this.accountManager = AccountManager.getInstance(application);
    }

    public SessionRecoveryViewModel(@NonNull Application application,
                                    @NonNull TimerStateRepository timerStateRepository,
                                    @NonNull AccountManager accountManager) {
        super(application);
        this.timerStateRepository = timerStateRepository;
        this.accountManager = accountManager;
    }

    public LiveData<SessionRecoveryUiState> getUiState() {
        return uiState;
    }

    public LiveData<SessionRecoveryEffect> getEffect() {
        return effect;
    }

    /** Controller 消费副作用后调用，避免配置变更重复触发。 */
    public void consumeEffect() {
        effect.setValue(null);
    }

    public boolean markControllerBound() {
        if (controllerBound) {
            return false;
        }
        controllerBound = true;
        return true;
    }

    public boolean isBlockingShortcuts() {
        SessionRecoveryUiState state = uiState.getValue();
        return state != null && state.blocking;
    }

    public void dispatch(SessionRecoveryIntent intent) {
        if (intent == null) {
            return;
        }
        switch (intent) {
            case EVALUATE_STARTUP:
                evaluate(false);
                break;
            case RETRY_EVALUATE:
            case SERVICE_READY:
                if (awaitingService || !terminalReached) {
                    evaluate(true);
                }
                break;
            case OPEN_TIMER:
                // 「查看休息」：仅当仍有可恢复 active 时进计时页，否则避免空闲假页
                if (ActiveSessionStore.hasActiveSession(getApplication())) {
                    emitEffect(SessionRecoveryEffect.FORCE_OPEN_TIMER);
                } else {
                    emitEffect(SessionRecoveryEffect.SHOW_BREAK_ENDED_TOAST);
                }
                finishToIdle();
                break;
            case START_NEW_ROUND:
                emitEffect(SessionRecoveryEffect.START_NEW_ROUND_TIMER);
                finishToIdle();
                break;
            case EDIT_NEXT_DURATION:
                emitEffect(SessionRecoveryEffect.OPEN_HOME_FOR_DURATION_EDIT);
                finishToIdle();
                break;
            case DISMISS:
            case ACK_DISCARD:
                finishToIdle();
                break;
            case RECHECK_UNREAD:
                recheckUnread();
                break;
            default:
                break;
        }
    }

    /**
     * 仅用于非启动入口的宿主（计时页）：启动评估由主界面负责，本实例只处理未读结果。
     * For hosts other than the launcher screen (timer page): startup evaluation belongs to the main
     * screen; this instance only presents unread results.
     */
    public void markStartupHandledElsewhere() {
        if (!evaluationInFlight && !awaitingService) {
            terminalReached = true;
        }
    }

    /**
     * 宿主可见时检查未读结果：空闲则展示一次并立即消费，保证每个结果只展示一次（不会在之后
     * 重新进入主界面时重复弹出）。调用方保证只在宿主 RESUMED 时触发。
     * <p>
     * 有活动快照时不处理：那是新会话或结算交接的过渡态，结果由 Service 与启动评估负责。
     * <p>
     * Check the unread result while the host is resumed: if idle, show it once and consume it
     * right away, so it can never pop again later. Skipped while a snapshot is active (transition
     * owned by the Service / startup evaluation).
     */
    private void recheckUnread() {
        if (!terminalReached || evaluationInFlight || awaitingService) {
            return;
        }
        SessionRecoveryUiState current = uiState.getValue();
        if (current != null && current.phase == SessionRecoveryUiState.Phase.RESULT) {
            return; // 已有结果弹窗在显示。A result dialog is already showing.
        }
        Application app = getApplication();
        if (!isAppDataReady(app)) {
            return;
        }
        String lastResult = ActiveSessionStore.peekLastResult(app);
        if (lastResult == null || lastResult.isEmpty()) {
            return;
        }
        if (ActiveSessionStore.hasActiveSession(app)) {
            return;
        }
        long lastResultSessionId = ActiveSessionStore.peekLastResultSessionId(app);
        RecoveryDecision decision = SessionRecoveryPolicy.decide(
                accountManager.getCurrentUserId(),
                lastResult,
                lastResultSessionId,
                false, "", false, false, false, 0L, 0L,
                TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS,
                0L);
        // 无论是否展示都消费：访客/无法识别的码不应残留到之后再被误判。
        // Consume in every case: guest/unknown codes must not linger.
        ActiveSessionStore.consumeLastResult(app);
        if (decision.kind != RecoveryDecision.Kind.SHOW_RESULT) {
            return;
        }
        setState(new SessionRecoveryUiState(
                SessionRecoveryUiState.Phase.RESULT,
                decision.resultKind,
                decision.sessionId,
                true));
        emitEffect(SessionRecoveryEffect.SHOW_RESULT_DIALOG);
    }

    private void evaluate(boolean fromRetry) {
        if (terminalReached && !fromRetry) {
            return;
        }
        if (evaluationInFlight && !fromRetry) {
            return;
        }
        SessionRecoveryUiState current = uiState.getValue();
        if (current != null && current.phase == SessionRecoveryUiState.Phase.RESULT && !fromRetry) {
            return;
        }

        clearPendingWork();
        evaluationInFlight = true;
        awaitingService = false;
        setState(new SessionRecoveryUiState(
                SessionRecoveryUiState.Phase.EVALUATING,
                RecoveryDecision.ResultKind.NONE,
                0L,
                true));

        Application app = getApplication();
        String activeUserId = accountManager.getCurrentUserId();
        String lastResult = ActiveSessionStore.peekLastResult(app);
        long lastResultSessionId = ActiveSessionStore.peekLastResultSessionId(app);
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(app);
        boolean hasActive = cp != null;

        long remaining = 0L;
        long pauseElapsed = 0L;
        boolean running = false;
        boolean paused = false;
        boolean awaiting = false;
        String cpUserId = "";
        long sessionId = 0L;
        if (cp != null) {
            running = cp.running;
            paused = cp.paused;
            awaiting = cp.awaitingPostBreakChoice;
            remaining = ActiveSessionStore.computeRemainingMillis(cp);
            pauseElapsed = ActiveSessionStore.computePauseElapsedMillis(cp);
            cpUserId = cp.userId;
            sessionId = cp.sessionId > 0L ? cp.sessionId : cp.sessionStartTime;
        }

        RecoveryDecision decision = SessionRecoveryPolicy.decide(
                activeUserId,
                lastResult,
                lastResultSessionId,
                hasActive,
                cpUserId,
                running,
                paused,
                awaiting,
                remaining,
                pauseElapsed,
                TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS,
                sessionId);

        switch (decision.kind) {
            case DISCARD_FOREIGN_OR_GUEST:
                if (!isAppDataReady(app)) {
                    // 防御：账户未完成冷启动恢复时 activeUserId 为 null 并不代表访客，绝不能据此删除快照。
                    // 正常流程中本 VM 只在初始化完成后绑定（MainActivity.setupMainContent），不会走到这里。
                    // Defensive: before the account is restored a null user does not mean guest;
                    // never delete on that basis. Normally this VM is bound only after init.
                    evaluationInFlight = false;
                    setState(SessionRecoveryUiState.idle());
                    break;
                }
                ActiveSessionStore.clear(app);
                ActiveSessionStore.consumeLastResult(app);
                evaluationInFlight = false;
                setState(new SessionRecoveryUiState(
                        SessionRecoveryUiState.Phase.DISCARDED,
                        RecoveryDecision.ResultKind.NONE,
                        0L,
                        false));
                emitEffect(SessionRecoveryEffect.SHOW_DISCARD_TOAST);
                terminalReached = true;
                break;
            case SHOW_RESULT:
                ActiveSessionStore.consumeLastResult(app);
                if (ActiveSessionStore.hasActiveSession(app)) {
                    TimerServiceLauncher.ensureRunning(app);
                    TimerServiceLauncher.deliverAction(app, TimerService.ACTION_EVALUATE_CHECKPOINT);
                }
                evaluationInFlight = false;
                setState(new SessionRecoveryUiState(
                        SessionRecoveryUiState.Phase.RESULT,
                        decision.resultKind,
                        decision.sessionId,
                        true));
                emitEffect(SessionRecoveryEffect.SHOW_RESULT_DIALOG);
                terminalReached = true;
                break;
            case CONTINUE_ACTIVE:
                beginContinueRestore(decision.sessionId);
                break;
            case SETTLE_THEN_RESULT:
                beginSettleThenResult(decision.sessionId);
                break;
            case NONE:
            default:
                evaluationInFlight = false;
                terminalReached = true;
                setState(SessionRecoveryUiState.idle());
                emitEffect(SessionRecoveryEffect.SHOW_EXACT_ALARM_HINT);
                break;
        }
    }

    private void beginContinueRestore(long sessionId) {
        setState(new SessionRecoveryUiState(
                SessionRecoveryUiState.Phase.AWAITING_SERVICE,
                RecoveryDecision.ResultKind.NONE,
                sessionId,
                true));
        awaitingService = true;

        TimerUiState already = timerStateRepository.getCurrentState();
        if (isActiveTimerState(already)) {
            onRestoreSucceeded(sessionId);
            return;
        }

        TimerServiceLauncher.ensureRunning(getApplication());
        TimerServiceLauncher.deliverAction(getApplication(), TimerService.ACTION_EVALUATE_CHECKPOINT);

        restoreObserver = state -> {
            if (isActiveTimerState(state)) {
                onRestoreSucceeded(sessionId);
            }
        };
        timerStateRepository.getState().observeForever(restoreObserver);

        restoreTimeoutRunnable = () -> {
            if (terminalReached) {
                return;
            }
            TimerUiState state = timerStateRepository.getCurrentState();
            if (isActiveTimerState(state)) {
                onRestoreSucceeded(sessionId);
                return;
            }
            // 仍有快照则保持等待 Service；否则失败
            if (ActiveSessionStore.hasActiveSession(getApplication())) {
                awaitingService = true;
                setState(new SessionRecoveryUiState(
                        SessionRecoveryUiState.Phase.AWAITING_SERVICE,
                        RecoveryDecision.ResultKind.NONE,
                        sessionId,
                        true));
                evaluationInFlight = false;
                return;
            }
            failRestore();
        };
        mainHandler.postDelayed(restoreTimeoutRunnable, RESTORE_TIMEOUT_MS);
        evaluationInFlight = false;
    }

    private void beginSettleThenResult(long sessionId) {
        setState(new SessionRecoveryUiState(
                SessionRecoveryUiState.Phase.AWAITING_SERVICE,
                RecoveryDecision.ResultKind.NONE,
                sessionId,
                true));
        awaitingService = true;
        settleRetryCount = 0;

        TimerServiceLauncher.ensureRunning(getApplication());
        TimerServiceLauncher.deliverAction(getApplication(), TimerService.ACTION_EVALUATE_CHECKPOINT);

        settlePollRunnable = new Runnable() {
            @Override
            public void run() {
                if (terminalReached) {
                    return;
                }
                Application app = getApplication();
                String result = ActiveSessionStore.peekLastResult(app);
                if (result != null && !result.isEmpty()) {
                    long resultId = ActiveSessionStore.peekLastResultSessionId(app);
                    ActiveSessionStore.consumeLastResult(app);
                    RecoveryDecision.ResultKind kind = mapResult(result);
                    evaluationInFlight = false;
                    awaitingService = false;
                    setState(new SessionRecoveryUiState(
                            SessionRecoveryUiState.Phase.RESULT,
                            kind,
                            resultId,
                            true));
                    emitEffect(SessionRecoveryEffect.SHOW_RESULT_DIALOG);
                    terminalReached = true;
                    return;
                }
                TimerUiState state = timerStateRepository.getCurrentState();
                if (isActiveTimerState(state)) {
                    // 结算后进入休息运行：按 CONTINUE 强制进页
                    onRestoreSucceeded(sessionId);
                    return;
                }
                settleRetryCount++;
                if (settleRetryCount >= SETTLE_POLL_MAX) {
                    if (!ActiveSessionStore.hasActiveSession(app)
                            && (ActiveSessionStore.peekLastResult(app) == null
                            || ActiveSessionStore.peekLastResult(app).isEmpty())) {
                        failRestore();
                        return;
                    }
                    awaitingService = true;
                    evaluationInFlight = false;
                    return;
                }
                mainHandler.postDelayed(this, SETTLE_POLL_INTERVAL_MS);
            }
        };
        mainHandler.postDelayed(settlePollRunnable, SETTLE_POLL_INTERVAL_MS);
        evaluationInFlight = false;
    }

    private void onRestoreSucceeded(long sessionId) {
        clearPendingWork();
        evaluationInFlight = false;
        awaitingService = false;
        // 兜底清掉陈旧未读结果，避免下次冷启动误弹
        String leftover = ActiveSessionStore.peekLastResult(getApplication());
        if (leftover != null && !leftover.isEmpty()) {
            ActiveSessionStore.consumeLastResult(getApplication());
        }
        setState(new SessionRecoveryUiState(
                SessionRecoveryUiState.Phase.CONTINUE_READY,
                RecoveryDecision.ResultKind.NONE,
                sessionId,
                true));
        if (!hasForcedOpened || forcedOpenSessionId != sessionId) {
            hasForcedOpened = true;
            forcedOpenSessionId = sessionId;
            emitEffect(SessionRecoveryEffect.FORCE_OPEN_TIMER);
        }
        terminalReached = true;
        // 打开页面后解除 blocking，允许后续交互
        setState(new SessionRecoveryUiState(
                SessionRecoveryUiState.Phase.CONTINUE_READY,
                RecoveryDecision.ResultKind.NONE,
                sessionId,
                false));
    }

    private void failRestore() {
        clearPendingWork();
        evaluationInFlight = false;
        awaitingService = false;
        terminalReached = true;
        setState(new SessionRecoveryUiState(
                SessionRecoveryUiState.Phase.FAILED,
                RecoveryDecision.ResultKind.NONE,
                0L,
                false));
        emitEffect(SessionRecoveryEffect.SHOW_RESTORE_FAILED_TOAST);
    }

    private void finishToIdle() {
        clearPendingWork();
        evaluationInFlight = false;
        awaitingService = false;
        terminalReached = true;
        setState(SessionRecoveryUiState.idle());
    }

    private void setState(SessionRecoveryUiState state) {
        uiState.setValue(state);
    }

    private void emitEffect(SessionRecoveryEffect value) {
        effect.setValue(value);
    }

    private void clearPendingWork() {
        if (restoreObserver != null) {
            timerStateRepository.getState().removeObserver(restoreObserver);
            restoreObserver = null;
        }
        if (restoreTimeoutRunnable != null) {
            mainHandler.removeCallbacks(restoreTimeoutRunnable);
            restoreTimeoutRunnable = null;
        }
        if (settlePollRunnable != null) {
            mainHandler.removeCallbacks(settlePollRunnable);
            settlePollRunnable = null;
        }
    }

    private static boolean isAppDataReady(Application app) {
        return !(app instanceof App) || ((App) app).isUserDataInitialized();
    }

    private static boolean isActiveTimerState(@Nullable TimerUiState state) {
        return state != null
                && (state.running || state.paused || state.awaitingPostBreakChoice);
    }

    private static RecoveryDecision.ResultKind mapResult(String result) {
        // 与冷启动策略共用同一映射。Same mapping as the cold-start policy.
        return RecoveryResultCodes.toKind(result);
    }

    @Override
    protected void onCleared() {
        clearPendingWork();
        super.onCleared();
    }
}
