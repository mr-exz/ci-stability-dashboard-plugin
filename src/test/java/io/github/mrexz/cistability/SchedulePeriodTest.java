package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The dashboard's periods: columns over the period, KPIs against the period before. */
class SchedulePeriodTest {

    /** Thursday 2026-12-03 15:00 UTC. */
    private static final long NOW = Instant.parse("2026-12-03T15:00:00Z").toEpochMilli();

    private static long t(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    @Test
    void thisWeekFromMonday() {
        DashboardModel.Schedule s = DashboardModel.Schedule.of("week");
        List<DashboardModel.Column> cols = s.columns(NOW);
        assertEquals(4, cols.size(), "Mon..Thu");
        assertEquals(t("2026-11-30T00:00:00Z"), cols.get(0).startMs());
        assertTrue(cols.get(0).daily());
        DashboardModel.Window w = s.window(NOW);
        assertEquals(t("2026-11-30T00:00:00Z"), w.from());
        assertEquals(t("2026-11-23T00:00:00Z"), w.prevFrom());
        assertEquals(w.from(), w.prevTo());
    }

    @Test
    void thisMonthFromTheFirst() {
        DashboardModel.Schedule s = DashboardModel.Schedule.of("month");
        assertEquals(3, s.columns(NOW).size(), "Dec 1..3");
        DashboardModel.Window w = s.window(NOW);
        assertEquals(t("2026-12-01T00:00:00Z"), w.from());
        assertEquals(t("2026-11-01T00:00:00Z"), w.prevFrom(), "the whole month before");
    }

    @Test
    void lastDaysAndMonths() {
        DashboardModel.Schedule d7 = DashboardModel.Schedule.of("7d");
        assertEquals(7, d7.columns(NOW).size());
        assertTrue(d7.columns(NOW).get(0).daily());
        DashboardModel.Window w = d7.window(NOW);
        assertEquals(NOW - 7 * DashboardModel.DAY, w.from());
        assertEquals(NOW - 14 * DashboardModel.DAY, w.prevFrom());

        DashboardModel.Schedule m3 = DashboardModel.Schedule.of("90d");
        assertEquals(13, m3.columns(NOW).size());
        assertFalse(m3.columns(NOW).get(0).daily(), "weekly columns");
        assertEquals(NOW - 90 * DashboardModel.DAY, m3.window(NOW).from());
        assertEquals(52, DashboardModel.Schedule.of("365d").columns(NOW).size());
    }

    @Test
    void onePeriodListForEveryPage() {
        assertEquals(DashboardModel.Schedule.LAST_7, DashboardModel.Schedule.of(null));
        assertEquals(
                DashboardModel.Schedule.LAST_7, DashboardModel.Schedule.of("days"), "the old job page keys are gone");
        net.sf.json.JSONObject p = DashboardModel.Schedule.of("week").json(NOW);
        assertEquals("week", p.getString("key"));
        assertEquals("This week", p.getString("label"));
        assertEquals("the week before", p.getString("before"));
        assertEquals(t("2026-11-30T00:00:00Z"), p.getLong("from"));
        assertEquals(t("2026-11-23T00:00:00Z"), p.getLong("prev_from"));
        assertEquals(8, p.getJSONArray("options").size(), "every period but the tests' mixed");
        assertEquals("7d", p.getJSONArray("options").getJSONObject(2).getString("key"));
    }
}
