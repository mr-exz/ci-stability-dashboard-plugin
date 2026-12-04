package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ActivityLogTest {

    @AfterEach
    void clear() {
        ActivityLog.clear();
    }

    @Test
    void newestFirstAndRepeatsCounted() {
        ActivityLog.clear();
        ActivityLog.add(ActivityLog.Level.INFO, "recalculation", "started", 1);
        ActivityLog.add(ActivityLog.Level.WARNING, "configuration", "view 'x' skipped", 2);
        ActivityLog.add(ActivityLog.Level.INFO, "recalculation", "done", 3);
        ActivityLog.add(ActivityLog.Level.WARNING, "configuration", "view 'x' skipped", 4);
        JSONArray a = ActivityLog.json();
        assertEquals(3, a.size());
        JSONObject top = a.getJSONObject(0);
        assertEquals("view 'x' skipped", top.getString("message"));
        assertEquals(2, top.getInt("count"));
        assertEquals(2, top.getLong("first_ms"));
        assertEquals(4, top.getLong("at_ms"));
        assertEquals("done", a.getJSONObject(1).getString("message"));
    }

    @Test
    void keepsTheNewest() {
        ActivityLog.clear();
        for (int i = 0; i < ActivityLog.MAX + 10; i++) {
            ActivityLog.add(ActivityLog.Level.INFO, "pull requests", "read " + i, i);
        }
        JSONArray a = ActivityLog.json();
        assertEquals(ActivityLog.MAX, a.size());
        assertEquals("read " + (ActivityLog.MAX + 9), a.getJSONObject(0).getString("message"));
        assertEquals("read 10", a.getJSONObject(ActivityLog.MAX - 1).getString("message"));
    }

    @Test
    void causeMessage() {
        assertEquals("x: boom", ActivityLog.withCause("x", new RuntimeException("boom")));
        assertEquals("x: IllegalStateException", ActivityLog.withCause("x", new IllegalStateException()));
    }
}
