package com.skyinit.pomodorotimer.domain.timer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 冻结的学习会话结算记录（不可变，纯 Java）。
 * <p>
 * 在结算瞬间由主线程从 Service 内存状态生成，此后与"当前账户 / 当前语言 / 当前设置"完全解耦：
 * 写库可能发生在数秒后（diskIo）、进程重建后（重放）、甚至账户已切换之后，因此所有影响记录内容的值
 * 都必须在此冻结，异步代码不得再回头读取可变状态。
 * <p>
 * 只承载"需要落库"的结果（{@link SettleOutcome#shouldPersist()}）；丢弃类结果没有待写记录。
 * 构造时校验关键字段：非法数据直接抛出 {@link IllegalArgumentException}，绝不静默变成默认值——
 * 静默默认值会把损坏的记录写成一条看似正常却错误的历史。
 * <p>
 * Frozen, immutable settlement of a study session, created on the main thread at the terminal
 * moment. Everything that affects the stored row is captured here because the write may run
 * seconds later, after a process restart (replay) or after an account switch; async code must
 * never re-read mutable state. Only persistable outcomes are represented. Invalid input throws
 * instead of silently becoming a default value, which would turn corruption into a plausible
 * but wrong history row.
 */
public final class SessionSettlement {

    /** 当前序列化格式版本；字段语义变化时递增。Current serialised format version. */
    public static final int FORMAT_VERSION = 1;

    public final String userId;
    /** 会话起点（毫秒墙钟），与 userId 一起构成终态幂等键。Idempotency key part. */
    public final long sessionStartTime;
    public final SettleOutcome outcome;
    public final SessionEndReason endReason;
    public final long activeDurationMs;
    public final long pausedDurationMs;
    public final long plannedDurationMs;
    public final long endTimeMs;
    public final int taskId;
    public final int subTaskId;
    public final String category;
    public final String tags;
    public final int pauseCount;
    /** 已规范化的暂停原因（失败记录已含超时原因的文案快照）。Normalised reasons. */
    public final List<String> pauseReasons;
    /** 写入 {@code pauseReason} 列的主原因，可为 null。Headline reason, nullable. */
    public final String headlinePauseReason;

    private SessionSettlement(Builder b) {
        if (b.userId == null || b.userId.isEmpty()) {
            throw new IllegalArgumentException("userId required");
        }
        if (b.sessionStartTime <= 0L) {
            throw new IllegalArgumentException("sessionStartTime must be > 0");
        }
        if (b.outcome == null || !b.outcome.shouldPersist()) {
            throw new IllegalArgumentException("persistable outcome required: " + b.outcome);
        }
        if (b.endReason == null) {
            throw new IllegalArgumentException("endReason required");
        }
        if (b.activeDurationMs < 0L || b.pausedDurationMs < 0L || b.plannedDurationMs < 0L) {
            throw new IllegalArgumentException("durations must be >= 0");
        }
        if (b.endTimeMs <= 0L) {
            throw new IllegalArgumentException("endTimeMs must be > 0");
        }
        if (b.pauseCount < 0) {
            throw new IllegalArgumentException("pauseCount must be >= 0");
        }
        List<String> reasons = new ArrayList<>();
        if (b.pauseReasons != null) {
            for (String reason : b.pauseReasons) {
                if (reason == null) {
                    throw new IllegalArgumentException("pause reason must not be null");
                }
                reasons.add(reason);
            }
        }
        this.userId = b.userId;
        this.sessionStartTime = b.sessionStartTime;
        this.outcome = b.outcome;
        this.endReason = b.endReason;
        this.activeDurationMs = b.activeDurationMs;
        this.pausedDurationMs = b.pausedDurationMs;
        this.plannedDurationMs = b.plannedDurationMs;
        this.endTimeMs = b.endTimeMs;
        this.taskId = b.taskId;
        this.subTaskId = b.subTaskId;
        this.category = b.category;
        this.tags = b.tags;
        this.pauseCount = b.pauseCount;
        this.pauseReasons = Collections.unmodifiableList(reasons);
        this.headlinePauseReason = b.headlinePauseReason;
    }

    /** 终态幂等键（日志与去重用）。Idempotency key, for logs and de-duplication. */
    public String key() {
        return userId + "@" + sessionStartTime;
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 构建器；{@link #build()} 执行全部校验。Builder; {@link #build()} validates everything. */
    public static final class Builder {
        private String userId;
        private long sessionStartTime;
        private SettleOutcome outcome;
        private SessionEndReason endReason;
        private long activeDurationMs;
        private long pausedDurationMs;
        private long plannedDurationMs;
        private long endTimeMs;
        private int taskId = -1;
        private int subTaskId = -1;
        private String category;
        private String tags;
        private int pauseCount;
        private List<String> pauseReasons;
        private String headlinePauseReason;

        private Builder() {
        }

        public Builder session(String userId, long sessionStartTime) {
            this.userId = userId;
            this.sessionStartTime = sessionStartTime;
            return this;
        }

        public Builder result(SettleOutcome outcome, SessionEndReason endReason) {
            this.outcome = outcome;
            this.endReason = endReason;
            return this;
        }

        public Builder durations(long activeMs, long pausedMs, long plannedMs, long endTimeMs) {
            this.activeDurationMs = activeMs;
            this.pausedDurationMs = pausedMs;
            this.plannedDurationMs = plannedMs;
            this.endTimeMs = endTimeMs;
            return this;
        }

        public Builder task(int taskId, int subTaskId, String category, String tags) {
            this.taskId = taskId;
            this.subTaskId = subTaskId;
            this.category = category;
            this.tags = tags;
            return this;
        }

        public Builder pauses(int pauseCount, List<String> reasons, String headlineReason) {
            this.pauseCount = pauseCount;
            this.pauseReasons = reasons;
            this.headlinePauseReason = headlineReason;
            return this;
        }

        public SessionSettlement build() {
            return new SessionSettlement(this);
        }
    }
}
