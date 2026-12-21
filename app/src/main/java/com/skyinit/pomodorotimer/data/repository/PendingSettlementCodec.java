package com.skyinit.pomodorotimer.data.repository;

import androidx.annotation.Nullable;

import com.skyinit.pomodorotimer.domain.timer.SessionEndReason;
import com.skyinit.pomodorotimer.domain.timer.SessionSettlement;
import com.skyinit.pomodorotimer.domain.timer.SettleOutcome;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 待写记录（{@link SessionSettlement}）与 JSON 字符串的互转，带 {@code formatVersion}。
 * <p>
 * 解码失败（未知版本、字段缺失、值非法）统一返回 null，由调用方<b>保留原值并跳过</b>：
 * 删除一条读不懂的记录等于静默丢失一次专注，而保留它最多只是每次重放多一行日志。
 * <p>
 * JSON codec for pending settlements, versioned. Any decode failure (unknown version, missing
 * field, invalid value) returns null and the caller keeps the raw value and skips it: deleting an
 * unreadable record silently loses a focus session, keeping it only costs a log line per replay.
 */
final class PendingSettlementCodec {

    private static final String F_VERSION = "v";
    private static final String F_USER = "userId";
    private static final String F_START = "startTime";
    private static final String F_OUTCOME = "outcome";
    private static final String F_END_REASON = "endReason";
    private static final String F_ACTIVE = "activeMs";
    private static final String F_PAUSED = "pausedMs";
    private static final String F_PLANNED = "plannedMs";
    private static final String F_END_TIME = "endTime";
    private static final String F_TASK = "taskId";
    private static final String F_SUB_TASK = "subTaskId";
    private static final String F_CATEGORY = "category";
    private static final String F_TAGS = "tags";
    private static final String F_PAUSE_COUNT = "pauseCount";
    private static final String F_REASONS = "pauseReasons";
    private static final String F_HEADLINE = "pauseReason";

    private PendingSettlementCodec() {
    }

    static String encode(SessionSettlement s) {
        try {
            JSONObject o = new JSONObject();
            o.put(F_VERSION, SessionSettlement.FORMAT_VERSION);
            o.put(F_USER, s.userId);
            o.put(F_START, s.sessionStartTime);
            o.put(F_OUTCOME, s.outcome.name());
            o.put(F_END_REASON, s.endReason.name());
            o.put(F_ACTIVE, s.activeDurationMs);
            o.put(F_PAUSED, s.pausedDurationMs);
            o.put(F_PLANNED, s.plannedDurationMs);
            o.put(F_END_TIME, s.endTimeMs);
            o.put(F_TASK, s.taskId);
            o.put(F_SUB_TASK, s.subTaskId);
            putNullable(o, F_CATEGORY, s.category);
            putNullable(o, F_TAGS, s.tags);
            o.put(F_PAUSE_COUNT, s.pauseCount);
            JSONArray reasons = new JSONArray();
            for (String reason : s.pauseReasons) {
                reasons.put(reason);
            }
            o.put(F_REASONS, reasons);
            putNullable(o, F_HEADLINE, s.headlinePauseReason);
            return o.toString();
        } catch (JSONException e) {
            // 只可能来自非有限数值，而字段全是 long/int/String，不会发生。
            // Only possible for non-finite numbers; all fields are long/int/String.
            throw new IllegalStateException("Unexpected JSON failure", e);
        }
    }

    /** @return 解码结果；任何问题返回 null（调用方保留原值）/ null on any problem (caller keeps raw) */
    @Nullable
    static SessionSettlement decode(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(raw);
            if (o.getInt(F_VERSION) != SessionSettlement.FORMAT_VERSION) {
                return null;
            }
            List<String> reasons = new ArrayList<>();
            JSONArray array = o.getJSONArray(F_REASONS);
            for (int i = 0; i < array.length(); i++) {
                reasons.add(array.getString(i));
            }
            return SessionSettlement.builder()
                    .session(o.getString(F_USER), o.getLong(F_START))
                    .result(SettleOutcome.valueOf(o.getString(F_OUTCOME)),
                            SessionEndReason.valueOf(o.getString(F_END_REASON)))
                    .durations(o.getLong(F_ACTIVE), o.getLong(F_PAUSED),
                            o.getLong(F_PLANNED), o.getLong(F_END_TIME))
                    .task(o.getInt(F_TASK), o.getInt(F_SUB_TASK),
                            getNullable(o, F_CATEGORY), getNullable(o, F_TAGS))
                    .pauses(o.getInt(F_PAUSE_COUNT), reasons, getNullable(o, F_HEADLINE))
                    .build();
        } catch (JSONException | IllegalArgumentException e) {
            // IllegalArgumentException 覆盖未知枚举名与 SessionSettlement 校验失败。
            // Covers unknown enum names and SessionSettlement validation failures.
            return null;
        }
    }

    private static void putNullable(JSONObject o, String name, @Nullable String value)
            throws JSONException {
        o.put(name, value != null ? value : JSONObject.NULL);
    }

    @Nullable
    private static String getNullable(JSONObject o, String name) throws JSONException {
        if (!o.has(name)) {
            throw new JSONException("missing " + name);
        }
        return o.isNull(name) ? null : o.getString(name);
    }
}
