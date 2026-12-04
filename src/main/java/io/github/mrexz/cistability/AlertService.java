package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.AsyncPeriodicWork;
import hudson.model.Item;
import hudson.model.Queue;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.github.mrexz.cistability.config.NotifyTarget;
import io.github.mrexz.cistability.config.QueueAlerts;
import io.github.mrexz.cistability.notify.Notification;
import io.github.mrexz.cistability.notify.Notifier;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;

/**
 * Keeps the alert state and notifies on changes: OK → WARNING/CRITICAL, WARNING ⇄ CRITICAL, and back to OK
 * (RECOVERED). Nothing is sent while a state holds, so a red job does not spam the channel.
 *
 * <p>Evaluated shortly after every recorded run (debounced) and hourly (time-window rules move without new
 * runs). The very first evaluation on a store only records the states, silently: installing the plugin or
 * importing history must not flood the channel with old problems. Disabling a rule clears its alerts silently.
 */
@Extension
public class AlertService {

    private static final Logger LOGGER = Logger.getLogger(AlertService.class.getName());

    static final String BASELINE = "alerts.baseline";
    static final long DEBOUNCE_SECONDS = 15;

    private final AtomicBoolean scheduled = new AtomicBoolean();

    @NonNull
    public static AlertService get() {
        return ExtensionList.lookupSingleton(AlertService.class);
    }

    /** After a run: evaluate in a few seconds, once for a burst of runs. */
    public void evaluateSoon() {
        if (scheduled.compareAndSet(false, true)) {
            Timer.get()
                    .schedule(
                            () -> {
                                scheduled.set(false);
                                evaluateQuietly();
                            },
                            DEBOUNCE_SECONDS,
                            TimeUnit.SECONDS);
        }
    }

    void evaluateQuietly() {
        try {
            evaluate(System.currentTimeMillis());
        } catch (SQLException | RuntimeException e) {
            LOGGER.log(Level.WARNING, "CI stability: alert evaluation failed", e);
            ActivityLog.error("alerts", ActivityLog.withCause("evaluation failed", e));
        }
    }

    /** Evaluate every rule, update the stored states, send the notifications. Returns what was sent (tests). */
    @NonNull
    synchronized List<Notification> evaluate(long nowMs) throws SQLException {
        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        List<Section> sections = cfg.sections();
        StatsStore store = StatsStore.get();
        List<Flow> flows = cfg.flows();
        List<StatsStore.RunRow> runs = store.allRuns();
        List<AlertEngine.Finding> findings = new ArrayList<>(AlertEngine.evaluate(runs, sections, nowMs));
        if (flows.stream().anyMatch(fl -> fl.leadTime().isEnabled())) {
            findings.addAll(AlertEngine.evaluateFlows(runs, store.allLinks(), flows, nowMs));
        }
        Map<String, StatsStore.AlertState> active = store.alerts();
        boolean baseline = store.meta(BASELINE) == null;

        Set<String> seen = new HashSet<>();
        List<Sent> out = apply(store, active, findings, nowMs, seen);
        // alerts of a rule turned off, of a lane no longer watched, or of a job no view tracks: gone silently
        for (StatsStore.AlertState a : active.values()) {
            if (seen.contains(a.key()) || AlertEngine.isQueue(a.key())) {
                continue; // queue alerts: evaluateQueue
            }
            String flowId = AlertEngine.flowId(a.key());
            if (flowId != null) {
                Flow flow = flow(flows, flowId);
                if (flow == null || !flow.leadTime().isEnabled()) {
                    store.deleteAlert(a.key());
                }
                continue;
            }
            Section view = Section.of(sections, a.project());
            if (view == null
                    || !view.alerts().enabled(a.rule())
                    || !view.alerts().lanes().contains(a.lane())) {
                store.deleteAlert(a.key());
            }
        }
        if (baseline) {
            store.putMeta(BASELINE, Long.toString(nowMs));
            LOGGER.log(
                    Level.INFO,
                    "CI stability: alert baseline recorded ({0} active), nothing sent",
                    store.alerts().size());
            ActivityLog.info(
                    "alerts", "first evaluation: " + store.alerts().size() + " active, recorded without sending");
            return List.of();
        }
        List<Notification> sent = new ArrayList<>();
        for (Sent s : out) {
            send(cfg, targets(s.key(), s.project(), sections, flows), s.notification());
            sent.add(s.notification());
        }
        return sent;
    }

