package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.github.mrexz.cistability.config.ReportConfig;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * The Report tab: per delivery flow, a summary for people outside the team. How many changes went through and
 * how many reached the last step, how fast, how often each step's runs pass, where they fail (the first failed
 * stage), per component, and findings: the items that need attention, by the thresholds of {@link ReportConfig}.
 *
 * <p>A <b>change</b> is a chain of {@link FlowModel} (one first-step run). An <b>attempt</b> is any run of a step
 * linked to the previous step's run of a chain: a step retried twice for one change is three attempts. Each
 * window counts the chains that started in it, and their attempts.
 */
final class ReportModel {

    /** Why a run failed, as far as its stages tell. */
    static final String NO_STAGE = "none"; // every stage passed (or was skipped), the run still failed

    static final String NO_DATA = "nodata"; // no stages recorded (not a Pipeline, or deleted before)

    private ReportModel() {}

    /** One run of a step, for a row (component); passed: by the results the flow counts as passed. */
    record Attempt(int step, @NonNull StatsStore.RunRow run, boolean passed) {}

    /** The chains of a window with all their attempts. */
    static final class Slice {
        final List<FlowModel.Chain> chains = new ArrayList<>();
        final List<List<Attempt>> attempts = new ArrayList<>(); // per chain, same index

        void add(@NonNull FlowModel.Chain c, @NonNull List<Attempt> a) {
            chains.add(c);
            attempts.add(a);
        }

        List<Attempt> all() {
            List<Attempt> out = new ArrayList<>();
            attempts.forEach(out::addAll);
            return out;
        }

        int delivered() {
            return (int)
                    chains.stream().filter(c -> "delivered".equals(c.status())).count();
        }

        int failed() {
            return (int)
                    chains.stream().filter(c -> "failed".equals(c.status())).count();
        }

        /** Delivered of the ended chains (delivered or failed); null when none ended. */
        @CheckForNull
        Double rate() {
            int ended = delivered() + failed();
            return ended == 0 ? null : (double) delivered() / ended;
        }
    }

    /**
     * Every attempt of a chain: the first-step run, then per step the runs linked to the run the chain took for
     * the step before (the successful one, else the last), deduplicated.
     */
    @NonNull
    static List<Attempt> attempts(
            @NonNull Flow flow,
            @NonNull FlowModel.Chain chain,
            @NonNull Map<String, StatsStore.RunRow> runs,
            @NonNull Map<String, List<StatsStore.LinkRow>> incoming) {
        List<Attempt> out = new ArrayList<>();
        out.add(new Attempt(0, chain.hits().get(0).run(), chain.hits().get(0).passed()));
        for (int k = 1; k < chain.hits().size(); k++) {
            StatsStore.RunRow prev = chain.hits().get(k - 1).run();
            for (StatsStore.RunRow r : FlowModel.candidates(flow.steps().get(k), prev, runs, incoming)) {
                if (flow.ignores(r.result())) {
                    continue; // does not count for the flow: not an attempt
                }
                out.add(new Attempt(k, r, flow.passes(r.result())));
            }
        }
        return out;
    }

    /** The first stage that did not pass, {@link #NO_STAGE} when all passed, {@link #NO_DATA} without stages. */
    @NonNull
    static String failedStage(@CheckForNull List<StatsStore.StageRow> stages) {
        if (stages == null || stages.isEmpty()) {
            return NO_DATA;
        }
        return stages.stream()
                .sorted(Comparator.comparingInt(StatsStore.StageRow::idx))
                .filter(s -> !"SUCCESS".equals(s.status()) && !"NOT_EXECUTED".equals(s.status()))
                .map(StatsStore.StageRow::name)
                .findFirst()
                .orElse(NO_STAGE);
    }

    private static String key(String job, int number) {
        return job + "#" + number;
    }

