package com.skyinit.pomodorotimer.data.repository;

import com.skyinit.pomodorotimer.AppDatabase;
import com.skyinit.pomodorotimer.data.entity.PomodoroSession;
import com.skyinit.pomodorotimer.data.entity.SubTask;
import com.skyinit.pomodorotimer.data.entity.TodoItem;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.domain.timer.SettleOutcome;
import com.skyinit.pomodorotimer.util.SessionPauseUtils;

/**
 * 学习会话结算的唯一 Room 写入入口：记录插入与待办计数在<b>同一事务</b>中完成。
 * <p>
 * 线程：只能在 diskIo 线程调用（同步方法）。异常直接向上抛出——由协调器保留待写记录、等待下次重放；
 * 在这里吞掉异常会让上层误以为写入成功并删除待写记录，记录就静默丢失了。
 * <p>
 * 幂等：同一 {@code (userId, startTime)} 已有终态行（completed=1 或 earlyEnd=1）时返回
 * {@link Result#ALREADY_SETTLED}，不插入、不计数（极端情况下宁可少计一次待办，也绝不重复计数）。
 * 因此同一条待写记录被重放任意次，
 * 结果都只有一行、计数只加一次。
 * <p>
 * Single Room write path for study settlements; the row insert and the task counter update run
 * in ONE transaction. diskIo only. Exceptions propagate so the coordinator keeps the pending
 * record; swallowing them would make the caller delete the record and lose it. Idempotent on
 * {@code (userId, startTime)}: an existing terminal row yields ALREADY_SETTLED with no insert and
 * no count (under-counting a task in a corner case is preferred over double counting), so
 * replaying the same record any number of times is safe.
 */
public class SessionSettlementRepository {

    /** 结算写入结果。Outcome of a settlement write. */
    public enum Result {
        /** 本次插入成功（计数按规则已同步更新）。Inserted (counter updated per rules). */
        INSERTED,
        /** 已有终态行：未插入、未计数。A terminal row already existed; nothing written. */
        ALREADY_SETTLED,
        /** 会话归属用户已不存在（外键无法满足）：未写入。Owner no longer exists; nothing written. */
        USER_MISSING
    }

    private final AppDatabase database;

    public SessionSettlementRepository(AppDatabase database) {
        this.database = database;
    }

    /**
     * 在一个事务中完成：用户存在性检查 → 终态幂等检查 → 清理旧版暂停快照行 → 插入记录 → 待办计数。
     * In one transaction: owner check → terminal idempotency check → delete legacy pause-snapshot
     * rows → insert row → task counter.
     *
     * @throws RuntimeException 任何数据库异常（整体回滚）/ any database failure (fully rolled back)
     */
    public Result settle(SessionSettlement s) {
        return database.runInTransaction(() -> {
            // 先查用户：插入一个外键不满足的行会抛异常，被误当作"可重试的失败"而无限重放。
            // Check the owner first: an FK violation would look like a retryable failure forever.
            if (database.userDao().checkUserIdExists(s.userId) == 0) {
                return Result.USER_MISSING;
            }
            if (database.pomodoroSessionDao().countTerminalSessions(s.userId, s.sessionStartTime) > 0) {
                return Result.ALREADY_SETTLED;
            }
            database.pomodoroSessionDao().deleteLegacyPauseSnapshots(s.userId, s.sessionStartTime);
            PomodoroSession row = toRow(s);
            row.blockEventCount = database.sessionAppBlockRecordDao()
                    .getCountBySession(s.userId, s.sessionStartTime);
            database.pomodoroSessionDao().insert(row);
            if (s.outcome.isCompletedTomato()) {
                incrementTaskCounters(s);
            }
            return Result.INSERTED;
        });
    }

    /**
     * 完成番茄的待办计数，沿用原 {@code TimerService.incrementTaskCompletedPomodoros} 的归属规则：
     * 无关联任务不计；子任务需父任务属于会话用户；普通任务需属于会话用户且为简单任务；
     * 任务已删除或不匹配时照常保留记录、不计数。
     * <p>
     * 包内可见且可覆写，仅为测试注入"事务中途异常"以验证整体回滚。
     * Task counter, same ownership rules as before. Package-visible and overridable only so tests
     * can inject a mid-transaction failure and verify full rollback.
     */
    void incrementTaskCounters(SessionSettlement s) {
        if (s.taskId < 0) {
            return;
        }
        if (s.subTaskId >= 0) {
            SubTask subTask = database.subTaskDao().getSubTaskByIdSync(s.subTaskId);
            TodoItem parent = subTask != null
                    ? database.todoDao().getTodoByIdSync(subTask.parentTaskId)
                    : null;
            if (parent != null && s.userId.equals(parent.userId)) {
                database.subTaskDao().incrementCompletedPomodoros(s.subTaskId);
            }
        } else {
            TodoItem task = database.todoDao().getTodoByIdSync(s.taskId);
            if (task != null && s.userId.equals(task.userId) && task.isSimple()) {
                database.todoDao().incrementCompletedPomodoros(s.taskId);
            }
        }
    }

    /**
     * 字段映射与此前的统计写入方法完全一致（统计口径不变）。
     * Field mapping identical to the former StatisticsRepository record methods.
     */
    static PomodoroSession toRow(SessionSettlement s) {
        PomodoroSession row = new PomodoroSession();
        row.userId = s.userId;
        row.startTime = s.sessionStartTime;
        row.endTime = Math.max(s.endTimeMs, s.sessionStartTime);
        row.duration = s.activeDurationMs;
        row.pausedDurationMs = s.pausedDurationMs;
        row.plannedDurationMs = s.plannedDurationMs;
        row.pauseCount = s.pauseCount;
        row.pauseReasons = SessionPauseUtils.encodeReasons(s.pauseReasons);
        row.pauseReason = s.headlinePauseReason;
        row.taskId = s.taskId;
        row.category = s.category;
        row.notes = null;
        SettleOutcome outcome = s.outcome;
        if (outcome == SettleOutcome.COMPLETE) {
            row.completed = true;
            row.earlyEnd = false;
            row.countedInFocusDuration = true;
            row.subTaskId = s.subTaskId;
            row.tags = s.tags;
        } else {
            // 提前结束与超时失败都以 earlyEnd=1 落库（原实现如此），这也是终态幂等查询的依据。
            // Early-end and timeout-failure rows both use earlyEnd=1, which the idempotency query uses.
            row.completed = false;
            row.earlyEnd = true;
            row.countedInFocusDuration = outcome.countsTowardFocusDuration();
            if (row.pauseReasons == null && row.pauseReason != null) {
                row.pauseReasons = row.pauseReason;
            }
            if (outcome.isFailureShape()) {
                // 失败记录沿用既有口径：不保存 subTaskId / tags。
                // Failure rows keep the existing behaviour (no subTaskId / tags).
                row.subTaskId = -1;
                row.tags = null;
            } else {
                row.subTaskId = s.subTaskId;
                row.tags = s.tags;
            }
        }
        return row;
    }
}
