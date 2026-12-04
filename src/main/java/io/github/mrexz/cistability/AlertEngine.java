package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.github.mrexz.cistability.alert.BuildTimeRule;
import io.github.mrexz.cistability.alert.DurationRule;
import io.github.mrexz.cistability.alert.FlakyRule;
import io.github.mrexz.cistability.alert.LeadTimeRule;
import io.github.mrexz.cistability.alert.LongRunningRule;
import io.github.mrexz.cistability.alert.RateRule;
import io.github.mrexz.cistability.alert.StreakRule;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Evaluates the alert rules over the stored runs. Pure: no Jenkins, no store; {@link AlertService} keeps the
 * state and sends the notifications on changes.
 *
 * <p>A subject is a (project, lane) — or a (branch job) for the red streak and the build time; a (flow, row) for
 * the lead time of a delivery flow. A subject without enough data for a rule (too few runs in the windows) gives
 * no finding: its state stays as it was.
 */
final class AlertEngine {

    static final long WINDOW = 7 * DashboardModel.DAY;

    /** The rule of a delivery flow's lead time; its findings have lane {@link #FLOW_LANE}. */
    static final String LEAD_TIME = "leadtime";

    static final String FLOW_LANE = "flow";

    /** The build queue rules; their keys start with {@link #QUEUE_PREFIX}. */
    static final String QUEUE_LENGTH = "queuelength";

    static final String QUEUE_WAIT = "queuewait";

    static final String QUEUE_PREFIX = "queue|";

    /** A build (or stage) still running past the limit; its keys end with the build number. */
    static final String LONG_RUNNING = "longrunning";

    private AlertEngine() {}

    enum Level {
        OK,
        WARNING,
        CRITICAL
    }

    /** Which rules run, on which lanes, with which thresholds: one per view. */
    record Settings(
            @NonNull Set<String> lanes,
            @NonNull StreakRule streak,
            @NonNull RateRule rate,
            @NonNull DurationRule duration,
            @NonNull FlakyRule flaky,
            @NonNull BuildTimeRule buildTime,
            @NonNull LongRunningRule longRunning) {

        static Settings of(@NonNull io.github.mrexz.cistability.config.AlertsConfig a) {
            return new Settings(
                    a.laneKeys(),
                    a.getRedStreak(),
                    a.getSuccessRate(),
                    a.getDurationRegression(),
                    a.getFlakiness(),
                    a.getBuildTime(),
                    a.getLongRunning());
        }

        /** Default rules and thresholds (build time off), lanes main / release / all. */
        static Settings defaults() {
            return of(new io.github.mrexz.cistability.config.AlertsConfig());
        }

        boolean enabled(@NonNull String rule) {
            return switch (rule) {
                case "streak" -> streak.isEnabled();
                case "rate" -> rate.isEnabled();
                case "duration" -> duration.isEnabled();
                case "flaky" -> flaky.isEnabled();
                case "buildtime" -> buildTime.isEnabled();
                case LONG_RUNNING -> longRunning.isEnabled();
                default -> false;
            };
        }
    }

    /**
     * One evaluated subject.
     *
     * @param key stable identity of the alert: rule + subject
     * @param value the measured value, readable ("3 failed in a row", "86.4%")
     * @param detail context ("last: master #412 FAILURE", "threshold < 90%")
     * @param url where the message links to; null: the job page of the project (or the dashboard, the queue)
     * @param measure the measured number and the thresholds, for the Alerts tab's charts; null: none
     */
    record Finding(
            @NonNull String key,
            @NonNull String rule,
            @NonNull String project,
            @NonNull String view,
            @NonNull String row,
            @NonNull String lane,
            @NonNull String laneName,
            @CheckForNull String job,
            @NonNull Level level,
            @NonNull String value,
            @NonNull String detail,
            @CheckForNull String url,
            @CheckForNull Measure measure) {}

    /**
     * A rule's measurement as a number: the value, its warning and critical thresholds (critical NaN: none).
     *
     * @param unit {@code count}, {@code pct} (0–100), {@code change} (percent against before) or {@code ms}
     * @param below the alert is below the thresholds (success rate), else above
     */
    record Measure(
            double value,
            double warning,
            double critical,
            @NonNull String unit,
            boolean below) {

        static Measure count(double v, double warning, double critical) {
            return new Measure(v, warning, critical, "count", false);
        }

        static Measure ms(double v, long warningMinutes, long criticalMinutes) {
            return new Measure(
                    v,
                    warningMinutes * 60_000.0,
                    criticalMinutes > 0 ? criticalMinutes * 60_000.0 : Double.NaN,
                    "ms",
                    false);
        }
    }

