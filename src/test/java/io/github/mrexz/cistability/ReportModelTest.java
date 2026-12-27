package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mrexz.cistability.config.ReportConfig;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

class ReportModelTest {

    private static final long NOW = Instant.parse("2026-12-17T12:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;
    private static final long DAY_MIN = 24 * 60;
    private static final Set<String> ALL = Set.of("upstream", "parameter", "changelog");

    private static final Flow FLOW = new Flow(
            "component-to-image",
            "Component to image",
            List.of(
                    new Flow.Step("Built", Pattern.compile("components/(?<name>.+)-build"), null, ALL),
                    new Flow.Step("Promoted", Pattern.compile("promote-component"), null, Set.of("upstream")),
                    new Flow.Step("Image", Pattern.compile("image-build"), null, Set.of("changelog"))));

    private final List<StatsStore.RunRow> runs = new ArrayList<>();
    private final List<StatsStore.StageRow> stages = new ArrayList<>();
    private final List<StatsStore.LinkRow> links = new ArrayList<>();
    private int promoteNo = 1;
    private int imageNo = 1;

    private StatsStore.RunRow comp(String c, int n, long startMin, String result) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "components/" + c + "-build/master",
                n,
                "components/" + c + "-build",
                "master",
                false,
                c + n,
                NOW - startMin * MIN,
                10 * MIN,
                result);
        runs.add(r);
        return r;
    }

    /** A promote run for a component build, with stages: each "name:STATUS". */
    private StatsStore.RunRow promote(StatsStore.RunRow comp, long startMin, long durMin, String result, String... st) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "promote-component",
                promoteNo++,
                "promote-component",
                null,
                false,
                null,
                NOW - startMin * MIN,
                durMin * MIN,
                result);
        runs.add(r);
        links.add(new StatsStore.LinkRow(r.job(), r.number(), comp.job(), comp.number(), "upstream"));
        for (int i = 0; i < st.length; i++) {
            String[] p = st[i].split(":");
            stages.add(new StatsStore.StageRow(r.job(), r.number(), i, p[0], p[1], r.startedMs(), MIN));
        }
        return r;
    }

    private void image(StatsStore.RunRow promote, long startMin) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "image-build/master",
                imageNo++,
                "image-build",
                "master",
                false,
                "i",
                NOW - startMin * MIN,
                5 * MIN,
                "SUCCESS");
        runs.add(r);
        links.add(new StatsStore.LinkRow(r.job(), r.number(), promote.job(), promote.number(), "changelog"));
    }

    private JSONObject report(ReportConfig cfg) {
        JSONArray a =
                ReportModel.compute(runs, stages, links, List.of(FLOW), NOW, DashboardModel.Schedule.of("7d"), cfg);
        assertEquals(1, a.size());
        return a.getJSONObject(0);
    }

    private static List<String> kinds(JSONObject r) {
        List<String> out = new ArrayList<>();
        for (Object f : r.getJSONArray("findings")) {
            out.add(((JSONObject) f).getString("kind"));
        }
        return out;
    }

    @Test
    void attemptsFailedStagesAndTimeLost() {
        StatsStore.RunRow c = comp("billing", 1, 300, "SUCCESS");
        promote(c, 280, 20, "FAILURE", "Build image:SUCCESS", "Create environment:FAILED", "Tests:NOT_EXECUTED");
        StatsStore.RunRow ok = promote(c, 250, 30, "SUCCESS", "Build image:SUCCESS", "Create environment:SUCCESS");
        image(ok, 210);

        JSONObject r = report(new ReportConfig());
        JSONObject cur = r.getJSONObject("current");
        assertEquals(1, cur.getInt("chains"));
        assertEquals(1, cur.getInt("delivered"));
        assertEquals(4, cur.getInt("attempts"), "the build, two promotions, the image");
        assertEquals(20 * MIN, cur.getLong("lost_ms"), "the failed promotion");
        assertEquals(95 * MIN, cur.getLong("lead_median"), "300 -> 205 min ago");

        JSONObject step = r.getJSONArray("steps").getJSONObject(1);
        assertEquals(2, step.getInt("runs"));
        assertEquals(1, step.getInt("passed"));
        assertEquals(30 * MIN, step.getLong("median_ms"));
        JSONObject why = step.getJSONArray("failures").getJSONObject(0);
        assertEquals("stage", why.getString("kind"));
        assertEquals("Create environment", why.getString("stage"));
        JSONArray st = step.getJSONArray("stages");
        assertEquals("Build image", st.getJSONObject(0).getString("name"), "pipeline order");
        assertEquals(1, st.getJSONObject(1).getInt("failed"));
        JSONObject stand = st.getJSONObject(1);
        assertEquals(2, stand.getInt("executed"), "ran in both promotions");
        assertEquals(0, stand.getInt("unstable"));
        assertEquals(1, stand.getInt("ok"));
        assertEquals(1, stand.getInt("n"), "times: only the stage of the run that passed");
        assertEquals(MIN, stand.getLong("p90_ms"));
        assertEquals(MIN, stand.getLong("max_ms"));
        assertEquals(2, stand.getInt("max_number"), "the slowest execution: the second promotion");
        JSONObject tests = st.getJSONObject(2);
        assertEquals(0, tests.getInt("executed"), "not executed is not a failure");
        assertEquals(0, tests.getInt("n"));
        assertFalse(tests.has("p90_ms"));

        JSONObject row = r.getJSONArray("rows").getJSONObject(0);
        assertEquals("billing", row.getString("label"));
        assertEquals(4, row.getInt("attempts_n"));
        assertEquals(0, row.getInt("streak"));
    }

    @Test
    void findingsNeverDeliveredUnexplainedAndStreak() {
        for (int i = 0; i < 4; i++) { // nfs: four changes, every promotion red with green stages
            StatsStore.RunRow c = comp("nfs", i + 1, 600 - i * 100, "SUCCESS");
            promote(c, 580 - i * 100, 30, "FAILURE", "Build image:SUCCESS", "Tests:SUCCESS");
        }
        StatsStore.RunRow api = comp("api", 1, 1000, "SUCCESS"); // api: delivered once, then three red tries
        StatsStore.RunRow ok = promote(api, 990, 30, "SUCCESS", "Build image:SUCCESS");
        image(ok, 950);
        StatsStore.RunRow cp2 = comp("api", 2, 400, "SUCCESS");
        for (int i = 0; i < 3; i++) {
            promote(cp2, 380 - i * 60, 30, "FAILURE", "Build image:FAILED");
        }

        ReportConfig cfg = new ReportConfig();
        cfg.setMinRuns(3);
        JSONObject r = report(cfg);
        List<String> kinds = kinds(r);
        assertTrue(kinds.contains("never"), kinds.toString());
        assertTrue(kinds.contains("streak"), kinds.toString());
        assertTrue(kinds.contains("unexplained"), kinds.toString());
        assertTrue(kinds.contains("step"), kinds.toString());
        assertEquals("critical", r.getJSONArray("findings").getJSONObject(0).getString("level"), "critical first");

        JSONObject step = r.getJSONArray("steps").getJSONObject(1);
        assertEquals(8, step.getInt("runs"), "nfs 4, api 1 + 3");
        assertEquals(7, step.getInt("failed_runs"), "every promotion but api's first");
        JSONObject top = step.getJSONArray("failures").getJSONObject(0);
        assertEquals(ReportModel.NO_STAGE, top.getString("kind"), "4 with no failed stage, 3 at Build image");

        cfg.setStreak(0);
        cfg.setNeverDelivered(0);
        cfg.setUnexplainedPercent(0);
        List<String> off = kinds(report(cfg));
        assertFalse(off.contains("never") || off.contains("streak") || off.contains("unexplained"), off.toString());
    }

    @Test
    void fallingDeliveryRate() {
        // three days: 2 of 2, 1 of 2, 0 of 1 delivered
        int n = 1;
        long[][] days = {{3, 1}, {3, 1}, {2, 1}, {2, 0}, {1, 0}};
        for (long[] d : days) {
            StatsStore.RunRow c = comp("web", n++, d[0] * DAY_MIN - n * 30, "SUCCESS");
            StatsStore.RunRow p = promote(c, d[0] * DAY_MIN - n * 30 - 15, 10, d[1] == 1 ? "SUCCESS" : "FAILURE");
            if (d[1] == 1) {
                image(p, d[0] * DAY_MIN - n * 30 - 30);
            }
        }
        ReportConfig cfg = new ReportConfig();
        assertTrue(kinds(report(cfg)).contains("falling"));
        cfg.setFallingPeriods(0);
        assertFalse(kinds(report(cfg)).contains("falling"));
    }

    @Test
    void flowFilterAndFailedStage() {
        comp("billing", 1, 100, "SUCCESS");
        ReportConfig cfg = new ReportConfig();
        cfg.setFlows("other-.*");
        assertEquals(
                0,
                ReportModel.compute(runs, stages, links, List.of(FLOW), NOW, DashboardModel.Schedule.of("7d"), cfg)
                        .size());

        assertEquals(ReportModel.NO_DATA, ReportModel.failedStage(null));
        assertEquals(ReportModel.NO_DATA, ReportModel.failedStage(List.of()));
        assertEquals(
                "Deploy",
                ReportModel.failedStage(List.of(
                        new StatsStore.StageRow("j", 1, 1, "Deploy", "ABORTED", 0, 0),
                        new StatsStore.StageRow("j", 1, 0, "Build", "SUCCESS", 0, 0),
                        new StatsStore.StageRow("j", 1, 2, "Tests", "NOT_EXECUTED", 0, 0))));
        assertEquals(
                ReportModel.NO_STAGE,
                ReportModel.failedStage(List.of(new StatsStore.StageRow("j", 1, 0, "Build", "SUCCESS", 0, 0))));
    }

    @Test
    void waitsBeforeAStepAndPyramidBoxes() {
        StatsStore.RunRow c = comp("billing", 1, 300, "SUCCESS"); // ends 290 min ago
        promote(c, 280, 20, "FAILURE", "Build image:SUCCESS", "Create environment:FAILED");
        StatsStore.RunRow ok = promote(c, 250, 30, "SUCCESS", "Build image:SUCCESS", "Create environment:SUCCESS");
        image(ok, 210);
        comp("api", 1, 30, "SUCCESS"); // built, not promoted yet

        Flow flow = new Flow(
                FLOW.id(),
                FLOW.title(),
                FLOW.steps(),
                FLOW.leadTime(),
                FLOW.targets(),
                List.of(new Flow.Tier(
                        "Checks",
                        false,
                        List.of(
                                new Flow.Box(
                                        "Image and environment",
                                        1,
                                        Pattern.compile("Build image|Create environment"),
                                        false),
                                new Flow.Box("Promotion", 1, null, false),
                                new Flow.Box("Later", -1, null, false)))));
        JSONObject r = ReportModel.compute(
                        runs, stages, links, List.of(flow), NOW, DashboardModel.Schedule.LAST_7, new ReportConfig())
                .getJSONObject(0);

        JSONObject promoted = r.getJSONArray("steps").getJSONObject(1);
        assertEquals(1, promoted.getInt("wait_n"), "the chain that reached the step");
        assertEquals(40 * MIN, promoted.getLong("wait_median_ms"), "290 -> 250 min ago: the run the chain took");
        assertEquals(1, promoted.getJSONArray("wait_histogram").getJSONObject(4).getInt("count"), "15m+");
        JSONArray waiting = promoted.getJSONArray("waiting");
        assertEquals(1, waiting.size());
        assertEquals("api", waiting.getJSONObject(0).getString("row"));
        assertFalse(r.getJSONArray("steps").getJSONObject(0).has("wait_n"), "a chain starts at the first step");

        JSONArray report = new JSONArray();
        report.add(r);
        ReportModel.attachQueues(
                report,
                List.of(flow),
                List.of(
                        new StatsStore.QueueWait("promote-component", 40 * MIN),
                        new StatsStore.QueueWait("promote-component", 10_000),
                        new StatsStore.QueueWait("image-build/master", 5_000),
                        new StatsStore.QueueWait("image-build/PR-7", 90 * MIN)),
                List.of(new StatsStore.QueueWait("promote-component", 3 * MIN)),
                java.util.Map.of("promote-component", List.of(2 * MIN, 7 * MIN), "other", List.of(MIN)));
        r = report.getJSONObject(0); // the array holds its own copy
        promoted = r.getJSONArray("steps").getJSONObject(1);
        assertEquals(2, promoted.getInt("queue_n"));
        assertEquals(1, promoted.getInt("queue_waited"), "a minute or more");
        assertEquals(40 * MIN, promoted.getLong("queue_max_ms"));
        assertEquals(3 * MIN, promoted.getLong("prev_queue_p90_ms"));
        assertEquals(2, promoted.getInt("queued_now"));
        assertEquals(7 * MIN, promoted.getLong("queued_longest_ms"));
        JSONObject image = r.getJSONArray("steps").getJSONObject(2);
        assertEquals(1, image.getInt("queue_n"), "the master branch job, not the pull request's");
        assertEquals(0, image.getInt("queued_now"));

        JSONArray boxes = r.getJSONArray("boxes").getJSONArray(0);
        assertEquals(1, boxes.getJSONObject(0).getInt("n"), "the passed promotion");
        assertEquals(2 * MIN, boxes.getJSONObject(0).getLong("median_ms"), "its two stages, a minute each");
        assertEquals(30 * MIN, boxes.getJSONObject(1).getLong("median_ms"), "without stages: the whole run");
        assertEquals(0, boxes.getJSONObject(2).getInt("n"));
    }
}
