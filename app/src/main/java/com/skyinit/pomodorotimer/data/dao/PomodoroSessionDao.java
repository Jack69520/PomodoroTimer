package com.skyinit.pomodorotimer.data.dao;

import androidx.lifecycle.LiveData;
import androidx.room.Dao;
import androidx.room.Delete;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.Update;

import com.skyinit.pomodorotimer.ui.statistics.CategoryStats;
import com.skyinit.pomodorotimer.ui.statistics.DailyStats;
import com.skyinit.pomodorotimer.ui.statistics.HourlyStats;
import com.skyinit.pomodorotimer.data.entity.PomodoroSession;

import java.util.List;

@Dao
public interface PomodoroSessionDao {
    @Insert
    void insert(PomodoroSession session);

    @Update
    void update(PomodoroSession session);

    @Delete
    void delete(PomodoroSession session);

    @Query("DELETE FROM pomodoro_sessions WHERE userId = :userId")
    void deleteSessionsByUserId(String userId);

    @Query("SELECT * FROM pomodoro_sessions WHERE id = :id LIMIT 1")
    LiveData<PomodoroSession> getSessionById(int id);

    @Query("SELECT * FROM pomodoro_sessions WHERE id = :id LIMIT 1")
    PomodoroSession getSessionByIdSync(int id);

    @Query("SELECT * FROM pomodoro_sessions WHERE userId = :userId ORDER BY startTime DESC")
    LiveData<List<PomodoroSession>> getAllSessions(String userId);

    @Query("SELECT * FROM pomodoro_sessions WHERE userId = :userId AND startTime >= :startTime AND startTime <= :endTime ORDER BY startTime DESC")
    LiveData<List<PomodoroSession>> getSessionsByDateRange(String userId, long startTime, long endTime);

    /**
     * 日历/列表展示用：排除同一轮专注中因暂停产生的未完成快照（存在同 startTime 的已完成记录时）。
     */
    @Query("SELECT * FROM pomodoro_sessions WHERE userId = :userId AND startTime >= :startTime AND startTime <= :endTime "
            + "AND NOT (completed = 0 AND EXISTS ("
            + "SELECT 1 FROM pomodoro_sessions AS twin WHERE twin.userId = pomodoro_sessions.userId "
            + "AND twin.startTime = pomodoro_sessions.startTime AND twin.completed = 1)) "
            + "ORDER BY startTime DESC")
    LiveData<List<PomodoroSession>> getDisplayableSessionsByDateRange(String userId, long startTime, long endTime);

    /**
     * 终态行计数：完成（completed=1）或提前结束/超时失败（earlyEnd=1）。结算幂等判定用。
     * Count terminal rows (completed, early-ended or failed) for settlement idempotency.
     */
    @Query("SELECT COUNT(*) FROM pomodoro_sessions WHERE userId = :userId AND startTime = :startTime "
            + "AND (completed = 1 OR earlyEnd = 1)")
    int countTerminalSessions(String userId, long startTime);

    /**
     * 只删除旧版本遗留的暂停快照行（completed=0 且 earlyEnd=0），绝不触及终态失败/提前结束行。
     * Delete only legacy pause-snapshot rows; never touches terminal failed/early-ended rows.
     */
    @Query("DELETE FROM pomodoro_sessions WHERE userId = :userId AND startTime = :startTime "
            + "AND completed = 0 AND earlyEnd = 0")
    int deleteLegacyPauseSnapshots(String userId, long startTime);

    @Query("SELECT * FROM pomodoro_sessions WHERE userId = :userId AND completed = 1 "
            + "AND startTime >= :startTime AND startTime <= :endTime "
            + "AND (pauseCount > 0 OR (pauseReasons IS NOT NULL AND pauseReasons != '') "
            + "OR (pauseReason IS NOT NULL AND pauseReason != ''))")
    List<PomodoroSession> getCompletedSessionsWithPausesInRangeSync(String userId, long startTime, long endTime);

    @Query("SELECT * FROM pomodoro_sessions WHERE userId = :userId AND completed = 1 ORDER BY startTime DESC")
    LiveData<List<PomodoroSession>> getCompletedSessions(String userId);

    @Query("SELECT COUNT(*) FROM pomodoro_sessions WHERE userId = :userId AND completed = 1 AND startTime >= :startTime AND startTime <= :endTime")
    LiveData<Integer> getCompletedSessionsCount(String userId, long startTime, long endTime);

    @Query("SELECT SUM(duration) FROM pomodoro_sessions WHERE userId = :userId "
            + "AND countedInFocusDuration = 1 AND startTime >= :startTime AND startTime <= :endTime")
    LiveData<Long> getTotalDuration(String userId, long startTime, long endTime);

    @Query("SELECT * FROM pomodoro_sessions WHERE userId = :userId AND startTime >= :startTime AND startTime <= :endTime AND category = :category ORDER BY startTime DESC")
    LiveData<List<PomodoroSession>> getSessionsByCategoryAndDateRange(String userId, long startTime, long endTime, String category);

