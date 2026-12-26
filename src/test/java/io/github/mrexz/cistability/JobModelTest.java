package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

class JobModelTest {

    private static final long NOW = Instant.parse("2026-11-29T12:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;
    private static final String P = "components/billing-build";

    private final List<StatsStore.RunRow> runs = new ArrayList<>();
    private final List<StatsStore.StageRow> stages = new ArrayList<>();

    private void run(String branch, boolean pr, int n, String iso, String result, Object... stageSpec) {
        String job = P + "/" + branch.replace("/", "%2F");
        runs.add(new StatsStore.RunRow(
                job, n, P, branch, pr, "rev" + n, Instant.parse(iso).toEpochMilli(), 30 * MIN, result));
        for (int i = 0; i < stageSpec.length; i += 3) {
            stages.add(new StatsStore.StageRow(
                    job,
                    n,
                    i / 3,
                    (String) stageSpec[i],
                    (String) stageSpec[i + 1],
                    0L,
                    ((Integer) stageSpec[i + 2]) * MIN));
        }
    }

    private static JSONObject lane(JSONObject model, String key) {
        for (Object o : model.getJSONArray("lanes")) {
            if (key.equals(((JSONObject) o).getString("key"))) {
                return (JSONObject) o;
            }
        }
        throw new AssertionError("no lane " + key + " in " + model.getJSONArray("lanes"));
    }

    @Test
    void lanesStagesBranchesAndRuns() {
        run("master", false, 1, "2026-11-25T08:00:00Z", "SUCCESS", "Build", "SUCCESS", 10, "Test", "SUCCESS", 20);
        run("master", false, 2, "2026-11-25T09:00:00Z", "FAILURE", "Build", "SUCCESS", 12, "Test", "FAILED", 5);
        run("master", false, 3, "2026-11-25T10:00:00Z", "SUCCESS", "Build", "SUCCESS", 14, "Test", "SUCCESS", 30);
        run("release/1.0", false, 1, "2026-11-26T08:00:00Z", "SUCCESS", "Build", "SUCCESS", 9);
        run("PR-7", true, 1, "2026-11-27T08:00:00Z", "SUCCESS", "Build", "SUCCESS", 8, "Test", "NOT_EXECUTED", 0);
        run("feature/x", false, 1, "2026-11-28T08:00:00Z", "ABORTED");

        JSONObject m = JobModel.compute(P, runs, stages, Section.EXAMPLE, NOW, DashboardModel.Schedule.MIXED);
        assertEquals("billing", m.getString("row"));
        JSONArray lanes = m.getJSONArray("lanes");
        assertEquals(4, lanes.size());
        assertEquals("main", lanes.getJSONObject(0).getString("key"), "lanes in rule order");
        assertEquals("release", lanes.getJSONObject(1).getString("key"));
        assertEquals("pr", lanes.getJSONObject(2).getString("key"));
        assertEquals("dev", lanes.getJSONObject(3).getString("key"));

        JSONObject main = lane(m, "main");
        JSONArray st = main.getJSONArray("stages");
        assertEquals("Build", st.getJSONObject(0).getString("name"), "stages in their usual order");
        assertEquals("Test", st.getJSONObject(1).getString("name"));
        int day = DashboardModel.columnOf(
                DashboardModel.columns(NOW, 13),
                Instant.parse("2026-11-25T08:00:00Z").toEpochMilli());
        JSONObject test = st.getJSONObject(1).getJSONArray("cells").getJSONObject(day);
        assertEquals(3, test.getInt("runs"));
        assertEquals(1, test.getInt("failed"), "a FAILED stage counts as a failure");
        assertEquals(25 * MIN, test.getLong("median"), "over the successful executions only: 20 and 30");
        JSONObject build = st.getJSONObject(0).getJSONArray("cells").getJSONObject(day);
        assertEquals(12 * MIN, build.getLong("median"));

        JSONArray mainRuns = main.getJSONArray("runs");
        assertEquals(3, mainRuns.size());
        assertEquals(3, mainRuns.getJSONObject(0).getInt("number"), "newest first");
        assertEquals(
                "FAILED",
                mainRuns.getJSONObject(1)
                        .getJSONArray("stages")
                        .getJSONObject(1)
                        .getString("status"));

        JSONObject pr = lane(m, "pr");
        assertEquals("PR-7", pr.getJSONArray("branches").getJSONObject(0).getString("branch"));
        JSONObject prTest = pr.getJSONArray("stages").getJSONObject(1);
        assertEquals("Test", prTest.getString("name"), "a skipped stage still shows as a column");
        int prDay = DashboardModel.columnOf(
                DashboardModel.columns(NOW, 13),
                Instant.parse("2026-11-27T08:00:00Z").toEpochMilli());
        assertEquals(
                0, prTest.getJSONArray("cells").getJSONObject(prDay).getInt("runs"), "skipped is not an execution");

        JSONObject dev = lane(m, "dev");
        assertEquals(0, dev.getJSONArray("stages").size(), "no stages recorded for that run");
    }

    @Test
    void untrackedProject() {
        assertNull(JobModel.compute(
                "testbeds/create-vm", runs, stages, Section.EXAMPLE, NOW, DashboardModel.Schedule.MIXED));
    }
}