    @NonNull
    static JSONArray compute(
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.StageRow> stages,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull List<Flow> flows,
            long nowMs,
            @NonNull DashboardModel.Schedule schedule,
            @NonNull ReportConfig cfg) {
        List<DashboardModel.Column> cols = schedule.columns(nowMs);
        DashboardModel.Window w = schedule.window(nowMs);
        long since = Math.min(cols.get(0).startMs(), w.prevFrom());
        Map<String, StatsStore.RunRow> byKey = FlowModel.byKey(runs);
        Map<String, List<StatsStore.LinkRow>> incoming = FlowModel.incoming(links);

        JSONArray out = new JSONArray();
        for (Flow flow : flows) {
            if (!cfg.covers(flow.id())) {
                continue;
            }
            Slice cur = new Slice();
            Slice prev = new Slice();
            List<Slice> perCol = new ArrayList<>();
            cols.forEach(c -> perCol.add(new Slice()));
            Set<String> wanted = new HashSet<>();
            for (FlowModel.Chain c : FlowModel.chains(flow, runs, links, since, nowMs)) {
                List<Attempt> a = attempts(flow, c, byKey, incoming);
                long t = c.startMs();
                if (t >= w.from() && t < w.to()) {
                    cur.add(c, a);
                    a.forEach(x -> wanted.add(key(x.run().job(), x.run().number())));
                } else if (t >= w.prevFrom() && t < w.prevTo()) {
                    prev.add(c, a);
                }
                int col = DashboardModel.columnOf(cols, t);
                if (col >= 0) {
                    perCol.get(col).add(c, a);
                }
            }
            Map<String, List<StatsStore.StageRow>> stagesOf = new HashMap<>();
            for (StatsStore.StageRow s : stages) {
                String k = key(s.job(), s.number());
                if (wanted.contains(k)) {
                    stagesOf.computeIfAbsent(k, x -> new ArrayList<>()).add(s);
                }
            }
            out.add(flowJson(flow, cur, prev, cols, perCol, stagesOf, cfg));
        }
        return out;
    }

    private static JSONObject flowJson(
            Flow flow,
            Slice cur,
            Slice prev,
            List<DashboardModel.Column> cols,
            List<Slice> perCol,
            Map<String, List<StatsStore.StageRow>> stagesOf,
            ReportConfig cfg) {
        int n = flow.steps().size();
        JSONObject fj = new JSONObject();
        fj.put("id", flow.id());
        fj.put("title", flow.title());
        fj.put("pass_warning", cfg.getPassWarningPercent() / 100.0);
        fj.put("pass_critical", cfg.getPassCriticalPercent() / 100.0);
        fj.put("current", summary(cur, n));
        fj.put("previous", summary(prev, n));

        JSONArray steps = new JSONArray();
        List<JSONObject> stepList = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            JSONObject sj = stepJson(flow.steps().get(k).name(), k, cur, prev, stagesOf);
            waits(sj, k, cur, prev);
            steps.add(sj);
            stepList.add(sj);
        }
        fj.put("steps", steps);
        if (!flow.pyramid().isEmpty()) {
            fj.put("boxes", boxes(flow, cur, stagesOf));
        }

        JSONArray colsJson = new JSONArray();
        List<Double> colRates = new ArrayList<>();
        for (int c = 0; c < cols.size(); c++) {
            Slice cw = perCol.get(c);
            JSONObject o = new JSONObject();
            o.put("start_ms", cols.get(c).startMs());
            o.put("end_ms", cols.get(c).endMs());
            o.put("daily", cols.get(c).daily());
            o.put("chains", cw.chains.size());
            o.put("delivered", cw.delivered());
            o.put("failed", cw.failed());
            Double r = cw.rate();
            o.put("rate", r == null ? JSONNull.getInstance() : (Object) r);
            colRates.add(r);
            List<Long> lead = leads(cw, n);
            o.put("lead_median", lead.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(lead));
            colsJson.add(o);
        }
        fj.put("columns", colsJson);

        List<JSONObject> rowList = rows(cur);
        JSONArray rowsJson = new JSONArray();
        rowsJson.addAll(rowList);
        fj.put("rows", rowsJson);

