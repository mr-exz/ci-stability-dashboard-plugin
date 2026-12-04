package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Queue tab: minute samples in hourly buckets for a week, KPIs against the week before. */
class QueueModelTest {

    @TempDir
    Path tmp;

    private static final long NOW = Instant.parse("2026-12-03T15:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;

    @Test
    void bucketsAndKpis() throws Exception {
        StatsStore store = new StatsStore(tmp.resolve("q.db").toFile());
        try {
            // this period (7 days): an hour of 12 waiting, 8 minutes longest wait at its end
            long h = NOW - 2 * QueueModel.HOUR;
            for (int m = 0; m < 60; m++) {
                store.addQueueSample(new StatsStore.QueueSample(h + m * MIN, 12, m * 8 * MIN / 59));
            }
            // the period before: one quiet minute
            store.addQueueSample(new StatsStore.QueueSample(NOW - 10 * DashboardModel.DAY, 1, 30_000));
            // too old: dropped by the next sample
            store.addQueueSample(new StatsStore.QueueSample(NOW - 500 * DashboardModel.DAY, 99, 0));
            store.addQueueSample(new StatsStore.QueueSample(NOW - 3 * DashboardModel.DAY, 0, 0));

            JSONObject q = QueueModel.compute(store, DashboardModel.Schedule.LAST_7, NOW, null);
            assertFalse(q.getBoolean("alerts"));
            assertEquals(QueueModel.HOUR, q.getLong("bucket_ms"));
            assertEquals(2, q.getJSONArray("points").size(), "the busy hour and the quiet minute 3 days ago");
            JSONObject busy = q.getJSONArray("points").getJSONObject(1);
            assertEquals(12, busy.getInt("max"));
            assertEquals(8 * MIN, busy.getLong("wait_max"));

            JSONObject cur = q.getJSONObject("kpi").getJSONObject("current");
            assertEquals(12, cur.getInt("peak"));
            assertEquals(60 * MIN, cur.getLong("over_length_ms"), "60 minutes with over 10 waiting (default)");
            assertTrue(
                    cur.getLong("over_wait_ms") > 0 && cur.getLong("over_wait_ms") < 60 * MIN, "the minutes over 5m");
            assertEquals(1, q.getJSONObject("kpi").getJSONObject("previous").getInt("peak"));
            assertEquals(NOW - 10 * DashboardModel.DAY, store.firstQueueSample(), "the 500 days old one is gone");
        } finally {
            store.close();
        }
    }

    @Test
    void bucketSizes() {
        assertEquals(QueueModel.HOUR, QueueModel.bucketMs(7 * DashboardModel.DAY));
        assertEquals(3 * QueueModel.HOUR, QueueModel.bucketMs(30 * DashboardModel.DAY));
        assertEquals(12 * QueueModel.HOUR, QueueModel.bucketMs(90 * DashboardModel.DAY));
        assertEquals(DashboardModel.DAY, QueueModel.bucketMs(365 * DashboardModel.DAY));
    }
}