    @Query("SELECT * FROM pomodoro_sessions WHERE userId = :userId AND completed = 1 AND startTime >= :startTime AND startTime <= :endTime AND category = :category ORDER BY startTime DESC")
    List<PomodoroSession> getSessionsByCategoryAndDateRangeSync(String userId, long startTime, long endTime, String category);

    @Query("SELECT category, "
            + "SUM(CASE WHEN completed = 1 THEN 1 ELSE 0 END) as count, "
            + "SUM(CASE WHEN countedInFocusDuration = 1 THEN duration ELSE 0 END) as totalDuration "
            + "FROM pomodoro_sessions WHERE userId = :userId "
            + "AND (completed = 1 OR countedInFocusDuration = 1) "
            + "AND startTime >= :startTime AND startTime <= :endTime GROUP BY category")
    LiveData<List<CategoryStats>> getCategoryStats(String userId, long startTime, long endTime);

    @Query("SELECT category, "
            + "SUM(CASE WHEN completed = 1 THEN 1 ELSE 0 END) as count, "
            + "SUM(CASE WHEN countedInFocusDuration = 1 THEN duration ELSE 0 END) as totalDuration "
            + "FROM pomodoro_sessions WHERE userId = :userId "
            + "AND (completed = 1 OR countedInFocusDuration = 1) "
            + "AND startTime >= :startTime AND startTime <= :endTime GROUP BY category")
    List<CategoryStats> getCategoryStatsSync(String userId, long startTime, long endTime);

    @Query("SELECT startTime FROM pomodoro_sessions WHERE userId = :userId AND completed = 1 AND startTime >= :startTime AND startTime <= :endTime")
    List<Long> getSessionStartTimesInRangeSync(String userId, long startTime, long endTime);

    @Query("SELECT COUNT(*) FROM pomodoro_sessions WHERE userId = :userId AND completed = 1 AND startTime >= :startTime AND startTime <= :endTime")
    int getCompletedCountInRangeForUser(String userId, long startTime, long endTime);

    @Query("SELECT COUNT(*) FROM pomodoro_sessions WHERE userId = :userId AND completed = 1")
    int getTotalCompletedCountForUser(String userId);

    @Query("SELECT COALESCE(SUM(duration), 0) FROM pomodoro_sessions WHERE userId = :userId "
            + "AND countedInFocusDuration = 1")
    long getTotalCompletedDurationForUser(String userId);

    @Query("SELECT SUM(duration) FROM pomodoro_sessions WHERE userId = :userId "
            + "AND countedInFocusDuration = 1 AND startTime >= :startTime AND startTime <= :endTime")
    long getTotalDurationInRangeForUser(String userId, long startTime, long endTime);

    @Query("SELECT date(startTime/1000, 'unixepoch') as date, "
            + "SUM(CASE WHEN completed = 1 THEN 1 ELSE 0 END) as count, "
            + "SUM(CASE WHEN countedInFocusDuration = 1 THEN duration ELSE 0 END) as totalDuration "
            + "FROM pomodoro_sessions WHERE userId = :userId "
            + "AND (completed = 1 OR countedInFocusDuration = 1) "
            + "AND startTime >= :startTime AND startTime <= :endTime "
            + "GROUP BY date(startTime/1000, 'unixepoch') ORDER BY date")
    LiveData<List<DailyStats>> getDailyStatsInRange(String userId, long startTime, long endTime);

    @Query("SELECT date(startTime/1000, 'unixepoch') as date, "
            + "SUM(CASE WHEN completed = 1 THEN 1 ELSE 0 END) as count, "
            + "SUM(CASE WHEN countedInFocusDuration = 1 THEN duration ELSE 0 END) as totalDuration "
            + "FROM pomodoro_sessions WHERE userId = :userId "
            + "AND (completed = 1 OR countedInFocusDuration = 1) "
            + "AND startTime >= :startTime AND startTime <= :endTime "
            + "GROUP BY date(startTime/1000, 'unixepoch') ORDER BY date")
    List<DailyStats> getDailyStatsInRangeSync(String userId, long startTime, long endTime);

    @Query("SELECT CAST(strftime('%H', startTime/1000, 'unixepoch', 'localtime') AS INTEGER) as hour, "
            + "SUM(duration) as totalDuration FROM pomodoro_sessions WHERE userId = :userId "
            + "AND countedInFocusDuration = 1 AND startTime >= :startTime AND startTime <= :endTime "
            + "GROUP BY CAST(strftime('%H', startTime/1000, 'unixepoch', 'localtime') AS INTEGER) ORDER BY hour")
    LiveData<List<HourlyStats>> getHourlyStatsInRange(String userId, long startTime, long endTime);

    @Query("SELECT CAST(strftime('%H', startTime/1000, 'unixepoch', 'localtime') AS INTEGER) as hour, "
            + "SUM(duration) as totalDuration FROM pomodoro_sessions WHERE userId = :userId "
            + "AND countedInFocusDuration = 1 AND startTime >= :startTime AND startTime <= :endTime "
            + "GROUP BY CAST(strftime('%H', startTime/1000, 'unixepoch', 'localtime') AS INTEGER) ORDER BY hour")
    List<HourlyStats> getHourlyStatsInRangeSync(String userId, long startTime, long endTime);
}
