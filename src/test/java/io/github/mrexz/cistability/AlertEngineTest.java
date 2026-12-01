package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    private static final String P = "components/ddb-build";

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
        s.setEnabled(rule.equals("streak"));
        r.setEnabled(rule.equals("rate"));
        d.setEnabled(rule.equals("duration"));
        f.setEnabled(rule.equals("flaky"));
        return new AlertEngine.Settings(Set.of("main", "release", "all"), s, r, d, f);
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
}
