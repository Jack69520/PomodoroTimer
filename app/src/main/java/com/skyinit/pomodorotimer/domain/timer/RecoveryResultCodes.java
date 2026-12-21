package com.skyinit.pomodorotimer.domain.timer;

import androidx.annotation.Nullable;

/**
 * 未读结算结果码（{@code last_result}）与 {@link RecoveryDecision.ResultKind} 的唯一映射（纯 Java）。
 * <p>
 * 之前冷启动策略（{@link SessionRecoveryPolicy}）与恢复 ViewModel 各自维护一份映射，前者只识别 3 种、
 * 后者识别 5 种，彼此不一致。现在两处都经由 {@link #toKind}；"哪些结果需要展示"
 * 由 {@link #isPresentable} 显式声明。
 * <p>
 * Single mapping from unread result codes to {@link RecoveryDecision.ResultKind}. The cold-start
 * policy and the recovery ViewModel used to keep diverging copies (3 vs 5 codes). Both now use
 * {@link #toKind}; which kinds are shown is declared in {@link #isPresentable}.
 */
public final class RecoveryResultCodes {

    public static final String NONE = "";
    public static final String COMPLETED = "completed";
    public static final String FAILED_TIMEOUT = "failed_timeout";
    public static final String BREAK_STARTED = "break_started";
    /** 用户提前结束并已保存专注时长。 */
    public static final String EARLY_ENDED = "early_ended";
    /** 有效专注不足门槛，已丢弃。 */
    public static final String DISCARDED_SHORT = "discarded_short";
    /** 严格模式下用户结束，已丢弃（目前只用于 UI 本地反馈，不写入 last_result）。 */
    public static final String DISCARDED_STRICT = "discarded_strict";

    private RecoveryResultCodes() {
    }

    /**
     * 完整映射；未知或空码返回 {@link RecoveryDecision.ResultKind#NONE}。
     * Full mapping; unknown/empty codes yield NONE.
     */
    public static RecoveryDecision.ResultKind toKind(@Nullable String code) {
        if (code == null || code.isEmpty()) {
            return RecoveryDecision.ResultKind.NONE;
        }
        switch (code) {
            case COMPLETED:
                return RecoveryDecision.ResultKind.COMPLETED;
            case FAILED_TIMEOUT:
                return RecoveryDecision.ResultKind.FAILED_TIMEOUT;
            case BREAK_STARTED:
                return RecoveryDecision.ResultKind.BREAK_STARTED;
            case EARLY_ENDED:
                return RecoveryDecision.ResultKind.EARLY_ENDED;
            case DISCARDED_SHORT:
                return RecoveryDecision.ResultKind.DISCARDED_SHORT;
            default:
                return RecoveryDecision.ResultKind.NONE;
        }
    }

    /**
     * 无活动快照时，该未读结果是否需要向用户展示。
     * <p>
     * 所有可识别结果（含 EARLY_ENDED / DISCARDED_SHORT）都展示，
     * 冷启动与"结算后再进入"两条路径不再因先后顺序不同而表现不一致。
     * 每个结果只展示一次：展示即消费（见 SessionRecoveryViewModel / UnreadResultWatcher）。
     * <p>
     * Whether an unread result is shown when there is no active snapshot. Every recognised kind
     * is shown, so the cold-start and settle-poll paths agree. Each result
     * is shown exactly once (consumed when shown).
     */
    public static boolean isPresentable(RecoveryDecision.ResultKind kind) {
        return kind != null && kind != RecoveryDecision.ResultKind.NONE;
    }
}
