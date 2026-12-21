package com.skyinit.pomodorotimer.service;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Service 命令就绪门禁：应用数据（数据库 + 账户）完成冷启动初始化前，把命令按到达顺序暂存，
 * 初始化完成后再交给执行者。
 * <p>
 * Command readiness gate for a service. Until the app data layer (database + account) finishes
 * its asynchronous cold-start initialisation, commands are buffered in arrival order and handed
 * to the executor once ready.
 * <p>
 * <b>为什么需要 / Why:</b> 进程被系统回收后，sticky 重启、Alarm、Activity {@code onStart} 都可能在
 * {@code App.initializeAfterConsent} 完成前把命令投给 Service。那时"当前用户"仍为 null，旧实现会把
 * 本人的计时快照误判为"他人快照"而删除（且取消兜底 Alarm），表现为"进程被杀后计时消失、无记录"。
 * After a process death, sticky restarts, alarms and Activity {@code onStart} can all reach the
 * service before {@code App.initializeAfterConsent} completes. The current user is still null at
 * that point and the old code deleted the user's own checkpoint (and its fallback alarms) as
 * "foreign" — the "timer vanished without a record" bug.
 * <p>
 * <b>线程 / Threading:</b> 仅限主线程（Service 回调与初始化完成回调均在主线程）。不加锁。
 * Main thread only (service callbacks and the init-completion callback both run there). No locks.
 * <p>
 * <b>生命周期 / Lifecycle:</b> Service {@code onDestroy} 时必须调用 {@link #dispose()}；之后迟到的
 * 就绪回调被忽略，不会触碰已销毁的 Service。被丢弃的命令无需持久化：磁盘快照与 Alarm 仍在，
 * 下一次冷启动会重新评估。
 * Call {@link #dispose()} from {@code onDestroy}; late readiness callbacks are then ignored and
 * never touch a destroyed service. Dropped commands need no persistence: the on-disk checkpoint
 * and alarms survive, so the next cold start re-evaluates them.
 *
 * @param <T> 命令类型（Service 中为 {@code Intent}，允许 null 表示空启动）/
 *            command type ({@code Intent} in the service; null means an empty start)
 */
final class ServiceCommandGate<T> {

    /** 就绪状态来源（由宿主适配到 Application）。Readiness source adapted by the host. */
    interface Readiness {
        /** 应用数据是否已可用。Whether app data is ready. */
        boolean isReady();

        /**
         * 是否允许触发初始化（例如已同意隐私政策）。不允许时命令被拒绝而非排队。
         * Whether initialisation may be requested (e.g. privacy consent accepted). If not, commands
         * are rejected instead of queued.
         */
        boolean isInitializationAllowed();

        /**
         * 请求初始化；完成后在主线程回调 {@code onReady}。必须幂等：可被多次调用，
         * 失败时可以不回调（下一条命令到来时会再次请求，从而实现重试）。
         * Request initialisation; {@code onReady} runs on the main thread once done. Must be
         * idempotent; on failure it may never call back (the next command re-requests, which acts
         * as a retry).
         */
        void requestInitialization(@NonNull Runnable onReady);
    }

    /** 命令执行者。Command executor. */
    interface Executor<T> {
        void execute(@Nullable T command);
    }

    /** 准入结果。Admission result. */
    enum Admission {
        /** 已就绪，调用方应立即执行。Ready; caller executes now. */
        EXECUTE_NOW,
        /** 已排队，等待就绪后执行。Queued until ready. */
        DEFERRED,
        /** 已排队，但队列已满，最早的一条被丢弃。Queued; the oldest entry was dropped (queue full). */
        DEFERRED_DROPPED_OLDEST,
        /** 不允许初始化（如未同意隐私政策），命令被拒绝。Initialisation not allowed; rejected. */
        REJECTED
    }

    /**
     * 队列上限：初始化通常在 1 秒内完成，正常不会超过个位数；上限只防异常情况下无限增长。
     * Queue cap: init normally completes within a second; the cap only guards against unbounded
     * growth in pathological cases.
     */
    static final int MAX_PENDING = 32;

    private final Readiness readiness;
    private final Executor<T> executor;
    /** ArrayList 允许 null 元素（空启动 Intent）。ArrayList permits null (empty-start Intent). */
    private final List<T> pending = new ArrayList<>();
    private boolean disposed;

    ServiceCommandGate(@NonNull Readiness readiness, @NonNull Executor<T> executor) {
        this.readiness = readiness;
        this.executor = executor;
    }

    /**
     * 提交一条命令。若已就绪且没有更早的排队命令，返回 {@link Admission#EXECUTE_NOW}，由调用方同步执行；
     * 否则排队（保持先来先执行，防止新命令越过旧命令）。
     * Submit a command. Returns {@link Admission#EXECUTE_NOW} when ready and nothing older is
     * queued (caller runs it synchronously); otherwise it is queued so that ordering is preserved.
     */
    @NonNull
    Admission admit(@Nullable T command) {
        if (disposed) {
            return Admission.REJECTED;
        }
        if (readiness.isReady() && pending.isEmpty()) {
            return Admission.EXECUTE_NOW;
        }
        if (!readiness.isReady() && !readiness.isInitializationAllowed()) {
            return Admission.REJECTED;
        }
        boolean dropped = false;
        if (pending.size() >= MAX_PENDING) {
            pending.remove(0);
            dropped = true;
        }
        pending.add(command);
        // 每次排队都请求一次：初始化失败时宿主会丢弃回调，下一条命令的请求即为重试。
        // Request on every deferral: if init failed the host dropped our callback, so the next
        // request doubles as a retry. Duplicate callbacks are harmless (drain is idempotent).
        readiness.requestInitialization(this::drainIfReady);
        return dropped ? Admission.DEFERRED_DROPPED_OLDEST : Admission.DEFERRED;
    }

    /** 当前排队数量（诊断与测试用）。Number of queued commands (diagnostics/tests). */
    int pendingCount() {
        return pending.size();
    }

    /** 是否仍有命令等待就绪。Whether commands are still waiting. */
    boolean hasPending() {
        return !pending.isEmpty();
    }

    /**
     * 释放门禁：清空队列并忽略之后的就绪回调。幂等。
     * Release the gate: clear the queue and ignore later readiness callbacks. Idempotent.
     */
    void dispose() {
        disposed = true;
        pending.clear();
    }

    private void drainIfReady() {
        if (disposed || pending.isEmpty() || !readiness.isReady()) {
            return;
        }
        // 先复制再清空：执行过程中若有新命令到达（同一主线程内重入），它会排在本批之后。
        // Snapshot then clear: a command arriving re-entrantly during execution goes after this batch.
        List<T> batch = new ArrayList<>(pending);
        pending.clear();
        for (T command : batch) {
            if (disposed) {
                return;
            }
            executor.execute(command);
        }
        // 执行期间若又有命令排队（理论上不会：此时已就绪），继续排空。
        // Drain anything queued during execution (should not happen once ready).
        if (!pending.isEmpty()) {
            drainIfReady();
        }
    }
}