    /** Stores the new states of the findings; returns the notifications of the changed ones. */
    private static List<Sent> apply(
            StatsStore store,
            Map<String, StatsStore.AlertState> active,
            List<AlertEngine.Finding> findings,
            long nowMs,
            Set<String> seen)
            throws SQLException {
        List<Sent> out = new ArrayList<>();
        for (AlertEngine.Finding f : findings) {
            seen.add(f.key());
            StatsStore.AlertState old = active.get(f.key());
            String oldLevel = old == null ? "OK" : old.level();
            String newLevel = f.level().name();
            if (f.level() == AlertEngine.Level.OK) {
                if (old != null) {
                    store.deleteAlert(f.key());
                    out.add(new Sent(
                            f.key(),
                            f.project(),
                            notification(Notification.Kind.RECOVERED, oldLevel, f, old.sinceMs())));
                }
                continue;
            }
            boolean changed = !newLevel.equals(oldLevel);
            long since = changed || old == null ? nowMs : old.sinceMs();
            store.putAlert(new StatsStore.AlertState(
                    f.key(),
                    f.rule(),
                    f.project(),
                    f.view(),
                    f.row(),
                    f.lane(),
                    f.laneName(),
                    f.job(),
                    newLevel,
                    f.value(),
                    f.detail(),
                    since,
                    nowMs));
            if (changed) {
                out.add(new Sent(
                        f.key(), f.project(), notification(Notification.Kind.valueOf(newLevel), oldLevel, f, since)));
            }
        }
        return out;
    }

    /**
     * The build queue alerts, every minute ({@link QueueWatch}): no history, so no baseline either. With the queue
     * alerts off, their states are cleared silently.
     */
    @NonNull
    synchronized List<Notification> evaluateQueue(long nowMs, @NonNull List<AlertEngine.Queued> items)
            throws SQLException {
        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        StatsStore store = StatsStore.get();
        Map<String, StatsStore.AlertState> active = store.alerts();
        QueueAlerts q = cfg.getQueue();
        if (q == null) {
            for (StatsStore.AlertState a : active.values()) {
                if (AlertEngine.isQueue(a.key())) {
                    store.deleteAlert(a.key());
                }
            }
            return List.of();
        }
        List<AlertEngine.Finding> findings = AlertEngine.evaluateQueue(items, q, nowMs);
        Set<String> seen = new HashSet<>();
        List<Sent> out = apply(store, active, findings, nowMs, seen);
        for (StatsStore.AlertState a : active.values()) {
            if (AlertEngine.isQueue(a.key()) && !seen.contains(a.key())) {
                store.deleteAlert(a.key()); // a rule turned off
            }
        }
        List<Notification> sent = new ArrayList<>();
        for (Sent s : out) {
            send(cfg, q.getNotify(), s.notification());
            sent.add(s.notification());
        }
        return sent;
    }

    /** A flow's alerts go to the flow's targets, the others to the view's. */
    @NonNull
    static List<NotifyTarget> targets(
            @NonNull String key, @NonNull String project, @NonNull List<Section> sections, @NonNull List<Flow> flows) {
        String flowId = AlertEngine.flowId(key);
        if (flowId != null) {
            Flow flow = flow(flows, flowId);
            return flow == null ? List.of() : flow.targets();
        }
        Section view = Section.of(sections, project);
        return view == null ? List.of() : view.targets();
    }

    @edu.umd.cs.findbugs.annotations.CheckForNull
    private static Flow flow(List<Flow> flows, String id) {
        return flows.stream().filter(f -> f.id().equals(id)).findFirst().orElse(null);
    }

    private record Sent(String key, String project, Notification notification) {}

    private static Notification notification(
            Notification.Kind kind, String previous, AlertEngine.Finding f, long sinceMs) {
        String subject = f.view() + " / " + f.row() + " · " + f.laneName() + " — " + AlertEngine.ruleTitle(f.rule())
                + ": " + f.value();
        String detail = f.detail();
        if (kind == Notification.Kind.RECOVERED) {
            detail = detail + " (was " + previous + " since "
                    + Instant.ofEpochMilli(sinceMs)
                            .toString()
                            .replace("T", " ")
                            .replaceAll(":\\d\\d(\\.\\d+)?Z$", " UTC")
                    + ")";
        }
        String url = AlertEngine.LEAD_TIME.equals(f.rule())
                ? dashboardUrl()
                : AlertEngine.isQueue(f.key()) ? queueUrl() : jobPageUrl(f.project());
        return new Notification(kind, previous, subject, detail, url);
    }

