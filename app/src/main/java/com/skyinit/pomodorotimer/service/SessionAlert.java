package com.skyinit.pomodorotimer.service;

/**
 * 需要响铃提醒的计时阶段切换节点（从 {@link TimerService} 搬出，供 {@link TimerAlertDispatcher} 使用）。
 * Phase transitions that trigger an alert.
 */
enum SessionAlert {
    STUDY_STARTED,
    BREAK_STARTED,
    BREAK_ENDED,
    SESSION_FAILED
}
