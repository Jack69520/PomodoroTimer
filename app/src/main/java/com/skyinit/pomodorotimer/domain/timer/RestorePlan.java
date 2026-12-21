package com.skyinit.pomodorotimer.domain.timer;

/**
 * 磁盘快照恢复计划：由 {@link RestorePlanner} 计算，{@code TimerService} 只负责执行。
 * <p>
 * Restore plan for an on-disk checkpoint. Computed by {@link RestorePlanner}; the service only
 * executes it. Keeping the decision in one pure function guarantees that a cold start
 * triggers at most one terminal action per snapshot (no second caller re-deciding from a
 * stale snapshot).
 * <p>
 * 安全约定 / Safety contract: 只有 {@link #INVALID} 允许执行端清除快照，且仅在归属已确认为当前账户时；
 * 其余"不处理"类计划一律<strong>不得</strong>删除快照或取消 Alarm。
 * Only {@link #INVALID} may clear the snapshot (owner already verified); every other
 * "no action" plan must leave both the snapshot and the alarms untouched.
 */
public enum RestorePlan {
    /**
     * 账户尚未完成异步恢复，无法判断归属：推迟处理，绝不删除。
     * Account not restored yet; ownership unknown. Defer, never delete.
     */
    DEFER_ACCOUNT_NOT_READY,
    /** 无活动快照。No active snapshot on disk. */
    NO_SNAPSHOT,
    /**
     * 快照不属于当前账户（或当前为访客）：Service 忽略并保留，由恢复 UI 策略统一决定是否丢弃。
     * Snapshot belongs to another account (or guest). Ignored and kept; the recovery UI policy
     * owns the discard decision.
     */
    FOREIGN_IGNORED,
    /** Alarm 代际与快照不符：过期触发，忽略。Alarm generation mismatch: stale trigger, ignore. */
    STALE_ALARM,
    /** 运行中且未到期：继续倒计时。Running and not expired: resume countdown. */
    RESUME_RUNNING,
    /** 暂停中且未超时：恢复暂停态。Paused within timeout: resume paused state. */
    RESUME_PAUSED,
    /** 休息结束等待选择：恢复等待态。Awaiting post-break choice: restore that state. */
    RESUME_AWAITING_CHOICE,
    /** 运行中已到期：执行一次自然完成。Running but expired: perform natural completion once. */
    COMPLETE_EXPIRED,
    /** 暂停已超时：执行一次暂停超时结算。Pause timed out: perform pause-timeout settlement once. */
    PAUSE_TIMEOUT,
    /**
     * active 标记存在但阶段不可识别（归属已确认）：清理残留。
     * Active flag set but phase unrecognised (owner verified): clear the leftover.
     */
    INVALID
}
