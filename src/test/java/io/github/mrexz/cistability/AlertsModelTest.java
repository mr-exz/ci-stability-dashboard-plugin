package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Alerts tab: what fired in the period, and what each alert measured against its thresholds. */
class AlertsModelTest {

    @TempDir
    Path tmp;

    private static final long NOW = Instant.parse("2026-12-03T15:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;

    private static StatsStore.AlertSample sample(String key, long at, double v, String level) {
        return new StatsStore.AlertSample(key, at, v, 10, Double.NaN, level, "count", false);
    }

    @Test
    void historyAndSeries() throws Exception {
        StatsStore store = new StatsStore(tmp.resolve("a.db").toFile());
        try {
            String q = "queue|queuelength";
            assertTrue(store.addAlertSample(sample(q, NOW - 60 * MIN, 3, "OK")));
            assertFalse(store.addAlertSample(sample(q, NOW - 58 * MIN, 4, "OK")), "too soon, same level");
            assertTrue(store.addAlertSample(sample(q, NOW - 57 * MIN, 12, "WARNING")), "the level changed");
            assertTrue(store.addAlertSample(sample(q, NOW - 30 * MIN, 5, "OK")));
            store.addAlertEvent(new StatsStore.AlertEvent(
                    NOW - 57 * MIN,
                    q,
                    "WARNING",
                    "OK",
                    "queuelength",
                    "",
                    "Jenkins / Build queue",
                    "12 builds wait",
                    "warning over 10"));
            store.addAlertEvent(new StatsStore.AlertEvent(
                    NOW - 30 * MIN,
                    q,
                    "RECOVERED",
                    "WARNING",
                    "queuelength",
                    "",
                    "Jenkins / Build queue",
                    "5 builds wait",
                    "warning over 10"));
            store.addAlertEvent(new StatsStore.AlertEvent(
                    NOW - 20 * MIN,
                    "streak|secret|main|secret/master",
                    "CRITICAL",
                    "OK",
                    "streak",
                    "secret",
                    "Secret / master",
                    "3 failed in a row",
                    ""));

            JSONObject m = AlertsModel.compute(
                    store, List.of(), DashboardModel.Schedule.LAST_7, NOW, project -> !project.equals("secret"));
            JSONArray h = m.getJSONArray("history");
            assertEquals(2, h.size(), "the hidden project's alert is left out");
            assertEquals("RECOVERED", h.getJSONObject(0).getString("kind"), "newest first");
            assertEquals("Queue length", h.getJSONObject(1).getString("rule"));
            JSONArray pts = m.getJSONObject("series").getJSONObject(q).getJSONArray("points");
            assertEquals(3, pts.size());
            assertEquals("WARNING", pts.getJSONArray(1).getString(4));
            assertEquals(12.0, pts.getJSONArray(1).getDouble(1));
            assertFalse(m.getJSONObject("series").has("streak|secret|main|secret/master"));
        } finally {
            store.close();
        }
    }
}
