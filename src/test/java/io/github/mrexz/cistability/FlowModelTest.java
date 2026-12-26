package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

class FlowModelTest {

    private static final long NOW = Instant.parse("2026-11-29T12:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;
    private static final Set<String> ALL = Set.of("upstream", "parameter", "changelog");

    /** Built on master -> verified (started by it) -> published (a commit message names the verify run). */
    private static final Flow FLOW = new Flow(
            "component-to-image",
            "Component to image",
            List.of(
                    new Flow.Step("Merged & built", Pattern.compile("components/(?<name>.+)-build"), null, ALL),
                    new Flow.Step("Verified", Pattern.compile("promote-component"), null, Set.of("upstream")),
                    new Flow.Step("Published", Pattern.compile("image-build"), null, Set.of("changelog"))));

    private final List<StatsStore.RunRow> runs = new ArrayList<>();
    private final List<StatsStore.LinkRow> links = new ArrayList<>();

    private StatsStore.RunRow comp(String c, int n, long startMin, long durMin, String result) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "components/" + c + "-build/master",
                n,
                "components/" + c + "-build",
                "master",
                false,
                "rev" + n,
                NOW - startMin * MIN,
                durMin * MIN,
                result);
        runs.add(r);
        return r;
    }

    private StatsStore.RunRow plain(String job, int n, long startMin, long durMin, String result) {
        StatsStore.RunRow r =
                new StatsStore.RunRow(job, n, job, null, false, null, NOW - startMin * MIN, durMin * MIN, result);
        runs.add(r);
        return r;
    }

    private StatsStore.RunRow image(int n, long startMin, long durMin, String result) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "image-build/master",
                n,
                "image-build",
                "master",
                false,
                "i" + n,
                NOW - startMin * MIN,
                durMin * MIN,
                result);
        runs.add(r);
        return r;
    }

    private void link(StatsStore.RunRow from, StatsStore.RunRow to, String kind) {
        links.add(new StatsStore.LinkRow(from.job(), from.number(), to.job(), to.number(), kind));
    }

    private List<FlowModel.Chain> chains() {
        return FlowModel.chains(FLOW, runs, links, 0, NOW);
    }

    @Test
    void deliveredChainLeadTimesAndWaits() {
        StatsStore.RunRow c = comp("billing", 1, 300, 20, "SUCCESS"); // 300 min ago, ends at -280
        StatsStore.RunRow v1 = plain("promote-component", 10, 250, 10, "FAILURE"); // a failed try...
        StatsStore.RunRow v2 = plain("promote-component", 11, 230, 40, "SUCCESS"); // ...then a green one
        StatsStore.RunRow i = image(5, 180, 15, "SUCCESS");
        link(v1, c, "upstream");
        link(v2, c, "upstream");
        link(i, v2, "changelog");

        FlowModel.Chain ch = chains().get(0);
        assertEquals("delivered", ch.status());
        assertEquals("billing", ch.row());
        assertEquals(11, ch.hits().get(1).run().number(), "the first successful run of the step is taken");
        assertEquals(50 * MIN, ch.hits().get(1).waitMs(), "from the build's end (-280) to the verify start (-230)");
        assertEquals(110 * MIN, ch.leadTo(1), "300 -> 190 min ago");
        assertEquals(135 * MIN, ch.leadTo(2), "300 -> 165 min ago");
    }

    @Test
    void failedWaitingStoppedAndLinkKinds() {
        StatsStore.RunRow red = comp("api", 1, 100, 10, "FAILURE");
        StatsStore.RunRow c2 = comp("web", 1, 100, 10, "SUCCESS");
        StatsStore.RunRow v = plain("promote-component", 3, 80, 10, "FAILURE");
        link(v, c2, "upstream");
        StatsStore.RunRow c3 = comp("auth", 1, 30, 10, "SUCCESS"); // nothing yet, 20 min after its end
        StatsStore.RunRow c4 = comp("billing", 1, 3 * 24 * 60, 10, "SUCCESS"); // nothing for 3 days
        StatsStore.RunRow v4 = plain("promote-component", 4, 3 * 24 * 60 - 20, 10, "SUCCESS");
        link(v4, c4, "parameter"); // this step only follows upstream links
        StatsStore.RunRow c5 = comp("events", 1, 4 * 24 * 60, 10, "SUCCESS"); // the oldest linked chain
        link(plain("promote-component", 2, 4 * 24 * 60 - 15, 10, "SUCCESS"), c5, "upstream");

        List<FlowModel.Chain> all = chains();
        assertEquals("stopped", find(all, "billing").status(), "a parameter link does not count for this step");
        assertEquals("failed", find(all, "api").status());
        assertEquals(0, find(all, "api").failedStep());
        assertEquals("failed", find(all, "web").status());
        assertEquals(1, find(all, "web").failedStep());
        assertEquals("waiting", find(all, "auth").status());
        assertNull(find(all, "web").leadTo(1));
        assertEquals(red.number(), find(all, "api").hits().get(0).run().number());
        assertEquals(c3.number(), find(all, "auth").hits().get(0).run().number());
    }

    @Test
    void measuredFromTheFirstLinkedChain() {
        comp("billing", 1, 10 * 24 * 60, 10, "SUCCESS"); // before the verify job existed: no chain
        comp("api", 1, 9 * 24 * 60, 10, "FAILURE"); // also before: not a failed chain either
        StatsStore.RunRow c = comp("web", 1, 2 * 24 * 60, 10, "SUCCESS");
        link(plain("promote-component", 1, 2 * 24 * 60 - 20, 10, "SUCCESS"), c, "upstream");
        StatsStore.RunRow later = comp("auth", 1, 24 * 60 + 60, 10, "SUCCESS"); // after: stopped

        List<FlowModel.Chain> all = chains();
        assertEquals(
                List.of("web", "auth"), all.stream().map(FlowModel.Chain::row).toList());
        assertEquals("stopped", find(all, "auth").status());
        assertEquals(later.number(), find(all, "auth").hits().get(0).run().number());

        links.clear();
        assertTrue(chains().isEmpty(), "nothing linked yet: nothing to measure");
    }

    private static FlowModel.Chain find(List<FlowModel.Chain> chains, String row) {
        return chains.stream().filter(c -> c.row().equals(row)).findFirst().orElseThrow();
    }

    @Test
    void cellsAndKpis() {
        StatsStore.RunRow c = comp("billing", 1, 300, 20, "SUCCESS");
        StatsStore.RunRow v = plain("promote-component", 11, 230, 40, "SUCCESS");
        StatsStore.RunRow i = image(5, 180, 15, "SUCCESS");
        link(v, c, "upstream");
        link(i, v, "changelog");

        JSONObject f = FlowModel.compute(runs, links, List.of(FLOW), NOW, DashboardModel.Schedule.MIXED)
                .getJSONObject(0);
        JSONObject kpi = f.getJSONObject("kpi").getJSONObject("current");
        assertEquals(1, kpi.getInt("delivered"));
        assertEquals(135 * MIN, kpi.getLong("lead_median"));
        assertEquals(110 * MIN, kpi.getLong("reach_1_median"), "time to the middle step");
        assertEquals("billing", f.getJSONArray("rows").getJSONObject(0).getString("label"));
        assertEquals("delivered", f.getJSONArray("chains").getJSONObject(0).getString("status"));
    }

    @Test
    void recentChainsGetTheirStagesInPipelineOrder() {
        StatsStore.RunRow c = comp("billing", 1, 300, 10, "SUCCESS");
        StatsStore.RunRow v = plain("promote-component", 7, 280, 20, "FAILURE");
        link(v, c, "upstream");
        JSONArray flows = FlowModel.compute(runs, links, List.of(FLOW), NOW, DashboardModel.Schedule.LAST_7);
        FlowModel.attachStages(
                flows,
                List.of(
                        new StatsStore.StageRow("promote-component", 7, 1, "Create environment", "FAILED", 0, 2 * MIN),
                        new StatsStore.StageRow("promote-component", 7, 0, "Build image", "SUCCESS", 0, MIN),
                        new StatsStore.StageRow("promote-component", 99, 0, "Another run", "SUCCESS", 0, MIN)));

        JSONArray hits =
                flows.getJSONObject(0).getJSONArray("chains").getJSONObject(0).getJSONArray("hits");
        assertEquals("rev1", hits.getJSONObject(0).getString("revision"));
        assertEquals(0, hits.getJSONObject(0).getJSONArray("stages").size(), "no stage data: an empty list");
        JSONArray stages = hits.getJSONObject(1).getJSONArray("stages");
        assertEquals(2, stages.size(), "only this run's stages");
        assertEquals("Build image", stages.getJSONObject(0).getString("name"));
        assertEquals("FAILED", stages.getJSONObject(1).getString("status"));
        assertEquals(2 * MIN, stages.getJSONObject(1).getLong("duration_ms"));
    }
}
