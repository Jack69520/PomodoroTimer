package com.skyinit.pomodorotimer.data.repository;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.skyinit.pomodorotimer.domain.timer.RecoveryResultCodes;
import com.skyinit.pomodorotimer.domain.timer.SessionPhase;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.domain.timer.TimerSessionPolicy;
import com.skyinit.pomodorotimer.util.AppLog;
import com.skyinit.pomodorotimer.util.CategoryDefaults;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 进行中番茄钟会话的磁盘快照，用于进程/服务被杀与重启后恢复。
 * <p>
 * 使用 elapsedRealtime + wall-clock 双时钟；{@code generation} 防止过期 Alarm 误结算。
 * 每次写入是一个 {@code commit()}，磁盘上只会是完整的旧文件或新文件。注意 commit() 返回 false 只表示
 * 持久化未确认：内存已被修改且不会自动回滚（终态交接对此做了补偿，见 {@link #commitTerminal}）。
 * 无 Room 依赖，与数据库版本无关。
 * <p>
 * Each write is one commit(), so the file is either wholly old or wholly new. A false commit only
 * means persistence was unconfirmed; memory was already changed (the terminal handoff compensates).
 */
public final class ActiveSessionStore {

    private static final String PREFS_NAME = "ActiveSessionPrefs";

    private static final String KEY_ACTIVE = "active";
    private static final String KEY_USER_ID = "user_id";
    private static final String KEY_SESSION_ID = "session_id";
    private static final String KEY_GENERATION = "generation";
    private static final String KEY_PHASE = "phase";
    private static final String KEY_TIMER_END_ELAPSED = "timer_end_elapsed";
    private static final String KEY_TIMER_END_WALL = "timer_end_wall";
    private static final String KEY_TIME_LEFT = "time_left";
    private static final String KEY_SAVED_AT_WALL = "saved_at_wall";
    private static final String KEY_RUNNING = "running";
    private static final String KEY_PAUSED = "paused";
    private static final String KEY_SESSION_TYPE = "session_type";
    private static final String KEY_SESSION_START = "session_start";
    private static final String KEY_PAUSE_COUNT = "pause_count";
    private static final String KEY_PAUSE_START_ELAPSED = "pause_start_elapsed";
    private static final String KEY_PAUSE_START_WALL = "pause_start_wall";
    private static final String KEY_PLANNED_DURATION = "planned_duration";
    private static final String KEY_TOTAL_PAUSED_ELAPSED = "total_paused_elapsed";
    private static final String KEY_TASK_ID = "task_id";
    private static final String KEY_SUB_TASK_ID = "sub_task_id";
    private static final String KEY_TASK_TITLE = "task_title";
    private static final String KEY_TASK_CATEGORY = "task_category";
    private static final String KEY_TASK_TAGS = "task_tags";
    private static final String KEY_PAUSE_REASONS = "pause_reasons";
    private static final String KEY_IS_LONG_BREAK = "is_long_break";
    private static final String KEY_AWAITING_POST_BREAK = "awaiting_post_break";
    private static final String KEY_LAST_RESULT = "last_result";
    private static final String KEY_LAST_RESULT_SESSION_ID = "last_result_session_id";
    /**
     * 待写记录键前缀：每条记录独立成键 {@code pending_settlement_<userId>_<startTime>}，
     * 新增与删除互不干扰，不存在对同一值"读-改-写"的竞态。
     * Prefix of pending-settlement keys; one key per record, so add/remove never race on a value.
     */
    private static final String KEY_PENDING_PREFIX = "pending_settlement_";
    /** 待写记录报警阈值（只报警，绝不丢弃）。Alarm threshold; records are never dropped. */
    static final int MAX_PENDING_WARN = 50;
    private static final String TAG = "ActiveSessionStore";
    /**
     * 让"终态交接（含失败回滚）"与"待写记录的读取/删除"互斥：diskIo 上的重放因此不会读到一条
     * 交接未确认、即将被回滚的记录。临界区只是内存 Map 读写与一次小文件 commit，主线程等待可忽略。
     * Makes the terminal handoff (including its rollback) mutually exclusive with pending-record
     * reads/removals, so a replay on diskIo never sees a record that is about to be rolled back.
     */
    private static final Object LOCK = new Object();

    /**
     * 有效专注满此时长才可保存为计入/留痕记录（与
     * {@link com.skyinit.pomodorotimer.domain.timer.SessionSettlePolicy#SAVE_ELIGIBLE_MS} 一致）。
     */
    public static final long SAVE_ELIGIBLE_MS =
            com.skyinit.pomodorotimer.domain.timer.SessionSettlePolicy.SAVE_ELIGIBLE_MS;

    /** 最近一次自动结算结果，供 UI 展示结果态（取值统一定义于 RecoveryResultCodes）。 */
    public static final String RESULT_NONE = RecoveryResultCodes.NONE;
    public static final String RESULT_COMPLETED = RecoveryResultCodes.COMPLETED;
    public static final String RESULT_FAILED_TIMEOUT = RecoveryResultCodes.FAILED_TIMEOUT;
    public static final String RESULT_BREAK_STARTED = RecoveryResultCodes.BREAK_STARTED;
    /** 用户提前结束并已保存专注时长。 */
    public static final String RESULT_EARLY_ENDED = RecoveryResultCodes.EARLY_ENDED;
    /** 有效专注不足门槛，已丢弃。 */
    public static final String RESULT_DISCARDED_SHORT = RecoveryResultCodes.DISCARDED_SHORT;
    /** 严格模式下用户结束，已丢弃。 */
    public static final String RESULT_DISCARDED_STRICT = RecoveryResultCodes.DISCARDED_STRICT;

    private ActiveSessionStore() {
    }

    /** 可恢复的会话快照。 */
    public static final class Checkpoint {
        public final String userId;
        public final long sessionId;
        public final int generation;
        public final SessionPhase phase;
        public final long timerEndElapsedRealtime;
        public final long timerEndWallClockMs;
        public final long timeLeftInMillis;
        public final long savedAtWallClockMs;
        public final boolean running;
        public final boolean paused;
        public final int sessionType;
        public final long sessionStartTime;
        public final int pauseCount;
        public final long pauseStartElapsedRealtime;
        public final long pauseStartWallClockMs;
        public final long plannedDurationMs;
        /** 已结束暂停段累计（不含当前未结束段）；旧 checkpoint 缺省为 0。 */
        public final long totalPausedElapsedMs;
        public final int taskId;
        public final int subTaskId;
        public final String taskTitle;
        public final String category;
        public final String tags;
        public final String pauseReasons;
        public final boolean isLongBreak;
        public final boolean awaitingPostBreakChoice;

        Checkpoint(String userId,
                   long sessionId,
                   int generation,
                   SessionPhase phase,
                   long timerEndElapsedRealtime,
                   long timerEndWallClockMs,
                   long timeLeftInMillis,
                   long savedAtWallClockMs,
                   boolean running,
                   boolean paused,
                   int sessionType,
                   long sessionStartTime,
                   int pauseCount,
                   long pauseStartElapsedRealtime,
                   long pauseStartWallClockMs,
                   long plannedDurationMs,
                   long totalPausedElapsedMs,
                   int taskId,
                   int subTaskId,
                   String taskTitle,
                   String category,
                   String tags,
                   String pauseReasons,
                   boolean isLongBreak,
                   boolean awaitingPostBreakChoice) {
            this.userId = userId != null ? userId : "";
            this.sessionId = sessionId;
            this.generation = generation;
            this.phase = phase != null ? phase : SessionPhase.IDLE;
            this.timerEndElapsedRealtime = timerEndElapsedRealtime;
            this.timerEndWallClockMs = timerEndWallClockMs;
            this.timeLeftInMillis = timeLeftInMillis;
            this.savedAtWallClockMs = savedAtWallClockMs;
            this.running = running;
            this.paused = paused;
            this.sessionType = sessionType;
            this.sessionStartTime = sessionStartTime;
            this.pauseCount = pauseCount;
            this.pauseStartElapsedRealtime = pauseStartElapsedRealtime;
            this.pauseStartWallClockMs = pauseStartWallClockMs;
            this.plannedDurationMs = plannedDurationMs;
            this.totalPausedElapsedMs = Math.max(0L, totalPausedElapsedMs);
            this.taskId = taskId;
            this.subTaskId = subTaskId;
            this.taskTitle = taskTitle != null ? taskTitle : "";
            this.category = category != null ? category : CategoryDefaults.getDefault();
            this.tags = tags != null ? tags : "";
            this.pauseReasons = pauseReasons != null ? pauseReasons : "";
            this.isLongBreak = isLongBreak;
            this.awaitingPostBreakChoice = awaitingPostBreakChoice;
        }

        public boolean belongsToUser(String activeUserId) {
            if (activeUserId == null || activeUserId.isEmpty()) {
                return false;
            }
            return activeUserId.equals(userId);
        }
    }

    public static boolean hasActiveSession(Context context) {
        return prefs(context).getBoolean(KEY_ACTIVE, false);
    }

    public static Checkpoint load(Context context) {
        SharedPreferences prefs = prefs(context);
        if (!prefs.getBoolean(KEY_ACTIVE, false)) {
            return null;
        }
        boolean running = prefs.getBoolean(KEY_RUNNING, false);
        boolean paused = prefs.getBoolean(KEY_PAUSED, false);
        int sessionType = prefs.getInt(KEY_SESSION_TYPE, 0);
        boolean awaiting = prefs.getBoolean(KEY_AWAITING_POST_BREAK, false);
        String phaseName = prefs.getString(KEY_PHASE, null);
        SessionPhase phase;
        if (phaseName != null) {
            try {
                phase = SessionPhase.valueOf(phaseName);
            } catch (IllegalArgumentException e) {
                phase = SessionPhase.fromFlags(running, paused, sessionType, awaiting);
            }
        } else {
            phase = SessionPhase.fromFlags(running, paused, sessionType, awaiting);
        }
        long sessionStart = prefs.getLong(KEY_SESSION_START, 0L);
        long sessionId = prefs.getLong(KEY_SESSION_ID, sessionStart);
        return new Checkpoint(
                prefs.getString(KEY_USER_ID, ""),
                sessionId,
                prefs.getInt(KEY_GENERATION, 0),
                phase,
                prefs.getLong(KEY_TIMER_END_ELAPSED, 0L),
                prefs.getLong(KEY_TIMER_END_WALL, 0L),
                prefs.getLong(KEY_TIME_LEFT, 0L),
                prefs.getLong(KEY_SAVED_AT_WALL, 0L),
                running,
                paused,
                sessionType,
                sessionStart,
                prefs.getInt(KEY_PAUSE_COUNT, 0),
                prefs.getLong(KEY_PAUSE_START_ELAPSED, 0L),
                prefs.getLong(KEY_PAUSE_START_WALL, 0L),
                prefs.getLong(KEY_PLANNED_DURATION, 0L),
                prefs.getLong(KEY_TOTAL_PAUSED_ELAPSED, 0L),
                prefs.getInt(KEY_TASK_ID, -1),
                prefs.getInt(KEY_SUB_TASK_ID, -1),
                prefs.getString(KEY_TASK_TITLE, ""),
                prefs.getString(KEY_TASK_CATEGORY, CategoryDefaults.getDefault()),
                prefs.getString(KEY_TASK_TAGS, ""),
                prefs.getString(KEY_PAUSE_REASONS, ""),
                prefs.getBoolean(KEY_IS_LONG_BREAK, false),
                awaiting
        );
    }

    public static void save(Context context,
                            String userId,
                            long sessionId,
                            int generation,
                            long timerEndElapsedRealtime,
                            long timeLeftInMillis,
                            boolean running,
                            boolean paused,
                            int sessionType,
                            long sessionStartTime,
                            int pauseCount,
                            long pauseStartElapsedRealtime,
                            long plannedDurationMs,
                            long totalPausedElapsedMs,
                            int taskId,
                            int subTaskId,
                            String taskTitle,
                            String category,
                            String tags,
                            String pauseReasons,
                            boolean isLongBreak,
                            boolean awaitingPostBreakChoice) {
        long nowElapsed = SystemClock.elapsedRealtime();
        long nowWall = System.currentTimeMillis();
        long endWall = 0L;
        if (running && timeLeftInMillis > 0L) {
            endWall = nowWall + timeLeftInMillis;
        } else if (running && timerEndElapsedRealtime > nowElapsed) {
            endWall = nowWall + (timerEndElapsedRealtime - nowElapsed);
        }
        long pauseWall = paused && pauseStartElapsedRealtime > 0L
                ? nowWall - Math.max(0L, nowElapsed - pauseStartElapsedRealtime)
                : (paused ? nowWall : 0L);
        SessionPhase phase = SessionPhase.fromFlags(running, paused, sessionType, awaitingPostBreakChoice);
        long sid = sessionId > 0L ? sessionId : sessionStartTime;

        prefs(context).edit()
                .putBoolean(KEY_ACTIVE, true)
                .putString(KEY_USER_ID, userId != null ? userId : "")
                .putLong(KEY_SESSION_ID, sid)
                .putInt(KEY_GENERATION, generation)
                .putString(KEY_PHASE, phase.name())
                .putLong(KEY_TIMER_END_ELAPSED, timerEndElapsedRealtime)
                .putLong(KEY_TIMER_END_WALL, endWall)
                .putLong(KEY_TIME_LEFT, timeLeftInMillis)
                .putLong(KEY_SAVED_AT_WALL, nowWall)
                .putBoolean(KEY_RUNNING, running)
                .putBoolean(KEY_PAUSED, paused)
                .putInt(KEY_SESSION_TYPE, sessionType)
                .putLong(KEY_SESSION_START, sessionStartTime)
                .putInt(KEY_PAUSE_COUNT, pauseCount)
                .putLong(KEY_PAUSE_START_ELAPSED, pauseStartElapsedRealtime)
                .putLong(KEY_PAUSE_START_WALL, pauseWall)
                .putLong(KEY_PLANNED_DURATION, plannedDurationMs)
                .putLong(KEY_TOTAL_PAUSED_ELAPSED, Math.max(0L, totalPausedElapsedMs))
                .putInt(KEY_TASK_ID, taskId)
                .putInt(KEY_SUB_TASK_ID, subTaskId)
                .putString(KEY_TASK_TITLE, taskTitle != null ? taskTitle : "")
                .putString(KEY_TASK_CATEGORY, category != null ? category : CategoryDefaults.getDefault())
                .putString(KEY_TASK_TAGS, tags != null ? tags : "")
                .putString(KEY_PAUSE_REASONS, pauseReasons != null ? pauseReasons : "")
                .putBoolean(KEY_IS_LONG_BREAK, isLongBreak)
                .putBoolean(KEY_AWAITING_POST_BREAK, awaitingPostBreakChoice)
                // 新会话覆盖旧未读结算结果，避免冷启动误弹过期弹窗
                .remove(KEY_LAST_RESULT)
                .remove(KEY_LAST_RESULT_SESSION_ID)
                .commit();
    }

    /**
     * 清除活动快照与 {@code last_result}，<b>保留待写记录</b>。
     * <p>
     * 不保留 last_result：用户主动结束/重置与「未读结算通知」解耦（结束时由界面即时反馈）；需要展示的结果只通过
     * {@link #commitTerminal} / {@link #markSettledResult} 写入。待写记录必须保留：它代表已确定、
     * 尚未落库的专注，切号/退出/重置都会走到这里，若一并清除就会丢记录。
     * <p>
     * Clears the active checkpoint and {@code last_result} but KEEPS pending settlements: they are
     * decided-but-unwritten focus sessions, and account switch/logout/reset all reach this method.
     *
     * @return 是否已确认持久化（false 时内存已清除，磁盘可能仍为旧快照）/
     *         whether persistence was confirmed (on false memory is cleared, disk may be old)
     */
    public static boolean clear(Context context) {
        SharedPreferences prefs = prefs(context);
        return removeNonPendingKeys(prefs, prefs.edit()).commit();
    }

    /**
     * 记录自动结算结果供 UI 展示，并清除进行中快照（单次 commit）。无待写记录的结算使用。
     * Record an automatic result for the UI and clear the checkpoint in a single commit. Used when
     * there is nothing to persist.
     *
     * @return 同 {@link #commitTerminal}：false 表示未确认且内存已回滚 / same as commitTerminal
     */
    public static boolean markSettledResult(Context context, long sessionId, String result) {
        return commitTerminal(context, null, result, sessionId);
    }

    /**
     * 学习会话终态的原子交接：一个 {@link SharedPreferences.Editor}、一次 {@code commit()} 内完成
     * "删除活动快照 + 写入待写记录 + 写入/清除 last_result"。
     * <p>
     * 为什么必须是同一次 commit：若先清快照再写待写记录，进程死在两者之间就同时失去"重新结算的依据"
     * 与"已结算的结果"，这次专注就永久消失；反过来先写记录再清快照，死在中间则会重复结算。
     * 一次 commit 写出的是一个完整文件，磁盘上只会是"全部旧"或"全部新"。
     * <p>
     * <b>返回 false 的真实含义：持久化未确认，不代表什么都没改。</b>Android 的 commit() 先改当前进程的
     * 内存 Map、再写磁盘；磁盘写入失败（磁盘上仍是旧文件）或等待被中断（写入仍可能在后台完成）时返回
     * false，内存不会自动回滚。若不处理，当前进程会看到"快照已没、待写记录与结果已在"，而调用方仍保持
     * 原会话：界面可能展示一个尚未成立的结果，未成立的待写记录也可能随之后任意一次成功写盘落盘。
     * 因此失败时本方法立即把本次涉及的键恢复为提交前的值（补偿写），保证返回 false 后当前进程看到的仍是
     * 旧状态，调用方可安全地保持原状态并稍后重试。
     * <p>
     * 补偿写之后的磁盘状态：磁盘写失败时本来就是旧文件，与回滚后的内存一致；等待被中断而原写入其实落盘时，
     * 补偿写排在它之后，会把磁盘也写回旧状态。极端情况下补偿写本身也未落盘，磁盘停在"已交接"状态——
     * 这仍是合法的已结算状态（重启后补写记录、展示结果），不会丢失专注。
     * <p>
     * 并发：主线程调用。补偿写在同一次调用内同步完成；界面对 last_result 的监听只投递检查任务（下一轮
     * 消息才读取），因此读不到中间状态。diskIo 上的重放读取待写记录时与本方法互斥（{@link #LOCK}），
     * 同样读不到未确认的记录。
     * <p>
     * Atomic terminal handoff (checkpoint delete + pending write + result) in one editor/commit.
     * {@code false} means persistence was NOT confirmed, not that nothing changed: the platform
     * applies edits to the in-memory map before writing the file and never rolls memory back. On
     * failure this method therefore restores every touched key to its pre-commit value, so after
     * {@code false} the process still sees the old state and the caller can keep its state and
     * retry. Main thread; mutually exclusive with pending-record reads on diskIo via {@link #LOCK}.
     *
     * @param pending             待写记录；丢弃类结果为 null / pending record, null for discards
     * @param lastResult          要写入的未读结果；null 表示清除 / result to store, null clears it
     * @param lastResultSessionId 结果对应的会话 ID / session id of the result
     * @return true 表示已确认持久化；false 表示未确认，且当前进程内存已回滚到提交前 /
     *         true if persisted; false if unconfirmed, with in-memory state rolled back
     */
    public static boolean commitTerminal(Context context,
                                         @Nullable SessionSettlement pending,
                                         @Nullable String lastResult,
                                         long lastResultSessionId) {
        SharedPreferences prefs = prefs(context);
        synchronized (LOCK) {
            // getAll() 返回副本：作为回滚依据。getAll() returns a copy: the rollback baseline.
            Map<String, ?> before = new HashMap<>(prefs.getAll());
            String newPendingKey = pending != null
                    ? pendingKey(pending.userId, pending.sessionStartTime)
                    : null;
            SharedPreferences.Editor editor = removeNonPendingKeys(prefs, prefs.edit());
            if (pending != null) {
                int existing = countPendingKeys(prefs);
                if (existing >= MAX_PENDING_WARN) {
                    // 上限只用于报警：丢弃任何一条都等于静默丢失专注记录。
                    // The cap only raises an alarm; dropping any record would silently lose focus.
                    AppLog.e(TAG, "SETTLEMENT_BACKLOG pending=" + existing + " (>= " + MAX_PENDING_WARN
                            + "); keeping all records");
                }
                editor.putString(newPendingKey, PendingSettlementCodec.encode(pending));
            }
            if (lastResult != null) {
                editor.putString(KEY_LAST_RESULT, lastResult)
                        .putLong(KEY_LAST_RESULT_SESSION_ID, lastResultSessionId);
            }
            if (editor.commit()) {
                return true;
            }
            rollbackUnconfirmedTerminal(prefs, before, newPendingKey);
            return false;
        }
    }

    /**
     * 把交接涉及的键恢复为提交前的值：全部非待写键（快照与结果）以及本次写入的待写键；
     * 其他待写记录不碰。调用方须持有 {@link #LOCK}。
     * Restore every key the handoff touched (all non-pending keys plus the new pending key) to
     * its pre-commit value; other pending records are left alone. Caller holds {@link #LOCK}.
     */
    private static void rollbackUnconfirmedTerminal(SharedPreferences prefs,
                                                    Map<String, ?> before,
                                                    @Nullable String newPendingKey) {
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : prefs.getAll().keySet()) {
            if (!isPendingKey(key) && !before.containsKey(key)) {
                editor.remove(key);
            }
        }
        for (Map.Entry<String, ?> e : before.entrySet()) {
            if (!isPendingKey(e.getKey())) {
                putTyped(editor, e.getKey(), e.getValue());
            }
        }
        if (newPendingKey != null) {
            if (before.containsKey(newPendingKey)) {
                putTyped(editor, newPendingKey, before.get(newPendingKey));
            } else {
                editor.remove(newPendingKey);
            }
        }
        boolean persisted = editor.commit();
        // 补偿写只要求内存恢复；其持久化结果仅用于诊断。The rollback only needs memory restored.
        AppLog.e(TAG, "SETTLEMENT_UNCONFIRMED handoff not persisted; in-memory state rolled back"
                + " (rollback persisted=" + persisted + ")");
    }

    /** 按原类型写回一个值（SharedPreferences 只存这几种类型）。Write back a value with its type. */
    @SuppressWarnings("unchecked")
    private static void putTyped(SharedPreferences.Editor editor, String key, @Nullable Object value) {
        if (value instanceof String) {
            editor.putString(key, (String) value);
        } else if (value instanceof Long) {
            editor.putLong(key, (Long) value);
        } else if (value instanceof Integer) {
            editor.putInt(key, (Integer) value);
        } else if (value instanceof Boolean) {
            editor.putBoolean(key, (Boolean) value);
        } else if (value instanceof Float) {
            editor.putFloat(key, (Float) value);
        } else if (value instanceof Set) {
            editor.putStringSet(key, new HashSet<>((Set<String>) value));
        } else {
            editor.remove(key);
        }
    }

    // ---------------------------------------------------------------------------------------
    // 待写记录 / Pending settlements
    // ---------------------------------------------------------------------------------------

    /** 一条磁盘上的待写记录；{@link #settlement} 为 null 表示无法解码（保留不删）。 */
    public static final class PendingEntry {
        public final String key;
        /** 解码失败（未知版本/损坏）时为 null。Null when undecodable (unknown version/corrupt). */
        @Nullable
        public final SessionSettlement settlement;

        PendingEntry(String key, @Nullable SessionSettlement settlement) {
            this.key = key;
            this.settlement = settlement;
        }
    }

    /**
     * 枚举全部待写记录（含无法解码的，{@code settlement == null}）。任意线程。
     * Enumerate all pending settlements, including undecodable ones. Any thread.
     */
    public static List<PendingEntry> loadPendingSettlements(Context context) {
        Map<String, ?> all;
        synchronized (LOCK) {
            all = prefs(context).getAll();
        }
        List<PendingEntry> entries = new ArrayList<>();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            if (!isPendingKey(e.getKey())) {
                continue;
            }
            Object value = e.getValue();
            SessionSettlement decoded = value instanceof String
                    ? PendingSettlementCodec.decode((String) value)
                    : null;
            entries.add(new PendingEntry(e.getKey(), decoded));
        }
        return entries;
    }

    /**
     * 按键删除一条待写记录（落库确认后调用）。只删除这一个键，与其他键的并发写互不影响。
     * 返回 false（持久化未确认）无害：当前进程已看不到它；若磁盘上仍在，下次重放会得到"已结算"再删。
     * Remove one pending settlement by key after the DB confirmed it. A false return is harmless:
     * the record is gone from memory, and if it survived on disk the next replay sees ALREADY_SETTLED.
     *
     * @return 是否已确认持久化 / whether persistence was confirmed
     */
    public static boolean removePendingSettlement(Context context, String key) {
        if (!isPendingKey(key)) {
            return false;
        }
        synchronized (LOCK) {
            return prefs(context).edit().remove(key).commit();
        }
    }

    /**
     * 删除某用户的全部待写记录（账户删除时调用：该用户的记录本就随外键级联消失）。
     * Remove every pending settlement of a user (on account deletion; its rows cascade away anyway).
     * 持久化未确认时当前进程已看不到这些记录；若磁盘上残留，下次重放得到"用户不存在"后丢弃，无害。
     * If persistence is unconfirmed, the records are already gone from memory; leftovers on disk are
     * dropped by the next replay as USER_MISSING.
     *
     * @return 删除条数 / number removed
     */
    public static int removePendingSettlementsForUser(Context context, String userId) {
        if (userId == null || userId.isEmpty()) {
            return 0;
        }
        SharedPreferences prefs = prefs(context);
        synchronized (LOCK) {
            SharedPreferences.Editor editor = prefs.edit();
            int removed = 0;
            for (String key : prefs.getAll().keySet()) {
                if (pendingKeyBelongsTo(key, userId)) {
                    editor.remove(key);
                    removed++;
                }
            }
            if (removed > 0 && !editor.commit()) {
                AppLog.w(TAG, "Removal of a deleted user's pending settlements not confirmed on disk");
            }
            return removed;
        }
    }

    static String pendingKey(String userId, long sessionStartTime) {
        return KEY_PENDING_PREFIX + userId + "_" + sessionStartTime;
    }

    private static boolean isPendingKey(@Nullable String key) {
        return key != null && key.startsWith(KEY_PENDING_PREFIX);
    }

    /** 键格式 {@code pending_settlement_<userId>_<startTime>}；尾段必须全为数字，避免前缀误匹配。 */
    private static boolean pendingKeyBelongsTo(String key, String userId) {
        String prefix = KEY_PENDING_PREFIX + userId + "_";
        if (!key.startsWith(prefix) || key.length() == prefix.length()) {
            return false;
        }
        for (int i = prefix.length(); i < key.length(); i++) {
            if (!Character.isDigit(key.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int countPendingKeys(SharedPreferences prefs) {
        int count = 0;
        for (String key : prefs.getAll().keySet()) {
            if (isPendingKey(key)) {
                count++;
            }
        }
        return count;
    }

    /** 在 editor 中移除除待写记录以外的所有键。Remove every key except pending settlements. */
    private static SharedPreferences.Editor removeNonPendingKeys(SharedPreferences prefs,
                                                                 SharedPreferences.Editor editor) {
        for (String key : prefs.getAll().keySet()) {
            if (!isPendingKey(key)) {
                editor.remove(key);
            }
        }
        return editor;
    }

    public static String consumeLastResult(Context context) {
        SharedPreferences prefs = prefs(context);
        String result = prefs.getString(KEY_LAST_RESULT, RESULT_NONE);
        if (result == null || result.isEmpty()) {
            return RESULT_NONE;
        }
        prefs.edit()
                .remove(KEY_LAST_RESULT)
                .remove(KEY_LAST_RESULT_SESSION_ID)
                .apply();
        return result;
    }

    public static String peekLastResult(Context context) {
        String result = prefs(context).getString(KEY_LAST_RESULT, RESULT_NONE);
        return result != null ? result : RESULT_NONE;
    }

    public static long peekLastResultSessionId(Context context) {
        return prefs(context).getLong(KEY_LAST_RESULT_SESSION_ID, 0L);
    }

    /**
     * 订阅 {@code last_result} 的变化（写入或清除都会回调）。回调在主线程执行；回调里应重新
     * {@link #peekLastResult} 读取当前值，而不是假设某个具体值。调用方必须在不再需要时
     * {@link LastResultSubscription#cancel()}（通常在 onPause）。
     * <p>
     * 本订阅对象持有监听器的强引用：SharedPreferences 只弱引用监听器，否则可能被 GC 静默回收。
     * <p>
     * Observe {@code last_result} writes/clears. Callbacks run on the main thread and should re-read
     * the current value. Cancel when done (usually onPause). The subscription keeps a strong
     * reference because SharedPreferences only holds listeners weakly.
     */
    public static LastResultSubscription observeLastResult(Context context, Runnable onChanged) {
        SharedPreferences prefs = prefs(context);
        SharedPreferences.OnSharedPreferenceChangeListener listener = (p, key) -> {
            // key == null：API 30+ 调用 Editor.clear() 时的通知。
            if (key == null || KEY_LAST_RESULT.equals(key)) {
                onChanged.run();
            }
        };
        prefs.registerOnSharedPreferenceChangeListener(listener);
        return new LastResultSubscription(prefs, listener);
    }

    /** {@link #observeLastResult} 的订阅句柄。Handle returned by observeLastResult. */
    public static final class LastResultSubscription {
        private final SharedPreferences prefs;
        private final SharedPreferences.OnSharedPreferenceChangeListener listener;

        private LastResultSubscription(SharedPreferences prefs,
                                       SharedPreferences.OnSharedPreferenceChangeListener listener) {
            this.prefs = prefs;
            this.listener = listener;
        }

        public void cancel() {
            prefs.unregisterOnSharedPreferenceChangeListener(listener);
        }
    }

    public static long computeRemainingMillis(Checkpoint cp) {
        if (cp == null) {
            return 0L;
        }
        if (cp.running) {
            long nowElapsed = SystemClock.elapsedRealtime();
            long nowWall = System.currentTimeMillis();
            long remaining = TimerSessionPolicy.resolveRunningRemaining(
                    cp.timerEndElapsedRealtime,
                    cp.timerEndWallClockMs,
                    nowElapsed,
                    nowWall);
            if (cp.timerEndElapsedRealtime <= 0L && cp.timerEndWallClockMs <= 0L
                    && cp.timeLeftInMillis > 0L && cp.savedAtWallClockMs > 0L) {
                return com.skyinit.pomodorotimer.domain.timer.SessionClock.computeRemainingFromSaved(
                        cp.timeLeftInMillis, cp.savedAtWallClockMs, nowWall);
            }
            // 重启后 elapsed 基准失效时，剩余不可能大于保存时剩余；否则回退墙钟推算。
            // After a reboot the elapsed base is invalid; remaining can never exceed the remaining
            // at save time, otherwise fall back to wall-clock reconstruction.
            return com.skyinit.pomodorotimer.domain.timer.SessionClock.clampRunningRemainingToSaved(
                    remaining, cp.timeLeftInMillis, cp.savedAtWallClockMs, nowWall);
        }
        return Math.max(0L, cp.timeLeftInMillis);
    }

    public static long computePauseElapsedMillis(Checkpoint cp) {
        if (cp == null || !cp.paused) {
            return 0L;
        }
        return TimerSessionPolicy.resolvePauseElapsed(
                cp.pauseStartElapsedRealtime,
                cp.pauseStartWallClockMs,
                SystemClock.elapsedRealtime(),
                System.currentTimeMillis());
    }

    /**
     * 有效专注已流逝毫秒：{@code planned - remaining}。
     * 暂停中 remaining 冻结，故不会被暂停墙钟抬高。
     * planned 缺失时回退为 0（避免用墙钟差在暂停中虚高）。
     */
    public static long computeElapsedMillis(Checkpoint cp) {
        if (cp == null) {
            return 0L;
        }
        long planned = cp.plannedDurationMs;
        if (planned <= 0L) {
            return 0L;
        }
        long remaining = computeRemainingMillis(cp);
        return com.skyinit.pomodorotimer.domain.timer.SessionAccountingPolicy
                .resolveActiveDurationMs(planned, remaining);
    }

    public static boolean isSaveEligible(Checkpoint cp) {
        return cp != null && cp.sessionType == 0 && computeElapsedMillis(cp) >= SAVE_ELIGIBLE_MS;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
