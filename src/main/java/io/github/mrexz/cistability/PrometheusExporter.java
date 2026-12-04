package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * {@code /ci-stability/metrics}: what the plugin collects, in the Prometheus text format (0.0.4).
 *
 * <p>Counters cover every stored run; gauges are over the last 7 days (as the dashboard's KPI tiles), so a
 * Prometheus can graph and alert on them without recomputing:
 *
 * <pre>
 * ci_stability_runs_total{view,row,lane,result}                 counter, every stored run
 * ci_stability_success_ratio{view,row,lane}                     7 days: SUCCESS / (SUCCESS+UNSTABLE+FAILURE)
 * ci_stability_duration_seconds{view,row,lane,quantile}         7 days, successful runs, 0.5 / 0.9
 * ci_stability_flaky_revisions{view,row,lane}                   7 days
 * ci_stability_last_run_success{view,row,lane}                  1 if the newest run passed
 * ci_stability_last_run_timestamp_seconds{view,row,lane}
 * ci_stability_stage_duration_seconds{view,row,lane,stage,quantile}   7 days, successful stage executions
 * ci_stability_stage_failures{view,row,lane,stage}              7 days
 * ci_stability_alert{view,row,lane,rule,level}                  1 per active alert
 * ci_stability_flow_lead_time_seconds{flow,row,step,quantile}   7 days, chain start to the step's successful end
 * ci_stability_flow_chains{flow,row,status}                     7 days, by status
 * ci_stability_stored_runs
 * </pre>
 */
final class PrometheusExporter {

    static final String CONTENT_TYPE = "text/plain; version=0.0.4; charset=utf-8";

    private PrometheusExporter() {}

    /** Metric family: help, type, samples (label string -> value), samples sorted for a stable output. */
    private static final class Family {
        final String help;
        final String type;
        final Map<String, Double> samples = new TreeMap<>();

        Family(String help, String type) {
            this.help = help;
            this.type = type;
        }
    }

    private static final class Out {
        final Map<String, Family> families = new LinkedHashMap<>();

        void family(String name, String help, String type) {
            families.put(name, new Family(help, type));
        }

        void add(String name, double value, String... labels) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i + 1 < labels.length; i += 2) {
                sb.append(sb.length() == 0 ? "{" : ",")
                        .append(labels[i])
                        .append("=\"")
                        .append(escape(labels[i + 1]))
                        .append('"');
            }
            if (sb.length() > 0) {
                sb.append('}');
            }
            families.get(name).samples.merge(sb.toString(), value, Double::sum);
        }

        String render() {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Family> e : families.entrySet()) {
                Family f = e.getValue();
                sb.append("# HELP ")
                        .append(e.getKey())
                        .append(' ')
                        .append(f.help)
                        .append('\n');
                sb.append("# TYPE ")
                        .append(e.getKey())
                        .append(' ')
                        .append(f.type)
                        .append('\n');
                for (Map.Entry<String, Double> s : f.samples.entrySet()) {
                    sb.append(e.getKey())
                            .append(s.getKey())
                            .append(' ')
                            .append(number(s.getValue()))
                            .append('\n');
                }
            }
            return sb.toString();
        }
    }

    static String escape(String v) {
        return v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    static String number(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return Long.toString((long) v);
        }
        return String.format(Locale.ROOT, "%.6g", v);
    }

    @NonNull
    static String render(
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.StageRow> stages,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull Iterable<StatsStore.AlertState> alerts,
            @NonNull List<Section> sections,
            @NonNull List<Flow> flows,
            long nowMs) {
        Out o = new Out();
        o.family("ci_stability_runs_total", "Stored runs of the tracked jobs, by result.", "counter");
        o.family("ci_stability_success_ratio", "Success ratio over the last 7 days.", "gauge");
        o.family("ci_stability_duration_seconds", "Duration of the successful runs of the last 7 days.", "gauge");
        o.family("ci_stability_flaky_revisions", "Revisions that failed and passed on a rerun, last 7 days.", "gauge");
        o.family("ci_stability_last_run_success", "1 if the newest run of the lane passed, else 0.", "gauge");
        o.family("ci_stability_last_run_timestamp_seconds", "Start of the newest run of the lane.", "gauge");
        o.family(
                "ci_stability_stage_duration_seconds",
                "Duration of the successful executions of a stage, last 7 days.",
                "gauge");
        o.family("ci_stability_stage_failures", "Failed or unstable executions of a stage, last 7 days.", "gauge");
        o.family("ci_stability_alert", "Active alerts (1 each).", "gauge");
        o.family(
                "ci_stability_flow_lead_time_seconds",
                "Delivery flow lead time from the chain start to the step's successful end, last 7 days.",
                "gauge");
        o.family("ci_stability_flow_chains", "Delivery flow chains started in the last 7 days, by status.", "gauge");
        o.family("ci_stability_stored_runs", "Runs in the store (visible to the scraping user).", "gauge");

        long from = nowMs - AlertEngine.WINDOW;
        Map<String, List<StatsStore.StageRow>> stagesByRun = new HashMap<>();
        for (StatsStore.StageRow s : stages) {
            stagesByRun
                    .computeIfAbsent(s.job() + "#" + s.number(), k -> new ArrayList<>())
                    .add(s);
        }

        // view / row / lane
        Map<List<String>, List<StatsStore.RunRow>> byLane = new TreeMap<>(Comparator.comparing(Object::toString));
        for (StatsStore.RunRow r : runs) {
            Section.Match m = Section.match(sections, r.project(), r.branch(), r.pr());
            if (m != null) {
                byLane.computeIfAbsent(
                                List.of(m.section().id(), m.row(), m.lane().key()), k -> new ArrayList<>())
                        .add(r);
            }
        }
        for (Map.Entry<List<String>, List<StatsStore.RunRow>> e : byLane.entrySet()) {
            String view = e.getKey().get(0);
            String row = e.getKey().get(1);
            String lane = e.getKey().get(2);
            List<StatsStore.RunRow> lr = e.getValue();
            for (StatsStore.RunRow r : lr) {
                o.add("ci_stability_runs_total", 1, "view", view, "row", row, "lane", lane, "result", r.result());
            }
            DashboardModel.Acc acc = DashboardModel.window(lr, from, nowMs + 1);
            int decided = acc.ok + acc.failed + acc.unstable;
            if (decided > 0) {
                o.add("ci_stability_success_ratio", (double) acc.ok / decided, "view", view, "row", row, "lane", lane);
            }
            quantiles(o, "ci_stability_duration_seconds", acc.durations, "view", view, "row", row, "lane", lane);
            if (acc.revisions) {
                o.add("ci_stability_flaky_revisions", acc.flaky, "view", view, "row", row, "lane", lane);
            }
            StatsStore.RunRow newest = lr.stream()
                    .max(Comparator.comparingLong(StatsStore.RunRow::startedMs))
                    .orElseThrow();
            o.add(
                    "ci_stability_last_run_success",
                    "SUCCESS".equals(newest.result()) ? 1 : 0,
                    "view",
                    view,
                    "row",
                    row,
                    "lane",
                    lane);
            o.add(
                    "ci_stability_last_run_timestamp_seconds",
                    newest.startedMs() / 1000.0,
                    "view",
                    view,
                    "row",
                    row,
                    "lane",
                    lane);

            Map<String, List<Long>> stageOk = new TreeMap<>();
            Map<String, Integer> stageFail = new TreeMap<>();
            for (StatsStore.RunRow r : lr) {
                if (r.startedMs() < from) {
                    continue;
                }
                for (StatsStore.StageRow s : stagesByRun.getOrDefault(r.job() + "#" + r.number(), List.of())) {
                    if ("SUCCESS".equals(s.status())) {
                        stageOk.computeIfAbsent(s.name(), k -> new ArrayList<>())
                                .add(s.durationMs());
                    } else if ("FAILED".equals(s.status()) || "UNSTABLE".equals(s.status())) {
                        stageFail.merge(s.name(), 1, Integer::sum);
                    }
                    stageFail.putIfAbsent(s.name(), 0);
                }
            }
            for (Map.Entry<String, List<Long>> s : stageOk.entrySet()) {
                quantiles(
                        o,
                        "ci_stability_stage_duration_seconds",
                        s.getValue(),
                        "view",
                        view,
                        "row",
                        row,
                        "lane",
                        lane,
                        "stage",
                        s.getKey());
            }
            for (Map.Entry<String, Integer> s : stageFail.entrySet()) {
                o.add(
                        "ci_stability_stage_failures",
                        s.getValue(),
                        "view",
                        view,
                        "row",
                        row,
                        "lane",
                        lane,
                        "stage",
                        s.getKey());
            }
        }

        for (StatsStore.AlertState a : alerts) {
            String flowId = AlertEngine.flowId(a.key());
            Section view = flowId != null || a.project().isEmpty() ? null : Section.of(sections, a.project());
            o.add(
                    "ci_stability_alert",
                    1,
                    "view",
                    flowId != null ? flowId : view == null ? a.view() : view.id(),
                    "row",
                    a.row(),
                    "lane",
                    a.lane(),
                    "rule",
                    a.rule(),
                    "level",
                    a.level());
        }

        for (Flow flow : flows) {
            Map<String, Map<Integer, List<Long>>> leads = new TreeMap<>();
            for (FlowModel.Chain c : FlowModel.chains(flow, runs, links, from, nowMs)) {
                o.add("ci_stability_flow_chains", 1, "flow", flow.id(), "row", c.row(), "status", c.status());
                for (int k = 1; k < flow.steps().size(); k++) {
                    Long l = c.leadTo(k);
                    if (l != null) {
                        leads.computeIfAbsent(c.row(), x -> new TreeMap<>())
                                .computeIfAbsent(k, x -> new ArrayList<>())
                                .add(l);
                    }
                }
            }
            for (Map.Entry<String, Map<Integer, List<Long>>> e : leads.entrySet()) {
                for (Map.Entry<Integer, List<Long>> s : e.getValue().entrySet()) {
                    quantiles(
                            o,
                            "ci_stability_flow_lead_time_seconds",
                            s.getValue(),
                            "flow",
                            flow.id(),
                            "row",
                            e.getKey(),
                            "step",
                            flow.steps().get(s.getKey()).name());
                }
            }
        }

        o.add("ci_stability_stored_runs", runs.size());
        return o.render();
    }

    private static void quantiles(Out o, String name, List<Long> durationsMs, String... labels) {
        if (durationsMs.isEmpty()) {
            return;
        }
        List<Long> s = new ArrayList<>(durationsMs);
        s.sort(Comparator.naturalOrder());
        String[] l5 = with(labels, "quantile", "0.5");
        String[] l9 = with(labels, "quantile", "0.9");
        o.add(name, DashboardModel.median(s) / 1000.0, l5);
        o.add(name, DashboardModel.p90(s) / 1000.0, l9);
    }

    private static String[] with(String[] labels, String k, String v) {
        String[] out = java.util.Arrays.copyOf(labels, labels.length + 2);
        out[labels.length] = k;
        out[labels.length + 1] = v;
        return out;
    }
}