    static String ruleTitle(@NonNull String rule) {
        return switch (rule) {
            case "streak" -> "Red streak";
            case "rate" -> "Success rate";
            case "duration" -> "Duration regression";
            case "flaky" -> "Flakiness";
            case "buildtime" -> "Build time";
            case LEAD_TIME -> "Lead time";
            case QUEUE_LENGTH -> "Queue length";
            case QUEUE_WAIT -> "Queue wait";
            case LONG_RUNNING -> "Long running";
            default -> rule;
        };
    }

    private record LaneKey(String project, String view, String row, String lane, String laneName) {}

    @NonNull
    static List<Finding> evaluate(@NonNull List<StatsStore.RunRow> runs, @NonNull List<Section> sections, long nowMs) {
        Map<LaneKey, List<StatsStore.RunRow>> byLane = new LinkedHashMap<>();
        Map<LaneKey, Settings> settings = new LinkedHashMap<>();
        for (StatsStore.RunRow r : runs) {
            Section.Match m = Section.match(sections, r.project(), r.branch(), r.pr());
            if (m == null || !m.section().alerts().lanes().contains(m.lane().key())) {
                continue;
            }
            byLane.computeIfAbsent(
                            new LaneKey(
                                    r.project(),
                                    m.section().title(),
                                    m.row(),
                                    m.lane().key(),
                                    m.lane().name()),
                            k -> new ArrayList<>())
                    .add(r);
            settings.putIfAbsent(
                    new LaneKey(
                            r.project(),
                            m.section().title(),
                            m.row(),
                            m.lane().key(),
                            m.lane().name()),
                    m.section().alerts());
        }
        List<Finding> out = new ArrayList<>();
        for (Map.Entry<LaneKey, List<StatsStore.RunRow>> e : byLane.entrySet()) {
            LaneKey k = e.getKey();
            List<StatsStore.RunRow> lr = e.getValue();
            Settings s = settings.get(k);
            if (s.streak().isEnabled()) {
                streaks(k, lr, s.streak(), out);
            }
            if (s.rate().isEnabled()) {
                rate(k, lr, s.rate(), nowMs, out);
            }
            if (s.duration().isEnabled()) {
                duration(k, lr, s.duration(), nowMs, out);
            }
            if (s.flaky().isEnabled()) {
                flaky(k, lr, s.flaky(), nowMs, out);
            }
            if (s.buildTime().isEnabled()) {
                buildTimes(k, lr, s.buildTime(), out);
            }
        }
        return out;
    }

    /**
     * The lead time alert of every flow that has it on: per row, the newest chain that is delivered (its lead time
     * to the last step) or still in progress (the time so far). Failed and stopped chains are not slow, they are
     * skipped; a row with no other chain in the last two weeks gives no finding.
     */
    @NonNull
    static List<Finding> evaluateFlows(
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull List<Flow> flows,
            long nowMs) {
        List<Finding> out = new ArrayList<>();
        for (Flow flow : flows) {
            LeadTimeRule rule = flow.leadTime();
            if (!rule.isEnabled()) {
                continue;
            }
            int last = flow.steps().size() - 1;
            Map<String, FlowModel.Chain> newest = new LinkedHashMap<>();
            for (FlowModel.Chain c : FlowModel.chains(flow, runs, links, nowMs - 2 * WINDOW, nowMs)) {
                if ("delivered".equals(c.status()) || "waiting".equals(c.status())) {
                    newest.put(c.row(), c); // oldest first: the last one put is the newest
                }
            }
            for (FlowModel.Chain c : newest.values()) {
                boolean delivered = "delivered".equals(c.status());
                Long lead = delivered ? c.leadTo(last) : null;
                long ms = lead != null ? lead : nowMs - c.startMs();
                Level level = ms > rule.getCriticalMinutes() * 60_000L
                        ? Level.CRITICAL
                        : ms > rule.getWarningMinutes() * 60_000L ? Level.WARNING : Level.OK;
                StatsStore.RunRow first = c.hits().get(0).run();
                String from = (first.branch() == null ? first.job() : first.branch()) + " #" + first.number();
                String state = delivered
                        ? "delivered (" + flow.steps().get(last).name() + ")"
                        : "in progress, last step reached: "
                                + flow.steps().get(c.hits().size() - 1).name();
                String key = LEAD_TIME + "|" + flow.id() + "|" + c.row();
                out.add(new Finding(
                        key,
                        LEAD_TIME,
                        c.project(),
                        flow.title(),
                        c.row(),
                        FLOW_LANE,
                        "Delivery flow",
                        null,
                        level,
                        minutes(ms) + (delivered ? "" : " so far"),
                        "chain from " + from + ", " + state + " (warning over " + rule.getWarningMinutes()
                                + "m, critical over " + rule.getCriticalMinutes() + "m)",
                        null,
                        Measure.ms(ms, rule.getWarningMinutes(), rule.getCriticalMinutes())));
            }
        }
        return out;
    }

