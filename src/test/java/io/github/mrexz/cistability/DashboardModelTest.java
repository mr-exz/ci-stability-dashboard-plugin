package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

class DashboardModelTest {

    /** Sunday 2026-11-29 12:00 UTC. */
    private static final long NOW = Instant.parse("2026-11-29T12:00:00Z").toEpochMilli();

    private static final long MIN = 60_000L;

    private static long at(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private static StatsStore.RunRow main(int n, String iso, long durMin, String result, String rev) {
        return new StatsStore.RunRow(
                "components/billing-build/master",
                n,
                "components/billing-build",
                "master",
                false,
                rev,
                at(iso),
                durMin * MIN,
                result);
    }

    @Test
    void scheduleIsWeeksThenDaysEndingToday() {
        List<DashboardModel.Column> cols = DashboardModel.columns(NOW, 13);
        // daily part starts on the Monday of the week holding today-7 (2026-11-22 -> Monday 2026-11-16)
        long dailyStart = at("2026-11-16T00:00:00Z");
        long weekly = cols.stream().filter(c -> !c.daily()).count();
        long daily = cols.stream().filter(DashboardModel.Column::daily).count();
        assertEquals(11, weekly, "13 weeks back from the current Monday, minus the two shown as days");
        assertEquals(14, daily, "2026-11-16 .. 2026-11-29");
        assertEquals(at("2026-08-31T00:00:00Z"), cols.get(0).startMs());
        assertEquals(dailyStart, cols.get((int) weekly).startMs());
        assertEquals(at("2026-11-29T00:00:00Z"), cols.get(cols.size() - 1).startMs());
        for (int i = 1; i < cols.size(); i++) {
            assertEquals(cols.get(i - 1).endMs(), cols.get(i).startMs(), "contiguous: no day lost or doubled");
        }
    }

    @Test
    void mondayIsEpochArithmetic() {
        assertEquals(at("2026-11-23T00:00:00Z"), DashboardModel.monday(NOW));
        assertEquals(at("2026-11-23T00:00:00Z"), DashboardModel.monday(at("2026-11-23T00:00:00Z")));
        assertEquals(at("2025-12-29T00:00:00Z"), DashboardModel.monday(at("2026-01-01T10:00:00Z")), "across years");
    }

    @Test
    void statsAreOverSuccessfulRuns() {
        List<Long> s = List.of(10 * MIN, 20 * MIN, 30 * MIN, 40 * MIN);
        assertEquals(25 * MIN, DashboardModel.mean(s));
        assertEquals(25 * MIN, DashboardModel.median(s), "even: mean of the middle pair");
        assertEquals(40 * MIN, DashboardModel.p90(s), "nearest rank: ceil(0.9*4)=4th");
        assertEquals(20 * MIN, DashboardModel.median(List.of(10 * MIN, 20 * MIN, 90 * MIN)));
    }

    @Test
    void cellCountsRateDurationsAndFlaky() {
        List<StatsStore.RunRow> runs = new ArrayList<>();
        runs.add(main(1, "2026-11-25T08:00:00Z", 10, "SUCCESS", "a"));
        runs.add(main(2, "2026-11-25T09:00:00Z", 99, "FAILURE", "b"));
        runs.add(main(3, "2026-11-25T10:00:00Z", 30, "SUCCESS", "b")); // rerun of b passes: flaky
        runs.add(main(4, "2026-11-25T11:00:00Z", 5, "ABORTED", "c"));

        JSONObject model = DashboardModel.compute(runs, Section.EXAMPLE, NOW, DashboardModel.Schedule.MIXED);
        JSONObject components = model.getJSONArray("sections").getJSONObject(0);
        JSONArray rows = components.getJSONArray("rows");
        assertEquals(1, rows.size());
        assertEquals("billing", rows.getJSONObject(0).getString("label"));

        JSONArray cells = rows.getJSONObject(0).getJSONArray("main");
        int day = DashboardModel.columnOf(DashboardModel.columns(NOW, 13), at("2026-11-25T08:00:00Z"));
        JSONObject cell = cells.getJSONObject(day);
        assertEquals("complete", cell.getString("state"), "run #1 is stored: complete since creation");
        assertEquals(4, cell.getInt("runs"));
        assertEquals(2, cell.getInt("ok"));
        assertEquals(1, cell.getInt("failed"));
        assertEquals(1, cell.getInt("aborted"));
        assertEquals(2.0 / 3.0, cell.getDouble("rate"), 1e-9, "aborted runs are neither pass nor fail");
        assertEquals(2, cell.getInt("n"));
        assertEquals(20 * MIN, cell.getLong("median"));
        assertEquals(1, cell.getInt("flaky"));

        JSONObject kpi = components.getJSONObject("kpi").getJSONObject("main");
        assertEquals(4, kpi.getJSONObject("current").getInt("runs"));
        assertEquals(0, kpi.getJSONObject("previous").getInt("runs"));
    }

    @Test
    void coverageUnknownBeforeHistoryPartialOnHoles() {
        List<StatsStore.RunRow> runs = List.of(
                main(40, "2026-11-17T08:00:00Z", 10, "SUCCESS", null), // oldest stored: #1..#39 never seen
                main(41, "2026-11-18T08:00:00Z", 10, "SUCCESS", null),
                main(45, "2026-11-24T08:00:00Z", 10, "SUCCESS", null)); // #42..#44 discarded unseen
        List<DashboardModel.Column> cols = DashboardModel.columns(NOW, 13);
        String[] st = DashboardModel.coverage(runs, cols);

        assertEquals("unknown", st[0], "weeks before the oldest stored run");
        assertEquals("unknown", st[DashboardModel.columnOf(cols, at("2026-11-16T12:00:00Z"))]);
        assertEquals("partial", st[DashboardModel.columnOf(cols, at("2026-11-17T12:00:00Z"))], "holds the oldest");
        assertEquals("partial", st[DashboardModel.columnOf(cols, at("2026-11-20T12:00:00Z"))], "inside the hole");
        assertEquals("complete", st[DashboardModel.columnOf(cols, at("2026-11-26T12:00:00Z"))]);

        JSONObject model = DashboardModel.compute(runs, Section.EXAMPLE, NOW, DashboardModel.Schedule.MIXED);
        JSONArray cells = model.getJSONArray("sections")
                .getJSONObject(0)
                .getJSONArray("rows")
                .getJSONObject(0)
                .getJSONArray("main");
        assertTrue(cells.get(0) instanceof net.sf.json.JSONNull, "unknown is null in JSON, not 0");
        JSONObject zero = cells.getJSONObject(DashboardModel.columnOf(cols, at("2026-11-26T12:00:00Z")));
        assertEquals(0, zero.getInt("runs"), "a known period without runs is a real 0");
        assertFalse(zero.has("median") && !(zero.get("median") instanceof net.sf.json.JSONNull));
    }

    @Test
    void sectionsWithoutRunsHaveNoRows() {
        JSONObject model = DashboardModel.compute(List.of(), Section.EXAMPLE, NOW, DashboardModel.Schedule.MIXED);
        assertEquals(3, model.getJSONArray("sections").size());
        assertEquals(25, model.getJSONArray("columns").size());
        for (Object s : model.getJSONArray("sections")) {
            assertTrue(((JSONObject) s).getJSONArray("rows").isEmpty());
        }
    }

    @Test
    void daysAndWeeksSchedules() {
        // NOW is a Sunday (2026-11-29)
        List<DashboardModel.Column> days = DashboardModel.Schedule.LAST_30.columns(NOW);
        assertEquals(30, days.size());
        assertTrue(days.stream().allMatch(DashboardModel.Column::daily));
        assertEquals(at("2026-11-29T00:00:00Z"), days.get(29).startMs(), "ends today");
        assertEquals(at("2026-10-31T00:00:00Z"), days.get(0).startMs());

        List<DashboardModel.Column> weeks = DashboardModel.Schedule.LAST_180.columns(NOW);
        assertEquals(26, weeks.size());
        assertTrue(weeks.stream().noneMatch(DashboardModel.Column::daily));
        assertEquals(at("2026-11-23T00:00:00Z"), weeks.get(25).startMs(), "the current week, from Monday");
        assertTrue(weeks.get(25).contains(NOW));

        assertEquals(DashboardModel.Schedule.LAST_7, DashboardModel.Schedule.of(null));
        assertEquals(DashboardModel.Schedule.LAST_180, DashboardModel.Schedule.of("180d"));
        assertEquals(DashboardModel.Schedule.LAST_7, DashboardModel.Schedule.of("bogus"));
    }
}
