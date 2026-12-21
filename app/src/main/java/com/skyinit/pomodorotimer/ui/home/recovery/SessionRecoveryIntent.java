package com.skyinit.pomodorotimer.ui.home.recovery;

/** 会话恢复用户意图。 */
public enum SessionRecoveryIntent {
    EVALUATE_STARTUP,
    RETRY_EVALUATE,
    SERVICE_READY,
    OPEN_TIMER,
    /** 立即开始新一轮学习倒计时。 */
    START_NEW_ROUND,
    /** 关闭弹窗并回首页，便于长按修改默认时长。 */
    EDIT_NEXT_DURATION,
    DISMISS,
    ACK_DISCARD,
    /**
     * 宿主界面处于可见（RESUMED）状态，且未读结果可能出现或变化：若空闲则展示一次并消费。
     * Host is resumed and the unread result may have appeared: show it once if idle.
     */
    RECHECK_UNREAD
}
