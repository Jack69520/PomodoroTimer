package com.skyinit.pomodorotimer.domain.timer;

/**
 * 启动恢复决策：根据账户边界、结算结果与快照时钟决定 UI/Service 行为。
 * <p>
 * 纯函数，无 Android 依赖。
 * <p>
 * 优先级：有效 active（静默恢复）&gt; 到期需结算 &gt; 无 active 的未读结果弹窗。
 */
public final class SessionRecoveryPolicy {

    private SessionRecoveryPolicy() {
    }

    /**
     * @param activeUserId         当前登录用户；Guest 时为 null/空
     * @param lastResult           未读结算结果码（见 RecoveryResultCodes）；空表示无
     * @param lastResultSessionId  结果对应会话 id
     * @param hasActiveCheckpoint  是否存在进行中快照
     * @param checkpointUserId     快照归属用户
     * @param running              快照是否运行中
     * @param paused               快照是否暂停
     * @param awaitingPostBreak    休息后待选择
     * @param remainingMs          运行中剩余毫秒（非运行可为 timeLeft）
     * @param pauseElapsedMs       已暂停时长
     * @param pauseTimeoutMs       暂停超时阈值
     * @param sessionId            快照会话 id
     */
    public static RecoveryDecision decide(String activeUserId,
                                          String lastResult,
                                          long lastResultSessionId,
                                          boolean hasActiveCheckpoint,
                                          String checkpointUserId,
                                          boolean running,
                                          boolean paused,
                                          boolean awaitingPostBreak,
                                          long remainingMs,
                                          long pauseElapsedMs,
                                          long pauseTimeoutMs,
                                          long sessionId) {
        boolean guest = activeUserId == null || activeUserId.isEmpty();
        boolean hasResult = lastResult != null && !lastResult.isEmpty();

        if (guest) {
            if (hasActiveCheckpoint || hasResult) {
                return RecoveryDecision.discardForeignOrGuest();
            }
            return RecoveryDecision.none();
        }

        if (hasActiveCheckpoint) {
            if (checkpointUserId == null || checkpointUserId.isEmpty()
                    || !activeUserId.equals(checkpointUserId)) {
                return RecoveryDecision.discardForeignOrGuest();
            }

            if (awaitingPostBreak) {
                return RecoveryDecision.continueActive(sessionId);
            }

            if (running) {
                if (remainingMs > 0L) {
                    return RecoveryDecision.continueActive(sessionId);
                }
                return RecoveryDecision.settleThenResult(sessionId);
            }

            if (paused) {
                long timeout = pauseTimeoutMs > 0L
                        ? pauseTimeoutMs
                        : TimerSessionPolicy.DEFAULT_PAUSE_TIMEOUT_MS;
                if (pauseElapsedMs < timeout) {
                    return RecoveryDecision.continueActive(sessionId);
                }
                return RecoveryDecision.settleThenResult(sessionId);
            }

            // active 标记存在但阶段不可识别：交 Service 结算/清理
            return RecoveryDecision.settleThenResult(sessionId);
        }

        // 无有效 active：仅「错过事件」时展示未读结算结果（映射与弹窗白名单见 RecoveryResultCodes）
        if (hasResult) {
            RecoveryDecision.ResultKind resultKind = RecoveryResultCodes.toKind(lastResult);
            if (RecoveryResultCodes.isPresentable(resultKind)) {
                return RecoveryDecision.showResult(resultKind, lastResultSessionId);
            }
        }

        return RecoveryDecision.none();
    }
}
