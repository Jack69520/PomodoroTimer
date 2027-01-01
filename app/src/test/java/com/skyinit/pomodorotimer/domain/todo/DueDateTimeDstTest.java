package com.skyinit.pomodorotimer.domain.todo;

import com.skyinit.pomodorotimer.data.entity.TodoItem;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DueDateTimeDstTest {

    private TimeZone originalTimeZone;

    @Before
    public void setUp() {
        originalTimeZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
    }

    @After
    public void tearDown() {
        TimeZone.setDefault(originalTimeZone);
    }

    private static long day(int year, int month, int dayOfMonth) {
        return LocalDate.of(year, month, dayOfMonth)
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static TodoItem task(long dueDate) {
        TodoItem item = new TodoItem();
        item.dueDate = dueDate;
        return item;
    }

    private static List<TodoItem> filter(List<TodoItem> tasks,
                                         TodoFilterQuery.DueDateFilter filter, long today) {
        return TodoFilterQuery.apply(tasks, TodoFilterQuery.PriorityFilter.ALL,
                filter, null, null, today, false);
    }

    @Test
    public void tomorrowAfterSpringForward_isRecognized() {
        long today = day(2026, 3, 8);
        long tomorrow = day(2026, 3, 9);
        assertTrue(DueDateTime.isTomorrow(tomorrow, today));
        assertEquals(DueDateTime.RelativeKind.TOMORROW,
                DueDateTime.relativeKind(tomorrow, today));
    }

    @Test
    public void tomorrowAfterFallBack_isRecognized() {
        long today = day(2026, 11, 1);
        long tomorrow = day(2026, 11, 2);
        assertTrue(DueDateTime.isTomorrow(tomorrow, today));
        assertEquals(DueDateTime.RelativeKind.TOMORROW,
                DueDateTime.relativeKind(tomorrow, today));
    }

    @Test
    public void yesterdayAfterSpringForward_isOneDayOverdue() {
        long today = day(2026, 3, 9);
        assertEquals(1, DueDateTime.overdueDays(day(2026, 3, 8), today));
    }

    @Test
    public void twoDaysAgoAcrossSpringForward_isTwoDaysOverdue() {
        assertEquals(2, DueDateTime.overdueDays(day(2026, 3, 7), day(2026, 3, 9)));
    }

    @Test
    public void tomorrowFilter_includesLocalMidnightOnShortAndLongDays() {
        for (int month : new int[]{3, 11}) {
            int date = month == 3 ? 8 : 1;
            long today = day(2026, month, date);
            TodoItem tomorrow = task(day(2026, month, date + 1));
            List<TodoItem> tasks = Arrays.asList(task(0L), task(today), tomorrow,
                    task(day(2026, month, date + 2)));
            assertEquals(Collections.singletonList(tomorrow),
                    filter(tasks, TodoFilterQuery.DueDateFilter.TOMORROW, today));
        }
    }

    @Test
    public void nextSevenDays_excludesEighthDayAcrossSpringForward() {
        long today = day(2026, 3, 2);
        TodoItem first = task(today);
        TodoItem seventh = task(day(2026, 3, 8));
        TodoItem eighth = task(day(2026, 3, 9));
        assertEquals(Arrays.asList(first, seventh), filter(
                Arrays.asList(task(0L), task(day(2026, 3, 1)), first, seventh, eighth),
                TodoFilterQuery.DueDateFilter.NEXT_7_DAYS, today));
    }

    @Test
    public void nextEightToFourteenDays_keepsCorrectBoundariesAcrossSpringForward() {
        long today = day(2026, 3, 2);
        TodoItem seventh = task(day(2026, 3, 8));
        TodoItem eighth = task(day(2026, 3, 9));
        TodoItem fourteenth = task(day(2026, 3, 15));
        TodoItem fifteenth = task(day(2026, 3, 16));
        assertEquals(Arrays.asList(eighth, fourteenth), filter(
                Arrays.asList(seventh, eighth, fourteenth, fifteenth),
                TodoFilterQuery.DueDateFilter.NEXT_8_TO_14_DAYS, today));
    }

    @Test
    public void nextThirtyDays_excludesThirtyFirstDayAcrossSpringForward() {
        long today = day(2026, 3, 2);
        TodoItem first = task(today);
        TodoItem thirtieth = task(day(2026, 3, 31));
        TodoItem thirtyFirst = task(day(2026, 4, 1));
        assertEquals(Arrays.asList(first, thirtieth),
                filter(Arrays.asList(first, thirtieth, thirtyFirst),
                        TodoFilterQuery.DueDateFilter.NEXT_30_DAYS, today));
    }

    @Test
    public void normalDayAndFallBack_keepExistingDateSemantics() {
        long today = day(2026, 11, 2);
        assertEquals(1, DueDateTime.overdueDays(day(2026, 11, 1), today));
        assertEquals(0, DueDateTime.overdueDays(today, today));
        assertEquals(0, DueDateTime.overdueDays(day(2026, 11, 3), today));
        assertEquals(0, DueDateTime.overdueDays(0L, today));
        assertFalse(DueDateTime.isTomorrow(0L, today));
        assertTrue(DueDateTime.isTomorrow(day(2026, 11, 3), today));

        TodoItem seventh = task(day(2026, 11, 8));
        TodoItem eighth = task(day(2026, 11, 9));
        assertEquals(Collections.singletonList(seventh),
                filter(Arrays.asList(seventh, eighth), TodoFilterQuery.DueDateFilter.NEXT_7_DAYS,
                        today));
    }
}
