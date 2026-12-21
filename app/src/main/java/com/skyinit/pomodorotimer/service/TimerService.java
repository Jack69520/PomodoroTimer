package com.skyinit.pomodorotimer.service;

import com.skyinit.pomodorotimer.App;
import com.skyinit.pomodorotimer.AppContainer;
import com.skyinit.pomodorotimer.data.repository.AccountManager;
import com.skyinit.pomodorotimer.data.repository.ActiveSessionStore;
import com.skyinit.pomodorotimer.data.repository.PrivacyConsentRepository;
import com.skyinit.pomodorotimer.data.repository.TimerSettingsRepository;
import com.skyinit.pomodorotimer.data.repository.TimerStateRepository;
import com.skyinit.pomodorotimer.data.repository.UserPomodoroSettingsRepository;
import com.skyinit.pomodorotimer.data.entity.UserPomodoroSettings;
import com.skyinit.pomodorotimer.ui.home.TimerActivity;
import com.skyinit.pomodorotimer.R;

import android.Manifest;
import android.app.Notification;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import androidx.core.content.ContextCompat;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import com.skyinit.pomodorotimer.data.repository.SessionSettlementCoordinator;
import com.skyinit.pomodorotimer.util.AppExecutors;
import com.skyinit.pomodorotimer.util.AppLog;
import com.skyinit.pomodorotimer.util.CategoryDefaults;
import com.skyinit.pomodorotimer.util.FocusDndHelper;
import com.skyinit.pomodorotimer.data.repository.SessionBlockRecordRepository;
import com.skyinit.pomodorotimer.util.AppBlockingServiceUtils;
import com.skyinit.pomodorotimer.util.LockScreenPresenter;
import com.skyinit.pomodorotimer.util.LogRedaction;
import com.skyinit.pomodorotimer.util.PermissionUtils;
import com.skyinit.pomodorotimer.util.SessionPauseUtils;
import com.skyinit.pomodorotimer.domain.timer.PauseReasonPolicy;
import com.skyinit.pomodorotimer.domain.timer.PauseReasonPromptMode;
import com.skyinit.pomodorotimer.domain.timer.RestorePlan;
import com.skyinit.pomodorotimer.domain.timer.RestorePlanner;
import com.skyinit.pomodorotimer.domain.timer.SessionAccountingPolicy;
import com.skyinit.pomodorotimer.domain.timer.SessionAccountingResult;
import com.skyinit.pomodorotimer.domain.timer.SessionEndReason;
import com.skyinit.pomodorotimer.domain.timer.SessionPhase;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlePolicy;
import com.skyinit.pomodorotimer.domain.timer.SettleDecision;
import com.skyinit.pomodorotimer.domain.timer.SettleOutcome;
import com.skyinit.pomodorotimer.domain.timer.TimerSessionPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationManagerCompat;

/**
 * 番茄钟核心前台服务：驱动学习/休息计时、阶段切换、暂停超时判定，并把学习会话的结算交给结算协调器。
 * Core foreground service: drives study/break countdowns, phase transitions and pause timeouts,
 * and hands each study session's settlement to the settlement coordinator.
 *
 * <h2>1. 职责边界 / Responsibilities</h2>
 * <ul>
 *   <li><b>本类负责</b>：内存中的计时状态机、命令分发、前台生命周期、何时结算、何时提醒。
 *       <br>Owns the in-memory state machine, command dispatch, foreground lifecycle, and the
 *       decisions of when to settle and when to alert.</li>
 *   <li><b>本类不负责</b>（已拆出，修改时请到对应类）/ Delegated elsewhere:
 *     <ul>
 *       <li>恢复判定：{@link com.skyinit.pomodorotimer.domain.timer.RestorePlanner}（纯函数）；
 *           内存 Alarm 判定：{@link com.skyinit.pomodorotimer.domain.timer.TimerSessionPolicy}。</li>
 *       <li>结算口径：{@code SessionSettlePolicy} / {@code SessionAccountingPolicy}；持久化：
 *           {@link SessionSettlementCoordinator}（原子交接 + Room 事务 + 重放）。</li>
 *       <li>磁盘快照与未读结果：{@link com.skyinit.pomodorotimer.data.repository.ActiveSessionStore}。</li>
 *       <li>通知构造：{@link TimerNotificationFactory}；提醒（渠道/铃声/兜底播放）：{@link TimerAlertDispatcher}。</li>
 *       <li>冷启动命令门禁：{@link ServiceCommandGate}；锁屏全屏展示：{@link LockScreenPresenter}；
 *           兜底闹钟：{@link TimerAlarmScheduler}；勿扰：{@link FocusDndHelper}；应用拦截：{@link AppBlockingService}。</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <h2>2. 状态机 / State machine</h2>
 * 由 {@code isRunning / isPaused / sessionType / awaitingPostBreakChoice} 四个字段共同表达
 * （{@code sessionType}: 0 = 学习 study，1 = 休息 break）：
 * <pre>
 *  IDLE ──START──▶ STUDY_RUNNING ──PAUSE──▶ STUDY_PAUSED ──RESUME──▶ STUDY_RUNNING
 *                     │    │                    │
 *                     │    │ RESET/FORCE_FAIL   │ 暂停超时 pause timeout ──▶ IDLE（失败结算 + stopSelf）
 *                     │    └────────────────────┴──▶ IDLE（按结束原因结算 settle by end reason）
 *                     │ 到点 time up（结算 + 原子交接 settle + atomic handoff）
 *                     ▼
 *                 BREAK_RUNNING ──END_BREAK──▶ IDLE
 *                     │ 到点 time up
 *                     ├─ 自动开始下一轮 auto-start ON ──▶ STUDY_RUNNING
 *                     └─ 自动开始关闭 auto-start OFF ──▶ AWAITING_POST_BREAK_CHOICE（等待用户在计时页选择）
 * </pre>
 * 休息不可暂停；只有学习阶段计入暂停次数与暂停超时。
 * Breaks cannot be paused; only study counts pauses and the pause timeout.
 *
 * <h2>3. 线程模型 / Threading</h2>
 * <ul>
 *   <li>全部计时状态字段只在<b>主线程</b>读写：生命周期回调、{@code onStartCommand}、两个 Handler
 *       都在主 Looper 上，因此字段无需加锁。新增代码不得在后台线程修改这些字段。
 *       <br>All timer state is read/written on the main thread only (lifecycle callbacks, commands
 *       and both Handlers run on the main Looper), so no locks are needed. Never mutate it off-main.</li>
 *   <li>磁盘与数据库：快照写入 SharedPreferences（commit/apply 由 ActiveSessionStore 决定）；
 *       Room 写入由协调器在 diskIo 执行器上完成，本类从不在主线程等待数据库。
 *       <br>Room writes run on the diskIo executor inside the coordinator; this class never waits on the DB.</li>
 *   <li>{@code listeners} 用 CopyOnWriteArrayList：允许回调中注册/注销而不抛并发修改异常。
 *       <br>CopyOnWriteArrayList so callbacks may (un)register during iteration.</li>
 * </ul>
 *
 * <h2>4. 生命周期与进程死亡 / Lifecycle and process death</h2>
 * <ul>
 *   <li><b>前台时限</b>：{@code startForegroundService()} 后约 5 秒内必须 {@code startForeground()}，
 *       所以 {@link #onStartCommand} 第一件事就是进入前台，哪怕命令要排队。
 *       <br>Promote to foreground first in onStartCommand, even if the command will be queued.</li>
 *   <li><b>冷启动门禁</b>：进程被 Alarm/系统重建时账户可能尚未恢复；此时评估快照会把本人快照误判为他人。
 *       因此所有命令先过 {@link ServiceCommandGate}，就绪后再执行。
 *       <br>Commands wait in the gate until app data (the account) is ready.</li>
 *   <li><b>兜底</b>：运行中每 {@link #CHECKPOINT_SAVE_INTERVAL_MS} 落盘一次快照，并挂到点/暂停超时 Alarm。
 *       进程死后由 Alarm 或 START_STICKY 重建服务，再经 {@link #handleRestoreTrigger} 从快照恢复或结算。
 *       <br>Periodic checkpoints plus alarms; after death, alarms or START_STICKY bring us back.</li>
 *   <li><b>onDestroy</b>：有活跃会话（内存或磁盘）时只停 Handler、保留 Alarm；完全空闲时才取消 Alarm。
 *       <br>Keep alarms whenever a session still exists in memory or on disk.</li>
 *   <li><b>前台降级</b>：空闲时 {@link #downgradeForegroundIfIdle} 退出前台；暂停态仍保持前台，
 *       否则后台进程容易被回收、暂停超时 Handler 丢失。
 *       <br>Paused sessions stay foreground so the pause-timeout Handler survives.</li>
 * </ul>
 *
 * <h2>5. 幂等与竞态 / Idempotency and races</h2>
 * 同一个终态可能由 Handler tick、内存 Alarm、快照恢复多路同时触发，靠三层防护保证只结算、只提醒一次：
 * The same terminal event may arrive from the tick Handler, an alarm, or snapshot restore; three
 * layers make sure it settles and alerts exactly once:
 * <ol>
 *   <li>状态守卫：{@link #onTimerComplete} 只接受运行态，{@link #endSessionDueToTimeout} 只接受暂停态。</li>
 *   <li>{@link #terminalStudySessionKey}：同一学习会话（userId@开始时间）只允许认领一次终态。</li>
 *   <li>{@link #isCompletingSession}：仅防同一调用栈内重入，不是跨调用幂等。</li>
 * </ol>
 * 另有 {@link #sessionGeneration}（代际）：每次开始/暂停/恢复都会自增并写入 Alarm，迟到的旧 Alarm 被识别为过期而忽略。
 * {@code sessionGeneration} bumps on start/pause/resume and is carried by alarms, so stale alarms are ignored.
 *
 * <h2>6. 结算交接顺序（不可调换）/ Settlement handoff order (do not reorder)</h2>
 * 冻结记录 → {@link SessionSettlementCoordinator#commitTerminal}（一次提交：清快照 + 写待写记录 + 写结果）
 * → 成功后才做状态转换（进入休息/回到空闲）。交接未确认（返回 false）时，存储层已把当前进程的内存状态
 * 回滚到提交前，本类保持原状态并稍后重试，
 * 否则内存已进入下一阶段而磁盘仍是旧快照，后续保存会覆盖并丢失本次结算。
 * Freeze → commitTerminal (one commit) → only then transition. On an unconfirmed handoff the store
 * has already rolled the in-memory prefs back, so keep the state and retry.
 *
 * <h2>7. 对外接口 / Public surface</h2>
 * <ul>
 *   <li>命令：{@code ACTION_*} Intent（经 {@link TimerServiceLauncher} 或通知按钮 PendingIntent 投递）。</li>
 *   <li>状态：{@link com.skyinit.pomodorotimer.data.repository.TimerStateRepository}（LiveData，UI 唯一推荐来源）。</li>
 *   <li>绑定：{@link LocalBinder} 提供少量查询与计时页前后台通知；{@link TimerListener} 仅为兼容保留。</li>
 * </ul>
 * 用户可见结果：自动终态（到点、暂停超时）写"未读结果"由恢复弹窗展示一次；用户主动结束不写未读结果，
 * 由计时页当场反馈。Automatic terminals write an unread result shown once; user stops do not.
 */
public class TimerService extends Service {
    private static final String TAG = "TimerService";
    /**
     * 前台进行中计时通知（静默，仅展示进度）。渠道 ID 见 {@link TimerNotificationFactory}，
     * 提醒渠道与提醒通知 ID 见 {@link TimerAlertDispatcher}。
     */
    private static final int NOTIFICATION_ID_ONGOING = 1;
    /** 连续提醒之间的间隔，避免通知与铃声互相覆盖。 */
    private static final long ALERT_SEQUENCE_GAP_MS = 800L;
    private static final long TICK_INTERVAL_MS = 1000L;
    /** 暂停超过此时长判定失败。 */
    private static final long PAUSE_TIMEOUT = 5 * 60 * 1000L;
    /** 运行中 checkpoint 落盘节流间隔，避免每秒写盘。 */
    private static final long CHECKPOINT_SAVE_INTERVAL_MS = 10_000L;

    public static final String ACTION_START = "START";
    public static final String ACTION_END_BREAK = "END_BREAK";
    public static final String ACTION_PAUSE = "PAUSE";
    public static final String ACTION_RESUME = "RESUME";
    public static final String ACTION_RESET = "RESET";
    public static final String ACTION_ACCOUNT_SWITCH_RESET = "ACCOUNT_SWITCH_RESET";
    public static final String ACTION_PAUSE_WITH_REASON = "PAUSE_WITH_REASON";
    /** 仅为当前暂停标注原因，不增加 pauseCount。 */
    public static final String ACTION_SET_PAUSE_REASON = "SET_PAUSE_REASON";
    /** 原子：settle「快速恢复」并 resume，消除双 Intent 竞态。 */
    public static final String ACTION_RESUME_WITH_QUICK_REASON = "RESUME_WITH_QUICK_REASON";
    public static final String ACTION_PAUSE_TIMEOUT = "PAUSE_TIMEOUT";
    public static final String EXTRA_PAUSE_REASON = "pause_reason";
    /** Alarm 触发的会话到点完成（进程被杀后的兜底入口）。 */
    public static final String ACTION_SESSION_COMPLETE = "SESSION_COMPLETE";
    /** 从快照恢复或评估结算。 */
    public static final String ACTION_RESTORE_SESSION = "RESTORE_SESSION";
    /** 统一评估磁盘快照：未到期恢复，已到期结算。 */
    public static final String ACTION_EVALUATE_CHECKPOINT = "EVALUATE_CHECKPOINT";
    public static final String ACTION_FORCE_FAIL = "FORCE_FAIL";

