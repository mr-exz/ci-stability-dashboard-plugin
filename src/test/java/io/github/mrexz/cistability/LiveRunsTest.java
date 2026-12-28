package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

class LiveRunsTest {

    private static final long NOW = Instant.parse("2026-12-28T12:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;

    private static final Flow FLOW = new Flow(
            "component-to-image",
            "Component to image",
            List.of(
                    new Flow.Step("Merged & built", Pattern.compile("components/(?<name>.+)-build"), null, Set.of()),
                    new Flow.Step(
                            "Verified", Pattern.compile("promote-component"), null, Set.of("upstream", "parameter")),
                    new Flow.Step("Published", Pattern.compile("image-build"), null, Set.of("changelog"))));

    private final List<StatsStore.RunRow> runs = new ArrayList<>();
    private final List<StatsStore.LinkRow> links = new ArrayList<>();

    private StatsStore.RunRow comp(String c, int n, long startMin) {
        String project = "components/" + c + "-build";
        StatsStore.RunRow r = new StatsStore.RunRow(
                project + "/master", n, project, "master", false, "rev" + n, NOW - startMin * MIN, 5 * MIN, "SUCCESS");
        runs.add(r);
        return r;
    }

    private static LiveRuns.Live promote(String state, int number, long sinceMin, StatsStore.RunRow to, String kind) {
        return new LiveRuns.Live(
                state,
                "promote-component",
                number,
                "promote-component",
                null,
                false,
                NOW - sinceMin * MIN,
                LiveRuns.QUEUED.equals(state) ? "Build #" + 181 + " is already in progress" : null,
                List.of(new StatsStore.LinkRow("promote-component", number, to.job(), to.number(), kind)));
    }

    private JSONArray flows() {
        return FlowModel.compute(runs, links, List.of(FLOW), NOW, DashboardModel.Schedule.of(null));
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
    void waitingChainsGetTheirQueuedOrRunningBuild() {
        StatsStore.RunRow old = comp("events", 1, 600); // delivered to the second step: the flow is measured
        StatsStore.RunRow done = new StatsStore.RunRow(
                "promote-component",
                170,
                "promote-component",
                null,
                false,
                null,
                NOW - 590 * MIN,
                10 * MIN,
                "SUCCESS");
        runs.add(done);
        links.add(new StatsStore.LinkRow(done.job(), done.number(), old.job(), old.number(), "upstream"));
        StatsStore.RunRow running = comp("s3-gw", 191, 90);
        StatsStore.RunRow first = comp("table-gw", 164, 60);
        StatsStore.RunRow second = comp("cp", 119, 40);
        comp("ui", 71, 30);
        StatsStore.RunRow other = comp("api", 77, 20);

        List<LiveRuns.Live> live = List.of(
                promote(LiveRuns.RUNNING, 181, 12, running, "upstream"),
                promote(LiveRuns.QUEUED, 0, 30, second, "parameter"),
                promote(LiveRuns.QUEUED, 0, 50, first, "upstream"),
                // an image build that names the api build in a parameter: the step only follows the changelog
                new LiveRuns.Live(
                        LiveRuns.RUNNING,
                        "image-build/master",
                        9,
                        "image-build",
                        "master",
                        false,
                        NOW,
                        null,
                        List.of(new StatsStore.LinkRow(
                                "image-build/master", 9, other.job(), other.number(), "parameter"))));

        JSONArray flows = flows();
        assertEquals(
                Set.of("Verified", "Published"), // events was verified and waits for its image
                Set.copyOf(LiveRuns.awaited(flows, List.of(FLOW)).stream()
                        .map(Flow.Step::name)
                        .toList()));
        LiveRuns.attach(flows, List.of(FLOW), live);

        JSONObject r = chain(flows, "s3-gw").getJSONObject("live");
        assertEquals("running", r.getString("state"));
        assertEquals(181, r.getInt("number"));
        assertFalse(r.has("ahead"));

        JSONObject q1 = chain(flows, "table-gw").getJSONObject("live");
        assertEquals("queued", q1.getString("state"));
        assertTrue(q1.get("number") instanceof net.sf.json.JSONNull, "no build number in the queue");
        assertEquals(0, q1.getInt("ahead"), "the oldest in the queue");
        assertEquals(1, q1.getInt("running"));
        assertEquals(NOW - 50 * MIN, q1.getLong("since_ms"));
        assertEquals("Build #181 is already in progress", q1.getString("why"));

        assertEquals(1, chain(flows, "cp").getJSONObject("live").getInt("ahead"), "queued after table-gw");
        assertFalse(chain(flows, "ui").has("live"), "nothing queued or running for it");
        assertFalse(chain(flows, "api").has("live"), "a link of a kind the step does not follow");
        JSONObject delivered = chain(flows, "events");
        assertFalse(delivered.has("live"), "verified, and no image build is queued or running for it");
    }
}
