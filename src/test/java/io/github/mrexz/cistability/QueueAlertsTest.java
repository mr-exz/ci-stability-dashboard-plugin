package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mrexz.cistability.config.QueueAlerts;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The build queue rules: length over 10, a wait over 5 minutes (the defaults). */
class QueueAlertsTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long MIN = 60_000L;

    private static List<AlertEngine.Queued> queue(int n, long waitedMs) {
        List<AlertEngine.Queued> q = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            q.add(new AlertEngine.Queued("folder/job-" + i, NOW - waitedMs, "Waiting for next available executor"));
        }
        return q;
    }

    private static AlertEngine.Finding rule(List<AlertEngine.Finding> f, String rule) {
        return f.stream().filter(x -> x.rule().equals(rule)).findFirst().orElseThrow();
    }

    @Test
    void lengthOverTenWarns() {
        QueueAlerts cfg = new QueueAlerts();
        assertEquals(
                AlertEngine.Level.OK,
                rule(AlertEngine.evaluateQueue(queue(10, MIN), cfg, NOW), AlertEngine.QUEUE_LENGTH)
                        .level());
        AlertEngine.Finding f = rule(AlertEngine.evaluateQueue(queue(11, MIN), cfg, NOW), AlertEngine.QUEUE_LENGTH);
        assertEquals(AlertEngine.Level.WARNING, f.level());
        assertEquals("11 builds wait", f.value());
        assertEquals("queue|queuelength", f.key());
        assertTrue(AlertEngine.isQueue(f.key()));
        assertEquals(
                AlertEngine.Level.CRITICAL,
                rule(AlertEngine.evaluateQueue(queue(31, MIN), cfg, NOW), AlertEngine.QUEUE_LENGTH)
                        .level());
    }

    @Test
    void waitOverFiveMinutesWarns() {
        QueueAlerts cfg = new QueueAlerts();
        assertEquals(
                AlertEngine.Level.OK,
                rule(AlertEngine.evaluateQueue(queue(1, 4 * MIN), cfg, NOW), AlertEngine.QUEUE_WAIT)
                        .level());
        AlertEngine.Finding f = rule(AlertEngine.evaluateQueue(queue(1, 6 * MIN), cfg, NOW), AlertEngine.QUEUE_WAIT);
        assertEquals(AlertEngine.Level.WARNING, f.level());
        assertTrue(f.detail().startsWith("folder/job-0 (Waiting for next available executor)"), f.detail());
        assertEquals(
                AlertEngine.Level.CRITICAL,
                rule(AlertEngine.evaluateQueue(queue(1, 16 * MIN), cfg, NOW), AlertEngine.QUEUE_WAIT)
                        .level());
        assertEquals(
                "nothing waits",
                rule(AlertEngine.evaluateQueue(List.of(), cfg, NOW), AlertEngine.QUEUE_WAIT)
                        .value());
    }

    @Test
    void jobsFilterAndCriticalOff() {
        QueueAlerts cfg = new QueueAlerts();
        cfg.setJobs("folder/job-[0-4]");
        cfg.getLength().setWarning(3);
        cfg.getLength().setCritical(0);
        AlertEngine.Finding f = rule(AlertEngine.evaluateQueue(queue(20, MIN), cfg, NOW), AlertEngine.QUEUE_LENGTH);
        assertEquals("5 builds wait", f.value(), "only the jobs of the filter count");
        assertEquals(AlertEngine.Level.WARNING, f.level(), "no critical level");
        cfg.getWait().setEnabled(false);
        assertEquals(1, AlertEngine.evaluateQueue(queue(1, MIN), cfg, NOW).size());
    }

    @Test
    void blockedWaitsDoNotCountByDefault() {
        QueueAlerts cfg = new QueueAlerts();
        List<AlertEngine.Queued> q = new ArrayList<>();
        for (int i = 0; i < 20; i++) { // no concurrent builds: by design
            q.add(new AlertEngine.Queued(
                    "promote-component", NOW - 30 * MIN, "Build #4 is already in progress", "blocked", null, null));
        }
        q.add(new AlertEngine.Queued(
                "stands/vm-stand-create",
                NOW - 6 * MIN,
                "Waiting for next available executor on atmo",
                "agent",
                "atmo",
                "#7"));
        AlertEngine.Finding len = rule(AlertEngine.evaluateQueue(q, cfg, NOW), AlertEngine.QUEUE_LENGTH);
        assertEquals(AlertEngine.Level.OK, len.level(), "1 waits for an agent");
        assertEquals("1 build waits (atmo: 1)", len.value());
        AlertEngine.Finding wait = rule(AlertEngine.evaluateQueue(q, cfg, NOW), AlertEngine.QUEUE_WAIT);
        assertEquals(AlertEngine.Level.WARNING, wait.level());
        assertTrue(wait.detail().startsWith("stands/vm-stand-create #7 on atmo (Waiting"), wait.detail());

        cfg.setReasons("agent, blocked");
        assertEquals(
                AlertEngine.Level.WARNING,
                rule(AlertEngine.evaluateQueue(q, cfg, NOW), AlertEngine.QUEUE_LENGTH)
                        .level(),
                "21 waiting or blocked");
        assertEquals(
                AlertEngine.Level.CRITICAL,
                rule(AlertEngine.evaluateQueue(q, cfg, NOW), AlertEngine.QUEUE_WAIT)
                        .level(),
                "blocked for 30 minutes");
    }

    @Test
    void ignoredJobsDoNotCount() {
        QueueAlerts cfg = new QueueAlerts();
        cfg.setIgnoreJobs("jenkins-maintenance/.*");
        List<AlertEngine.Queued> q = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            q.add(new AlertEngine.Queued("jenkins-maintenance/disk-guard", NOW - MIN, "Waiting"));
        }
        assertEquals(
                AlertEngine.Level.OK,
                rule(AlertEngine.evaluateQueue(q, cfg, NOW), AlertEngine.QUEUE_LENGTH)
                        .level());
        cfg.setIgnoreJobs(null);
        assertEquals(
                AlertEngine.Level.WARNING,
                rule(AlertEngine.evaluateQueue(q, cfg, NOW), AlertEngine.QUEUE_LENGTH)
                        .level(),
                "12 waiting without the option");
    }
}