    public static final String EXTRA_TASK_ID = "task_id";
    public static final String EXTRA_TASK_TITLE = "task_title";
    public static final String EXTRA_TASK_CATEGORY = "task_category";
    public static final String EXTRA_TASK_TAGS = "task_tags";
    public static final String EXTRA_SUB_TASK_ID = "sub_task_id";
    public static final String EXTRA_SUB_TASK_TITLE = "sub_task_title";
    public static final String EXTRA_POST_STUDY = "post_study";
    public static final String EXTRA_POST_BREAK = "post_break";
    /** 覆盖默认学习时长（毫秒），用于快捷方式等场景。 */
    public static final String EXTRA_STUDY_DURATION_MS = "study_duration_ms";

    // ---------------------------------------------------------------------------------------
    // 字段：计时状态（仅主线程读写） / Fields: timer state (main thread only)
    // ---------------------------------------------------------------------------------------

    private final IBinder binder = new LocalBinder();

    private Handler timerHandler;
    private Runnable tickRunnable;
    private Handler pauseTimeoutHandler;
    private Runnable pauseTimeoutRunnable;
    private Runnable pauseTickRunnable;

    private long timeLeftInMillis;
    private long timerEndElapsedRealtime;
    private boolean isRunning;
    private boolean isPaused;
    private final CopyOnWriteArrayList<TimerListener> listeners = new CopyOnWriteArrayList<>();
    private int sessionType; // 0 = 学习, 1 = 休息
    private boolean isLongBreak;
    private boolean awaitingPostBreakChoice;
    private TimerStateRepository timerStateRepository;
    private TimerSettingsRepository timerSettingsRepository;
    private UserPomodoroSettingsRepository pomodoroSettingsRepository;
    private SessionBlockRecordRepository sessionBlockRecordRepository;
    private long sessionStartTime;
    /** 会话归属账户在开始/恢复时固定，统计写入不得使用切换后的当前账户。 */
    private String sessionUserId = "";
    private int currentTaskId = -1;
    private int currentSubTaskId = -1;
    private String currentTaskTitle = "";
    private String currentCategory = CategoryDefaults.getDefault();
    private String currentTags = "";

    /**
     * 会话归属账户：优先使用会话开始/恢复时冻结的账户，仅在尚未冻结时取当前账户并就地冻结。
     * 无登录账户时抛异常——调用方（结算、落盘）只应在有会话时调用，抛出意味着上游逻辑有误。
     * Session owner: the frozen user if set, else the current user (then frozen). Throws without
     * a logged-in account; callers only run with a live session, so a throw signals an upstream bug.
     */
    private String getSessionUserIdOrActive() {
        if (sessionUserId != null && !sessionUserId.isEmpty()) {
            return sessionUserId;
        }
        String activeUserId = AccountManager.getInstance(this).getCurrentUserId();
        if (activeUserId == null || activeUserId.isEmpty()) {
            throw new IllegalStateException("No active registered session");
        }
        sessionUserId = activeUserId;
        return sessionUserId;
    }

    /** 新轮次开始时绑定会话归属；若内存中残留其他账户 ID 则纠正为当前活跃账户。 */
    private void bindSessionUserForNewSession() {
        String activeUserId = AccountManager.getInstance(this).getCurrentUserId();
        if (activeUserId == null || activeUserId.isEmpty()) {
            throw new IllegalStateException("No active registered session");
        }
        if (sessionUserId == null || sessionUserId.isEmpty()) {
            sessionUserId = activeUserId;
        } else if (!activeUserId.equals(sessionUserId)) {
            AppLog.w(TAG, "Rebinding stale session user " + LogRedaction.user(sessionUserId)
                    + " to " + LogRedaction.user(activeUserId));
            sessionUserId = activeUserId;
        }
    }

    private int pauseCount;
    private final List<String> sessionPauseReasons = new ArrayList<>();
    private long pauseStartElapsedRealtime;
    private long plannedDurationMs;
    /** 已结束暂停段累计（elapsed）；当前未结束段在结算时另计。 */
    private long totalPausedElapsedMs;
    private long lastCheckpointSaveElapsed;
    /**
     * 同步重入保护：防止同一调用栈内（如结算回调再触发结算）重复进入终态处理。
     * <b>它不提供跨调用/跨进程的幂等</b>，CAS 在 finally 中释放后，post 的迟到回调仍可再次进入；
     * 跨调用的去重由状态守卫（{@link #onTimerComplete} 要求 running、{@link #endSessionDueToTimeout}
     * 要求 paused）与 {@link #terminalStudySessionKey} 负责，跨进程由磁盘快照的清除负责。
     * <p>
     * Synchronous re-entrancy guard only. It does NOT provide idempotency across calls or
     * processes: once released in {@code finally}, a late posted callback can enter again.
     * Cross-call de-duplication is done by the state guards and {@link #terminalStudySessionKey};
     * cross-process by clearing the on-disk checkpoint.
     */
    private final AtomicBoolean isCompletingSession = new AtomicBoolean(false);
    /**
     * 最近一个已完成终态处理的学习会话键（userId@sessionStartTime）。同一键的第二次终态请求直接忽略，
     * 防止重复写记录、重复提醒。仅主线程访问。
     * Key (userId@sessionStartTime) of the last study session whose terminal handling ran. A second
     * terminal request for the same key is ignored (no duplicate record/alert). Main thread only.
     */
    @Nullable
    private String terminalStudySessionKey;
    /** Alarm / checkpoint 代际，防止过期触发误结算。 */
    private int sessionGeneration;
    /**
     * 结算交接/投递/重放协调器（AppContainer 提供；不持有本 Service）。
     * Settlement coordinator from AppContainer; holds no reference to this Service.
     */
    private SessionSettlementCoordinator settlementCoordinator;
    /** 本实例是否已在通过门禁后触发过一次重放。Whether this instance already kicked a replay. */
    private boolean settlementReplayKicked;
    /**
     * 交接未确认后的重试间隔。未确认几乎只发生在磁盘满/IO 错误，快速循环无益。
     * Retry delay after a failed handoff commit (disk full / IO error); a tight loop helps nobody.
     */
    private static final long HANDOFF_RETRY_MS = 5_000L;
    private final Runnable pauseTimeoutHandoffRetry = this::endSessionDueToTimeout;
    /** 前台通知构造（无状态）。Foreground notification builder (stateless). */
    private TimerNotificationFactory notificationFactory;
    /** 阶段提醒（渠道、铃声、兜底）。Phase alerts (channels, ringtone, fallback). */
    private TimerAlertDispatcher alertDispatcher;

    /**
     * 冷启动就绪门禁：应用数据未初始化完成前暂存全部命令，见 {@link ServiceCommandGate}。
     * Cold-start readiness gate; buffers every command until app data is initialised.
     */
    private ServiceCommandGate<Intent> commandGate;
    /**
     * 初始化迟迟未完成时（例如初始化失败）解除前台，避免常驻通知；不丢弃排队命令。
     * Drops foreground if initialisation never completes (e.g. it failed) so the notification
     * does not linger; queued commands are kept.
     */
    private static final long DEFERRED_FOREGROUND_GRACE_MS = 15_000L;
    private final Runnable deferredForegroundGrace = () -> {
        if (commandGate != null && commandGate.hasPending()) {
            AppLog.w(TAG, "App data still not initialised; dropping foreground while commands wait");
            downgradeForegroundIfIdle();
        }
    };

    /** 恢复/Alarm 触发来源。Source of a restore/alarm trigger. */
    private enum RestoreTrigger {
        /** 空启动、ensureRunning、EVALUATE_CHECKPOINT / RESTORE_SESSION。 */
        SILENT,
        SESSION_COMPLETE_ALARM,
        PAUSE_TIMEOUT_ALARM
    }

