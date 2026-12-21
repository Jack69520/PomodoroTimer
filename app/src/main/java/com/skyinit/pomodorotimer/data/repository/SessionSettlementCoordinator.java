package com.skyinit.pomodorotimer.data.repository;

import android.content.Context;

import androidx.annotation.MainThread;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.util.AppExecutors;
import com.skyinit.pomodorotimer.util.AppLog;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 结算协调器：冻结记录的交接 commit、投递 Room 事务、重放、删除已确认的待写记录。
 * <p>
 * 不负责计时、UI、提醒；不持有 Service 引用，因此 Service 销毁后 diskIo 上的写入仍能完成。
 * <p>
 * 可靠性来自顺序而不是等待：先用一次 commit 把记录写进磁盘（{@link #commitTerminal}），再异步写库；
 * 写库确认后才删除记录。任何一步之间进程死亡，下次重放都会补写；写过的由仓库返回
 * {@code ALREADY_SETTLED}，不会重复。所以主线程无需等待数据库，休息可立即开始（与原有体验一致）。
 * <p>
 * 线程：{@link #commitTerminal} 在主线程；重放全部在 diskIo 串行执行（AppExecutors 的 diskIo 为单线程）。
 * <p>
 * Settlement coordinator: handoff commit, Room delivery, replay and removal of confirmed pending
 * records. It owns no timing/UI/alert logic and holds no Service reference, so writes finish even
 * after the Service is destroyed. Reliability comes from ordering, not waiting: persist the
 * record with one commit first, write to Room asynchronously, delete the record only after Room
 * confirmed it. A crash between any two steps is repaired by replay, and already-written records
 * come back as ALREADY_SETTLED, so the main thread never waits for the DB and the break starts
 * immediately, as before.
 */
public class SessionSettlementCoordinator {

    private static final String TAG = "SettlementCoordinator";

    private final Context appContext;
    private final SessionSettlementRepository repository;
    /** 合并重复的重放请求；在任务开始执行时复位，保证执行期间新写入的记录会触发下一轮。 */
    private final AtomicBoolean replayQueued = new AtomicBoolean(false);

    public SessionSettlementCoordinator(Context context, SessionSettlementRepository repository) {
        this.appContext = context.getApplicationContext();
        this.repository = repository;
    }

    /**
     * 终态交接：一次 commit 内清除活动快照、写入待写记录与未读结果（见
     * {@link ActiveSessionStore#commitTerminal}）。成功且有记录时立即安排重放写库。
     * <p>
     * Terminal handoff in one commit; on success with a record, schedules a replay right away.
     *
     * @param pending    待写记录；丢弃类结果为 null / record to persist, null for discards
     * @param lastResult 未读结果；null 表示清除（用户主动结束时由界面即时反馈）/ result, null clears it
     * @return false 表示持久化未确认；当前进程内存已回滚到提交前，调用方必须保持原状态并稍后重试 /
     *         false: persistence unconfirmed and in-memory state rolled back; keep state and retry
     */
    @MainThread
    public boolean commitTerminal(@Nullable SessionSettlement pending,
                                  @Nullable String lastResult,
                                  long lastResultSessionId) {
        boolean committed = ActiveSessionStore.commitTerminal(
                appContext, pending, lastResult, lastResultSessionId);
        if (!committed) {
            AppLog.e(TAG, "SETTLEMENT_FAILED handoff not persisted (rolled back)"
                    + (pending != null ? " for " + describe(pending) : ""));
            return false;
        }
        if (pending != null) {
            AppLog.i(TAG, "SETTLEMENT_COMMITTED " + describe(pending) + " outcome=" + pending.outcome);
            requestReplay();
        }
        return true;
    }

    /**
     * 安排一次重放（diskIo，合并重复请求）。重放时机：App 初始化成功后、TimerService 通过就绪门禁后、
     * 每次产生新的待写记录后。不做快速循环重试：失败的记录留待下一个时机。
     * <p>
     * Schedule a replay on diskIo (coalesced). Triggered after app init, after the TimerService
     * readiness gate and after each new record. No tight retry loop: failures wait for the next
     * trigger.
     */
    public void requestReplay() {
        if (!replayQueued.compareAndSet(false, true)) {
            return;
        }
        AppExecutors.getInstance().diskIo(() -> {
            replayQueued.set(false);
            replayPendingSync();
        }, throwable -> {
            replayQueued.set(false);
            AppLog.e(TAG, "SETTLEMENT_FAILED replay task crashed", throwable);
        });
    }

    /**
     * 同步重放全部待写记录。只能在 diskIo 线程调用（测试可直接调用）。
     * Replay every pending record synchronously. diskIo only (tests may call it directly).
     *
     * @return 本次确认并删除的记录数 / records confirmed and removed in this pass
     */
    @WorkerThread
    public int replayPendingSync() {
        List<ActiveSessionStore.PendingEntry> entries =
                ActiveSessionStore.loadPendingSettlements(appContext);
        int cleared = 0;
        for (ActiveSessionStore.PendingEntry entry : entries) {
            if (entry.settlement == null) {
                // 读不懂的记录保留不删：删除等于静默丢失一次专注。Keep undecodable records.
                AppLog.w(TAG, "PENDING_UNREADABLE kept key=" + redactKey(entry.key));
                continue;
            }
            SessionSettlement s = entry.settlement;
            SessionSettlementRepository.Result result;
            try {
                result = repository.settle(s);
            } catch (RuntimeException e) {
                // 事务已整体回滚；保留记录，等待下一个重放时机。Rolled back; keep for next trigger.
                AppLog.e(TAG, "SETTLEMENT_FAILED db write for " + describe(s) + "; record kept", e);
                continue;
            }
            switch (result) {
                case INSERTED:
                    AppLog.i(TAG, "DB_INSERTED " + describe(s));
                    break;
                case ALREADY_SETTLED:
                    AppLog.i(TAG, "ALREADY_SETTLED " + describe(s));
                    break;
                case USER_MISSING:
                default:
                    // 用户已删除：其记录本应随外键级联消失，重试永远不会成功，丢弃并留日志。
                    // Owner deleted: retrying can never succeed; drop with a log line.
                    AppLog.w(TAG, "USER_MISSING record dropped " + describe(s));
                    break;
            }
            if (ActiveSessionStore.removePendingSettlement(appContext, entry.key)) {
                AppLog.i(TAG, "PENDING_CLEARED " + describe(s));
                cleared++;
            } else {
                // 删除失败无害：下次重放会得到 ALREADY_SETTLED 再删。Harmless: next pass re-tries.
                AppLog.w(TAG, "Failed to clear pending record " + describe(s));
            }
        }
        return cleared;
    }

    /** 日志用描述：用户 ID 截断，避免完整标识进入日志。Log description with a truncated user id. */
    private static String describe(SessionSettlement s) {
        return redactUser(s.userId) + "@" + s.sessionStartTime;
    }

    static String redactUser(@Nullable String userId) {
        return com.skyinit.pomodorotimer.util.LogRedaction.user(userId);
    }

    private static String redactKey(String key) {
        int lastUnderscore = key.lastIndexOf('_');
        return lastUnderscore > 0 ? "…" + key.substring(lastUnderscore) : "…";
    }
}
