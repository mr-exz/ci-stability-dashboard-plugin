package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.mrexz.cistability.config.NotifyTarget;
import io.github.mrexz.cistability.notify.Notification;
import io.github.mrexz.cistability.notify.Notifier;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.DataBoundConstructor;

@WithJenkins
class AlertServiceTest {

    /** Records what would have been posted, with the target channel. */
    public static class RecordingNotifier extends Notifier {
        static final List<String> SENT = new ArrayList<>();
        private final String id;

        @DataBoundConstructor
        public RecordingNotifier(String id) {
            this.id = id;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public void send(Notification n, String channel) {
            SENT.add(id + "#" + channel + " " + n.kind());
        }

        @TestExtension
        public static class DescriptorImpl extends NotifierDescriptor {}
    }

    @AfterEach
    void closeStore() {
        StatsStore.shutdown();
        RecordingNotifier.SENT.clear();
    }

    private int number;

    private void run(StatsStore store, long at, String result) throws Exception {
        store.upsertRuns(List.of(new StatsStore.RunRow(
                "promote-component", ++number, "promote-component", null, false, null, at, 60_000L, result)));
    }

    /** The views with only the red streak on; alerts to connection "rec", channel "ci". */
    private static void configure() {
        NotifyTarget target = new NotifyTarget("rec");
        target.setChannel("ci");
        TestViews.example(target);
        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        cfg.getViews().forEach(v -> {
            v.getAlerts().getSuccessRate().setEnabled(false);
            v.getAlerts().getDurationRegression().setEnabled(false);
        });
        cfg.setViews(cfg.getViews()); // rebuild the runtime views
        cfg.setConnections(List.of(new RecordingNotifier("rec"), new RecordingNotifier("other")));
    }

    @Test
    void notifiesOnChangesOnlyAndOnRecovery(JenkinsRule j) throws Exception {
        configure();
        StatsStore store = StatsStore.get();
        AlertService alerts = AlertService.get();
        long t = System.currentTimeMillis() - 3_600_000L;

        run(store, t, "FAILURE");
        run(store, t + 1, "FAILURE");
        assertTrue(alerts.evaluate(t + 10).isEmpty(), "first evaluation is the silent baseline");
        assertEquals(1, store.alerts().size(), "...but the state is recorded");

        run(store, t + 2, "FAILURE"); // 3 in a row
        List<Notification> sent = alerts.evaluate(t + 20);
        assertEquals(1, sent.size());
        assertEquals(Notification.Kind.CRITICAL, sent.get(0).kind());
        assertEquals("WARNING", sent.get(0).previous());
        assertTrue(
                sent.get(0).subject().contains("Red streak: 3 failed in a row"),
                sent.get(0).subject());

        assertTrue(alerts.evaluate(t + 30).isEmpty(), "same state: nothing sent again");

        run(store, t + 3, "SUCCESS");
        sent = alerts.evaluate(t + 40);
        assertEquals(1, sent.size());
        assertEquals(Notification.Kind.RECOVERED, sent.get(0).kind());
        assertTrue(
                sent.get(0).detail().contains("was CRITICAL since"), sent.get(0).detail());
        assertTrue(store.alerts().isEmpty());
        assertEquals(
                List.of("rec#ci CRITICAL", "rec#ci RECOVERED"),
                RecordingNotifier.SENT,
                "to the view's target only: its connection, its channel");
    }

    @Test
    void disablingARuleClearsItsAlertsSilently(JenkinsRule j) throws Exception {
        configure();
        StatsStore store = StatsStore.get();
        long t = System.currentTimeMillis() - 3_600_000L;
        AlertService.get().evaluate(t); // baseline on an empty store
        run(store, t, "FAILURE");
        run(store, t + 1, "FAILURE");
        assertEquals(1, AlertService.get().evaluate(t + 10).size());

        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        cfg.getViews().forEach(v -> v.getAlerts().getRedStreak().setEnabled(false));
        cfg.setViews(cfg.getViews());
        assertTrue(AlertService.get().evaluate(t + 20).isEmpty());
        assertTrue(store.alerts().isEmpty(), "the streak alert is gone");
    }

    @Test
    void markdownMessage() {
        Notification n = new Notification(
                Notification.Kind.WARNING, "CRITICAL", "Components / billing · Main — Success rate: 86.0%", "x", "u");
        assertEquals(
                ":warning: **WARNING** (improved from CRITICAL) · Components / billing · Main — Success rate: 86.0%\n"
                        + "x\n[Open in CI Stability](u)",
                n.markdown());
    }
}
