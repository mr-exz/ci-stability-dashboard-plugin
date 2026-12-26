package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mrexz.cistability.alert.LongRunningRule;
import io.github.mrexz.cistability.config.AlertsConfig;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The long running rule on running builds: the whole build, or one stage of it. */
class LongRunningAlertsTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long MIN = 60_000L;
    private static final String JOB = "staging/vm-create";

    private static List<Section> view(String stage, int critical) {
        LongRunningRule rule = new LongRunningRule();
        rule.setEnabled(true);
        rule.setStage(stage);
        rule.setCriticalMinutes(critical);
        AlertsConfig a = new AlertsConfig();
        a.setLongRunning(rule);
        return List.of(new Section(
                "staging",
                "Staging",
                Pattern.compile(JOB),
                Section.DEFAULT_LANES,
                AlertEngine.Settings.of(a),
                List.of()));
    }

    private static AlertEngine.Running run(int number, long startedMs, AlertEngine.RunningStage... stages) {
        return new AlertEngine.Running(
                JOB, number, JOB, null, false, startedMs, List.of(stages), "https://ci/job/x/" + number + "/");
    }

    private static AlertEngine.Finding only(List<AlertEngine.Finding> f) {
        assertEquals(1, f.size(), f.toString());
        return f.get(0);
    }

    @Test
    void wholeBuild() {
        List<Section> v = view(null, 60);
        assertEquals(
                AlertEngine.Level.OK,
                only(AlertEngine.evaluateRunning(List.of(run(7, NOW - 29 * MIN)), v, NOW))
                        .level());
        AlertEngine.Finding f = only(AlertEngine.evaluateRunning(List.of(run(7, NOW - 31 * MIN)), v, NOW));
        assertEquals(AlertEngine.Level.WARNING, f.level());
        assertEquals("#7 build running 31m 00s", f.value());
        assertEquals("longrunning|" + JOB + "|all|" + JOB + "|7", f.key());
        assertEquals(7, AlertEngine.longRunningNumber(f.key()));
        assertTrue(AlertEngine.isLive(f.key()));
        assertEquals("https://ci/job/x/7/", f.url());
        assertEquals(
                AlertEngine.Level.CRITICAL,
                only(AlertEngine.evaluateRunning(List.of(run(7, NOW - 61 * MIN)), v, NOW))
                        .level());
    }

    @Test
    void stageOnly() {
        List<Section> v = view("Create environment", 60);
        long start = NOW - 90 * MIN;
        // not reached yet: nothing to say
        assertTrue(AlertEngine.evaluateRunning(
                        List.of(run(8, start, new AlertEngine.RunningStage("Prepare env", start, 0))), v, NOW)
                .isEmpty());
        // the build is long, the stage is not
        AlertEngine.Finding ok = only(AlertEngine.evaluateRunning(
                List.of(run(
                        8,
                        start,
                        new AlertEngine.RunningStage("Prepare env", start, NOW - 10 * MIN),
                        new AlertEngine.RunningStage("Create environment", NOW - 10 * MIN, 0))),
                v,
                NOW));
        assertEquals(AlertEngine.Level.OK, ok.level());
        AlertEngine.Finding slow = only(AlertEngine.evaluateRunning(
                List.of(run(8, start, new AlertEngine.RunningStage("Create environment", NOW - 45 * MIN, 0))), v, NOW));
        assertEquals(AlertEngine.Level.WARNING, slow.level());
        assertEquals("#8 Create environment running 45m 00s", slow.value());
        // the stage ended: OK, with its time (the recovery message)
        AlertEngine.Finding done = only(AlertEngine.evaluateRunning(
                List.of(run(
                        8, start, new AlertEngine.RunningStage("Create environment", NOW - 45 * MIN, NOW - 5 * MIN))),
                v,
                NOW));
        assertEquals(AlertEngine.Level.OK, done.level());
        assertEquals("#8 Create environment took 40m 00s", done.value());
    }

    @Test
    void criticalOffAndOtherJobs() {
        List<Section> v = view(null, 0);
        assertEquals(
                AlertEngine.Level.WARNING,
                only(AlertEngine.evaluateRunning(List.of(run(9, NOW - 600 * MIN)), v, NOW))
                        .level());
        AlertEngine.Running other =
                new AlertEngine.Running("other", 1, "other", null, false, NOW - 600 * MIN, List.of(), null);
        assertTrue(AlertEngine.evaluateRunning(List.of(other), v, NOW).isEmpty());
    }

    @Test
    void offByDefault() {
        assertTrue(AlertEngine.evaluateRunning(
                        List.of(run(1, NOW - 600 * MIN)),
                        List.of(new Section("staging", "Staging", Pattern.compile(JOB), Section.DEFAULT_LANES)),
                        NOW)
                .isEmpty());
    }
}