    /** Jenkins' own page shows the build queue. */
    private static String queueUrl() {
        return Jenkins.get().getRootUrl();
    }

    private static String dashboardUrl() {
        String root = Jenkins.get().getRootUrl();
        return root == null ? null : root + "ci-stability/";
    }

    private static String jobPageUrl(String project) {
        String root = Jenkins.get().getRootUrl();
        return root == null
                ? null
                : root + "ci-stability/job?project=" + URLEncoder.encode(project, StandardCharsets.UTF_8);
    }

    /** To every target of the view: its connection, its channel. A failing target does not stop the others. */
    private static void send(CiStabilityConfiguration cfg, List<NotifyTarget> targets, Notification n) {
        LOGGER.log(Level.INFO, "CI stability alert: {0} {1}", new Object[] {n.kind(), n.subject()});
        ActivityLog.info("alerts", n.kind() + " " + n.subject() + " → " + targets.size() + " targets");
        for (NotifyTarget t : targets) {
            Notifier connection = t.getConnection() == null ? null : cfg.connection(t.getConnection());
            if (connection == null) {
                LOGGER.log(Level.WARNING, "CI stability: no connection with id ''{0}''", t.getConnection());
                ActivityLog.warning("notify", "no connection with id '" + t.getConnection() + "'");
                continue;
            }
            try {
                connection.send(n, t.getChannel());
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "CI stability: sending to " + t.getConnection() + " failed", e);
                ActivityLog.error("notify", ActivityLog.withCause("sending to " + t.getConnection() + " failed", e));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Every minute: a sample of the build queue (the Queue tab), and the queue alerts when configured. */
    @Extension
    public static class QueueWatch extends AsyncPeriodicWork {

        public QueueWatch() {
            super("CI Stability queue alerts");
        }

        @Override
        public long getRecurrencePeriod() {
            return MIN;
        }

        @Override
        protected void execute(TaskListener listener) {
            long now = System.currentTimeMillis();
            List<AlertEngine.Queued> items = queued();
            try {
                // the history for the Queue tab, always: the jobs filter of the queue alerts applies
                QueueAlerts q = CiStabilityConfiguration.get().getQueue();
                java.util.regex.Pattern jobs = q == null ? null : q.jobsPattern();
                int n = 0;
                long longest = 0;
                for (AlertEngine.Queued i : items) {
                    if (jobs == null || jobs.matcher(i.name()).matches()) {
                        n++;
                        longest = Math.max(longest, now - i.sinceMs());
                    }
                }
                StatsStore.get().addQueueSample(new StatsStore.QueueSample(now - now % MIN, n, longest));
                if (q == null && !hasQueueAlerts()) {
                    return;
                }
                AlertService.get().evaluateQueue(now, items);
            } catch (SQLException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "CI stability: queue alert evaluation failed", e);
                ActivityLog.error("alerts", ActivityLog.withCause("queue evaluation failed", e));
            }
        }

        private static boolean hasQueueAlerts() {
            try {
                return StatsStore.get().alerts().keySet().stream().anyMatch(AlertEngine::isQueue);
            } catch (SQLException e) {
                return false;
            }
        }

        /** The queued builds (not those still in their quiet period), as the system sees them. */
        static List<AlertEngine.Queued> queued() {
            List<AlertEngine.Queued> out = new ArrayList<>();
            try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
                for (Queue.Item item : Jenkins.get().getQueue().getItems()) {
                    if (item instanceof Queue.WaitingItem) {
                        continue; // quiet period: not waiting for anything yet
                    }
                    Queue.Task owner = item.task.getOwnerTask();
                    String name = owner instanceof Item i ? i.getFullName() : owner.getFullDisplayName();
                    String why = item.getWhy();
                    out.add(new AlertEngine.Queued(name, item.getInQueueSince(), why == null ? "" : why));
                }
            }
            return out;
        }
    }

    /** Hourly: time-window rules (success rate, duration, flakiness) change without new runs. */
    @Extension
    public static class Hourly extends AsyncPeriodicWork {

        public Hourly() {
            super("CI Stability alerts");
        }

        @Override
        public long getRecurrencePeriod() {
            return HOUR;
        }

        @Override
        protected void execute(TaskListener listener) {
            AlertService.get().evaluateQuietly();
        }
    }
}