    /**
     * A queued item: its job (of a Pipeline's node block: the Pipeline), since when it waits for its reason, why.
     *
     * @param reason {@code agent}: ready, waiting for an agent (since it became ready); {@code blocked}: held by
     *     design — no concurrent builds, throttled, ... (since it entered the queue)
     * @param label the agent label it asks for, if any
     * @param build the build it belongs to ("#12"), when known
     */
    record Queued(
            @NonNull String name,
            long sinceMs,
            @NonNull String why,
            @NonNull String reason,
            @CheckForNull String label,
            @CheckForNull String build) {

        Queued(@NonNull String name, long sinceMs, @NonNull String why) {
            this(name, sinceMs, why, "agent", null, null);
        }
    }

    static boolean isQueue(@NonNull String key) {
        return key.startsWith(QUEUE_PREFIX);
    }

    /**
     * The build queue: its length, and the longest wait, against the rules of {@code cfg}. Always a finding per
     * enabled rule (OK included), so a recovery is noticed. Items of jobs outside {@code cfg.getJobs()} do not
     * count.
     */
    @NonNull
    static List<Finding> evaluateQueue(
            @NonNull List<Queued> items, @NonNull io.github.mrexz.cistability.config.QueueAlerts cfg, long nowMs) {
        java.util.regex.Pattern jobs = cfg.jobsPattern();
        Set<String> reasons = cfg.reasonSet();
        List<Queued> counted = new ArrayList<>();
        for (Queued q : items) {
            if ((jobs == null || jobs.matcher(q.name()).matches()) && reasons.contains(q.reason())) {
                counted.add(q);
            }
        }
        String jobsRegex = cfg.getJobs();
        String what = reasons.contains("blocked")
                ? (reasons.contains("agent") ? "waiting or blocked" : "blocked")
                : "waiting for an agent";
        String scope = (jobsRegex == null ? "all jobs" : "jobs " + jobsRegex) + ", " + what;
        List<Finding> out = new ArrayList<>();
        io.github.mrexz.cistability.alert.QueueLengthRule len = cfg.getLength();
        if (len.isEnabled()) {
            int n = counted.size();
            Level level = len.getCritical() > 0 && n > len.getCritical()
                    ? Level.CRITICAL
                    : n > len.getWarning() ? Level.WARNING : Level.OK;
            out.add(queueFinding(
                    QUEUE_LENGTH,
                    scope,
                    level,
                    n + (n == 1 ? " build waits" : " builds wait") + labels(counted),
                    "warning over " + len.getWarning()
                            + (len.getCritical() > 0 ? ", critical over " + len.getCritical() : "")
                            + oldest(counted, nowMs),
                    Measure.count(n, len.getWarning(), len.getCritical() > 0 ? len.getCritical() : Double.NaN)));
        }
        io.github.mrexz.cistability.alert.QueueWaitRule wait = cfg.getWait();
        if (wait.isEnabled()) {
            Queued longest = counted.stream()
                    .min(Comparator.comparingLong(Queued::sinceMs))
                    .orElse(null);
            long ms = longest == null ? 0 : Math.max(0, nowMs - longest.sinceMs());
            Level level = wait.getCriticalMinutes() > 0 && ms > wait.getCriticalMinutes() * 60_000L
                    ? Level.CRITICAL
                    : ms > wait.getWarningMinutes() * 60_000L ? Level.WARNING : Level.OK;
            long over = counted.stream()
                    .filter(q -> nowMs - q.sinceMs() > wait.getWarningMinutes() * 60_000L)
                    .count();
            out.add(queueFinding(
                    QUEUE_WAIT,
                    scope,
                    level,
                    longest == null ? "nothing waits" : minutes(ms) + " the longest wait",
                    (longest == null ? "" : describe(longest) + why(longest) + "; ")
                            + over + " waiting over " + wait.getWarningMinutes() + "m (warning over "
                            + wait.getWarningMinutes() + "m"
                            + (wait.getCriticalMinutes() > 0
                                    ? ", critical over " + wait.getCriticalMinutes() + "m"
                                    : "")
                            + ")",
                    Measure.ms(ms, wait.getWarningMinutes(), wait.getCriticalMinutes())));
        }
        return out;
    }

