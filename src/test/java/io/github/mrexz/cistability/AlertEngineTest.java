package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mrexz.cistability.alert.BuildTimeRule;
import io.github.mrexz.cistability.alert.DurationRule;
import io.github.mrexz.cistability.alert.FlakyRule;
import io.github.mrexz.cistability.alert.RateRule;
import io.github.mrexz.cistability.alert.StreakRule;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AlertEngineTest {

    private static final long NOW = Instant.parse("2026-11-29T12:00:00Z").toEpochMilli();
    private static final long HOUR = 3_600_000L;
    private static final String P = "components/billing-build";

    private final List<StatsStore.RunRow> runs = new ArrayList<>();
    private int n;

    private void run(String branch, long hoursAgo, String result, long durMin, String rev) {
        boolean pr = branch.startsWith("PR-");
        runs.add(new StatsStore.RunRow(
                P + "/" + branch, ++n, P, branch, pr, rev, NOW - hoursAgo * HOUR, durMin * 60_000L, result));
    }

    private static AlertEngine.Settings only(String rule) {
        StreakRule s = new StreakRule();
        RateRule r = new RateRule();
        DurationRule d = new DurationRule();
        FlakyRule f = new FlakyRule();
        BuildTimeRule b = new BuildTimeRule();
        b.setWarningMinutes(30);
        b.setCriticalMinutes(60);
        b.setEnabled(rule.equals("buildtime"));
        s.setEnabled(rule.equals("streak"));
        r.setEnabled(rule.equals("rate"));
        d.setEnabled(rule.equals("duration"));
        f.setEnabled(rule.equals("flaky"));
        return new AlertEngine.Settings(
                Set.of("main", "release", "all"),
                s,
                r,
                d,
                f,
                b,
                new io.github.mrexz.cistability.alert.LongRunningRule());
    }

    private List<AlertEngine.Finding> eval(String rule) {
        AlertEngine.Settings settings = only(rule);
        List<Section> views = Section.EXAMPLE.stream()
                .map(v -> new Section(v.id(), v.title(), v.jobs(), v.lanes(), settings, List.of()))
                .toList();
        return AlertEngine.evaluate(runs, views, NOW);
    }

    @Test
    void redStreakLevelsAndAbortedRunsAreSkipped() {
        run("master", 10, "SUCCESS", 10, "a");
        run("master", 9, "FAILURE", 10, "b");
        run("master", 8, "ABORTED", 10, "c"); // neither counts nor breaks
        run("master", 7, "UNSTABLE", 10, "d");
        List<AlertEngine.Finding> f = eval("streak");
        assertEquals(1, f.size());
        assertEquals(AlertEngine.Level.WARNING, f.get(0).level(), "2 in a row: warning");
        assertEquals("2 failed in a row", f.get(0).value());
        assertEquals("main", f.get(0).lane());

        run("master", 6, "FAILURE", 10, "e");
        assertEquals(AlertEngine.Level.CRITICAL, eval("streak").get(0).level());

        run("master", 5, "SUCCESS", 10, "f");
        assertEquals(AlertEngine.Level.OK, eval("streak").get(0).level(), "a green run ends it");
    }

    @Test
    void streakIsPerBranchAndOnlyOnConfiguredLanes() {
        run("release/1.0", 3, "FAILURE", 10, "a");
        run("release/1.0", 2, "FAILURE", 10, "b");
        run("release/2.0", 1, "SUCCESS", 10, "c");
        run("feature/x", 1, "FAILURE", 10, "d"); // dev lane: not in the alert lanes
        run("feature/x", 0, "FAILURE", 10, "e");
        List<AlertEngine.Finding> f = eval("streak");
        assertEquals(2, f.size(), "one finding per release branch, none for dev: " + f);
        AlertEngine.Finding r1 = f.stream()
                .filter(x -> x.job().endsWith("release/1.0"))
                .findFirst()
                .orElseThrow();
        assertEquals(AlertEngine.Level.WARNING, r1.level());
    }

    @Test
    void successRateNeedsEnoughRuns() {
        for (int i = 0; i < 4; i++) {
            run("master", 10 + i, i == 0 ? "FAILURE" : "SUCCESS", 10, "r" + i);
        }
        assertTrue(eval("rate").isEmpty(), "4 decided runs < minRuns 5: no judgement");
        run("master", 20, "FAILURE", 10, "x"); // 3 of 5 = 60% < 75%
        AlertEngine.Finding f = eval("rate").get(0);
        assertEquals(AlertEngine.Level.CRITICAL, f.level());
        assertEquals("60.0%", f.value());
    }

    @Test
    void durationRegressionAgainstThePreviousWeek() {
        for (int i = 0; i < 5; i++) {
            run("master", 24 * 10 + i, "SUCCESS", 10, "p" + i); // previous week: 10 min
            run("master", 24 * 2 + i, "SUCCESS", 13, "c" + i); // this week: 13 min (+30%)
        }
        AlertEngine.Finding f = eval("duration").get(0);
        assertEquals(AlertEngine.Level.WARNING, f.level());
        assertEquals("+30%", f.value());
    }

    @Test
    void flakinessCountsRevisionsThatPassedOnRerun() {
        run("master", 5, "FAILURE", 10, "a");
        run("master", 4, "SUCCESS", 10, "a");
        run("master", 3, "FAILURE", 10, "b");
        run("master", 2, "SUCCESS", 10, "b");
        AlertEngine.Finding f = eval("flaky").get(0);
        assertEquals(AlertEngine.Level.WARNING, f.level());
        assertEquals("2 flaky revisions", f.value());
    }

    @Test
    void buildTimeTakesTheNewestFinishedRunPerBranch() {
        run("master", 5, "SUCCESS", 70, "a"); // older and slow: not the newest
        run("master", 4, "FAILURE", 45, "b"); // the newest finished run: a failed run counts too
        run("master", 3, "ABORTED", 120, "c"); // cut short or cancelled: skipped
        run("release/1.0", 2, "SUCCESS", 20, "d");
        List<AlertEngine.Finding> f = eval("buildtime");
        AlertEngine.Finding master =
                f.stream().filter(x -> x.job().endsWith("/master")).findFirst().orElseThrow();
        assertEquals(AlertEngine.Level.WARNING, master.level(), "45m: over 30, under 60");
        assertEquals("45m 00s", master.value());
        assertTrue(master.detail().startsWith("last: master #2 FAILURE"), master.detail());
        AlertEngine.Finding release = f.stream()
                .filter(x -> x.job().endsWith("/release/1.0"))
                .findFirst()
                .orElseThrow();
        assertEquals(AlertEngine.Level.OK, release.level());
        assertEquals("Build time", AlertEngine.ruleTitle(master.rule()));
    }

    @Test
    void buildTimeIsOffByDefault() {
        run("master", 1, "SUCCESS", 500, "a");
        List<Section> views = Section.EXAMPLE; // default settings
        assertTrue(AlertEngine.evaluate(runs, views, NOW).stream()
                .noneMatch(x -> x.rule().equals("buildtime")));
    }

    @Test
    void leadTimeOfTheNewestChainPerRowAndOfChainsInProgress() {
        Flow.Step build = new Flow.Step(
                "Built", java.util.regex.Pattern.compile("components/(?<name>.+)-build"), null, Set.of("upstream"));
        Flow.Step verify = new Flow.Step(
                "Verified", java.util.regex.Pattern.compile("promote-component"), null, Set.of("upstream"));
        io.github.mrexz.cistability.alert.LeadTimeRule rule = new io.github.mrexz.cistability.alert.LeadTimeRule();
        rule.setEnabled(true);
        rule.setWarningMinutes(60);
        rule.setCriticalMinutes(120);
        Flow flow = new Flow("c2i", "Component to image", List.of(build, verify), rule, List.of());
        List<StatsStore.LinkRow> links = new ArrayList<>();

        // billing: an older chain delivered in 3h, the newest in 50 min -> OK
        StatsStore.RunRow c1 = comp("billing", 1, 10 * HOUR, 20);
        StatsStore.RunRow v1 = plain("promote-component", 1, 10 * HOUR - 20 * MIN_MS, 160);
        links.add(new StatsStore.LinkRow(v1.job(), v1.number(), c1.job(), c1.number(), "upstream"));
        StatsStore.RunRow c2 = comp("billing", 2, 5 * HOUR, 20);
        StatsStore.RunRow v2 = plain("promote-component", 2, 5 * HOUR - 20 * MIN_MS, 30);
        links.add(new StatsStore.LinkRow(v2.job(), v2.number(), c2.job(), c2.number(), "upstream"));
        // web: built 2.5h ago, not verified yet -> in progress for 2h 30m: critical
        comp("web", 1, 150 * MIN_MS, 20);

        List<AlertEngine.Finding> f = AlertEngine.evaluateFlows(runs, links, List.of(flow), NOW);
        AlertEngine.Finding billing =
                f.stream().filter(x -> x.row().equals("billing")).findFirst().orElseThrow();
        assertEquals(AlertEngine.Level.OK, billing.level());
        assertEquals("50m 00s", billing.value());
        AlertEngine.Finding web =
                f.stream().filter(x -> x.row().equals("web")).findFirst().orElseThrow();
        assertEquals(AlertEngine.Level.CRITICAL, web.level());
        assertEquals("2h 30m so far", web.value());
        assertTrue(web.detail().contains("in progress, last step reached: Built"), web.detail());
        assertEquals("c2i", AlertEngine.flowId(web.key()));
        assertEquals("Component to image", web.view());

        rule.setEnabled(false);
        assertTrue(AlertEngine.evaluateFlows(runs, links, List.of(flow), NOW).isEmpty());
    }

    private static final long MIN_MS = 60_000L;

    private StatsStore.RunRow comp(String c, int number, long agoMs, long durMin) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "components/" + c + "-build/master",
                number,
                "components/" + c + "-build",
                "master",
                false,
                "r" + number,
                NOW - agoMs,
                durMin * MIN_MS,
                "SUCCESS");
        runs.add(r);
        return r;
    }

    private StatsStore.RunRow plain(String job, int number, long agoMs, long durMin) {
        StatsStore.RunRow r =
                new StatsStore.RunRow(job, number, job, null, false, null, NOW - agoMs, durMin * MIN_MS, "SUCCESS");
        runs.add(r);
        return r;
    }
}
