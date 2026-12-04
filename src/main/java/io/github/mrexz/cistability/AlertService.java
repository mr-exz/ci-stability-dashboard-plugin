package io.github.mrexz.cistability;

import com.cloudbees.workflow.rest.external.RunExt;
import com.cloudbees.workflow.rest.external.StageNodeExt;
import com.cloudbees.workflow.rest.external.StatusExt;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.AsyncPeriodicWork;
import hudson.model.Computer;
import hudson.model.Executor;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.Run;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.util.Timer;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;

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
            if (seen.contains(a.key()) || AlertEngine.isLive(a.key())) {
                continue; // queue and long running alerts: evaluateQueue, evaluateRunning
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
            record(s, nowMs);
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
            sample(store, f, nowMs);
            StatsStore.AlertState old = active.get(f.key());
            String oldLevel = old == null ? "OK" : old.level();
            String newLevel = f.level().name();
            if (f.level() == AlertEngine.Level.OK) {
                if (old != null) {
                    store.deleteAlert(f.key());
                    out.add(new Sent(
                            f.key(),
                            f.project(),
                            f.rule(),
                            f.value(),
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
                        f.key(),
                        f.project(),
                        f.rule(),
                        f.value(),
                        notification(Notification.Kind.valueOf(newLevel), oldLevel, f, since)));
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
            record(s, nowMs);
            sent.add(s.notification());
        }
        return sent;
    }

    /**
     * The long running alerts, every minute ({@link RunningWatch}). An alert whose build is no longer running
     * recovers with the build's result and time; with the rule turned off, its alerts are cleared silently.
     */
    @NonNull
    synchronized List<Notification> evaluateRunning(long nowMs, @NonNull List<AlertEngine.Running> running)
            throws SQLException {
        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        List<Section> sections = cfg.sections();
        StatsStore store = StatsStore.get();
        Map<String, StatsStore.AlertState> active = store.alerts();
        List<AlertEngine.Finding> findings = new ArrayList<>(AlertEngine.evaluateRunning(running, sections, nowMs));
        Set<String> current = new HashSet<>();
        findings.forEach(f -> current.add(f.key()));
        for (StatsStore.AlertState a : active.values()) {
            if (!AlertEngine.isLongRunning(a.key()) || current.contains(a.key())) {
                continue;
            }
            Section view = Section.of(sections, a.project());
            if (view == null || !view.alerts().longRunning().isEnabled()) {
                store.deleteAlert(a.key()); // the rule turned off
                continue;
            }
            AlertEngine.Finding f = ended(a);
            if (f != null) {
                findings.add(f);
            }
        }
        List<Sent> out = apply(store, active, findings, nowMs, new HashSet<>());
        List<Notification> sent = new ArrayList<>();
        for (Sent s : out) {
            send(cfg, targets(s.key(), s.project(), sections, cfg.flows()), s.notification());
            record(s, nowMs);
            sent.add(s.notification());
        }
        return sent;
    }

    /**
     * An OK finding for a long running alert whose build is not among the running ones: its result and time, when
     * Jenkins has it. Null while the build is still running (e.g. not back on an executor after a restart).
     */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    private static AlertEngine.Finding ended(StatsStore.AlertState a) {
        int number = AlertEngine.longRunningNumber(a.key());
        String value = "#" + number + " no longer running";
        String url = null;
        String job = a.job();
        if (job != null) {
            try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
                Job<?, ?> j = Jenkins.get().getItemByFullName(job, Job.class);
                Run<?, ?> run = j == null ? null : j.getBuildByNumber(number);
                if (run != null && run.isBuilding()) {
                    return null;
                }
                if (run != null) {
                    Result result = run.getResult();
                    value = "#" + number + " ended" + (result == null ? "" : " " + result) + " after "
                            + AlertEngine.minutes(run.getDuration());
                    url = run.getAbsoluteUrl();
                }
            }
        }
        return new AlertEngine.Finding(
                a.key(),
                a.rule(),
                a.project(),
                a.view(),
                a.row(),
                a.lane(),
                a.laneName(),
                job,
                AlertEngine.Level.OK,
                value,
                a.value() + " when last checked",
                url,
                null);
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

    private record Sent(String key, String project, String rule, String value, Notification notification) {}

    /** The measurement of a finding, for the Alerts tab's charts (at most every few minutes per alert). */
    private static void sample(StatsStore store, AlertEngine.Finding f, long nowMs) {
        AlertEngine.Measure m = f.measure();
        if (m == null || Double.isNaN(m.value()) || Double.isInfinite(m.value())) {
            return;
        }
        try {
            store.addAlertSample(new StatsStore.AlertSample(
                    f.key(),
                    nowMs,
                    m.value(),
                    m.warning(),
                    m.critical(),
                    f.level().name(),
                    m.unit(),
                    m.below()));
        } catch (SQLException e) {
            LOGGER.log(Level.FINE, "CI stability: alert sample not stored", e);
        }
    }

    /** A sent notification goes to the alert history. */
    private static void record(Sent s, long nowMs) {
        try {
            Notification n = s.notification();
            StatsStore.get()
                    .addAlertEvent(new StatsStore.AlertEvent(
                            nowMs,
                            s.key(),
                            n.kind().name(),
                            n.previous(),
                            s.rule(),
                            s.project(),
                            n.subject(),
                            s.value(),
                            n.detail()));
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "CI stability: alert history not stored", e);
        }
    }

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
        String url = f.url() != null
                ? f.url()
                : AlertEngine.LEAD_TIME.equals(f.rule())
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
                int agents = 0;
                long agentLongest = 0;
                for (AlertEngine.Queued i : items) {
                    if (jobs == null || jobs.matcher(i.name()).matches()) {
                        long w = Math.max(0, now - i.sinceMs());
                        n++;
                        longest = Math.max(longest, w);
                        if (QueueTracker.AGENT.equals(i.reason())) {
                            agents++;
                            agentLongest = Math.max(agentLongest, w);
                        }
                    }
                }
                StatsStore.get()
                        .addQueueSample(new StatsStore.QueueSample(now - now % MIN, n, longest, agents, agentLongest));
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

        /**
         * The queued items (not those still in their quiet period), as the system sees them: blocked ones (by
         * design: no concurrent builds, throttled, ...) since they entered the queue, ready ones waiting for an
         * agent since they became ready.
         */
        static List<AlertEngine.Queued> queued() {
            List<AlertEngine.Queued> out = new ArrayList<>();
            try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
                for (Queue.Item item : Jenkins.get().getQueue().getItems()) {
                    String reason;
                    long since;
                    if (item instanceof Queue.BlockedItem) {
                        reason = QueueTracker.BLOCKED;
                        since = item.getInQueueSince();
                    } else if (item instanceof Queue.BuildableItem bi) {
                        reason = QueueTracker.AGENT;
                        since = bi.buildableStartMilliseconds;
                    } else {
                        continue; // quiet period: not waiting for anything yet
                    }
                    Queue.Task owner = item.task.getOwnerTask();
                    String name = owner instanceof Item i ? i.getFullName() : owner.getFullDisplayName();
                    String build = null;
                    if (owner != item.task && item.task.getOwnerExecutable() instanceof Run<?, ?> r) {
                        build = "#" + r.getNumber();
                    }
                    hudson.model.Label label = item.getAssignedLabel();
                    String why = item.getWhy();
                    out.add(new AlertEngine.Queued(
                            name,
                            since,
                            why == null ? "" : why,
                            reason,
                            label == null ? null : label.getName(),
                            build));
                }
            }
            return out;
        }
    }

    /** Every minute, when a view has the long running rule on: the running builds of tracked jobs. */
    @Extension
    public static class RunningWatch extends AsyncPeriodicWork {

        public RunningWatch() {
            super("CI Stability long running alerts");
        }

        @Override
        public long getRecurrencePeriod() {
            return MIN;
        }

        @Override
        protected void execute(TaskListener listener) {
            try {
                List<Section> sections = CiStabilityConfiguration.get().sections();
                boolean on =
                        sections.stream().anyMatch(s -> s.alerts().longRunning().isEnabled());
                if (!on && StatsStore.get().alerts().keySet().stream().noneMatch(AlertEngine::isLongRunning)) {
                    return;
                }
                AlertService.get().evaluateRunning(System.currentTimeMillis(), on ? running(sections) : List.of());
            } catch (SQLException | RuntimeException e) {
                LOGGER.log(Level.WARNING, "CI stability: long running alert evaluation failed", e);
                ActivityLog.error("alerts", ActivityLog.withCause("long running evaluation failed", e));
            }
        }

        /**
         * The running builds of views with the rule on, from the executors (a Pipeline runs on a flyweight
         * executor; its {@code node} blocks lead back to it). Stages are read only when the rule names one.
         */
        static List<AlertEngine.Running> running(List<Section> sections) {
            Map<String, Run<?, ?>> runs = new LinkedHashMap<>();
            try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
                for (Computer c : Jenkins.get().getComputers()) {
                    List<Executor> executors = new ArrayList<>(c.getExecutors());
                    executors.addAll(c.getOneOffExecutors());
                    for (Executor e : executors) {
                        Run<?, ?> r = runOf(e.getCurrentExecutable());
                        if (r != null && r.isBuilding()) {
                            runs.putIfAbsent(r.getExternalizableId(), r);
                        }
                    }
                }
                List<AlertEngine.Running> out = new ArrayList<>();
                for (Run<?, ?> r : runs.values()) {
                    RunExtractor.JobKey k = RunExtractor.key(r.getParent());
                    Section.Match m = Section.match(sections, k.project(), k.branch(), k.pr());
                    if (m == null || !m.section().alerts().longRunning().isEnabled()) {
                        continue;
                    }
                    boolean byStage = m.section().alerts().longRunning().stagePattern() != null;
                    out.add(new AlertEngine.Running(
                            r.getParent().getFullName(),
                            r.getNumber(),
                            k.project(),
                            k.branch(),
                            k.pr(),
                            r.getStartTimeInMillis(),
                            byStage ? stages(r) : List.of(),
                            r.getAbsoluteUrl()));
                }
                return out;
            }
        }

        /** The build an executable belongs to: itself, or up its parents (a Pipeline's {@code node} block). */
        @edu.umd.cs.findbugs.annotations.CheckForNull
        private static Run<?, ?> runOf(@edu.umd.cs.findbugs.annotations.CheckForNull Queue.Executable x) {
            for (Queue.Executable e = x; e != null; e = e.getParentExecutable()) {
                if (e instanceof Run<?, ?> r) {
                    return r;
                }
            }
            return null;
        }

        /** The stages of a running Pipeline so far; empty when the flow graph cannot be read. */
        private static List<AlertEngine.RunningStage> stages(Run<?, ?> run) {
            if (!(run instanceof WorkflowRun wr)) {
                return List.of();
            }
            List<AlertEngine.RunningStage> out = new ArrayList<>();
            try {
                List<StageNodeExt> stages = RunExt.create(wr).getStages();
                if (stages == null) {
                    return List.of();
                }
                for (StageNodeExt s : stages) {
                    StatusExt status = s.getStatus();
                    if (s.getName() == null || status == null || status == StatusExt.NOT_EXECUTED) {
                        continue;
                    }
                    boolean running = status == StatusExt.IN_PROGRESS || status == StatusExt.PAUSED_PENDING_INPUT;
                    long start = s.getStartTimeMillis();
                    out.add(new AlertEngine.RunningStage(
                            s.getName(), start, running ? 0 : start + Math.max(1, s.getDurationMillis())));
                }
            } catch (RuntimeException | LinkageError e) {
                LOGGER.log(Level.FINE, "CI stability: no stages for " + run.getExternalizableId(), e);
                return List.of();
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
