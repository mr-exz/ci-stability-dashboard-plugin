package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * Delivery flows: chains of runs across jobs and their lead times.
 *
 * <p>A chain starts at a run of the first step (its start is the chain's start, e.g. the main-branch build a merge
 * triggers). Each next step is a run of that step's jobs linked ({@link RunLinks}, by the step's link kinds) to the
 * previous step's run; the first successful one is taken, else the chain failed at that step. A chain is
 * <b>delivered</b> when every step succeeded, <b>failed</b> at the step whose linked runs all failed, <b>waiting</b>
 * when the next step has no linked run yet, <b>stopped</b> when that lasts over a day (nothing went on).
 *
 * <p>Lead time to a step: from the chain's start to that step's successful end. Per step the time is split into
 * the wait before it (from the previous step's end to its start: queue, approvals) and its run.
 *
 * <p>The JSON has the shape of a dashboard view with one lane ({@code all}), so the overview draws it with the
 * same charts and tables; the chain cells carry their own fields.
 */
final class FlowModel {

    static final long STOPPED_AFTER = DashboardModel.DAY;
    static final int MAX_CHAINS = 200;

    private FlowModel() {}

    /** One step of a chain: the run taken for it, and whether its result counts as passed in the flow. */
    record Hit(@NonNull StatsStore.RunRow run, long waitMs, boolean passed) {
        long endMs() {
            return run.startedMs() + run.durationMs();
        }
    }

    record Chain(
            @NonNull String row,
            @NonNull String project,
            @NonNull List<Hit> hits,
            @NonNull String status,
            int failedStep) {
        long startMs() {
            return hits.get(0).run().startedMs();
        }

        /** Lead time to step k, when step k passed. */
        @CheckForNull
        Long leadTo(int k) {
            if (k >= hits.size() || !hits.get(k).passed()) {
                return null;
            }
            return hits.get(k).endMs() - startMs();
        }
    }

    private static String key(String job, int number) {
        return job + "#" + number;
    }

    /** The runs of a step linked to a run of the previous step (by the step's link kinds), in link order. */
    @NonNull
    static List<StatsStore.RunRow> candidates(
            @NonNull Flow.Step step,
            @NonNull StatsStore.RunRow prev,
            @NonNull Map<String, StatsStore.RunRow> runs,
            @NonNull Map<String, List<StatsStore.LinkRow>> incoming) {
        List<StatsStore.RunRow> cands = new ArrayList<>();
        for (StatsStore.LinkRow l : incoming.getOrDefault(key(prev.job(), prev.number()), List.of())) {
            if (!step.linkBy().contains(l.kind())) {
                continue;
            }
            StatsStore.RunRow r = runs.get(key(l.job(), l.number()));
            if (r != null && step.takes(r) && !cands.contains(r)) {
                cands.add(r);
            }
        }
        return cands;
    }

    /** Runs by {@code job#number}. */
    @NonNull
    static Map<String, StatsStore.RunRow> byKey(@NonNull List<StatsStore.RunRow> runs) {
        Map<String, StatsStore.RunRow> out = new HashMap<>();
        runs.forEach(r -> out.put(key(r.job(), r.number()), r));
        return out;
    }

    /** Links by the run they point to ({@code toJob#toNumber}). */
    @NonNull
    static Map<String, List<StatsStore.LinkRow>> incoming(@NonNull List<StatsStore.LinkRow> links) {
        Map<String, List<StatsStore.LinkRow>> out = new HashMap<>();
        for (StatsStore.LinkRow l : links) {
            out.computeIfAbsent(key(l.toJob(), l.toNumber()), k -> new ArrayList<>())
                    .add(l);
        }
        return out;
    }

    /** Links by the run they come from ({@code job#number}): the runs it is linked to. */
    @NonNull
    static Map<String, List<StatsStore.LinkRow>> outgoing(@NonNull List<StatsStore.LinkRow> links) {
        Map<String, List<StatsStore.LinkRow>> out = new HashMap<>();
        for (StatsStore.LinkRow l : links) {
            out.computeIfAbsent(key(l.job(), l.number()), k -> new ArrayList<>())
                    .add(l);
        }
        return out;
    }

    /** Whether a run of the flow's first step starts no chain of it: it continues one of another flow. */
    static boolean ofAnotherFlow(
            @NonNull Flow flow, @NonNull StatsStore.RunRow r, @NonNull Map<String, List<StatsStore.LinkRow>> outgoing) {
        return !flow.except().isEmpty()
                && flow.continues(r, outgoing.getOrDefault(key(r.job(), r.number()), List.of()));
    }

    /** Follow the links from a first-step run through the steps. */
    @NonNull
    static Chain follow(
            @NonNull Flow flow,
            @NonNull StatsStore.RunRow first,
            @NonNull Map<String, StatsStore.RunRow> runs,
            @NonNull Map<String, List<StatsStore.LinkRow>> incoming,
            long nowMs) {
        List<Hit> hits = new ArrayList<>();
        hits.add(new Hit(first, 0, flow.passes(first.result())));
        String row = flow.steps().get(0).rowLabel(first.project());
        if (!flow.passes(first.result())) {
            return new Chain(row, first.project(), hits, "failed", 0);
        }
        StatsStore.RunRow cur = first;
        for (int k = 1; k < flow.steps().size(); k++) {
            Flow.Step step = flow.steps().get(k);
            List<StatsStore.RunRow> cands = new ArrayList<>(candidates(step, cur, runs, incoming));
            cands.removeIf(r -> flow.ignores(r.result())); // as if they had not run
            long prevEnd = cur.startedMs() + cur.durationMs();
            if (cands.isEmpty()) {
                String status = nowMs - prevEnd > STOPPED_AFTER ? "stopped" : "waiting";
                return new Chain(row, first.project(), hits, status, -1);
            }
            StatsStore.RunRow ok = cands.stream()
                    .filter(r -> flow.passes(r.result()))
                    .min(Comparator.comparingLong(r -> r.startedMs() + r.durationMs()))
                    .orElse(null);
            StatsStore.RunRow taken = ok != null
                    ? ok
                    : cands.stream()
                            .max(Comparator.comparingLong(StatsStore.RunRow::startedMs))
                            .orElseThrow();
            hits.add(new Hit(taken, Math.max(0, taken.startedMs() - prevEnd), ok != null));
            if (ok == null) {
                return new Chain(row, first.project(), hits, "failed", k);
            }
            cur = ok;
        }
        return new Chain(row, first.project(), hits, "delivered", -1);
    }

    /**
     * When a flow can be measured: the start of the oldest first-step run a second-step run is linked to. Before
     * that the next step did not exist yet (a job introduced later, links not recorded yet), so those runs are no
     * chains at all — not "stopped" ones. {@link Long#MAX_VALUE} when nothing is linked yet; a one-step flow is
     * measured from the start.
     */
    static long measuredFrom(
            @NonNull Flow flow,
            @NonNull Map<String, StatsStore.RunRow> runs,
            @NonNull Map<String, List<StatsStore.LinkRow>> incoming) {
        if (flow.steps().size() < 2) {
            return Long.MIN_VALUE;
        }
        Flow.Step first = flow.steps().get(0);
        Flow.Step next = flow.steps().get(1);
        long min = Long.MAX_VALUE;
        for (Map.Entry<String, List<StatsStore.LinkRow>> e : incoming.entrySet()) {
            StatsStore.RunRow to = runs.get(e.getKey());
            if (to == null || to.startedMs() >= min || !first.takes(to)) {
                continue;
            }
            for (StatsStore.LinkRow l : e.getValue()) {
                StatsStore.RunRow from = runs.get(key(l.job(), l.number()));
                if (next.linkBy().contains(l.kind()) && from != null && next.takes(from)) {
                    min = to.startedMs();
                    break;
                }
            }
        }
        return min;
    }

    /**
     * The chains of a flow whose first run started at or after {@code since} (and once the flow can be measured,
     * {@link #measuredFrom}), oldest first.
     */
    @NonNull
    static List<Chain> chains(
            @NonNull Flow flow,
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.LinkRow> links,
            long since,
            long nowMs) {
        Map<String, StatsStore.RunRow> byKey = byKey(runs);
        Map<String, List<StatsStore.LinkRow>> incoming = incoming(links);
        Map<String, List<StatsStore.LinkRow>> outgoing = flow.except().isEmpty() ? Map.of() : outgoing(links);
        List<Chain> out = new ArrayList<>();
        Flow.Step first = flow.steps().get(0);
        long from = Math.max(since, measuredFrom(flow, byKey, incoming));
        for (StatsStore.RunRow r : runs) {
            // a first-step run that does not count (e.g. aborted) starts no chain; nor one of another flow's chain
            if (r.startedMs() >= from
                    && first.takes(r)
                    && !flow.ignores(r.result())
                    && !ofAnotherFlow(flow, r, outgoing)) {
                out.add(follow(flow, r, byKey, incoming, nowMs));
            }
        }
        out.sort(Comparator.comparingLong(Chain::startMs));
        return out;
    }

    /** Accumulates the chains of one cell (or KPI window). */
    static final class Acc {
        final int steps;
        int chains;
        int delivered;
        int failed;
        int waiting;
        int stopped;
        final List<List<Long>> reach = new ArrayList<>(); // per step: lead times to it

        Acc(int steps) {
            this.steps = steps;
            for (int k = 0; k < steps; k++) {
                reach.add(new ArrayList<>());
            }
        }

        void add(@NonNull Chain c) {
            chains++;
            switch (c.status()) {
                case "delivered" -> delivered++;
                case "failed" -> failed++;
                case "waiting" -> waiting++;
                default -> stopped++;
            }
            for (int k = 0; k < steps; k++) {
                Long l = c.leadTo(k);
                if (l != null) {
                    reach.get(k).add(l);
                }
            }
        }

        void merge(@NonNull Acc o) {
            chains += o.chains;
            delivered += o.delivered;
            failed += o.failed;
            waiting += o.waiting;
            stopped += o.stopped;
            for (int k = 0; k < steps; k++) {
                reach.get(k).addAll(o.reach.get(k));
            }
        }

        @NonNull
        JSONObject json(@CheckForNull String state) {
            JSONObject o = new JSONObject();
            if (state != null) {
                o.put("state", state);
            }
            o.put("chains", chains);
            o.put("delivered", delivered);
            o.put("failed", failed);
            o.put("waiting", waiting);
            o.put("stopped", stopped);
            int ended = delivered + failed;
            o.put("delivery_rate", ended == 0 ? JSONNull.getInstance() : (Object) ((double) delivered / ended));
            for (int k = 1; k < steps; k++) {
                List<Long> s = new ArrayList<>(reach.get(k));
                s.sort(Comparator.naturalOrder());
                String p = k == steps - 1 ? "lead" : "reach_" + k;
                o.put(p + "_n", s.size());
                o.put(p + "_median", s.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.median(s));
                o.put(p + "_p90", s.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.p90(s));
                o.put(p + "_mean", s.isEmpty() ? JSONNull.getInstance() : (Object) DashboardModel.mean(s));
            }
            return o;
        }
    }

    @NonNull
    static JSONArray compute(
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull List<Flow> flows,
            long nowMs,
            @NonNull DashboardModel.Schedule schedule) {
        return compute(runs, links, flows, nowMs, schedule, null);
    }

    /** The flows; with {@code features} (pull requests, issues), each flow also has its features. */
    @NonNull
    static JSONArray compute(
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull List<Flow> flows,
            long nowMs,
            @NonNull DashboardModel.Schedule schedule,
            @CheckForNull FeatureModel.Data features) {
        List<DashboardModel.Column> cols = schedule.columns(nowMs);
        DashboardModel.Window kpiWindow = schedule.window(nowMs);
        long since = Math.min(cols.get(0).startMs(), kpiWindow.prevFrom());
        JSONArray out = new JSONArray();
        for (Flow flow : flows) {
            int n = flow.steps().size();
            List<Chain> chains = chains(flow, runs, links, since, nowMs);

            Map<String, List<Chain>> byRow = new TreeMap<>();
            Map<String, String> rowProject = new HashMap<>();
            for (Chain c : chains) {
                byRow.computeIfAbsent(c.row(), k -> new ArrayList<>()).add(c);
                rowProject.putIfAbsent(c.row(), c.project());
            }

            JSONArray rowsJson = new JSONArray();
            List<List<Acc>> colAccs = new ArrayList<>();
            List<Boolean> colKnown = new ArrayList<>();
            for (int c = 0; c < cols.size(); c++) {
                colAccs.add(new ArrayList<>());
                colKnown.add(false);
            }
            for (Map.Entry<String, List<Chain>> e : byRow.entrySet()) {
                long oldest = e.getValue().get(0).startMs();
                Acc[] accs = new Acc[cols.size()];
                for (int c = 0; c < cols.size(); c++) {
                    accs[c] = new Acc(n);
                }
                for (Chain ch : e.getValue()) {
                    int c = DashboardModel.columnOf(cols, ch.startMs());
                    if (c >= 0) {
                        accs[c].add(ch);
                    }
                }
                JSONArray cells = new JSONArray();
                for (int c = 0; c < cols.size(); c++) {
                    if (cols.get(c).endMs() <= oldest) {
                        cells.add(JSONNull.getInstance()); // before the recorded history of this row
                    } else {
                        cells.add(accs[c].json("complete"));
                        colAccs.get(c).add(accs[c]);
                        colKnown.set(c, true);
                    }
                }
                JSONObject rj = new JSONObject();
                rj.put("label", e.getKey());
                rj.put("project", rowProject.get(e.getKey()));
                rj.put("all", cells);
                rowsJson.add(rj);
            }
            JSONArray total = new JSONArray();
            for (int c = 0; c < cols.size(); c++) {
                if (!colKnown.get(c)) {
                    total.add(JSONNull.getInstance());
                    continue;
                }
                Acc sum = new Acc(n);
                colAccs.get(c).forEach(sum::merge);
                total.add(sum.json("complete"));
            }

            JSONObject kpi = new JSONObject();
            kpi.put("current", window(chains, n, kpiWindow.from(), kpiWindow.to()));
            kpi.put("previous", window(chains, n, kpiWindow.prevFrom(), kpiWindow.prevTo()));

            JSONArray recent = new JSONArray();
            List<Chain> newest = new ArrayList<>(chains);
            newest.sort(Comparator.comparingLong(Chain::startMs).reversed());
            for (Chain ch : newest.subList(0, Math.min(MAX_CHAINS, newest.size()))) {
                recent.add(chainJson(flow, ch));
            }

            JSONObject fj = new JSONObject();
            fj.put("id", flow.id());
            fj.put("title", flow.title());
            JSONArray steps = new JSONArray();
            flow.steps().forEach(s -> steps.add(s.name()));
            fj.put("steps", steps);
            JSONArray waitWarnings = new JSONArray(); // per step: the wait that is highlighted, null: none
            flow.steps()
                    .forEach(s -> waitWarnings.add(
                            s.waitWarningMs() > 0 ? (Object) s.waitWarningMs() : JSONNull.getInstance()));
            fj.put("wait_warning_ms", waitWarnings);
            JSONObject results = new JSONObject(); // what each run result means for a chain of this flow
            Flow.Results.ALL.forEach(r -> results.put(r, flow.results().meaning(r)));
            fj.put("results", results);
            if (!flow.pyramid().isEmpty()) {
                fj.put("pyramid", pyramidJson(flow));
            }
            if (flow.pullRequestTitle() != null) {
                fj.put("pr_title", flow.pullRequestTitle());
            }
            JSONArray lanes = new JSONArray();
            JSONObject all = new JSONObject();
            all.put("key", "all");
            all.put("name", "All");
            lanes.add(all);
            fj.put("lanes", lanes);
            fj.put("rows", rowsJson);
            JSONObject totalJson = new JSONObject();
            totalJson.put("all", total);
            fj.put("total", totalJson);
            fj.put("kpi", kpi);
            fj.put("chains", recent);
            if (features != null) {
                JSONObject fs = FeatureModel.compute(flow, runs, links, features, nowMs - FeatureModel.HISTORY, nowMs);
                if (fs != null) {
                    fj.put("features", fs);
                }
            }
            out.add(fj);
        }
        return out;
    }

    /** The configured pyramid: tiers of boxes, each with its step index (-1: none) and stage regex (null: the run). */
    private static JSONArray pyramidJson(Flow flow) {
        JSONArray tiers = new JSONArray();
        for (Flow.Tier t : flow.pyramid()) {
            JSONObject tj = new JSONObject();
            tj.put("title", t.title());
            tj.put("planned", t.planned());
            JSONArray boxes = new JSONArray();
            for (Flow.Box b : t.boxes()) {
                JSONObject bj = new JSONObject();
                bj.put("name", b.name());
                bj.put("step", b.step());
                java.util.regex.Pattern stages = b.stages();
                bj.put("stages", stages == null ? JSONNull.getInstance() : stages.pattern());
                bj.put("parallel", b.parallel());
                boxes.add(bj);
            }
            tj.put("boxes", boxes);
            tiers.add(tj);
        }
        return tiers;
    }

    private static JSONObject window(List<Chain> chains, int steps, long from, long to) {
        Acc acc = new Acc(steps);
        chains.stream().filter(c -> c.startMs() >= from && c.startMs() < to).forEach(acc::add);
        return acc.json(null);
    }

    /**
     * Adds to every run of the recent chains its stages in pipeline order ({@code name}, {@code status},
     * {@code start_ms}, {@code duration_ms}): what the History tab draws for a chain. A run without stage data
     * gets an empty list.
     */
    static void attachStages(@NonNull JSONArray flows, @NonNull List<StatsStore.StageRow> stages) {
        Map<String, JSONObject> hits = new HashMap<>();
        for (Object f : flows) {
            for (Object c : ((JSONObject) f).getJSONArray("chains")) {
                for (Object h : ((JSONObject) c).getJSONArray("hits")) {
                    JSONObject ho = (JSONObject) h;
                    hits.put(key(ho.getString("job"), ho.getInt("number")), ho);
                }
            }
        }
        Map<String, List<StatsStore.StageRow>> byRun = new HashMap<>();
        for (StatsStore.StageRow s : stages) {
            String k = key(s.job(), s.number());
            if (hits.containsKey(k)) {
                byRun.computeIfAbsent(k, x -> new ArrayList<>()).add(s);
            }
        }
        for (Map.Entry<String, JSONObject> e : hits.entrySet()) {
            List<StatsStore.StageRow> list = byRun.getOrDefault(e.getKey(), new ArrayList<>());
            list.sort(Comparator.comparingInt(StatsStore.StageRow::idx));
            JSONArray out = new JSONArray();
            for (StatsStore.StageRow s : list) {
                JSONObject so = new JSONObject();
                so.put("name", s.name());
                so.put("status", s.status());
                so.put("start_ms", s.startedMs());
                so.put("duration_ms", s.durationMs());
                out.add(so);
            }
            e.getValue().put("stages", out);
        }
    }

    /**
     * Adds to the runs of the recent chains what they produced ({@code produced}: {@code kind}, {@code name},
     * {@code url} when known, {@code stages} it was produced in, innermost first). A run that produced nothing
     * has no such field.
     */
    static void attachProduced(@NonNull JSONArray flows, @NonNull List<StatsStore.ProducedRow> produced) {
        if (produced.isEmpty()) {
            return;
        }
        Map<String, List<StatsStore.ProducedRow>> byRun = new HashMap<>();
        for (StatsStore.ProducedRow p : produced) {
            byRun.computeIfAbsent(key(p.job(), p.number()), x -> new ArrayList<>())
                    .add(p);
        }
        for (Object f : flows) {
            for (Object c : ((JSONObject) f).getJSONArray("chains")) {
                for (Object h : ((JSONObject) c).getJSONArray("hits")) {
                    JSONObject ho = (JSONObject) h;
                    List<StatsStore.ProducedRow> list = byRun.get(key(ho.getString("job"), ho.getInt("number")));
                    if (list == null) {
                        continue;
                    }
                    list.sort(Comparator.comparingInt(StatsStore.ProducedRow::idx));
                    JSONArray out = new JSONArray();
                    for (StatsStore.ProducedRow p : list) {
                        JSONObject po = new JSONObject();
                        po.put("kind", p.kind());
                        po.put("name", p.name());
                        if (p.url() != null) {
                            po.put("url", p.url());
                        }
                        JSONArray stages = new JSONArray();
                        stages.addAll(p.stages());
                        po.put("stages", stages);
                        out.add(po);
                    }
                    ho.put("produced", out);
                }
            }
        }
    }

    private static JSONObject chainJson(Flow flow, Chain ch) {
        JSONObject o = new JSONObject();
        o.put("row", ch.row());
        o.put("status", ch.status());
        o.put("failed_step", ch.failedStep());
        o.put("start_ms", ch.startMs());
        Long lead = ch.leadTo(flow.steps().size() - 1);
        o.put("lead_ms", lead == null ? JSONNull.getInstance() : (Object) lead);
        JSONArray hits = new JSONArray();
        for (Hit h : ch.hits()) {
            JSONObject ho = new JSONObject();
            ho.put("job", h.run().job());
            ho.put(
                    "branch",
                    h.run().branch() == null ? JSONNull.getInstance() : h.run().branch());
            ho.put("number", h.run().number());
            ho.put(
                    "revision",
                    h.run().revision() == null
                            ? JSONNull.getInstance()
                            : h.run().revision());
            ho.put("result", h.run().result());
            ho.put("passed", h.passed()); // by the flow's "passed" results: an unstable run may count
            ho.put("start_ms", h.run().startedMs());
            ho.put("duration_ms", h.run().durationMs());
            ho.put("wait_ms", h.waitMs());
            hits.add(ho);
        }
        o.put("hits", hits);
        return o;
    }
}
