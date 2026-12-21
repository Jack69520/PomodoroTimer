package com.skyinit.pomodorotimer.domain.timer;

/**
 * 磁盘快照恢复的唯一决策者（纯函数，无 Android 依赖）。
 * <p>
 * Single decision maker for restoring an on-disk checkpoint (pure function, no Android
 * dependencies). Callers (service start, alarms, recovery UI) build an {@link Input} from the
 * snapshot and the current clocks, then execute exactly the returned {@link RestorePlan}.
 * <p>
 * 设计理由 / Rationale:
 * <ul>
 *   <li>旧实现由 {@code restoreFromCheckpoint()} 内部结算后，外层再按旧快照二次结算，导致休息被立即结束、
 *       暂停超时被结算两次。统一到一个函数后，每个快照只产生一个计划。<br>
 *       The old code settled inside {@code restoreFromCheckpoint()} and then settled again in the
 *       caller from the stale snapshot (break ended instantly, pause timeout settled twice). One
 *       function → one plan per snapshot.</li>
 *   <li>"账户未就绪"与"账户不匹配"必须区分：前者推迟，后者忽略，二者都不删除快照。<br>
 *       "Account not ready" and "account mismatch" are distinct: defer vs. ignore; neither deletes.</li>
 * </ul>
 * 线程 / Threading: 无状态，任意线程可调用。Stateless; callable from any thread.
 */
public final class RestorePlanner {

    private RestorePlanner() {
    }

    /**
     * 计算恢复计划。Compute the restore plan.
     *
     * @param input 快照与时钟视图，不可为 null / snapshot and clock view, non-null
     * @return 唯一恢复计划 / the single restore plan
     */
    public static RestorePlan plan(Input input) {
        if (input == null || !input.hasSnapshot) {
            return RestorePlan.NO_SNAPSHOT;
        }
        // 归属判断必须先于一切时钟判断：未知归属时任何结算都可能写错账户。
        // Ownership comes before any clock decision: settling with unknown ownership could write
        // the record to the wrong account.
        if (isEmpty(input.activeUserId)) {
            return input.accountReady ? RestorePlan.FOREIGN_IGNORED : RestorePlan.DEFER_ACCOUNT_NOT_READY;
        }
        if (isEmpty(input.snapshotUserId) || !input.activeUserId.equals(input.snapshotUserId)) {
            return RestorePlan.FOREIGN_IGNORED;
        }
        if (input.alarmGeneration >= 0 && input.alarmGeneration != input.snapshotGeneration) {
            return RestorePlan.STALE_ALARM;
        }
        if (input.awaitingPostBreakChoice) {
            return RestorePlan.RESUME_AWAITING_CHOICE;
        }
        if (input.running) {
            return input.remainingMs <= 0L ? RestorePlan.COMPLETE_EXPIRED : RestorePlan.RESUME_RUNNING;
        }
        if (input.paused) {
            long timeout = input.pauseTimeoutMs > 0L
                    ? input.pauseTimeoutMs
                    : TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS;
            return input.pauseElapsedMs >= timeout ? RestorePlan.PAUSE_TIMEOUT : RestorePlan.RESUME_PAUSED;
        }
        return RestorePlan.INVALID;
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    /**
     * 恢复决策输入（不可变）。Immutable restore decision input.
     */
    public static final class Input {
        final boolean hasSnapshot;
        final boolean accountReady;
        final String activeUserId;
        final String snapshotUserId;
        final int alarmGeneration;
        final int snapshotGeneration;
        final boolean running;
        final boolean paused;
        final boolean awaitingPostBreakChoice;
        final long remainingMs;
        final long pauseElapsedMs;
        final long pauseTimeoutMs;

        private Input(Builder b) {
            this.hasSnapshot = b.hasSnapshot;
            this.accountReady = b.accountReady;
            this.activeUserId = b.activeUserId;
            this.snapshotUserId = b.snapshotUserId;
            this.alarmGeneration = b.alarmGeneration;
            this.snapshotGeneration = b.snapshotGeneration;
            this.running = b.running;
            this.paused = b.paused;
            this.awaitingPostBreakChoice = b.awaitingPostBreakChoice;
            this.remainingMs = b.remainingMs;
            this.pauseElapsedMs = b.pauseElapsedMs;
            this.pauseTimeoutMs = b.pauseTimeoutMs;
        }

        public static Builder builder() {
            return new Builder();
        }
    }

    /** {@link Input} 构造器。Builder for {@link Input}. */
    public static final class Builder {
        private boolean hasSnapshot;
        private boolean accountReady;
        private String activeUserId;
        private String snapshotUserId;
        private int alarmGeneration = -1;
        private int snapshotGeneration;
        private boolean running;
        private boolean paused;
        private boolean awaitingPostBreakChoice;
        private long remainingMs;
        private long pauseElapsedMs;
        private long pauseTimeoutMs = TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS;

        private Builder() {
        }

        /** 是否存在 active 快照。Whether an active snapshot exists. */
        public Builder snapshotPresent(boolean present) {
            this.hasSnapshot = present;
            return this;
        }

        /**
         * 应用账户层是否已完成冷启动恢复；未完成时 {@code activeUserId == null} 不代表访客。
         * Whether the account layer finished cold-start restore; when false a null active user
         * does NOT mean guest.
         */
        public Builder account(boolean ready, String activeUserId) {
            this.accountReady = ready;
            this.activeUserId = activeUserId;
            return this;
        }

        public Builder snapshotUser(String userId) {
            this.snapshotUserId = userId;
            return this;
        }

        /**
         * @param alarmGeneration    Alarm 携带的代际；&lt;0 表示非 Alarm 触发，不校验 /
         *                           generation carried by the alarm; &lt;0 means not an alarm
         * @param snapshotGeneration 快照代际 / snapshot generation
         */
        public Builder generations(int alarmGeneration, int snapshotGeneration) {
            this.alarmGeneration = alarmGeneration;
            this.snapshotGeneration = snapshotGeneration;
            return this;
        }

        public Builder phase(boolean running, boolean paused, boolean awaitingPostBreakChoice) {
            this.running = running;
            this.paused = paused;
            this.awaitingPostBreakChoice = awaitingPostBreakChoice;
            return this;
        }

        /**
         * @param remainingMs    运行中剩余（双时钟解析后）/ running remaining (dual-clock resolved)
         * @param pauseElapsedMs 当前暂停已流逝（双时钟解析后）/ current pause elapsed (dual-clock resolved)
         * @param pauseTimeoutMs 暂停超时阈值；&lt;=0 使用默认 / pause timeout; &lt;=0 uses default
         */
        public Builder clocks(long remainingMs, long pauseElapsedMs, long pauseTimeoutMs) {
            this.remainingMs = remainingMs;
            this.pauseElapsedMs = pauseElapsedMs;
            this.pauseTimeoutMs = pauseTimeoutMs;
            return this;
        }

        public Input build() {
            return new Input(this);
        }
    }
}
