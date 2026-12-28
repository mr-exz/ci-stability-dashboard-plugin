package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

class ChainPullsTest {

    private static final long NOW = Instant.parse("2026-12-28T12:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;

    private static final Flow FLOW = new Flow(
            "component-to-image",
            "Component to image",
            List.of(
                    new Flow.Step("Merged & built", Pattern.compile("components/(?<name>.+)-build"), null, Set.of()),
                    new Flow.Step(
                            "Verified",
                            Pattern.compile("promote-component"),
                            null,
                            Set.of("upstream", "parameter"),
                            120 * MIN),
                    new Flow.Step("Published", Pattern.compile("image-build"), null, Set.of("changelog"))));

    private final List<StatsStore.RunRow> runs = new ArrayList<>();
    private final List<StatsStore.LinkRow> links = new ArrayList<>();
    private final List<StatsStore.PullRequestRow> pulls = new ArrayList<>();

    private StatsStore.RunRow run(String job, int n, String project, String branch, boolean pr, String rev, long ago) {
        StatsStore.RunRow r =
                new StatsStore.RunRow(job, n, project, branch, pr, rev, NOW - ago * MIN, 5 * MIN, "SUCCESS");
        runs.add(r);
        return r;
    }

    private void link(StatsStore.RunRow from, StatsStore.RunRow to, String kind) {
        links.add(new StatsStore.LinkRow(from.job(), from.number(), to.job(), to.number(), kind));
    }

    private void pull(String project, int id, String state, String mergeSha) {
        pulls.add(new StatsStore.PullRequestRow(
                project,
                id,
                "Update " + project + " " + id,
                "robot",
                "dev/x-" + id,
                "master",
                state,
                NOW - 200 * MIN,
                NOW - 100 * MIN,
                "MERGED".equals(state) ? NOW - 100 * MIN : null,
                mergeSha,
                null,
                1,
                "https://scm.example.com/pr/" + id,
                List.of()));
    }

    private JSONArray flows() {
        JSONArray flows = FlowModel.compute(runs, links, List.of(FLOW), NOW, DashboardModel.Schedule.of(null));
        ChainPulls.attach(flows, runs, links, pulls);
        return flows;
    }

    private static JSONObject chain(JSONArray flows, String row) {
        for (Object c : flows.getJSONObject(0).getJSONArray("chains")) {
            if (row.equals(((JSONObject) c).getString("row"))) {
                return (JSONObject) c;
            }
        }
        throw new AssertionError("no chain of " + row);
    }

    @Test
    void aLaterStepsPullRequestIsFoundByItsBuildsLinksAndByItsMergeCommit() {
        // core: its promote run started a test run that names the image pull request's build; not merged yet
        StatsStore.RunRow core =
                run("components/core-build/master", 379, "components/core-build", "master", false, "c1", 300);
        StatsStore.RunRow promote = run("promote-component", 190, "promote-component", null, false, null, 280);
        link(promote, core, "upstream");
        StatsStore.RunRow prBuild = run("image-build/PR-306", 1, "image-build", "PR-306", true, "p306", 270);
        StatsStore.RunRow verify = run("image-verify", 38, "image-verify", null, false, null, 260);
        link(verify, promote, "upstream");
        link(verify, prBuild, "parameter");
        link(verify, core, "parameter"); // also names the component build: not what makes it a later step's
        pull("image-build", 306, "OPEN", null);

        // api: nothing links its pull request's build; the master image build is of its merge commit
        StatsStore.RunRow api =
                run("components/api-build/master", 78, "components/api-build", "master", false, "c2", 500);
        StatsStore.RunRow promote2 = run("promote-component", 189, "promote-component", null, false, null, 480);
        link(promote2, api, "upstream");
        StatsStore.RunRow image = run("image-build/master", 430, "image-build", "master", false, "04B884E9", 440);
        link(image, promote2, "changelog");
        pull("image-build", 305, "MERGED", "04b884e9");

        // ui: no pull request after its first step; its own project's pull request is its feature, not one of these
        StatsStore.RunRow ui = run("components/ui-build/master", 71, "components/ui-build", "master", false, "c3", 100);
        StatsStore.RunRow uiPr = run("components/ui-build/PR-9", 4, "components/ui-build", "PR-9", true, "c3", 150);
        StatsStore.RunRow promote3 = run("promote-component", 191, "promote-component", null, false, null, 90);
        link(promote3, ui, "upstream");
        link(promote3, uiPr, "parameter");

        JSONArray flows = flows();

        JSONArray ofCore = chain(flows, "core").getJSONArray("pulls");
        assertEquals(1, ofCore.size());
        JSONObject p = ofCore.getJSONObject(0);
        assertEquals("image-build", p.getString("project"));
        assertEquals(306, p.getInt("id"));
        assertEquals(1, p.getInt("step"), "the step whose run it is linked with, not the first one");
        assertEquals("OPEN", p.getString("state"));
        assertEquals("https://scm.example.com/pr/306", p.getString("url"));
        assertEquals(
                "image-build/PR-306", p.getJSONArray("runs").getJSONObject(0).getString("job"));

        JSONArray ofApi = chain(flows, "api").getJSONArray("pulls");
        assertEquals(1, ofApi.size());
        assertEquals(305, ofApi.getJSONObject(0).getInt("id"));
        assertEquals(2, ofApi.getJSONObject(0).getInt("step"), "the step that built its merge commit");
        assertTrue(ofApi.getJSONObject(0).getJSONArray("runs").isEmpty());

        assertFalse(chain(flows, "ui").has("pulls"));
    }

    @Test
    void aRunningBuildOfTheNextStepAlsoLeadsToThePullRequestAndWithoutAStoredOneItIsStillNamed() {
        StatsStore.RunRow core =
                run("components/core-build/master", 380, "components/core-build", "master", false, "c1", 60);
        StatsStore.RunRow old =
                run("components/core-build/master", 1, "components/core-build", "master", false, "c0", 900);
        StatsStore.RunRow done = run("promote-component", 100, "promote-component", null, false, null, 880);
        link(done, old, "upstream");
        // promote-component #192 still runs (not stored); the test run it started has finished
        StatsStore.RunRow prBuild = run("image-build/PR-307", 1, "image-build", "PR-307", true, "p307", 40);
        StatsStore.RunRow verify = run("image-verify", 39, "image-verify", null, false, null, 30);
        links.add(new StatsStore.LinkRow("image-verify", 39, "promote-component", 192, "upstream"));
        link(verify, prBuild, "parameter");

        JSONArray flows = FlowModel.compute(runs, links, List.of(FLOW), NOW, DashboardModel.Schedule.of(null));
        LiveRuns.attach(
                flows,
                List.of(FLOW),
                List.of(new LiveRuns.Live(
                        LiveRuns.RUNNING,
                        "promote-component",
                        192,
                        "promote-component",
                        null,
                        false,
                        NOW - 50 * MIN,
                        null,
                        List.of(new StatsStore.LinkRow(
                                "promote-component", 192, core.job(), core.number(), "upstream")))));
        ChainPulls.attach(flows, runs, links, pulls);

        JSONObject newest = null;
        for (Object c : flows.getJSONObject(0).getJSONArray("chains")) {
            JSONObject cj = (JSONObject) c;
            if (cj.getJSONArray("hits").getJSONObject(0).getInt("number") == 380) {
                newest = cj;
            }
        }
        JSONObject p = newest.getJSONArray("pulls").getJSONObject(0);
        assertEquals(307, p.getInt("id"));
        assertEquals(1, p.getInt("step"));
        assertTrue(net.sf.json.JSONNull.getInstance().equals(p.get("url")), "no stored pull request: only named");
        assertEquals(1, p.getJSONArray("runs").size());
    }

    @Test
    void aFlowSaysWhichWaitOfAStepIsLong() {
        run("components/core-build/master", 379, "components/core-build", "master", false, "c1", 300);
        JSONArray w = flows().getJSONObject(0).getJSONArray("wait_warning_ms");
        assertEquals(3, w.size());
        assertEquals(120 * MIN, w.getLong(1));
        assertTrue(net.sf.json.JSONNull.getInstance().equals(w.get(0)));
    }
}