        fj.put("findings", findings(flow, cur, prev, stepList, rowList, colRates, cfg));
        return fj;
    }

    /** Lead times to the last step of the delivered chains, sorted. */
    private static List<Long> leads(Slice w, int steps) {
        List<Long> out = new ArrayList<>();
        for (FlowModel.Chain c : w.chains) {
            Long l = c.leadTo(steps - 1);
            if (l != null && "delivered".equals(c.status())) {
                out.add(l);
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static JSONObject summary(Slice w, int steps) {
        JSONObject o = new JSONObject();
        o.put("chains", w.chains.size());
        o.put("delivered", w.delivered());
        o.put("failed", w.failed());
        o.put("open", w.chains.size() - w.delivered() - w.failed());
        Double r = w.rate();
        o.put("rate", r == null ? JSONNull.getInstance() : (Object) r);
        List<Long> lead = leads(w, steps);
        o.put("lead_n", lead.size());
        o.put("lead_median", lead.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(lead));
        o.put("lead_p90", lead.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.p90(lead));
        List<Attempt> all = w.all();
        o.put("attempts", all.size());
        o.put(
                "lost_ms",
                all.stream()
                        .filter(a -> !a.passed())
                        .mapToLong(a -> a.run().durationMs())
                        .sum());
        // where the time of a delivered change goes: per step the median wait before it and its run
        JSONArray waits = new JSONArray();
        JSONArray durations = new JSONArray();
        for (int k = 0; k < steps; k++) {
            List<Long> wait = new ArrayList<>();
            List<Long> dur = new ArrayList<>();
            for (FlowModel.Chain c : w.chains) {
                if ("delivered".equals(c.status())) {
                    wait.add(c.hits().get(k).waitMs());
                    dur.add(c.hits().get(k).run().durationMs());
                }
            }
            wait.sort(Comparator.naturalOrder());
            dur.sort(Comparator.naturalOrder());
            waits.add(wait.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(wait));
            durations.add(dur.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(dur));
        }
        o.put("wait_median", waits);
        o.put("run_median", durations);
        return o;
    }

    private static JSONObject stepJson(
            String name, int k, Slice cur, Slice prev, Map<String, List<StatsStore.StageRow>> stagesOf) {
        List<Attempt> mine = cur.all().stream().filter(a -> a.step() == k).toList();
        List<Attempt> before = prev.all().stream().filter(a -> a.step() == k).toList();
        JSONObject o = new JSONObject();
        o.put("name", name);
        o.put("runs", mine.size());
        long passed = mine.stream().filter(Attempt::passed).count();
        o.put("passed", passed);
        o.put("rate", mine.isEmpty() ? JSONNull.getInstance() : (Object) ((double) passed / mine.size()));
        o.put("prev_runs", before.size());
        long prevPassed = before.stream().filter(Attempt::passed).count();
        o.put("prev_rate", before.isEmpty() ? JSONNull.getInstance() : (Object) ((double) prevPassed / before.size()));
        List<Long> dur = new ArrayList<>();
        mine.stream().filter(Attempt::passed).forEach(a -> dur.add(a.run().durationMs()));
        dur.sort(Comparator.naturalOrder());
        o.put("median_ms", dur.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(dur));

        // per stage, in pipeline order: the median time when the run passed, how often it was the first to fail
        Map<String, Integer> order = new HashMap<>();
        Map<String, List<Long>> stageDur = new HashMap<>();
        Map<String, Integer> stageFail = new HashMap<>();
        Map<String, int[]> stageRuns = new HashMap<>(); // executed, passed, unstable
        Map<String, StatsStore.StageRow> slowest = new HashMap<>();
        Map<String, Integer> reasons = new TreeMap<>();
        int failedRuns = 0;
        for (Attempt a : mine) {
            List<StatsStore.StageRow> ss =
                    stagesOf.get(key(a.run().job(), a.run().number()));
            if (ss != null) {
                for (StatsStore.StageRow s : ss) {
                    order.merge(s.name(), s.idx(), Math::min);
                    if (!"NOT_EXECUTED".equals(s.status())) {
                        int[] c = stageRuns.computeIfAbsent(s.name(), x -> new int[3]);
                        c[0]++;
                        if ("SUCCESS".equals(s.status())) {
                            c[1]++;
                        } else if ("UNSTABLE".equals(s.status())) {
                            c[2]++;
                        }
                    }
                    if (a.passed() && "SUCCESS".equals(s.status())) {
                        stageDur.computeIfAbsent(s.name(), x -> new ArrayList<>())
                                .add(s.durationMs());
                        slowest.merge(s.name(), s, (x, y) -> y.durationMs() > x.durationMs() ? y : x);
                    }
                }
            }
            if (!a.passed()) {
                failedRuns++;
                String why = failedStage(ss);
                reasons.merge(why, 1, Integer::sum);
                if (!NO_STAGE.equals(why) && !NO_DATA.equals(why)) {
                    stageFail.merge(why, 1, Integer::sum);
                }
            }
        }
        List<String> names = new ArrayList<>(order.keySet());
        names.sort(Comparator.comparingInt((String s) -> order.get(s)).thenComparing(s -> s));
        JSONArray st = new JSONArray();
        for (String s : names) {
            JSONObject so = new JSONObject();
            so.put("name", s);
            List<Long> d = stageDur.getOrDefault(s, new ArrayList<>());
            d.sort(Comparator.naturalOrder());
            so.put("median_ms", d.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(d));
            so.put("failed", stageFail.getOrDefault(s, 0));
            // how its time spreads (same sample as the median), and how often it passed when it ran
            so.put("n", d.size());
            if (!d.isEmpty()) {
                so.put("min_ms", d.get(0));
                so.put("p25_ms", DashboardModel.percentile(d, 25));
                so.put("p75_ms", DashboardModel.percentile(d, 75));
                so.put("p90_ms", DashboardModel.p90(d));
                so.put("mean_ms", DashboardModel.mean(d));
                so.put("max_ms", d.get(d.size() - 1));
                StatsStore.StageRow slow = slowest.get(s);
                if (slow != null) {
                    so.put("max_job", slow.job());
                    so.put("max_number", slow.number());
                }
            }
            int[] ran = stageRuns.getOrDefault(s, new int[3]);
            so.put("executed", ran[0]);
            so.put("ok", ran[1]);
            so.put("unstable", ran[2]);
            st.add(so);
        }
        o.put("stages", st);
        o.put("failed_runs", failedRuns);
        JSONArray fr = new JSONArray();
        reasons.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> {
                    JSONObject x = new JSONObject();
                    boolean stage = !NO_STAGE.equals(e.getKey()) && !NO_DATA.equals(e.getKey());
                    x.put("kind", stage ? "stage" : e.getKey());
                    x.put("stage", stage ? e.getKey() : JSONNull.getInstance());
                    x.put("count", e.getValue());
                    fr.add(x);
                });
        o.put("failures", fr);
        return o;
    }

    /**
     * The wait before a step (from the end of the previous step's run to this step's start), over the chains of
     * the window that reached it: median, p90, longest, in classes; the same median for the window before; and
     * the chains that wait for it now (the previous step passed, this one has no run yet).
     */
    private static void waits(JSONObject sj, int k, Slice cur, Slice prev) {
        if (k == 0) {
            return; // a chain starts at its first step
        }
        List<Long> w = stepWaits(cur, k);
        List<Long> before = stepWaits(prev, k);
        sj.put("wait_n", w.size());
        sj.put("wait_median_ms", w.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(w));
        sj.put("wait_p90_ms", w.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.p90(w));
        sj.put("wait_max_ms", w.isEmpty() ? JSONNull.getInstance() : (Object) w.get(w.size() - 1));
        sj.put(
                "prev_wait_median_ms",
                before.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(before));
        sj.put("wait_histogram", QueueModel.histogramOf(w));
        JSONArray waiting = new JSONArray();
        for (FlowModel.Chain c : cur.chains) {
            if ("waiting".equals(c.status()) && c.hits().size() == k) {
                JSONObject o = new JSONObject();
                o.put("row", c.row());
                o.put("number", c.hits().get(0).run().number());
                o.put("since_ms", c.hits().get(k - 1).endMs());
                waiting.add(o);
            }
        }
        sj.put("waiting", waiting);
    }

    /**
     * Adds to each step of each reported flow how long the builds of its jobs were in the Jenkins queue (blocked,
     * e.g. one build at a time, and waiting for an agent): {@code queue_n}, {@code queue_waited} (a minute or
     * more), {@code queue_median_ms}, {@code queue_p90_ms}, {@code queue_max_ms}, {@code queue_histogram},
     * {@code prev_queue_p90_ms} for the window before, and what is queued now: {@code queued_now},
     * {@code queued_longest_ms}.
     *
     * @param queuedNow per job full name, how long each of its builds has been in the queue so far
     */
    static void attachQueues(
            @NonNull JSONArray report,
            @NonNull List<Flow> flows,
            @NonNull List<StatsStore.QueueWait> cur,
            @NonNull List<StatsStore.QueueWait> prev,
            @NonNull Map<String, List<Long>> queuedNow) {
        for (Object o : report) {
            JSONObject fj = (JSONObject) o;
            Flow flow = flows.stream()
                    .filter(f -> f.id().equals(fj.getString("id")))
                    .findFirst()
                    .orElse(null);
            if (flow == null) {
                continue;
            }
            JSONArray steps = fj.getJSONArray("steps");
            for (int k = 0; k < steps.size() && k < flow.steps().size(); k++) {
                Flow.Step step = flow.steps().get(k);
                List<Long> w = queueWaits(cur, step);
                List<Long> before = queueWaits(prev, step);
                JSONObject sj = steps.getJSONObject(k);
                sj.put("queue_n", w.size());
                sj.put(
                        "queue_waited",
                        w.stream().filter(ms -> ms >= StatsStore.WAITED_MS).count());
                sj.put("queue_median_ms", w.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(w));
                sj.put("queue_p90_ms", w.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.p90(w));
                sj.put("queue_max_ms", w.isEmpty() ? JSONNull.getInstance() : (Object) w.get(w.size() - 1));
                sj.put(
                        "prev_queue_p90_ms",
                        before.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.p90(before));
                sj.put("queue_histogram", QueueModel.histogramOf(w));
                int now = 0;
                long longest = 0;
                for (Map.Entry<String, List<Long>> e : queuedNow.entrySet()) {
                    if (step.takesJob(e.getKey())) {
                        now += e.getValue().size();
                        for (long ms : e.getValue()) {
                            longest = Math.max(longest, ms);
                        }
                    }
                }
                sj.put("queued_now", now);
                sj.put("queued_longest_ms", longest);
            }
        }
    }

    private static List<Long> queueWaits(List<StatsStore.QueueWait> waits, Flow.Step step) {
        List<Long> out = new ArrayList<>();
        for (StatsStore.QueueWait q : waits) {
            if (step.takesJob(q.job())) {
                out.add(q.waitMs());
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    private static List<Long> stepWaits(Slice s, int k) {
        List<Long> out = new ArrayList<>();
        for (FlowModel.Chain c : s.chains) {
            if (c.hits().size() > k) {
                out.add(c.hits().get(k).waitMs());
            }
        }
        out.sort(Comparator.naturalOrder());
        return out;
    }

    /**
     * Statistics of the boxes of the flow's pyramid, as {@code [tier][box]}: over the passed runs of the box's
     * step, the time of the stages it stands for (their sum per run; the whole run without a stage regex):
     * {@code n}, {@code median_ms}, {@code p90_ms}. A box with nothing behind it has {@code n: 0}.
     */
    private static JSONArray boxes(Flow flow, Slice cur, Map<String, List<StatsStore.StageRow>> stagesOf) {
        List<Attempt> all = cur.all();
        JSONArray tiers = new JSONArray();
        for (Flow.Tier t : flow.pyramid()) {
            JSONArray row = new JSONArray();
            for (Flow.Box b : t.boxes()) {
                List<Long> times = new ArrayList<>();
                for (Attempt a : all) {
                    if (a.step() != b.step() || !a.passed()) {
                        continue;
                    }
                    if (b.stages() == null) {
                        times.add(a.run().durationMs());
                        continue;
                    }
                    long sum = 0;
                    boolean any = false;
                    for (StatsStore.StageRow s :
                            stagesOf.getOrDefault(key(a.run().job(), a.run().number()), List.of())) {
                        if ("SUCCESS".equals(s.status()) && b.takes(s.name())) {
                            sum += s.durationMs();
                            any = true;
                        }
                    }
                    if (any) {
                        times.add(sum);
                    }
                }
                times.sort(Comparator.naturalOrder());
                JSONObject o = new JSONObject();
                o.put("n", times.size());
                if (!times.isEmpty()) {
                    o.put("median_ms", DashboardModel.median(times));
                    o.put("p90_ms", DashboardModel.p90(times));
                }
                row.add(o);
            }
            tiers.add(row);
        }
        return tiers;
    }

    /** Per row (component): its changes and attempts in the window, most attempts first. */
    private static List<JSONObject> rows(Slice w) {
        Map<String, List<FlowModel.Chain>> byRow = new TreeMap<>();
        Map<String, List<Attempt>> rowAttempts = new HashMap<>();
        for (int i = 0; i < w.chains.size(); i++) {
            FlowModel.Chain c = w.chains.get(i);
            byRow.computeIfAbsent(c.row(), k -> new ArrayList<>()).add(c);
            rowAttempts.computeIfAbsent(c.row(), k -> new ArrayList<>()).addAll(w.attempts.get(i));
        }
        List<JSONObject> out = new ArrayList<>();
        for (Map.Entry<String, List<FlowModel.Chain>> e : byRow.entrySet()) {
            List<Attempt> attempts = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (Attempt a : rowAttempts.get(e.getKey())) {
                if (seen.add(key(a.run().job(), a.run().number()))) {
                    attempts.add(a);
                }
            }
            attempts.sort(Comparator.comparingLong(a -> a.run().startedMs()));
            JSONObject o = new JSONObject();
            o.put("label", e.getKey());
            o.put("project", e.getValue().get(0).project());
            o.put("chains", e.getValue().size());
            long delivered = e.getValue().stream()
                    .filter(c -> "delivered".equals(c.status()))
                    .count();
            long failed = e.getValue().stream()
                    .filter(c -> "failed".equals(c.status()))
                    .count();
            o.put("delivered", delivered);
            o.put("failed", failed);
            o.put("attempts_n", attempts.size());
            o.put("passed_n", attempts.stream().filter(Attempt::passed).count());
            int streak = 0;
            int streakStep = -1;
            for (int i = attempts.size() - 1; i >= 0 && !attempts.get(i).passed(); i--) {
                streak++;
                streakStep = attempts.get(i).step();
            }
            o.put("streak", streak);
            o.put("streak_step", streakStep);
            JSONArray aj = new JSONArray();
            for (Attempt a : attempts) {
                JSONObject x = new JSONObject();
                x.put("step", a.step());
                x.put("job", a.run().job());
                x.put("number", a.run().number());
                x.put("result", a.run().result());
                x.put("start_ms", a.run().startedMs());
                aj.add(x);
            }
            o.put("attempts", aj);
            out.add(o);
        }
        out.sort(Comparator.comparingInt((JSONObject o) -> o.getInt("attempts_n"))
                .reversed()
                .thenComparing(o -> o.getString("label")));
        return out;
    }

    private static String pct(double v) {
        return Math.round(v * 100) + "%";
    }

    private static JSONObject finding(String level, String kind, String text) {
        JSONObject o = new JSONObject();
        o.put("level", level);
        o.put("kind", kind);
        o.put("text", text);
        return o;
    }

    /** The items that need attention, critical first; each a plain sentence with its numbers. */
    @NonNull
    static JSONArray findings(
            @NonNull Flow flow,
            @NonNull Slice cur,
            @NonNull Slice prev,
            @NonNull List<JSONObject> steps,
            @NonNull List<JSONObject> rows,
            @NonNull List<Double> colRates,
            @NonNull ReportConfig cfg) {
        List<JSONObject> out = new ArrayList<>();
        double warn = cfg.getPassWarningPercent() / 100.0;
        double crit = cfg.getPassCriticalPercent() / 100.0;
        String last = flow.steps().get(flow.steps().size() - 1).name();

        Double rate = cur.rate();
        int ended = cur.delivered() + cur.failed();
        if (rate != null && ended >= cfg.getMinRuns() && rate < warn) {
            Double before = prev.rate();
            out.add(finding(
                    rate < crit ? "critical" : "warning",
                    "delivery",
                    cur.delivered() + " of " + ended + " changes reached " + last + " (" + pct(rate) + ")"
                            + (before == null ? "" : ", " + pct(before) + " the period before") + "."));
        }

        for (int k = 0; k < steps.size(); k++) {
            JSONObject s = steps.get(k);
            int runs = s.getInt("runs");
            if (runs < cfg.getMinRuns() || s.get("rate") instanceof JSONNull) {
                continue;
            }
            double r = s.getDouble("rate");
            if (r < warn) {
                String before = s.get("prev_rate") instanceof JSONNull
                        ? ""
                        : ", " + pct(s.getDouble("prev_rate")) + " the period before";
                out.add(finding(
                        r < crit ? "critical" : "warning",
                        "step",
                        s.getString("name") + " passed " + s.getInt("passed") + " of " + runs + " runs (" + pct(r) + ")"
                                + before + "."));
            }
            int failedRuns = s.getInt("failed_runs");
            if (cfg.getUnexplainedPercent() > 0 && failedRuns >= cfg.getMinRuns()) {
                int none = 0;
                for (Object f : s.getJSONArray("failures")) {
                    if (NO_STAGE.equals(((JSONObject) f).getString("kind"))) {
                        none = ((JSONObject) f).getInt("count");
                    }
                }
                if (none * 100 >= cfg.getUnexplainedPercent() * failedRuns && none > 0) {
                    out.add(finding(
                            "warning",
                            "unexplained",
                            none + " of " + failedRuns + " failed " + s.getString("name")
                                    + " runs show no failed stage: the reason is only in the build log."));
                }
            }
        }

        int falling = cfg.getFallingPeriods();
        if (falling >= 2) {
            List<Double> known = colRates.stream().filter(x -> x != null).toList();
            if (known.size() >= falling) {
                List<Double> tail = known.subList(known.size() - falling, known.size());
                boolean down = true;
                for (int i = 1; i < tail.size(); i++) {
                    down &= tail.get(i) < tail.get(i - 1);
                }
                if (down) {
                    StringBuilder sb = new StringBuilder();
                    tail.forEach(x -> sb.append(sb.length() == 0 ? "" : " → ").append(pct(x)));
                    out.add(finding(
                            "warning",
                            "falling",
                            "The share of changes delivered fell " + (falling - 1) + " times in a row: " + sb + "."));
                }
            }
        }

        for (JSONObject row : rows) {
            int chains = row.getInt("chains");
            if (cfg.getNeverDelivered() > 0
                    && chains >= cfg.getNeverDelivered()
                    && row.getInt("delivered") == 0
                    && row.getInt("failed") > 0) {
                out.add(finding(
                        "critical",
                        "never",
                        row.getString("label") + ": none of " + chains + " changes reached " + last + "."));
            } else if (cfg.getStreak() > 0 && row.getInt("streak") >= cfg.getStreak()) {
                int k = row.getInt("streak_step");
                out.add(finding(
                        "warning",
                        "streak",
                        row.getString("label") + ": the last " + row.getInt("streak") + " attempts failed"
                                + (k >= 0 ? " (" + flow.steps().get(k).name() + ")" : "") + "."));
            }
        }
        out.sort(Comparator.comparingInt((JSONObject o) -> "critical".equals(o.getString("level")) ? 0 : 1));
        JSONArray a = new JSONArray();
        a.addAll(out);
        return a;
    }
}
