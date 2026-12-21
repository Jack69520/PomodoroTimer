package com.skyinit.pomodorotimer.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class LogRedactionTest {

    @Test
    public void user_keepsOnlyFourCharPrefix() {
        assertEquals("<none>", LogRedaction.user(null));
        assertEquals("<none>", LogRedaction.user(""));
        assertEquals("abc", LogRedaction.user("abc"));
        assertEquals("abcd", LogRedaction.user("abcd"));
        assertEquals("abcd…", LogRedaction.user("abcde"));
        assertEquals("1234…", LogRedaction.user("1234567890"));
    }
}
