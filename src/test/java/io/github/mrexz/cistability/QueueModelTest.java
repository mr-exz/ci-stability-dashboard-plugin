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

    private static StatsStore.QueueItemRow item(
            long id, String job, Integer number, String kind, String label, long leftMs, long blockedMs, long agentMs) {
        return new StatsStore.QueueItemRow(
                id,
                job,
                number,
                kind,
                label,
                leftMs - blockedMs - agentMs,
                leftMs,
                blockedMs,
                agentMs,
                true,
                "why " + id);
    }

    @Test
    void itemsByLabelAndLongest() throws Exception {
        StatsStore store = new StatsStore(tmp.resolve("items.db").toFile());
        try {
            long at = NOW - 2 * QueueModel.HOUR;
            store.addQueueSample(new StatsStore.QueueSample(at, 3, 20 * MIN, 1, 20 * MIN));
            store.addQueueItem(item(1, "staging/vm-create", 7, "node", "cloud", at, 0, 20 * MIN));
            store.addQueueItem(item(2, "staging/vm-create", 8, "node", "cloud", at + MIN, 0, 2 * MIN));
            store.addQueueItem(item(3, "promote-component", 41, "build", null, at, 40 * MIN, 0));
            store.addQueueItem(item(4, "components/api-build/master", 9, "node", "docker", at, 0, 1_000));
            store.addQueueItem(item(5, "hidden", 1, "node", "cloud", at, 0, 50 * MIN));
            // a multibranch scan: apart from the builds
            store.addQueueItem(item(7, "image-build", null, "scan", "built-in", at, 0, 90_000));
            // the period before
            store.addQueueItem(
                    item(6, "staging/vm-create", 1, "node", "cloud", NOW - 10 * DashboardModel.DAY, 0, 5 * MIN));

            JSONObject q = QueueModel.compute(
                    store,
                    DashboardModel.Schedule.LAST_7,
                    NOW,
                    null,
                    job -> job.equals("hidden") ? null : "/job/" + job + "/");
            JSONObject cur = q.getJSONObject("kpi").getJSONObject("current");
            assertEquals(3, cur.getInt("waited"), "20m, 2m and the hidden 50m; 1s is not a wait");
            assertEquals(50 * MIN, cur.getLong("agent_max"));
            assertEquals(1, cur.getInt("agent_peak"));
            assertEquals(1, q.getJSONObject("kpi").getJSONObject("previous").getInt("waited"));

            JSONObject cloud = q.getJSONArray("labels").getJSONObject(0);
            assertEquals("cloud", cloud.getString("label"));
            assertEquals(3, cloud.getInt("items"));
            assertEquals(3, cloud.getInt("waited"));
            assertEquals(72 * MIN, cloud.getLong("total"));
            assertEquals((at / QueueModel.HOUR) % 24, cloud.getInt("busiest_hour"));

            var hist = q.getJSONArray("wait_histogram");
            assertEquals(5, hist.size(), "<1m, 1–2m, 2–5m, 5–15m, 15m+");
            assertEquals("<1m", hist.getJSONObject(0).getString("label"));
            assertEquals(2, hist.getJSONObject(0).getInt("count"), "the blocked build (no agent wait) and the 1s");
            assertEquals("2–5m", hist.getJSONObject(2).getString("label"));
            assertEquals(1, hist.getJSONObject(2).getInt("count"), "2m is in 2–5m; the scan is not counted");
            assertEquals(2, hist.getJSONObject(4).getInt("count"), "20m and 50m");

            var longest = q.getJSONArray("longest");
            assertEquals(4, longest.size(), "the hidden job and the 1s wait are left out; the scan shows");
            assertEquals("scan", longest.getJSONObject(3).getString("kind"));
            JSONObject first = longest.getJSONObject(0);
            assertEquals("promote-component", first.getString("job"), "40m blocked");
            assertEquals("/job/promote-component/41/", first.getString("url"));
            assertEquals(20 * MIN, longest.getJSONObject(1).getLong("agent_ms"));

            int entered = 0;
            int started = 0;
            int scans = 0;
            for (Object o : q.getJSONArray("flow")) {
                entered += ((JSONObject) o).getInt("entered");
                started += ((JSONObject) o).getInt("started");
                scans += ((JSONObject) o).getInt("scans");
            }
            assertEquals(5, entered, "builds and node blocks");
            assertEquals(5, started);
            assertEquals(1, scans);
            for (Object o : q.getJSONArray("labels")) {
                assertFalse("built-in".equals(((JSONObject) o).getString("label")), "scans are not in the labels");
            }
        } finally {
            store.close();
        }
    }

    @Test
    void scansStoredAsBuildsAreMovedOnce() throws Exception {
        java.io.File db = tmp.resolve("old.db").toFile();
        StatsStore store = new StatsStore(db);
        try {
            store.addQueueItem(item(1, "components/api-build", null, "build", null, NOW, 0, 2 * MIN)); // 18.3: a scan
            store.addQueueItem(item(2, "components/api-build/master", 4, "build", null, NOW, 0, 2 * MIN));
        } finally {
            store.close();
        }
        store = new StatsStore(db);
        try {
            var kinds = new java.util.HashMap<Long, String>();
            for (StatsStore.QueueItemRow r : store.longestQueueItems(0, NOW + 1, 10)) {
                kinds.put(r.id(), r.kind());
            }
            assertEquals("scan", kinds.get(1L));
            assertEquals("build", kinds.get(2L));
        } finally {
            store.close();
        }
    }
}