    private LockScreenPresenter lockScreenPresenter;
    private boolean lockScreenReceiverRegistered;
    private final BroadcastReceiver lockScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null || lockScreenPresenter == null) {
                return;
            }
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                lockScreenPresenter.onScreenOff();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                lockScreenPresenter.onScreenOn();
            } else if (Intent.ACTION_USER_UNLOCKED.equals(action)
                    || Intent.ACTION_USER_PRESENT.equals(action)) {
                lockScreenPresenter.onUserUnlocked();
            }
        }
    };

    /** 供 TimerService 绑定 Activity 时获取服务实例。 */
    public class LocalBinder extends Binder {
        public TimerService getService() {
            return TimerService.this;
        }
    }

    /** 计时事件回调（保留接口，UI 已改由 LiveData 驱动）。 */
    public interface TimerListener {
        void onTimerTick(long millisUntilFinished);
        void onTimerFinish();
        void onTimerReset();
        void onTimerStateChanged();
    }

    // ---------------------------------------------------------------------------------------
    // 生命周期：创建 / Lifecycle: creation
    // ---------------------------------------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        // Alarm 唤醒进程时可能未走完 App 业务 init：幂等孤儿勿扰兜底（有活跃会话则跳过）
        FocusDndHelper.recoverOrphanIfNeeded(this);
        AppContainer container = AppContainer.getInstance(this);
        notificationFactory = new TimerNotificationFactory(this);
        alertDispatcher = new TimerAlertDispatcher(
                this, container.getSettingsManager(), notificationFactory);
        alertDispatcher.createNotificationChannels();
        timerSettingsRepository = container.getTimerSettingsRepository();
        timerStateRepository = container.getTimerStateRepository();
        pomodoroSettingsRepository = container.getUserPomodoroSettingsRepository();
        sessionBlockRecordRepository = container.getSessionBlockRecordRepository();
        settlementCoordinator = container.getSessionSettlementCoordinator();
        pomodoroSettingsRepository.warmCache();
        AppExecutors.getInstance().diskIo(() -> {
            String userId = AccountManager.getInstance(TimerService.this).getCurrentUserId();
            container.getUserAppBlockingRepository().warmForUser(userId);
        });
        timeLeftInMillis = timerSettingsRepository.getDefaultStudyTimeMs();
        lockScreenPresenter = new LockScreenPresenter(this);
        alertDispatcher.syncAlertChannelSound();
        timerHandler = new Handler(Looper.getMainLooper());
        pauseTimeoutHandler = new Handler(Looper.getMainLooper());
        tickRunnable = this::onTick;
        commandGate = new ServiceCommandGate<>(new AppDataReadiness(), this::executeDeferredCommand);
        // 有快照时保留 Alarm，不在此处 cancelAll（否则拆掉进程死后兜底）
        publishState();
        syncLockScreenPresenter();
    }

    /**
     * 把门禁适配到 {@link App} 的冷启动初始化。Adapts the gate to {@link App}'s cold-start init.
     * <p>
     * 非 {@link App} 宿主（理论上不存在）视为已就绪，保持旧行为。
     * A non-{@link App} host (should not exist) is treated as ready, keeping legacy behaviour.
     */
    private final class AppDataReadiness implements ServiceCommandGate.Readiness {
        @Override
        public boolean isReady() {
            return isAppDataReady();
        }

        @Override
        public boolean isInitializationAllowed() {
            // 未同意隐私政策时不得触发初始化（也不可能存在计时会话）。
            // Never initialise without privacy consent (no session can exist then anyway).
            return PrivacyConsentRepository.getInstance(TimerService.this).hasAccepted();
        }

        @Override
        public void requestInitialization(Runnable onReady) {
            if (getApplication() instanceof App) {
                ((App) getApplication()).initializeAfterConsent(onReady);
            }
        }
    }

    private boolean isAppDataReady() {
        return !(getApplication() instanceof App) || ((App) getApplication()).isUserDataInitialized();
    }

    /** 门禁排空时逐条执行（主线程）。Runs each queued command when the gate drains (main thread). */
    private void executeDeferredCommand(@Nullable Intent intent) {
        timerHandler.removeCallbacks(deferredForegroundGrace);
        AppLog.i(TAG, "Executing deferred command: " + describeCommand(intent));
        handleCommand(intent);
    }

    private static String describeCommand(@Nullable Intent intent) {
        return intent == null || intent.getAction() == null ? "<empty start>" : intent.getAction();
    }

    private long getDefaultStudyTimeMs() {
        return timerSettingsRepository.getDefaultStudyTimeMs();
    }

    private long getBreakTimeMs() {
        return timerSettingsRepository.getDefaultBreakTimeMs();
    }

    /**
     * 把当前内存状态整体推送到 {@link TimerStateRepository}（UI 的唯一推荐数据源），并同步锁屏展示器。
     * 只写内存、不落盘，每秒 tick 都会调用，必须保持轻量。
     * Push the whole in-memory state to TimerStateRepository and sync the lock-screen presenter.
     * Memory only (no disk); called every tick, so keep it cheap.
     */
    private void publishState() {
        long pauseRemaining = 0L;
        if (isPaused && pauseStartElapsedRealtime > 0L) {
            long pauseElapsed = TimerSessionPolicy.resolvePauseElapsed(
                    pauseStartElapsedRealtime,
                    0L,
                    SystemClock.elapsedRealtime(),
                    System.currentTimeMillis());
            pauseRemaining = Math.max(0L, PAUSE_TIMEOUT - pauseElapsed);
        }
        timerStateRepository.publish(
                getTimeLeft(),
                isRunning,
                isPaused,
                sessionType,
                awaitingPostBreakChoice,
                isLongBreak,
                sessionStartTime,
                sessionGeneration,
                pauseRemaining,
                ExactAlarmPermissionHelperCanSchedule(),
                canPause(),
                isCurrentPauseReasonSettled(),
                pauseCount);
        syncLockScreenPresenter();
    }

    /**
     * 按"偏好开启 且 运行/暂停中"决定是否需要监听亮灭屏广播：不需要时立即注销，避免空闲时常驻接收器。
     * Register screen on/off receivers only while the preference is on and a session is
     * running/paused; unregister otherwise so nothing lingers while idle.
     */
    private void syncLockScreenPresenter() {
        if (lockScreenPresenter == null || timerSettingsRepository == null) {
            return;
        }
        boolean pref = timerSettingsRepository.isLockScreenFullscreenEnabled();
        boolean eligible = isRunning || isPaused;
        lockScreenPresenter.updateSession(pref, isRunning, isPaused);
        if (pref && eligible) {
            ensureLockScreenReceiverRegistered();
        } else {
            unregisterLockScreenReceiver();
        }
    }

    /** 幂等注册亮灭屏/解锁广播。Idempotently register screen/unlock broadcasts. */
    private void ensureLockScreenReceiverRegistered() {
        if (lockScreenReceiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            filter.addAction(Intent.ACTION_USER_UNLOCKED);
        }
        // 系统广播需 EXPORTED，否则部分机型收不到 USER_PRESENT/USER_UNLOCKED，
        // 导致长按解锁后 suppress 无法清除、再次亮屏不再全屏展示。
        ContextCompat.registerReceiver(this, lockScreenReceiver, filter, ContextCompat.RECEIVER_EXPORTED);
        lockScreenReceiverRegistered = true;
    }

    /** 幂等注销；接收器可能已被系统移除，异常忽略。Idempotent; ignore if already gone. */
    private void unregisterLockScreenReceiver() {
        if (!lockScreenReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(lockScreenReceiver);
        } catch (Exception ignored) {
        }
        lockScreenReceiverRegistered = false;
    }

    /** 是否可调度精确闹钟（影响 UI 是否提示授权）。Whether exact alarms can be scheduled. */
    private boolean ExactAlarmPermissionHelperCanSchedule() {
        return com.skyinit.pomodorotimer.util.ExactAlarmPermissionHelper.canScheduleExactAlarms(this);
    }

    // ---------------------------------------------------------------------------------------
    // 命令入口与分发 / Command entry and dispatch
    // ---------------------------------------------------------------------------------------

    /**
     * 所有 Intent 命令的唯一入口（主线程）。顺序固定：先进入前台（满足时限），再交给门禁。
     * <ul>
     *   <li>EXECUTE_NOW：数据已就绪，立即分发，返回值由 {@link #handleCommand} 决定。</li>
     *   <li>DEFERRED：排队等待初始化；保持前台一段宽限期，返回 START_STICKY 以便被杀后重建。</li>
     *   <li>REJECTED：未同意隐私政策，不可能有会话，返回 START_NOT_STICKY。</li>
     * </ul>
     * Single entry for every Intent command (main thread): foreground first, then the gate.
     */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // startForegroundService() 要求在约 5 秒内调用 startForeground()，否则系统 ANR。
        // 必须先于门禁执行：排队等待初始化期间也要满足时限。
        // Must run before the gate: the 5-second deadline applies while commands wait too.
        promoteToForegroundImmediately();

        ServiceCommandGate.Admission admission = commandGate.admit(intent);
        switch (admission) {
            case EXECUTE_NOW:
                return handleCommand(intent);
            case DEFERRED_DROPPED_OLDEST:
                AppLog.w(TAG, "Deferred command queue full; oldest command dropped");
                // fall through
            case DEFERRED:
                // 进程刚被重建、账户尚未恢复：先排队，绝不在此时评估快照（否则会把本人快照误判为他人而删除）。
                // 保持前台以维持进程优先级，宽限期后若仍未就绪再降级。
                // Process just recreated and the account is not restored yet: queue, never evaluate
                // the snapshot now (it would be misjudged as foreign and deleted). Stay foreground
                // to keep process priority; downgrade after a grace period if still not ready.
                AppLog.i(TAG, "RESTORE_DEFERRED until app data initialised: " + describeCommand(intent));
                timerHandler.removeCallbacks(deferredForegroundGrace);
                timerHandler.postDelayed(deferredForegroundGrace, DEFERRED_FOREGROUND_GRACE_MS);
                return START_STICKY;
            case REJECTED:
            default:
                AppLog.w(TAG, "Ignoring command without privacy consent: " + describeCommand(intent));
                downgradeForegroundIfIdle();
                return START_NOT_STICKY;
        }
    }

    /**
     * 命令分发（应用数据已就绪后执行，主线程）。返回值仅对 {@link #onStartCommand} 的同步路径有意义。
     * Command dispatch (runs once app data is ready, main thread). The return value only matters
     * for the synchronous {@link #onStartCommand} path.
     */
    private int handleCommand(@Nullable Intent intent) {
        // 通过门禁即代表应用数据已就绪：本实例首次执行命令时重放遗留的待写结算。
        // Passing the gate means app data is ready: replay leftovers once per instance.
        if (!settlementReplayKicked) {
            settlementReplayKicked = true;
            settlementCoordinator.requestReplay();
        }
        // 空启动 / START_STICKY / ensureRunning：静默评估磁盘快照
        if (intent == null || intent.getAction() == null) {
            handleRestoreTrigger(RestoreTrigger.SILENT, -1);
            downgradeForegroundIfIdle();
            return START_STICKY;
        }

        // 原 `if (intent != null)` 块：此处 intent 与 action 均非空。Former `if (intent != null)` block.
        {
            String action = intent.getAction();
            int alarmGeneration = intent.getIntExtra(TimerAlarmScheduler.EXTRA_GENERATION, -1);
            if (ACTION_START.equals(action)) {
                if (!AccountManager.getInstance(this).hasActiveSession()) {
                    AppLog.w(TAG, "Refuse ACTION_START without registered session");
                    downgradeForegroundIfIdle();
                    return START_NOT_STICKY;
                }
                // 进行中（含暂停）会话禁止被 START 重置，否则会清零 pauseCount，绕过暂停上限
                if (isRunning || isPaused) {
                    AppLog.w(TAG, "Ignore ACTION_START while session active"
                            + " (running=" + isRunning + ", paused=" + isPaused + ")");
                    startForegroundWithNotification();
                    return START_STICKY;
                }
                awaitingPostBreakChoice = false;
                long customStudyMs = intent.getLongExtra(EXTRA_STUDY_DURATION_MS, -1L);
                if (sessionType == 1 && timeLeftInMillis > 0L) {
                    isLongBreak = false;
                    timeLeftInMillis = getBreakTimeMs();
                    beginNewSession();
                    dispatchSessionAlert(SessionAlert.BREAK_STARTED);
                } else {
                    sessionType = 0;
                    isLongBreak = false;
                    if (customStudyMs > 0L) {
                        timeLeftInMillis = TimerSettingsRepository.clampStudy(customStudyMs);
                    } else {
                        timeLeftInMillis = getDefaultStudyTimeMs();
                    }
                    beginNewSession();
                    dispatchSessionAlert(SessionAlert.STUDY_STARTED, false);
                }
            } else if (ACTION_END_BREAK.equals(action)) {
                endBreakEarly();
            } else if (ACTION_PAUSE.equals(action)) {
                pauseTimer();
            } else if (ACTION_RESUME.equals(action)) {
                resumeTimer();
            } else if (ACTION_RESUME_WITH_QUICK_REASON.equals(action)) {
                resumeWithQuickReason();
            } else if (ACTION_RESET.equals(action)) {
                resetTimer(SessionEndReason.USER_ABORT);
            } else if (ACTION_ACCOUNT_SWITCH_RESET.equals(action)) {
                resetTimer(SessionEndReason.ACCOUNT_SWITCH);
            } else if (ACTION_SET_PAUSE_REASON.equals(action)) {
                setPauseReason(intent.getStringExtra(EXTRA_PAUSE_REASON));
            } else if (ACTION_PAUSE_WITH_REASON.equals(action)) {
                pauseTimerWithReason(intent.getStringExtra(EXTRA_PAUSE_REASON));
            } else if (ACTION_FORCE_FAIL.equals(action)) {
                endSessionDueToLeave();
            } else if (ACTION_PAUSE_TIMEOUT.equals(action)) {
                handleRestoreTrigger(RestoreTrigger.PAUSE_TIMEOUT_ALARM, alarmGeneration);
            } else if (ACTION_SESSION_COMPLETE.equals(action)) {
                handleRestoreTrigger(RestoreTrigger.SESSION_COMPLETE_ALARM, alarmGeneration);
            } else if (ACTION_RESTORE_SESSION.equals(action)
                    || ACTION_EVALUATE_CHECKPOINT.equals(action)) {
                handleRestoreTrigger(RestoreTrigger.SILENT, alarmGeneration);
            }
        }

        // 空闲时降为后台服务；暂停态保持轻量 FGS，避免被杀后丢 Handler
        downgradeForegroundIfIdle();
        return START_STICKY;
    }

    // ---------------------------------------------------------------------------------------
    // 恢复与 Alarm 处理 / Restore & alarm handling
    // ---------------------------------------------------------------------------------------

    /** 内存中是否有需要服务继续持有的会话。Whether memory holds a session we must keep. */
    private boolean hasInMemorySession() {
        return isRunning || isPaused || awaitingPostBreakChoice;
    }

    /**
     * 恢复/Alarm 的唯一入口。内存中已有会话时以内存为准（Handler/Alarm 竞速由状态守卫去重）；
     * 否则从磁盘快照计算唯一的 {@link RestorePlan} 并执行。
     * <p>
     * Single entry for restore/alarm triggers. If a session is live in memory, memory is the
     * source of truth (Handler vs. alarm races are de-duplicated by state guards); otherwise a
     * single {@link RestorePlan} is computed from the on-disk checkpoint and executed.
     * <p>
     * 调用前提 / Precondition: 已通过 {@link ServiceCommandGate}，应用数据已就绪。
     */
    private void handleRestoreTrigger(RestoreTrigger trigger, int alarmGeneration) {
        if (hasInMemorySession()) {
            // 静默触发不改变进行中的会话；只有 Alarm 需要按内存状态判定。
            // A silent trigger never disturbs a live session; only alarms are evaluated.
            if (trigger != RestoreTrigger.SILENT) {
                handleInMemoryAlarm(trigger, alarmGeneration);
            }
            return;
        }
        ActiveSessionStore.Checkpoint cp = ActiveSessionStore.load(this);
        // 时钟只解析一次，计划与执行使用同一组数值，避免判定与执行之间的时间差导致结论不一致。
        // Resolve clocks once so planning and execution use identical values.
        long remaining = cp != null ? ActiveSessionStore.computeRemainingMillis(cp) : 0L;
        long pauseElapsed = cp != null ? ActiveSessionStore.computePauseElapsedMillis(cp) : 0L;
        boolean accountReady = isAppDataReady();
        RestorePlan plan = RestorePlanner.plan(RestorePlanner.Input.builder()
                .snapshotPresent(cp != null)
                .account(accountReady, accountReady
                        ? AccountManager.getInstance(this).getCurrentUserId()
                        : null)
                .snapshotUser(cp != null ? cp.userId : null)
                .generations(alarmGeneration, cp != null ? cp.generation : 0)
                .phase(cp != null && cp.running,
                        cp != null && cp.paused,
                        cp != null && cp.awaitingPostBreakChoice)
                .clocks(remaining, pauseElapsed, PAUSE_TIMEOUT)
                .build());
        if (plan != RestorePlan.NO_SNAPSHOT) {
            AppLog.i(TAG, "RESTORE_PLAN=" + plan + " trigger=" + trigger
                    + " alarmGen=" + alarmGeneration);
        }
        applyRestorePlan(plan, cp, remaining, pauseElapsed);
    }

    /**
     * 执行恢复计划。除 {@link RestorePlan#INVALID} 外，任何"不处理"计划都不得删除快照或取消 Alarm。
     * Execute a restore plan. Apart from {@link RestorePlan#INVALID}, no "no action" plan may
     * delete the snapshot or cancel alarms.
     */
    private void applyRestorePlan(RestorePlan plan,
                                  @Nullable ActiveSessionStore.Checkpoint cp,
                                  long remaining,
                                  long pauseElapsed) {
        switch (plan) {
            case NO_SNAPSHOT:
                return;
            case DEFER_ACCOUNT_NOT_READY:
                // 门禁应已拦截；防御性保留快照。Gate should have caught this; keep the snapshot.
                AppLog.w(TAG, "Account not ready during restore; checkpoint kept");
                return;
            case FOREIGN_IGNORED:
                // Service 不删除他人快照：账户变更时快照本就会被清空，这种不匹配几乎只来自竞态，
                // 交由已等待初始化完成的恢复 UI 策略决定是否丢弃。
                // Never delete a foreign snapshot here (a mismatch is almost always a race, since an
                // account change clears the snapshot anyway); the recovery UI policy decides.
                AppLog.w(TAG, "Checkpoint not owned by active account; ignored and kept");
                return;
            case STALE_ALARM:
                AppLog.d(TAG, "Ignoring stale alarm for on-disk checkpoint");
                return;
            case INVALID:
                clearCheckpoint();
                resetTimerQuietly();
                return;
            default:
                break;
        }
        if (cp == null) {
            return;
        }
        hydrateFromCheckpoint(cp);
        switch (plan) {
            case RESUME_RUNNING:
                resumeRunningFromCheckpoint(remaining);
                break;
            case RESUME_PAUSED:
                resumePausedFromCheckpoint(cp, pauseElapsed);
                break;
            case RESUME_AWAITING_CHOICE:
                timeLeftInMillis = cp.timeLeftInMillis > 0L ? cp.timeLeftInMillis : getDefaultStudyTimeMs();
                notifyStateChanged();
                break;
            case COMPLETE_EXPIRED:
                completeExpiredFromCheckpoint();
                break;
            case PAUSE_TIMEOUT:
                timeoutPausedFromCheckpoint(cp, pauseElapsed);
                break;
            default:
                break;
        }
    }

    /** 从快照装载会话身份与记账字段（不启动任何计时）。Load identity/accounting fields only. */
    private void hydrateFromCheckpoint(ActiveSessionStore.Checkpoint cp) {
        sessionUserId = cp.userId;
        sessionType = cp.sessionType;
        isLongBreak = cp.isLongBreak;
        awaitingPostBreakChoice = cp.awaitingPostBreakChoice;
        sessionStartTime = cp.sessionStartTime;
        sessionGeneration = cp.generation;
        pauseCount = cp.pauseCount;
        sessionPauseReasons.clear();
        sessionPauseReasons.addAll(SessionPauseUtils.decodeReasons(cp.pauseReasons, null));
        currentTaskId = cp.taskId;
        currentSubTaskId = cp.subTaskId;
        currentTaskTitle = cp.taskTitle;
        currentCategory = cp.category;
        currentTags = cp.tags;
        plannedDurationMs = cp.plannedDurationMs;
        totalPausedElapsedMs = cp.totalPausedElapsedMs;
        isRunning = false;
        isPaused = false;
        AppLog.d(TAG, "Restoring session: running=" + cp.running + ", paused=" + cp.paused
                + ", awaiting=" + cp.awaitingPostBreakChoice);
    }

    /**
     * 从快照恢复到"运行中"：剩余时长由调用方按双时钟解析好传入；重新进入前台、重启计时循环，
     * 学习阶段同时恢复应用拦截与勿扰。
     * Restore into RUNNING with the pre-resolved remaining time; restart the loop and, for study,
     * re-apply blocking and DND.
     */
    private void resumeRunningFromCheckpoint(long remaining) {
        isRunning = true;
        isPaused = false;
        timeLeftInMillis = remaining;
        startForegroundWithNotification();
        // startTimerLoop 以当前 elapsed 重建终点并重挂 Alarm（兼容重启后的墙钟解析）。
        // startTimerLoop rebuilds the end point from current elapsed and re-arms the alarm.
        startTimerLoop();
        if (sessionType == 0) {
            maybeStartTimerBlocking();
            syncStudyDndForRunning();
        }
        notifyStateChanged();
    }

    /**
     * 从快照恢复到"暂停中"：重建暂停起点、归还勿扰，并重新开始暂停超时计时（Handler + Alarm）。
     * Restore into PAUSED: rebuild the pause start, release DND, and restart the pause-timeout clock.
     */
    private void resumePausedFromCheckpoint(ActiveSessionStore.Checkpoint cp, long pauseElapsed) {
        isPaused = true;
        isRunning = false;
        timeLeftInMillis = cp.timeLeftInMillis;
        // 用双时钟解析出的已暂停时长重建当前 elapsed 基准下的暂停起点（重启后旧 elapsed 无效）。
        // Rebuild the pause start on the current elapsed base (old elapsed is invalid after reboot).
        pauseStartElapsedRealtime = SystemClock.elapsedRealtime() - pauseElapsed;
        if (sessionType == 0) {
            // 暂停态不应持有勿扰：但旧版本或进程被杀时可能残留"本应用已接管勿扰"的标记，
            // 因此恢复到暂停态时须立即无条件归还勿扰，避免用户被永久静音。
            // A paused session must not hold DND, yet an older version or a killed process may have
            // left the "DND owned by us" marker behind, so release it unconditionally on restore.
            releaseStudyDnd();
        }
        startPauseTimeoutCheck();
        startPauseTick();
        startForegroundWithNotification();
        notifyStateChanged();
    }

    /**
     * 到期快照：以"运行中且终点已到"的一致状态进入 {@link #onTimerComplete}，只结算一次。
     * Expired snapshot: enter {@link #onTimerComplete} in a consistent "running, end reached"
     * state so it settles exactly once (no caller re-checks the stale snapshot afterwards).
     */
    private void completeExpiredFromCheckpoint() {
        isRunning = true;
        isPaused = false;
        timeLeftInMillis = 0L;
        // 终点设为当前时刻：getTimeLeft() == 0 → 有效专注 = 计划时长（自然完成口径不变）。
        // 不能沿用快照中的 elapsed 终点：重启后它属于旧时钟基准，可能被误算为"仍有剩余"。
        // End = now so getTimeLeft() == 0 (natural-completion accounting unchanged). The saved
        // elapsed end belongs to the old clock base after a reboot and must not be reused.
        timerEndElapsedRealtime = SystemClock.elapsedRealtime();
        onTimerComplete();
    }

    /**
     * 暂停超时快照：以暂停态同步执行一次超时结算（旧实现 post + 同步各一次，导致二次结算并把时长抬高为计划时长）。
     * Pause-timeout snapshot: settle once, synchronously, from the paused state (the old code
     * posted one call and ran another, settling twice and inflating duration to the full plan).
     */
    private void timeoutPausedFromCheckpoint(ActiveSessionStore.Checkpoint cp, long pauseElapsed) {
        isPaused = true;
        isRunning = false;
        timeLeftInMillis = cp.timeLeftInMillis;
        pauseStartElapsedRealtime = SystemClock.elapsedRealtime() - pauseElapsed;
        if (sessionType == 0) {
            releaseStudyDnd();
        }
        endSessionDueToTimeout();
    }

    /**
     * 内存会话收到 Alarm：按内存状态与代际判定（Handler 可能已先处理，状态守卫保证不重复）。
     * Alarm for a live in-memory session: decide from memory state and generation (the Handler
     * may already have handled it; state guards prevent duplicates).
     */
    private void handleInMemoryAlarm(RestoreTrigger trigger, int alarmGeneration) {
        SessionPhase phase = SessionPhase.fromFlags(
                isRunning, isPaused, sessionType, awaitingPostBreakChoice);
        long now = SystemClock.elapsedRealtime();
        long remaining = isRunning ? timerEndElapsedRealtime - now : timeLeftInMillis;
        long pauseElapsed = resolveCurrentPauseElapsedMs();
        SettleDecision decision = TimerSessionPolicy.decide(
                phase, remaining, pauseElapsed, PAUSE_TIMEOUT, alarmGeneration, sessionGeneration);
        switch (decision) {
            case COMPLETE_RUNNING:
                AppLog.d(TAG, "Session complete via AlarmManager");
                timeLeftInMillis = 0L;
                onTimerComplete();
                break;
            case FAIL_PAUSE_TIMEOUT:
                AppLog.d(TAG, "Pause timeout reached via AlarmManager");
                endSessionDueToTimeout();
                break;
            case NONE:
                // Alarm 早到（非精确闹钟）：按当前状态重挂对应兜底。
                // Early (inexact) alarm: re-arm the matching fallback for the current state.
                if (trigger == RestoreTrigger.SESSION_COMPLETE_ALARM && isRunning) {
                    TimerAlarmScheduler.scheduleSessionComplete(
                            this, timerEndElapsedRealtime, sessionGeneration);
                } else if (trigger == RestoreTrigger.PAUSE_TIMEOUT_ALARM && isPaused) {
                    TimerAlarmScheduler.schedulePauseTimeout(
                            this, now + Math.max(0L, PAUSE_TIMEOUT - pauseElapsed), sessionGeneration);
                }
                break;
            case IGNORE:
            default:
                AppLog.d(TAG, "Ignoring stale in-memory alarm: " + trigger + " gen=" + alarmGeneration);
                break;
        }
    }

    // ---------------------------------------------------------------------------------------
    // 前台状态的进入与退出 / Entering and leaving the foreground
    // ---------------------------------------------------------------------------------------

    /**
     * 立即进入前台状态，满足 startForegroundService 的时限要求。
     * 空闲时使用轻量通知，运行/暂停时使用计时通知。
     */
    private void promoteToForegroundImmediately() {
        Notification notification;
        if (isRunning || isPaused) {
            notification = createNotification();
        } else if (ActiveSessionStore.hasActiveSession(this)) {
            notification = createNotification();
        } else {
            notification = createIdleNotification();
        }
        enterForeground(notification);
    }

    /** 非运行且非暂停时降回后台。暂停保持 FGS。 */
    private void downgradeForegroundIfIdle() {
        if (!isRunning && !isPaused) {
            stopForeground(STOP_FOREGROUND_DETACH);
        }
    }

    /** 结束中断会话后重置为空闲，不触发 stopSelf（保持 Service 绑定）。 */
    private void resetTimerQuietly() {
        cancelPauseTimeoutCheck();
        stopTimerLoop();
        isRunning = false;
        isPaused = false;
        pauseCount = 0;
        sessionPauseReasons.clear();
        pauseStartElapsedRealtime = 0L;
        plannedDurationMs = 0L;
        totalPausedElapsedMs = 0L;
        timeLeftInMillis = getDefaultStudyTimeMs();
        sessionType = 0;
        isLongBreak = false;
        awaitingPostBreakChoice = false;
        sessionUserId = "";
        clearCurrentTask();
        publishState();
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    // ---------------------------------------------------------------------------------------
    // 会话开始、恢复与计时循环 / Session start, resume and the tick loop
    // ---------------------------------------------------------------------------------------

    /** 全新开始一轮计时（重置暂停次数与会话起点）。 */
    private void beginNewSession() {
        if (isRunning || isPaused) {
            return;
        }

        bindSessionUserForNewSession();
        cancelPauseTimeoutCheck();
        sessionGeneration++;
        isRunning = true;
        isPaused = false;
        pauseCount = 0;
        sessionPauseReasons.clear();
        pauseStartElapsedRealtime = 0L;
        totalPausedElapsedMs = 0L;
        sessionStartTime = System.currentTimeMillis();
        plannedDurationMs = timeLeftInMillis;

        if (sessionType == 0 && isRunning && !isPaused) {
            maybeStartTimerBlocking();
            syncStudyDndForRunning();
        }

        startForegroundWithNotification();
        startTimerLoop();
        notifyStateChanged();
    }

    /** 从暂停恢复，保留 pauseCount 与 sessionStartTime。 */
    private void resumeTimer() {
        if (!isPaused || isRunning) {
            return;
        }

        cancelPauseTimeoutCheck();
        sessionGeneration++;
        totalPausedElapsedMs += resolveCurrentPauseElapsedMs();
        isPaused = false;
        pauseStartElapsedRealtime = 0L;
        isRunning = true;

        if (sessionType == 0) {
            // 暂停不再写"暂停快照"行，恢复时无需清理；历史遗留行在结算事务内清理
            // （SessionSettlementRepository.settle → deleteLegacyPauseSnapshots）。
            maybeStartTimerBlocking();
            syncStudyDndForRunning();
        }

        startForegroundWithNotification();
        startTimerLoop();
        notifyStateChanged();
    }

    /**
     * 启动/重启计时循环：以当前 elapsedRealtime 重算终点（不受改系统时间影响），立即 tick 一次，
     * 并按当前代际挂上到点 Alarm 作为进程死亡/Doze 下的兜底。
     * (Re)start the loop: recompute the end from the current elapsedRealtime (immune to wall-clock
     * changes), tick now, and arm the completion alarm tagged with the current generation.
     */
    private void startTimerLoop() {
        timerEndElapsedRealtime = SystemClock.elapsedRealtime() + timeLeftInMillis;
        timerHandler.removeCallbacks(tickRunnable);
        timerHandler.post(tickRunnable);
        TimerAlarmScheduler.scheduleSessionComplete(this, timerEndElapsedRealtime, sessionGeneration);
    }

    /** 停 Handler 并取消到点 Alarm（用户主动停止/正常结算时使用）。 */
    private void stopTimerLoop() {
        stopHandlerTicksOnly();
        TimerAlarmScheduler.cancelSessionComplete(this);
    }

    /** 仅停 Handler，保留 Alarm（onDestroy 活跃会话时使用）。 */
    private void stopHandlerTicksOnly() {
        if (timerHandler != null && tickRunnable != null) {
            timerHandler.removeCallbacks(tickRunnable);
        }
    }

    /**
     * 每秒一次的 tick：剩余时长总是用"终点 - 当前 elapsed"计算，Handler 延迟或被 Doze 推迟都不会累积误差；
     * 真正到点由本方法或到点 Alarm 中先到者触发 {@link #onTimerComplete}。
     * One-second tick. Remaining is always "end - now", so delayed Handlers never accumulate drift;
     * whichever of this tick or the alarm arrives first triggers completion.
     */
    private void onTick() {
        if (!isRunning) {
            return;
        }

        long remaining = timerEndElapsedRealtime - SystemClock.elapsedRealtime();
        if (remaining <= 0L) {
            timeLeftInMillis = 0L;
            onTimerComplete();
            return;
        }

        timeLeftInMillis = remaining;
        notifyTimerTick(remaining);
        updateNotification();
        maybeSaveCheckpointThrottled();
        timerHandler.postDelayed(tickRunnable, TICK_INTERVAL_MS);
    }

    // ---------------------------------------------------------------------------------------
    // 终态：到点完成与休息流程 / Terminal: time up and the break flow
    // ---------------------------------------------------------------------------------------

    /**
     * 运行中会话到点的唯一终态处理（学习 → 结算并进入休息；休息 → 休息结束流程）。
     * <p>
     * 状态守卫：只接受"运行中"状态。Handler tick、内存 Alarm、到期快照恢复可能先后到达，
     * 第一个调用结束后 {@code isRunning=false}（或已进入新的休息会话），迟到者在此被拒绝或命中
     * {@link #terminalStudySessionKey}。
     * <p>
     * Single terminal handler for a running session reaching its end. State guard: only accepted
     * while running. Handler ticks, in-memory alarms and expired-snapshot restore may race; after
     * the first call {@code isRunning=false} (or a new break session started), so late callers are
     * rejected here or by {@link #terminalStudySessionKey}.
     */
    private void onTimerComplete() {
        if (!isRunning) {
            AppLog.d(TAG, "Ignoring onTimerComplete: session not running");
            return;
        }
        if (!isCompletingSession.compareAndSet(false, true)) {
            AppLog.d(TAG, "Ignoring duplicate onTimerComplete");
            return;
        }
        try {
            int completedSessionType = sessionType;
            long settledId = sessionStartTime;
            SettleOutcome studyOutcome = null;

            if (completedSessionType == 0) {
                if (!claimStudyTerminal()) {
                    // 同一会话已终结过（理论上不应发生）：停止计时但不再结算/提醒。
                    // Already terminated (should not happen): stop ticking, no second settlement.
                    stopTimerLoop();
                    isRunning = false;
                    publishState();
                    return;
                }
                StudySettle settle = settleStudySessionLocked(SessionEndReason.NATURAL_COMPLETE);
                studyOutcome = settle.outcome;
                String result = studyOutcome == SettleOutcome.COMPLETE
                        ? ActiveSessionStore.RESULT_BREAK_STARTED
                        : resultCodeForOutcome(studyOutcome);
                // 先原子交接（清快照 + 写待写记录 + 写结果），成功后才进入休息（不等数据库写完）。
                // Atomic handoff first; only then start the break (no wait for the DB write).
                if (!settlementCoordinator.commitTerminal(settle.record, result, settledId)) {
                    deferTerminalAfterFailedHandoff();
                    return;
                }
            }

            stopTimerLoop();
            isRunning = false;
            isPaused = false;
            cancelPauseTimeoutCheck();

            notifyTimerFinish();
            stopTimerBlocking();
            releaseStudyDnd();

            if (completedSessionType == 0 && studyOutcome == SettleOutcome.COMPLETE) {
                // 待办计数已在结算事务内完成；周期计数在交接成功之后保存（最多一次：最坏少计、绝不重复）。
                // Task counters are updated inside the settlement transaction; the cycle count is
                // saved after a successful handoff (at most once: may under-count, never doubles).
                prepareAndAutoStartBreak();
            } else if (completedSessionType != 0) {
                ActiveSessionStore.markSettledResult(
                        this, settledId, ActiveSessionStore.RESULT_COMPLETED);
                handleBreakComplete();
            }
            if (!isRunning && !isPaused) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            }
        } finally {
            isCompletingSession.set(false);
        }
    }

    /** 学习完成后自动进入休息（短休息或长休息）。 */
    private void prepareAndAutoStartBreak() {
        UserPomodoroSettings settings = pomodoroSettingsRepository.getSettings();
        int newCount = settings.pomodoroCycleCount + 1;
        boolean useLongBreak = settings.longBreakEnabled
                && newCount >= settings.pomodorosBeforeLongBreak;

        sessionType = 1;
        awaitingPostBreakChoice = false;
        if (useLongBreak) {
            settings.pomodoroCycleCount = 0;
            isLongBreak = true;
            timeLeftInMillis = UserPomodoroSettingsRepository.clampLongBreakDurationMs(
                    settings.longBreakDurationMs);
        } else {
            settings.pomodoroCycleCount = newCount;
            isLongBreak = false;
            timeLeftInMillis = getBreakTimeMs();
        }
        pomodoroSettingsRepository.saveSettings(settings);

        beginNewSession();
        // beginNewSession→notifyStateChanged 已落盘；再显式写一次，缩短
        // 交接（last_result=BREAK_STARTED，无活动快照）与 break active 之间的空窗。
        // 进程恰好死在空窗内：记录已在待写记录中、必定补写；恢复 UI 展示"已进入休息"结果（与旧行为一致）。
        // A crash inside the gap still keeps the record (pending) and shows the BREAK_STARTED result.
        saveCheckpoint();
        dispatchSessionAlert(SessionAlert.BREAK_STARTED);
        openTimerForBreakSession();
    }

    /** 休息自然结束：按设置自动开始下一轮或等待用户选择。 */
    private void handleBreakComplete() {
        isLongBreak = false;

        UserPomodoroSettings settings = pomodoroSettingsRepository.getSettings();
        if (settings.autoStartAfterBreak) {
            dispatchSessionAlert(SessionAlert.BREAK_ENDED, true);

            awaitingPostBreakChoice = false;
            sessionType = 0;
            timeLeftInMillis = getDefaultStudyTimeMs();
            publishState();
            beginNewSession();
            // 立即落盘，清除 markSettledResult(COMPLETED) 残留，避免冷启动误弹
            saveCheckpoint();

            timerHandler.postDelayed(
                    () -> dispatchSessionAlert(SessionAlert.STUDY_STARTED, true),
                    ALERT_SEQUENCE_GAP_MS);
        } else {
            dispatchSessionAlert(SessionAlert.BREAK_ENDED, false);
            sessionType = 0;
            timeLeftInMillis = getDefaultStudyTimeMs();
            awaitingPostBreakChoice = true;
            saveCheckpoint();
            publishState();
            openTimerForPostBreakChoice();
        }
    }

    /** 用户提前结束休息，返回空闲学习态。 */
    private void endBreakEarly() {
        if (sessionType != 1) {
            return;
        }
        cancelPauseTimeoutCheck();
        stopTimerLoop();
        isRunning = false;
        isPaused = false;
        isLongBreak = false;
        awaitingPostBreakChoice = false;
        sessionType = 0;
        timeLeftInMillis = getDefaultStudyTimeMs();
        sessionUserId = "";
        clearCheckpoint();
        publishState();
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    /**
     * 进入休息后把计时页带到前台。后台启动 Activity 可能被系统拦截（静默失败），
     * 这只影响"自动打开页面"，提醒通知仍会正常发出。
     * Bring the timer page forward for the break. A background activity start may be blocked
     * silently; only the auto-open is lost, the alert notification still goes out.
     */
    private void openTimerForBreakSession() {
        try {
            Intent intent = new Intent(this, TimerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (currentTaskTitle != null && !currentTaskTitle.isEmpty()) {
                intent.putExtra(EXTRA_TASK_TITLE, currentTaskTitle);
            }
            if (currentTaskId >= 0) {
                intent.putExtra(EXTRA_TASK_ID, currentTaskId);
                intent.putExtra(EXTRA_TASK_CATEGORY, currentCategory);
                intent.putExtra(EXTRA_TASK_TAGS, currentTags);
            }
            startActivity(intent);
        } catch (Exception e) {
            AppLog.e(TAG, "Failed to open timer for break session", e);
        }
    }

    /** 休息结束等待用户选择时打开计时页（同样可能被后台启动限制拦截）。Open the page for the post-break choice. */
    private void openTimerForPostBreakChoice() {
        try {
            Intent intent = new Intent(this, TimerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            intent.putExtra(EXTRA_POST_BREAK, true);
            if (currentTaskTitle != null && !currentTaskTitle.isEmpty()) {
                intent.putExtra(EXTRA_TASK_TITLE, currentTaskTitle);
            }
            if (currentTaskId >= 0) {
                intent.putExtra(EXTRA_TASK_ID, currentTaskId);
                intent.putExtra(EXTRA_TASK_CATEGORY, currentCategory);
                intent.putExtra(EXTRA_TASK_TAGS, currentTags);
            }
            startActivity(intent);
        } catch (Exception e) {
            AppLog.e(TAG, "Failed to open timer after break", e);
        }
    }

    // ---------------------------------------------------------------------------------------
    // 暂停、暂停原因与暂停超时计时 / Pause, pause reasons and the pause-timeout clock
    // ---------------------------------------------------------------------------------------

    /** 用户暂停（无原因）：仅学习运行中且未达暂停上限时生效。Pause without a reason; study only, within the limit. */
    private void pauseTimer() {
        if (!isRunning || sessionType != 0) {
            return;
        }

        int maxPauseCount = timerSettingsRepository.getMaxPauseCount();
        if (pauseCount >= maxPauseCount) {
            AppLog.d(TAG, "Maximum pause count reached: " + maxPauseCount);
            return;
        }

        pauseSessionInternal(null);
    }

    /**
     * 带原因暂停：若已在暂停中，则只补填当前这次暂停的原因（不再计一次暂停）。
     * Pause with a reason; if already paused, only fill in the current pause's reason.
     */
    private void pauseTimerWithReason(String reason) {
        if (isPaused && !isRunning) {
            setPauseReason(reason);
            return;
        }
        if (!isRunning || sessionType != 0) {
            return;
        }

        int maxPauseCount = timerSettingsRepository.getMaxPauseCount();
        if (pauseCount >= maxPauseCount) {
            AppLog.d(TAG, "Maximum pause count reached: " + maxPauseCount);
            return;
        }

        pauseSessionInternal(reason);
    }

    /** 为当前这次暂停填写原因（不增加暂停次数），立即落盘。Set the current pause's reason and persist. */
    private void setPauseReason(String reason) {
        if (!isPaused || isRunning || sessionType != 0 || pauseCount <= 0) {
            return;
        }
        if (reason == null || reason.trim().isEmpty()) {
            return;
        }
        List<String> updated = PauseReasonPolicy.settleCurrentReason(
                sessionPauseReasons, pauseCount, reason.trim());
        sessionPauseReasons.clear();
        sessionPauseReasons.addAll(updated);
        saveCheckpoint();
        notifyStateChanged();
    }

    /** 以"快速恢复"作为原因并恢复：单个命令完成，避免两个 Intent 之间的竞态。One command, no two-intent race. */
    private void resumeWithQuickReason() {
        if (!isPaused || isRunning) {
            return;
        }
        String quick = getString(R.string.timer_pause_reason_quick_resume);
        List<String> updated = PauseReasonPolicy.settleCurrentReason(
                sessionPauseReasons, pauseCount, quick);
        sessionPauseReasons.clear();
        sessionPauseReasons.addAll(updated);
        resumeTimer();
    }

    /**
     * 暂停的公共实现。顺序：停计时循环并取消到点 Alarm → 冻结剩余时长 → 代际自增（使旧 Alarm 失效）
     * → 计一次暂停并占位原因 → 学习阶段解除拦截与勿扰 → 开始暂停超时计时 → 刷新前台通知 → 落盘。
     * Shared pause implementation: stop the loop/alarm, freeze remaining, bump the generation,
     * count the pause, release blocking/DND, start the timeout clock, refresh, persist.
     */
    private void pauseSessionInternal(String reasonOrNull) {
        stopTimerLoop();
        timeLeftInMillis = Math.max(0L, timerEndElapsedRealtime - SystemClock.elapsedRealtime());
        isRunning = false;
        isPaused = true;
        sessionGeneration++;
        pauseStartElapsedRealtime = SystemClock.elapsedRealtime();

        pauseCount++;
        List<String> withSlot = PauseReasonPolicy.appendUnsettledSlot(sessionPauseReasons, pauseCount);
        sessionPauseReasons.clear();
        sessionPauseReasons.addAll(withSlot);
        if (reasonOrNull != null && !reasonOrNull.trim().isEmpty()) {
            List<String> settled = PauseReasonPolicy.settleCurrentReason(
                    sessionPauseReasons, pauseCount, reasonOrNull.trim());
            sessionPauseReasons.clear();
            sessionPauseReasons.addAll(settled);
        }

        if (sessionType == 0) {
            stopTimerBlocking();
            releaseStudyDnd();
        }

        startPauseTimeoutCheck();
        startPauseTick();
        startForegroundWithNotification();
        saveCheckpoint();
        notifyStateChanged();
    }

    /** 暂停期间每秒刷新 UI 与通知中的"暂停剩余"倒计时（不改变任何状态）。Refresh the pause countdown each second. */
    private void startPauseTick() {
        cancelPauseTick();
        if (!isPaused || isRunning) {
            return;
        }
        pauseTickRunnable = () -> {
            if (isPaused && !isRunning) {
                publishState();
                updateNotification();
                if (pauseTimeoutHandler != null && pauseTickRunnable != null) {
                    pauseTimeoutHandler.postDelayed(pauseTickRunnable, TICK_INTERVAL_MS);
                }
            }
        };
        pauseTimeoutHandler.postDelayed(pauseTickRunnable, TICK_INTERVAL_MS);
    }

    /** 停止暂停倒计时刷新。Stop the pause countdown refresh. */
    private void cancelPauseTick() {
        if (pauseTimeoutHandler != null && pauseTickRunnable != null) {
            pauseTimeoutHandler.removeCallbacks(pauseTickRunnable);
        }
        pauseTickRunnable = null;
    }

    /**
     * 开始暂停超时计时：剩余时长从暂停起点算起（恢复场景下可能已过去一部分；已超时则立即结算）。
     * Handler 负责进程存活时的准时触发，Alarm 负责进程死亡后的兜底；两者竞速由状态守卫去重。
     * Start the pause-timeout clock from the pause start (ends immediately if already exceeded).
     * Handler for the live process, alarm for after death; state guards de-duplicate.
     */
    private void startPauseTimeoutCheck() {
        cancelPauseTimeoutCheck();

        long remaining = PAUSE_TIMEOUT;
        if (pauseStartElapsedRealtime > 0L) {
            remaining = PAUSE_TIMEOUT - (SystemClock.elapsedRealtime() - pauseStartElapsedRealtime);
            if (remaining <= 0L) {
                endSessionDueToTimeout();
                return;
            }
        }

        final long pauseTimeoutRemaining = remaining;
        pauseTimeoutRunnable = () -> {
            if (isPaused && !isRunning && pauseStartElapsedRealtime > 0L) {
                long pauseDuration = SystemClock.elapsedRealtime() - pauseStartElapsedRealtime;
                if (pauseDuration >= PAUSE_TIMEOUT) {
                    AppLog.d(TAG, "Pause timeout reached via Handler");
                    endSessionDueToTimeout();
                }
            }
        };
        pauseTimeoutHandler.postDelayed(pauseTimeoutRunnable, pauseTimeoutRemaining);
        TimerAlarmScheduler.schedulePauseTimeout(
                this,
                SystemClock.elapsedRealtime() + pauseTimeoutRemaining,
                sessionGeneration
        );
    }

    /**
     * 完全取消暂停超时：Handler、交接重试、暂停倒计时与 Alarm 一并取消。会话离开暂停态时调用。
     * Fully cancel the pause timeout (Handler, handoff retry, countdown and alarm).
     */
    private void cancelPauseTimeoutCheck() {
        if (pauseTimeoutHandler != null && pauseTimeoutRunnable != null) {
            pauseTimeoutHandler.removeCallbacks(pauseTimeoutRunnable);
        }
        if (pauseTimeoutHandler != null) {
            pauseTimeoutHandler.removeCallbacks(pauseTimeoutHandoffRetry);
        }
        pauseTimeoutRunnable = null;
        cancelPauseTick();
        TimerAlarmScheduler.cancelPauseTimeout(this);
    }

    /** 仅移除暂停超时 Handler，保留 Alarm（onDestroy 用）。 */
    private void stopPauseTimeoutHandlerOnly() {
        if (pauseTimeoutHandler != null && pauseTimeoutRunnable != null) {
            pauseTimeoutHandler.removeCallbacks(pauseTimeoutRunnable);
        }
        if (pauseTimeoutHandler != null) {
            pauseTimeoutHandler.removeCallbacks(pauseTimeoutHandoffRetry);
        }
        cancelPauseTick();
    }

    // ---------------------------------------------------------------------------------------
    // 终态：暂停超时与交接失败重试 / Terminal: pause timeout and handoff retry
    // ---------------------------------------------------------------------------------------

    /**
     * 暂停超时的唯一终态处理。
     * <p>
     * 状态守卫：只接受"暂停中"状态。Handler、内存 Alarm、快照恢复可能先后触发；第一次处理后
     * {@code isPaused=false} 且记账字段被清空，迟到者在此被拒绝。旧实现缺少该守卫：第二次调用时
     * 剩余已被置 0，有效专注被算成整段计划时长，导致丢弃的会话被写入、已写入的会话时长被抬高。
     * <p>
     * Single terminal handler for a pause timeout. State guard: only accepted while paused.
     * Without it, a second call (remaining already zeroed) computed active focus as the whole
     * planned duration — discarded sessions got recorded and saved ones had inflated durations.
     */
    private void endSessionDueToTimeout() {
        if (!isPaused || isRunning) {
            AppLog.d(TAG, "Ignoring endSessionDueToTimeout: session not paused");
            return;
        }
        if (!isCompletingSession.compareAndSet(false, true)) {
            return;
        }
        try {
            SettleOutcome outcome = SettleOutcome.DISCARD_SHORT;
            SessionSettlement record = null;
            long settledId = sessionStartTime;
            boolean wasStudy = sessionType == 0;
            if (wasStudy) {
                if (!claimStudyTerminal()) {
                    // 同一会话已终结过：只收拢状态，不再结算/提醒。Already terminated: tidy up only.
                    cancelPauseTimeoutCheck();
                    isPaused = false;
                    publishState();
                    return;
                }
                StudySettle settle = settleStudySessionLocked(SessionEndReason.PAUSE_TIMEOUT);
                outcome = settle.outcome;
                record = settle.record;
            }
            // 原子交接：清快照 + 写待写记录 + 写结果。失败则保持暂停态并稍后重试，不做任何状态转换。
            // Atomic handoff; on failure stay paused and retry later without any transition.
            if (!settlementCoordinator.commitTerminal(
                    record, resultCodeForOutcome(outcome), settledId)) {
                deferPauseTimeoutAfterFailedHandoff();
                return;
            }

            cancelPauseTimeoutCheck();
            stopTimerLoop();
            isRunning = false;
            isPaused = false;
            timeLeftInMillis = 0L;

            if (wasStudy) {
                if (!outcome.shouldPersist()) {
                    discardSessionBlockRecords(sessionUserId);
                }
                stopTimerBlocking();
                releaseStudyDnd();
            }

            // 终态后清空记账字段：任何迟到的结算都无法再用"剩余=0"算出整段计划时长。
            // Clear accounting after the terminal step so no late settlement can derive the full
            // planned duration from "remaining = 0".
            clearStudyAccountingAfterTerminal();
            notifyTimerFinish();

            dispatchSessionAlert(SessionAlert.SESSION_FAILED);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        } finally {
            isCompletingSession.set(false);
        }
    }

    /**
     * 认领当前学习会话的终态处理权；同一会话（userId@sessionStartTime）只能认领一次。
     * Claim the terminal step for the current study session; each session key can be claimed once.
     *
     * @return true 表示本次调用负责终态；false 表示该会话已终结，调用方必须跳过结算与提醒 /
     *         true if this call owns the terminal step; false if already terminated
     */
    private boolean claimStudyTerminal() {
        if (sessionStartTime <= 0L) {
            // 无有效会话身份：交由结算策略按"非学习会话"处理（不落库），不占用幂等键。
            // No valid identity: the settle policy treats it as non-study (nothing persisted).
            return true;
        }
        String key = sessionUserId + "@" + sessionStartTime;
        if (key.equals(terminalStudySessionKey)) {
            AppLog.w(TAG, "Duplicate terminal request ignored for session " + sessionStartTime);
            return false;
        }
        terminalStudySessionKey = key;
        return true;
    }

    /**
     * 交接未确认后的处理（到点路径）：持久化没有得到确认，存储层已把当前进程看到的快照、待写记录与结果
     * 回滚为提交前的样子（旧学习快照仍可见，界面不会看到未成立的结果）。释放终态认领、保持运行态，
     * 由 tick 在 {@link #HANDOFF_RETRY_MS} 后再次触发 {@link #onTimerComplete}；重试使用同一会话键，
     * 数据库按会话去重，不会重复记录。不进入休息——否则内存进入休息而磁盘仍是学习快照，
     * 后续保存会覆盖掉这次结算，记录丢失。
     * <p>
     * After an unconfirmed handoff on the completion path the store has rolled the in-memory
     * checkpoint/pending/result back, so the old study checkpoint is visible and no unconfirmed
     * result can be shown. Release the claim, stay running and retry later (same session key, so the
     * DB de-duplicates). Do NOT start the break: memory would move on while disk still holds the
     * study snapshot, and the next save would overwrite this settlement.
     */
    private void deferTerminalAfterFailedHandoff() {
        terminalStudySessionKey = null;
        timerHandler.removeCallbacks(tickRunnable);
        timerHandler.postDelayed(tickRunnable, HANDOFF_RETRY_MS);
        publishState();
    }

    /** 交接失败（暂停超时路径）：保持暂停态，稍后重试。Failed handoff on timeout: stay paused, retry. */
    private void deferPauseTimeoutAfterFailedHandoff() {
        terminalStudySessionKey = null;
        pauseTimeoutHandler.removeCallbacks(pauseTimeoutHandoffRetry);
        pauseTimeoutHandler.postDelayed(pauseTimeoutHandoffRetry, HANDOFF_RETRY_MS);
        publishState();
    }

    /** 终态后清空本轮学习的记账字段。Clear the study round's accounting fields after terminal. */
    private void clearStudyAccountingAfterTerminal() {
        sessionStartTime = 0L;
        plannedDurationMs = 0L;
        totalPausedElapsedMs = 0L;
        pauseStartElapsedRealtime = 0L;
    }

    /**
     * 结算前快照：有效专注 = planned − remaining；暂停含当前未结束段。
     */
    private SessionAccountingResult snapshotStudyAccounting() {
        // 运行中用 getTimeLeft()（基于 elapsedRealtime），避免字段节流导致门槛误判
        long remaining = Math.max(0L, getTimeLeft());
        long currentPause = isPaused ? resolveCurrentPauseElapsedMs() : 0L;
        return SessionAccountingPolicy.settle(
                plannedDurationMs,
                remaining,
                totalPausedElapsedMs,
                currentPause,
                isPaused,
                System.currentTimeMillis(),
                sessionStartTime);
    }

    /**
     * 当前这段暂停已持续多久（双时钟解析，兼容重启后 elapsed 归零）；非暂停态为 0。
     * Duration of the current pause (dual-clock, survives reboots); 0 when not paused.
     */
    private long resolveCurrentPauseElapsedMs() {
        if (!isPaused || pauseStartElapsedRealtime <= 0L) {
            return 0L;
        }
        return TimerSessionPolicy.resolvePauseElapsed(
                pauseStartElapsedRealtime,
                0L,
                SystemClock.elapsedRealtime(),
                System.currentTimeMillis());
    }

    // ---------------------------------------------------------------------------------------
    // 终态：用户结束 / 强制失败 / 切换账户 / Terminal: user stop / forced failure / account switch
    // ---------------------------------------------------------------------------------------

    /** 外部判定强制失败（ACTION_FORCE_FAIL）：按 FORCE_FAIL 结算并发出失败提醒。Forced failure with alert. */
    private void endSessionDueToLeave() {
        resetTimerInternal(true, true, SessionEndReason.FORCE_FAIL, true);
    }

    /** 用户主动结束（绑定调用）。User stop via the binder. */
    public void resetTimer() {
        resetTimer(SessionEndReason.USER_ABORT);
    }

    /** 按指定原因结束会话（USER_ABORT / ACCOUNT_SWITCH 等）。End the session for the given reason. */
    public void resetTimer(SessionEndReason reason) {
        resetTimerInternal(true, true, reason, false);
    }

    /**
     * 非自动终态的统一收尾：如有进行中的学习会话先结算并原子交接，再把全部状态清回空闲。
     * 交接失败时放弃本次重置、会话继续（宁可让用户再点一次，也不丢记录）。
     * Common wrap-up for non-automatic terminals: settle and hand off an active study session
     * first, then clear everything. If the handoff fails, abort the reset and keep the session.
     *
     * @param notifyListeners     是否回调监听者（否则只发布状态）/ call listeners or only publish
     * @param stopServiceWhenDone 结束后是否 stopSelf / stop the service afterwards
     * @param reason              结束原因，决定结算口径 / end reason driving the settle policy
     * @param forceFailAlert      是否发出失败提醒（仅强制失败）/ post the failure alert
     */
    private void resetTimerInternal(boolean notifyListeners,
                                    boolean stopServiceWhenDone,
                                    SessionEndReason reason,
                                    boolean forceFailAlert) {
        boolean wasActiveStudy = sessionType == 0
                && sessionStartTime > 0L
                && (isRunning || isPaused);
        // 在下方清空 sessionUserId 之前冻结归属。Freeze the owner before sessionUserId is cleared below.
        final String sessionOwnerUserId = sessionUserId;
        SettleOutcome outcome = SettleOutcome.DISCARD_FORCE;
        // 仅当本次调用真正执行了结算时才可能丢弃拦截记录；否则（空闲重置、会话已终结）不能删除
        // 上一轮已保存会话的拦截明细。
        // Block records may only be discarded when this call actually settled a session; an idle
        // reset or an already-terminated session must not delete a saved session's block records.
        boolean settledHere = false;

        if (wasActiveStudy) {
            if (!isCompletingSession.compareAndSet(false, true)) {
                AppLog.d(TAG, "Ignoring reset: settle already in progress");
                return;
            }
            try {
                if (claimStudyTerminal()) {
                    SessionEndReason endReason = reason != null ? reason : SessionEndReason.USER_ABORT;
                    StudySettle settle = settleStudySessionLocked(endReason);
                    outcome = settle.outcome;
                    if (settle.record != null
                            && !settlementCoordinator.commitTerminal(settle.record, null, 0L)) {
                        // 待保存的专注未确认落盘：放弃本次重置、会话继续，绝不能清快照丢记录。
                        // 存储层已回滚内存，不会残留这条"提前结束"待写记录（否则它可能随之后的写盘落盘，
                        // 进程死后被补写，盖过这轮的真实结果）。用户可再次结束。
                        // Persistence unconfirmed: abort this reset and keep the session. The store
                        // rolled memory back, so no early-end pending record lingers.
                        terminalStudySessionKey = null;
                        AppLog.e(TAG, "Reset aborted: settlement handoff failed");
                        publishState();
                        return;
                    }
                    settledHere = true;
                }
                // 不写 last_result（交接时传 null）：用户主动结束/切号时结果由 UI 当场反馈
                // （TimerViewModel 本地计算结果码），重置与"未读结算通知"解耦，避免之后重复弹窗。
                // No last_result (null in the handoff): on user stop/account switch the UI gives
                // immediate feedback (TimerViewModel computes the code locally), so reset stays
                // decoupled from the unread-result dialog and never pops it again later.
            } finally {
                isCompletingSession.set(false);
            }
        }

        cancelPauseTimeoutCheck();
        stopTimerLoop();
        boolean wasStudy = sessionType == 0;
        isRunning = false;
        isPaused = false;
        sessionUserId = "";
        pauseCount = 0;
        sessionPauseReasons.clear();
        pauseStartElapsedRealtime = 0L;
        plannedDurationMs = 0L;
        totalPausedElapsedMs = 0L;
        timeLeftInMillis = getDefaultStudyTimeMs();
        sessionType = 0;
        isLongBreak = false;
        awaitingPostBreakChoice = false;
        clearCurrentTask();
        clearCheckpoint();

        if (wasStudy) {
            if (settledHere && !outcome.shouldPersist()) {
                discardSessionBlockRecords(sessionOwnerUserId);
            }
            stopTimerBlocking();
            releaseStudyDnd();
        }

        if (notifyListeners) {
            notifyTimerTick(timeLeftInMillis);
            notifyTimerReset();
            notifyStateChanged();
        } else {
            publishState();
        }

        if (forceFailAlert) {
            notifyTimerFinish();
            dispatchSessionAlert(SessionAlert.SESSION_FAILED);
        }

        stopForeground(STOP_FOREGROUND_REMOVE);
        if (stopServiceWhenDone) {
            stopSelf();
        }
    }

    // ---------------------------------------------------------------------------------------
    // 结算：快照、决策、冻结 / Settlement: snapshot, decide, freeze
    // ---------------------------------------------------------------------------------------

    /**
     * 学习会话唯一结算入口（调用方须已持有 {@link #isCompletingSession} CAS）。
     * 先快照再决策，再<b>冻结</b>为不可变记录；本方法不写任何存储，持久化由调用方经
     * {@link SessionSettlementCoordinator#commitTerminal} 原子交接。
     * <p>
     * Single settlement entry (caller holds the CAS): snapshot, decide, then FREEZE into an
     * immutable record. Writes nothing; the caller hands it off atomically via the coordinator.
     */
    private StudySettle settleStudySessionLocked(SessionEndReason reason) {
        boolean isStudy = sessionType == 0 && sessionStartTime > 0L;
        SessionAccountingResult accounting = isStudy ? snapshotStudyAccounting() : null;
        long activeMs = accounting != null ? accounting.activeDurationMs : 0L;
        boolean strict = pomodoroSettingsRepository.getSettings().strictPomodoro;
        SessionEndReason endReason = reason != null ? reason : SessionEndReason.FORCE_FAIL;
        SettleOutcome outcome = SessionSettlePolicy.decide(endReason, strict, activeMs, isStudy);
        SessionSettlement record = accounting != null
                ? freezeSettlement(outcome, endReason, accounting)
                : null;
        return new StudySettle(outcome, record);
    }

    /** 结算决策与（可选的）冻结记录。Settle decision plus the optional frozen record. */
    private static final class StudySettle {
        final SettleOutcome outcome;
        /** 仅可落库结果非 null。Non-null only for persistable outcomes. */
        @Nullable
        final SessionSettlement record;

        StudySettle(SettleOutcome outcome, @Nullable SessionSettlement record) {
            this.outcome = outcome;
            this.record = record;
        }
    }

    /** 当前学习有效专注毫秒（供 UI Preview，与结算快照算法一致）。 */
    public long getActiveFocusDurationMs() {
        if (sessionType != 0 || sessionStartTime <= 0L || (!isRunning && !isPaused)) {
            return 0L;
        }
        return snapshotStudyAccounting().activeDurationMs;
    }

    /**
     * 把可落库的结算冻结为不可变记录。字段取值与原 {@code persistSettleOutcome} 完全一致：
     * 暂停原因在此规范化，失败记录的超时原因文案在此取快照（重放时语言可能已切换）。
     * 归属用户取会话冻结的 {@link #sessionUserId}，不回退到"当前账户"以外的来源。
     * <p>
     * Freeze a persistable settlement. Values are identical to the former persistSettleOutcome;
     * reasons are normalised and the timeout text is captured now (the locale may change before a
     * replay). The owner is the session's frozen user.
     *
     * @return 不落库的结果返回 null / null for non-persistable outcomes
     */
    @Nullable
    private SessionSettlement freezeSettlement(SettleOutcome outcome,
                                               SessionEndReason endReason,
                                               SessionAccountingResult accounting) {
        if (outcome == null || !outcome.shouldPersist()) {
            return null;
        }
        List<String> reasons = PauseReasonPolicy.normalizeForPersist(
                sessionPauseReasons, pauseCount,
                getString(R.string.timer_pause_reason_unfilled));
        int pauses = Math.max(0, pauseCount);
        String headline;
        if (outcome.isFailureShape()) {
            String timeoutReason = getString(R.string.timer_pause_reason_timeout);
            List<String> failReasons = new ArrayList<>(reasons);
            if (!failReasons.contains(timeoutReason)) {
                failReasons.add(timeoutReason);
            }
            reasons = failReasons;
            headline = timeoutReason;
            pauses = Math.max(pauseCount, 1);
        } else if (outcome == SettleOutcome.COMPLETE) {
            headline = reasons.isEmpty() ? null : reasons.get(reasons.size() - 1);
        } else {
            headline = null;
        }
        return SessionSettlement.builder()
                .session(getSessionUserIdOrActive(), sessionStartTime)
                .result(outcome, endReason)
                .durations(accounting.activeDurationMs, accounting.pausedDurationMs,
                        accounting.plannedDurationMs, accounting.endTimeMs)
                .task(currentTaskId, currentSubTaskId, currentCategory, currentTags)
                .pauses(pauses, reasons, headline)
                .build();
    }

    /** 结算结果 → 未读结果码（恢复弹窗用）。Settle outcome to unread-result code. */
    private static String resultCodeForOutcome(SettleOutcome outcome) {
        if (outcome == null) {
            return ActiveSessionStore.RESULT_NONE;
        }
        switch (outcome) {
            case SAVE_EARLY_END:
                return ActiveSessionStore.RESULT_EARLY_ENDED;
            case DISCARD_SHORT:
                return ActiveSessionStore.RESULT_DISCARDED_SHORT;
            case DISCARD_STRICT:
                return ActiveSessionStore.RESULT_DISCARDED_STRICT;
            case SAVE_FAILED_COUNTED:
            case SAVE_FAILED_RECORD_ONLY:
                return ActiveSessionStore.RESULT_FAILED_TIMEOUT;
            case COMPLETE:
                return ActiveSessionStore.RESULT_COMPLETED;
            default:
                return ActiveSessionStore.RESULT_NONE;
        }
    }

    // ---------------------------------------------------------------------------------------
    // 前台服务声明 / Foreground service promotion
    // ---------------------------------------------------------------------------------------

    /**
     * 使用 specialUse 前台服务类型，支持长时间番茄钟，避免 shortService 3 分钟超时 ANR。
     */
    private void startForegroundWithNotification() {
        enterForeground(createNotification());
    }

    /**
     * 进入/刷新前台（同一通知 ID 重复调用即更新通知）。Android 12+ 在后台不允许启动前台服务时，
     * 记录告警后以普通服务继续运行：会话不中断，进程死亡仍由 Alarm 兜底；其他异常照常抛出。
     * Enter/refresh the foreground (same id updates the notification). If Android 12+ refuses a
     * background FGS start, log and keep running as a plain service (alarms remain the fallback).
     */
    private void enterForeground(Notification notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startForeground(
                            NOTIFICATION_ID_ONGOING,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    );
                } else {
                    startForeground(NOTIFICATION_ID_ONGOING, notification);
                }
            } else {
                startForeground(NOTIFICATION_ID_ONGOING, notification);
            }
        } catch (RuntimeException e) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isForegroundStartNotAllowed(e)) {
                AppLog.w(TAG, "Unable to promote timer service to foreground while app is in background", e);
                return;
            }
            throw e;
        }
    }

    /** 沿异常链查找 ForegroundServiceStartNotAllowedException。Walk the cause chain. */
    private static boolean isForegroundStartNotAllowed(Throwable throwable) {
        while (throwable != null) {
            if (throwable instanceof android.app.ForegroundServiceStartNotAllowedException) {
                return true;
            }
            throwable = throwable.getCause();
        }
        return false;
    }

    // ---------------------------------------------------------------------------------------
    // 通知与提醒（实现已搬至 TimerNotificationFactory / TimerAlertDispatcher，此处只传入当前状态）
    // Notifications & alerts: implementations live in the factory/dispatcher; we pass state in.
    // ---------------------------------------------------------------------------------------

    /** 以当前状态构造进行中通知（暂停态附带暂停剩余时长）。Build the ongoing notification from current state. */
    private Notification createNotification() {
        long pauseRemaining = 0L;
        if (isPaused && pauseStartElapsedRealtime > 0L) {
            pauseRemaining = Math.max(0L,
                    PAUSE_TIMEOUT - (SystemClock.elapsedRealtime() - pauseStartElapsedRealtime));
        }
        return notificationFactory.buildOngoing(
                sessionType, isLongBreak, isRunning, isPaused, getTimeLeft(), pauseRemaining, canPause());
    }

    /** 服务已启动但无活跃计时时的占位通知（满足 startForeground 时限）。 */
    private Notification createIdleNotification() {
        return notificationFactory.buildIdle();
    }

    /** 阶段切换提醒（手动路径）。Phase alert, manual context. */
    private void dispatchSessionAlert(SessionAlert alert) {
        dispatchSessionAlert(alert, false);
    }

    /**
     * @param autoStartContext 仅用于 STUDY_STARTED / BREAK_ENDED：休息结束后自动开始下一轮时为 true。
     */
    private void dispatchSessionAlert(SessionAlert alert, boolean autoStartContext) {
        alertDispatcher.dispatch(alert, autoStartContext, isLongBreak);
    }

    // ---------------------------------------------------------------------------------------
    // 磁盘快照与监听者通知 / Checkpoint and listener fan-out
    // ---------------------------------------------------------------------------------------

    /** 将会话快照写入磁盘，供进程回收后恢复。 */
    private void saveCheckpoint() {
        if (!isRunning && !isPaused && !awaitingPostBreakChoice) {
            return;
        }
        ActiveSessionStore.save(
                this,
                getSessionUserIdOrActive(),
                sessionStartTime,
                sessionGeneration,
                timerEndElapsedRealtime,
                getTimeLeft(),
                isRunning,
                isPaused,
                sessionType,
                sessionStartTime,
                pauseCount,
                pauseStartElapsedRealtime,
                plannedDurationMs,
                totalPausedElapsedMs,
                currentTaskId,
                currentSubTaskId,
                currentTaskTitle,
                currentCategory,
                currentTags,
                SessionPauseUtils.encodeReasons(sessionPauseReasons),
                isLongBreak,
                awaitingPostBreakChoice
        );
    }

    /** 运行中按固定间隔节流落盘，避免每秒写盘。Throttled checkpoint while running. */
    private void maybeSaveCheckpointThrottled() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastCheckpointSaveElapsed >= CHECKPOINT_SAVE_INTERVAL_MS) {
            lastCheckpointSaveElapsed = now;
            saveCheckpoint();
        }
    }

    /** 清除磁盘快照并取消全部兜底 Alarm（会话已彻底结束时调用）。Clear the checkpoint and all alarms. */
    private void clearCheckpoint() {
        ActiveSessionStore.clear(this);
        TimerAlarmScheduler.cancelAll(this);
    }

    /**
     * 状态发生"结构性"变化（开始/暂停/恢复/阶段切换）时调用：发布状态 + 立即落盘 + 回调监听者。
     * 每秒 tick 不走这里（只发布不落盘），以控制写盘频率。
     * Structural change: publish, persist immediately, call listeners. Ticks do not come here.
     */
    private void notifyStateChanged() {
        publishState();
        saveCheckpoint();
        for (TimerListener listener : listeners) {
            listener.onTimerStateChanged();
        }
    }

    /** 每秒进度：仅发布状态并回调监听者。Per-second progress: publish and call listeners. */
    private void notifyTimerTick(long millis) {
        publishState();
        for (TimerListener listener : listeners) {
            listener.onTimerTick(millis);
        }
    }

    private void notifyTimerFinish() {
        publishState();
        for (TimerListener listener : listeners) {
            listener.onTimerFinish();
        }
    }

    private void notifyTimerReset() {
        publishState();
        for (TimerListener listener : listeners) {
            listener.onTimerReset();
        }
    }

    /**
     * 刷新进行中通知：运行/暂停时经 startForeground 刷新（保持前台）；否则仅在有通知权限时普通更新。
     * Refresh the ongoing notification: via startForeground while running/paused, otherwise a plain
     * notify only if notification permission is granted.
     */
    private void updateNotification() {
        Notification notification = createNotification();
        if (isRunning || isPaused) {
            // 运行/暂停均通过 startForeground 刷新，保持轻量 FGS
            startForegroundWithNotification();
            return;
        }
        NotificationManagerCompat manager = NotificationManagerCompat.from(this);
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            manager.notify(NOTIFICATION_ID_ONGOING, notification);
        }
    }

    // ---------------------------------------------------------------------------------------
    // 生命周期：任务移除与销毁 / Lifecycle: task removal and destruction
    // ---------------------------------------------------------------------------------------

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户划掉最近任务时落盘，便于下次启动恢复
        saveCheckpoint();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        // 释放门禁：迟到的初始化回调不得再操作已销毁的 Service；排队命令无需保留（磁盘快照与 Alarm 仍在）。
        // Release the gate: late init callbacks must not touch a destroyed service; queued
        // commands need not survive (checkpoint and alarms are still on disk).
        if (commandGate != null) {
            commandGate.dispose();
        }
        if (timerHandler != null) {
            timerHandler.removeCallbacks(deferredForegroundGrace);
        }
        unregisterLockScreenReceiver();
        if (lockScreenPresenter != null) {
            lockScreenPresenter.teardown();
        }
        boolean sessionActive = isRunning || isPaused || awaitingPostBreakChoice;
        if (sessionActive) {
            saveCheckpoint();
            // 只停 Handler，保留 Alarm 作为进程死后兜底
            stopHandlerTicksOnly();
            stopPauseTimeoutHandlerOnly();
        } else if (ActiveSessionStore.hasActiveSession(this)) {
            // 内存空闲但磁盘仍有会话（命令尚在排队、他人快照被忽略、过期 Alarm 被忽略等）：
            // 这些 Alarm 属于磁盘会话，是进程死后唯一兜底，不能随本实例销毁而取消。
            // Memory idle but a session is still on disk (commands queued, foreign snapshot or
            // stale alarm ignored): its alarms are the only post-death fallback; keep them.
            stopHandlerTicksOnly();
            stopPauseTimeoutHandlerOnly();
        } else {
            cancelPauseTimeoutCheck();
            stopTimerLoop();
        }
        listeners.clear();

        if (!isRunning && !isPaused) {
            NotificationManagerCompat manager = NotificationManagerCompat.from(this);
            manager.cancel(NOTIFICATION_ID_ONGOING);
            TimerAlertDispatcher.cancelAllAlertNotifications(manager);
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------------------------------
    // 绑定接口：计时页可见性（转发给锁屏展示器） / Binder API: timer UI visibility (forwarded to the lock-screen presenter)
    // ---------------------------------------------------------------------------------------

    /** 普通计时页进入前台（抑制锁屏页强拉回）。 */
    public void notifyTimerUiResumed() {
        if (lockScreenPresenter != null) {
            lockScreenPresenter.onNormalTimerUiResumed();
        }
    }

    /**
     * 普通计时页离开前台。
     * @param dueToConfigChange 配置变更（旋转等）不触发强拉回
     */
    public void notifyTimerUiStopped(boolean dueToConfigChange) {
        if (lockScreenPresenter != null) {
            lockScreenPresenter.onNormalTimerUiStopped(dueToConfigChange);
        }
    }

    /** 锁屏专用计时页进入前台。 */
    public void notifyLockScreenUiResumed() {
        if (lockScreenPresenter != null) {
            lockScreenPresenter.onLockScreenUiResumed();
        }
    }

    /** 锁屏专用计时页离开前台。 */
    public void notifyLockScreenUiStopped(boolean dueToConfigChange) {
        if (lockScreenPresenter != null) {
            lockScreenPresenter.onLockScreenUiStopped(dueToConfigChange);
        }
    }

    /** 用户在锁屏计时页长按解锁，抑制立即再次强拉回。 */
    public void notifyUserRequestedUnlock() {
        if (lockScreenPresenter != null) {
            lockScreenPresenter.onUserRequestedUnlock();
        }
    }

    public boolean isLockScreenFullscreenEnabled() {
        return timerSettingsRepository != null
                && timerSettingsRepository.isLockScreenFullscreenEnabled();
    }

    // ---------------------------------------------------------------------------------------
    // 绑定接口：监听者、状态查询、当前任务 / Binder API: listeners, state queries, current task
    // ---------------------------------------------------------------------------------------

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    /** 注册监听者并立即回放一次当前状态（兼容接口；新代码请观察 TimerStateRepository）。Legacy listener. */
    public void addListener(TimerListener listener) {
        if (listener == null) {
            return;
        }
        listeners.addIfAbsent(listener);
        listener.onTimerTick(getTimeLeft());
        listener.onTimerStateChanged();
        publishState();
    }

    public void removeListener(TimerListener listener) {
        listeners.remove(listener);
    }

    /** @deprecated 请使用 {@link #addListener(TimerListener)} / {@link #removeListener(TimerListener)} */
    @Deprecated
    public void setListener(TimerListener listener) {
        listeners.clear();
        if (listener != null) {
            addListener(listener);
        }
    }

    public void publishStateForSync() {
        publishState();
    }

    public boolean isRunning() {
        return isRunning;
    }

    public boolean isPaused() {
        return isPaused;
    }

    public boolean isCurrentPauseReasonSettled() {
        return PauseReasonPolicy.isCurrentReasonSettled(sessionPauseReasons, pauseCount);
    }

    public PauseReasonPromptMode getPauseReasonPromptMode() {
        return timerSettingsRepository.getPauseReasonPromptMode();
    }

    public int getPauseCount() {
        return pauseCount;
    }

    public int getRemainingPauseCount() {
        int maxPauseCount = timerSettingsRepository.getMaxPauseCount();
        return Math.max(0, maxPauseCount - pauseCount);
    }

    public boolean canPause() {
        return sessionType == 0 && pauseCount < timerSettingsRepository.getMaxPauseCount();
    }

    /** 剩余毫秒：运行中按终点实时计算，否则返回冻结值。Remaining ms: live while running, frozen otherwise. */
    public long getTimeLeft() {
        if (isRunning) {
            return Math.max(0L, timerEndElapsedRealtime - SystemClock.elapsedRealtime());
        }
        return timeLeftInMillis;
    }

    public int getSessionType() {
        return sessionType;
    }

    public boolean isLongBreak() {
        return isLongBreak;
    }

    public boolean isAwaitingPostBreakChoice() {
        return awaitingPostBreakChoice;
    }

    public void setCurrentTask(int taskId, String category, String tags) {
        setCurrentTask(taskId, null, category, tags, -1);
    }

    public void setCurrentTask(int taskId, String title, String category, String tags) {
        setCurrentTask(taskId, title, category, tags, -1);
    }

    /**
     * 绑定当前任务信息（随结算记录写入）。仅在有活跃会话时才会真正落盘（见 {@link #saveCheckpoint}）。
     * Attach task info (written with the settlement record); persisted only with an active session.
     */
    public void setCurrentTask(int taskId, String title, String category, String tags, int subTaskId) {
        this.currentTaskId = taskId;
        this.currentSubTaskId = subTaskId;
        this.currentTaskTitle = title != null ? title : "";
        this.currentCategory = category != null ? category : CategoryDefaults.getDefault();
        this.currentTags = tags != null ? tags : "";
        saveCheckpoint();
    }

    public void clearCurrentTask() {
        currentTaskId = -1;
        currentSubTaskId = -1;
        currentTaskTitle = "";
        currentCategory = CategoryDefaults.getDefault();
        currentTags = "";
    }

    public String getCurrentTaskTitle() {
        return currentTaskTitle;
    }

    public int getCurrentTaskId() {
        return currentTaskId;
    }

    // ---------------------------------------------------------------------------------------
    // 学习阶段联动：应用拦截与勿扰 / Study-phase side effects: app blocking and DND
    // ---------------------------------------------------------------------------------------

    /**
     * 学习阶段挂上计时联动屏蔽源，并把 sessionStartTime 写入拦截服务以便记账。
     * 「番茄内自动屏蔽」开启时会主动启动屏蔽；「我的」独立屏蔽已在跑时仅挂会话键，
     * 避免拦了应用却因缺少 SOURCE_TIMER 而不落库。
     */
    private void maybeStartTimerBlocking() {
        if (sessionType != 0 || isPaused || !isRunning) {
            return;
        }
        if (sessionStartTime <= 0L) {
            return;
        }
        // 与 BlockingRecoveryPolicy 同一产品语义：自动屏蔽 / 已在监控 / 独立意图 ON
        // 运行中以内存会话为准；Sticky 空 Intent 路径读 checkpoint + Policy。
        boolean autoBlock = timerSettingsRepository.isAutoBlockDuringPomodoroEnabled();
        boolean monitoringAlreadyOn = AppBlockingServiceUtils.isServiceRunning(this);
        boolean standalonePrefsOn = AppContainer.getInstance(this)
                .getUserAppBlockingRepository()
                .isEnabledForCurrentUser();
        if (!autoBlock && !monitoringAlreadyOn && !standalonePrefsOn) {
            return;
        }
        if (!PermissionUtils.hasAllAppBlockingPermissions(this)) {
            return;
        }
        AppBlockingServiceUtils.startTimerBlocking(this, sessionStartTime);
    }

    private void stopTimerBlocking() {
        AppBlockingServiceUtils.stopTimerBlocking(this);
    }

    /**
     * 学习 running 时按偏好尝试启用勿扰；休息/暂停不调用。
     * 已 owned 时 Helper 只 re-apply、不重采样（进程恢复安全）。
     */
    private void syncStudyDndForRunning() {
        if (sessionType != 0 || isPaused || !isRunning) {
            return;
        }
        FocusDndHelper.maybeEnableDnd(this, timerSettingsRepository.isDndDuringFocusEnabled());
    }

    /**
     * 学习暂停或会话结束时无条件恢复开局勿扰状态（即使用户中途手动改过也写回原状态）；幂等。
     */
    private void releaseStudyDnd() {
        FocusDndHelper.restoreDnd(this);
    }

    /**
     * 丢弃本轮学习的应用拦截明细（结算结果为不保存时调用）。
     * 使用会话冻结的归属账户：不得在切号/退出后回退到"当前用户"（会删错账户，或在访客态抛异常）。
     * Discard this round's block records (called when the outcome is not persisted). Uses the
     * session's frozen owner; never falls back to the "current user" after an account switch or
     * logout (wrong account, or an exception in guest state).
     *
     * @param ownerUserId 会话归属账户；为空时跳过 / session owner; skipped when empty
     */
    private void discardSessionBlockRecords(@Nullable String ownerUserId) {
        if (sessionStartTime <= 0L || ownerUserId == null || ownerUserId.isEmpty()) {
            return;
        }
        sessionBlockRecordRepository.deleteSessionRecords(ownerUserId, sessionStartTime);
    }
}
