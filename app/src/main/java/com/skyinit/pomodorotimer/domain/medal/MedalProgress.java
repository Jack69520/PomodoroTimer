package com.skyinit.pomodorotimer.domain.medal;

/**
 * 单枚勋章的解锁状态与进度。
 */
public final class MedalProgress {

    public final Medal medal;
    public final long current;
    public final long target;
    public final boolean unlocked;

    public MedalProgress(Medal medal, long current, long target, boolean unlocked) {
        this.medal = medal;
        this.current = current;
        this.target = target;
        this.unlocked = unlocked;
    }
}