    private static String oldest(List<Queued> counted, long nowMs) {
        return counted.stream()
                .min(Comparator.comparingLong(Queued::sinceMs))
                .map(q ->
                        "; waiting longest: " + describe(q) + " " + minutes(Math.max(0, nowMs - q.sinceMs())) + why(q))
                .orElse("");
    }

    /** "promote-component #12 (node on atmo)". */
    static String describe(@NonNull Queued q) {
        String b = q.build() == null ? "" : " " + q.build();
        return q.name() + b + (q.label() == null ? "" : " on " + q.label());
    }

    /** " (atmo: 5, docker: 2)": the busiest labels of the counted items. */
    private static String labels(List<Queued> counted) {
        Map<String, Integer> by = new LinkedHashMap<>();
        for (Queued q : counted) {
            if (q.label() != null) {
                by.merge(q.label(), 1, Integer::sum);
            }
        }
        if (by.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(" (");
        by.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(3)
                .forEach(e -> sb.append(sb.length() > 2 ? ", " : "")
                        .append(e.getKey())
                        .append(": ")
                        .append(e.getValue()));
        return sb.append(")").toString();
    }

    private static String why(Queued q) {
        return q.why().isEmpty() ? "" : " (" + q.why() + ")";
    }

    private static Finding queueFinding(
            String rule, String scope, Level level, String value, String detail, Measure measure) {
        return new Finding(
                QUEUE_PREFIX + rule,
                rule,
                "",
                "Jenkins",
                "Build queue",
                "queue",
                scope,
                null,
                level,
                value,
                detail,
                null,
                measure);
    }

    /** Alerts checked every minute (queue, long running): the run-based evaluation leaves them alone. */
    static boolean isLive(@NonNull String key) {
        return isQueue(key) || isLongRunning(key);
    }

    static boolean isLongRunning(@NonNull String key) {
        return key.startsWith(LONG_RUNNING + "|");
    }

    /** A running build: its stages so far (top-level and parallel, as Stage View sees them). */
    record Running(
            @NonNull String job,
            int number,
            @NonNull String project,
            @CheckForNull String branch,
            boolean pr,
            long startedMs,
            @NonNull List<RunningStage> stages,
            @CheckForNull String url) {}

    /** A stage of a running build; {@code endMs} 0 while it runs. */
    record RunningStage(@NonNull String name, long startMs, long endMs) {}

    /** The alert key of a running build: rule, project, lane, job, number. */
    static String longRunningKey(@NonNull String project, @NonNull String lane, @NonNull String job, int number) {
        return LONG_RUNNING + "|" + project + "|" + lane + "|" + job + "|" + number;
    }

    /** The build number of a long running alert key, or -1. */
    static int longRunningNumber(@NonNull String key) {
        try {
            return isLongRunning(key) ? Integer.parseInt(key.substring(key.lastIndexOf('|') + 1)) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Running builds of views with the long running rule on: the time so far of the build, or of its newest stage
     * matching {@code stage}. A build whose stage has not started yet gives no finding; one whose stage ended gives
     * an OK finding with the time the stage took (a recovery when it had alerted).
     */
    @NonNull
    static List<Finding> evaluateRunning(@NonNull List<Running> running, @NonNull List<Section> sections, long nowMs) {
        List<Finding> out = new ArrayList<>();
        for (Running r : running) {
            Section.Match m = Section.match(sections, r.project(), r.branch(), r.pr());
            if (m == null) {
                continue;
            }
            Settings s = m.section().alerts();
            LongRunningRule rule = s.longRunning();
            if (!rule.isEnabled() || !s.lanes().contains(m.lane().key())) {
                continue;
            }
            java.util.regex.Pattern stage = rule.stagePattern();
            String what;
            long ms;
            boolean ended = false;
            if (stage == null) {
                what = "build";
                ms = nowMs - r.startedMs();
            } else {
                RunningStage st = null;
                for (RunningStage x : r.stages()) {
                    if (stage.matcher(x.name()).matches()) {
                        st = x; // in order: the last one is the newest
                    }
                }
                if (st == null) {
                    continue;
                }
                what = st.name();
                ended = st.endMs() > 0;
                ms = (ended ? st.endMs() : nowMs) - st.startMs();
            }
            ms = Math.max(0, ms);
            Level level = ended
                    ? Level.OK
                    : rule.getCriticalMinutes() > 0 && ms > rule.getCriticalMinutes() * 60_000L
                            ? Level.CRITICAL
                            : ms > rule.getWarningMinutes() * 60_000L ? Level.WARNING : Level.OK;
            String where = (r.branch() == null ? "" : r.branch() + " ") + "#" + r.number();
            String value = ended ? what + " took " + minutes(ms) : what + " running " + minutes(ms);
            String detail = where + " (warning over " + rule.getWarningMinutes() + "m"
                    + (rule.getCriticalMinutes() > 0 ? ", critical over " + rule.getCriticalMinutes() + "m" : "")
                    + ")";
            out.add(new Finding(
                    longRunningKey(r.project(), m.lane().key(), r.job(), r.number()),
                    LONG_RUNNING,
                    r.project(),
                    m.section().title(),
                    m.row(),
                    m.lane().key(),
                    m.lane().name(),
                    r.job(),
                    level,
                    value,
                    detail,
                    r.url(),
                    Measure.ms(ms, rule.getWarningMinutes(), rule.getCriticalMinutes())));
        }
        return out;
    }

    /** The flow id of a lead time alert key, or null for another rule's key. */
    @edu.umd.cs.findbugs.annotations.CheckForNull
    static String flowId(@NonNull String key) {
        String[] parts = key.split("\\|", 3);
        return parts.length == 3 && LEAD_TIME.equals(parts[0]) ? parts[1] : null;
    }

    private static Finding finding(
            LaneKey k,
            String rule,
            @CheckForNull String job,
            Level level,
            String value,
            String detail,
            @CheckForNull Measure measure) {
        String key = rule + "|" + k.project() + "|" + k.lane() + (job == null ? "" : "|" + job);
        return new Finding(
                key,
                rule,
                k.project(),
                k.view(),
                k.row(),
                k.lane(),
                k.laneName(),
                job,
                level,
                value,
                detail,
                null,
                measure);
    }

    /** Per branch job: failed/unstable runs in a row, newest first; aborted runs are skipped. */
    private static void streaks(LaneKey k, List<StatsStore.RunRow> lr, StreakRule rule, List<Finding> out) {
        Map<String, List<StatsStore.RunRow>> byJob = new LinkedHashMap<>();
        for (StatsStore.RunRow r : lr) {
            byJob.computeIfAbsent(r.job(), x -> new ArrayList<>()).add(r);
        }
        for (List<StatsStore.RunRow> jr : byJob.values()) {
            jr.sort(Comparator.comparingInt(StatsStore.RunRow::number).reversed());
            int streak = 0;
            StatsStore.RunRow newest = null;
            for (StatsStore.RunRow r : jr) {
                if ("FAILURE".equals(r.result()) || "UNSTABLE".equals(r.result())) {
                    streak++;
                    if (newest == null) {
                        newest = r;
                    }
                } else if ("SUCCESS".equals(r.result())) {
                    break;
                }
            }
            StatsStore.RunRow last = jr.get(0);
            Level level = streak >= rule.getCritical()
                    ? Level.CRITICAL
                    : streak >= rule.getWarning() ? Level.WARNING : Level.OK;
            String where = last.branch() == null ? "" : last.branch() + " ";
            out.add(finding(
                    k,
                    "streak",
                    last.job(),
                    level,
                    streak + " failed in a row",
                    "last: " + where + "#" + last.number() + " " + last.result(),
                    Measure.count(streak, rule.getWarning(), rule.getCritical())));
        }
    }

    /**
     * Per branch job: the newest finished run against the limit. Aborted runs are skipped (cancelled, or cut by a
     * timeout: their duration is not the build's).
     */
    private static void buildTimes(LaneKey k, List<StatsStore.RunRow> lr, BuildTimeRule rule, List<Finding> out) {
        Map<String, StatsStore.RunRow> newest = new LinkedHashMap<>();
        for (StatsStore.RunRow r : lr) {
            if ("ABORTED".equals(r.result())) {
                continue;
            }
            newest.merge(r.job(), r, (a, b) -> b.number() > a.number() ? b : a);
        }
        for (StatsStore.RunRow last : newest.values()) {
            long ms = last.durationMs();
            Level level = ms > rule.getCriticalMinutes() * 60_000L
                    ? Level.CRITICAL
                    : ms > rule.getWarningMinutes() * 60_000L ? Level.WARNING : Level.OK;
            String where = last.branch() == null ? "" : last.branch() + " ";
            out.add(finding(
                    k,
                    "buildtime",
                    last.job(),
                    level,
                    minutes(ms),
                    "last: " + where + "#" + last.number() + " " + last.result() + " (warning over "
                            + rule.getWarningMinutes() + "m, critical over " + rule.getCriticalMinutes() + "m)",
                    Measure.ms(ms, rule.getWarningMinutes(), rule.getCriticalMinutes())));
        }
    }

    private static void rate(LaneKey k, List<StatsStore.RunRow> lr, RateRule rule, long now, List<Finding> out) {
        DashboardModel.Acc acc = DashboardModel.window(lr, now - WINDOW, now + 1);
        int decided = acc.ok + acc.failed + acc.unstable;
        if (decided < Math.max(1, rule.getMinRuns())) {
            return; // too few runs to judge
        }
        double pct = 100.0 * acc.ok / decided;
        Level level = pct < rule.getCriticalPercent()
                ? Level.CRITICAL
                : pct < rule.getWarningPercent() ? Level.WARNING : Level.OK;
        out.add(finding(
                k,
                "rate",
                null,
                level,
                String.format(Locale.ROOT, "%.1f%%", pct),
                acc.ok + " of " + decided + " runs passed in 7 days (warning below " + rule.getWarningPercent()
                        + "%, critical below " + rule.getCriticalPercent() + "%)",
                new Measure(pct, rule.getWarningPercent(), rule.getCriticalPercent(), "pct", true)));
    }

    private static void duration(
            LaneKey k, List<StatsStore.RunRow> lr, DurationRule rule, long now, List<Finding> out) {
        List<Long> cur = successDurations(lr, now - WINDOW, now + 1);
        List<Long> prev = successDurations(lr, now - 2 * WINDOW, now - WINDOW);
        int min = Math.max(1, rule.getMinRuns());
        if (cur.size() < min || prev.size() < min) {
            return;
        }
        boolean p90 = "p90".equals(rule.getStatistic());
        long c = p90 ? DashboardModel.p90(cur) : DashboardModel.median(cur);
        long p = p90 ? DashboardModel.p90(prev) : DashboardModel.median(prev);
        if (p <= 0) {
            return;
        }
        double increase = 100.0 * (c - p) / p;
        Level level = increase >= rule.getCriticalPercent()
                ? Level.CRITICAL
                : increase >= rule.getWarningPercent() ? Level.WARNING : Level.OK;
        String stat = p90 ? "p90" : "median";
        out.add(finding(
                k,
                "duration",
                null,
                level,
                String.format(Locale.ROOT, "%+.0f%%", increase),
                stat + " " + minutes(c) + " in the last 7 days vs " + minutes(p) + " the 7 before (n=" + cur.size()
                        + "/" + prev.size() + ")",
                new Measure(increase, rule.getWarningPercent(), rule.getCriticalPercent(), "change", false)));
    }

    private static void flaky(LaneKey k, List<StatsStore.RunRow> lr, FlakyRule rule, long now, List<Finding> out) {
        if (lr.stream().noneMatch(r -> r.revision() != null)) {
            return; // no revisions recorded (plain jobs): flakiness is unknown
        }
        long n = DashboardModel.flakyPasses(lr).stream()
                .filter(t -> t >= now - WINDOW && t <= now)
                .count();
        Level level = n >= rule.getCritical() ? Level.CRITICAL : n >= rule.getWarning() ? Level.WARNING : Level.OK;
        out.add(finding(
                k,
                "flaky",
                null,
                level,
                n + " flaky revisions",
                "revisions that failed and passed on a rerun, last 7 days",
                Measure.count(n, rule.getWarning(), rule.getCritical())));
    }

    private static List<Long> successDurations(List<StatsStore.RunRow> lr, long from, long to) {
        List<Long> out = new ArrayList<>();
        for (StatsStore.RunRow r : lr) {
            if ("SUCCESS".equals(r.result()) && r.startedMs() >= from && r.startedMs() < to) {
                out.add(r.durationMs());
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    static String minutes(long ms) {
        long s = Math.round(ms / 1000.0);
        if (s >= 3600) {
            return (s / 3600) + "h " + String.format(Locale.ROOT, "%02d", s / 60 % 60) + "m";
        }
        return s < 60 ? s + "s" : (s / 60) + "m " + String.format(Locale.ROOT, "%02d", s % 60) + "s";
    }
}
