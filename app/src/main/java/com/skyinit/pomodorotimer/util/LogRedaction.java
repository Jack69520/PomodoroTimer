package com.skyinit.pomodorotimer.util;

import androidx.annotation.Nullable;

/**
 * 日志脱敏（纯 Java）：用户 ID 只保留前 4 位，避免日志泄露完整账户标识。
 * Log redaction: user ids keep only their first 4 characters.
 */
public final class LogRedaction {

    private static final int VISIBLE_PREFIX = 4;

    private LogRedaction() {
    }

    public static String user(@Nullable String userId) {
        if (userId == null || userId.isEmpty()) {
            return "<none>";
        }
        return userId.length() <= VISIBLE_PREFIX
                ? userId
                : userId.substring(0, VISIBLE_PREFIX) + "…";
    }
}
