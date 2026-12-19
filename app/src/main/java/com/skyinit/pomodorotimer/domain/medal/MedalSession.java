package com.skyinit.pomodorotimer.domain.medal;

/**
 * 勋章评估所需的会话输入快照，避免 domain 层直接依赖 Room 实体。
 */
public final class MedalSession {

    public final long startTime;
    public final long durationMs;
    public final boolean completed;
    public final boolean countedInFocusDuration;

    public MedalSession(long startTime, long durationMs, boolean completed, boolean countedInFocusDuration) {
        this.startTime = startTime;
        this.durationMs = durationMs;
        this.completed = completed;
        this.countedInFocusDuration = countedInFocusDuration;
    }
}
