package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.github.mrexz.cistability.alert.QueueLengthRule;
import io.github.mrexz.cistability.alert.QueueWaitRule;
import io.github.mrexz.cistability.config.QueueAlerts;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * The Queue tab of the dashboard: the build queue over the period (sampled every minute by
 * {@link AlertService.QueueWatch}) split into waiting for an agent and blocked by design; every item that left the
 * queue ({@link QueueTracker}): queued against started, the agent waits per label, the longest waits. In buckets
 * sized to the period, KPIs against the period before.
 */
final class QueueModel {

    static final long HOUR = 3600_000L;

    private QueueModel() {}

    /** Buckets for a span: hours up to a week, 3 hours up to a month, 12 hours up to ~3 months, then days. */
    static long bucketMs(long spanMs) {
        if (spanMs <= 8 * DashboardModel.DAY) {
            return HOUR;
        }
        if (spanMs <= 32 * DashboardModel.DAY) {
            return 3 * HOUR;
        }
        if (spanMs <= 100 * DashboardModel.DAY) {
            return 12 * HOUR;
        }
        return DashboardModel.DAY;
    }

    /** Rows of the longest waits table. */
    static final int LONGEST = 20;

    /** Tests: no job links. */
    @NonNull
    static JSONObject compute(
            @NonNull StatsStore store,
            @NonNull DashboardModel.Schedule schedule,
            long nowMs,
            @CheckForNull QueueAlerts cfg)
            throws SQLException {
        return compute(store, schedule, nowMs, cfg, job -> "");
    }

    /**
     * @param jobUrl the URL of a job the viewer may see (absolute or root-relative, ending with "/"), "" without
     *     one, null when the viewer may not see it: its items are left out of the longest waits
     */
    @NonNull
    static JSONObject compute(
            @NonNull StatsStore store,
            @NonNull DashboardModel.Schedule schedule,
            long nowMs,
            @CheckForNull QueueAlerts cfg,
            @NonNull Function<String, String> jobUrl)
            throws SQLException {
        DashboardModel.Window w = schedule.window(nowMs);
        // the "minutes over" KPIs use the alert thresholds, or the rules' defaults without queue alerts
        QueueLengthRule len = cfg != null ? cfg.getLength() : new QueueLengthRule();
        QueueWaitRule wait = cfg != null ? cfg.getWait() : new QueueWaitRule();
        int overLength = len.getWarning();
        long overWaitMs = wait.getWarningMinutes() * 60_000L;

        long bucket = bucketMs(w.to() - w.from());
        List<StatsStore.QueueBucket> cur = store.queueBuckets(w.from(), w.to(), bucket, overLength, overWaitMs);
        List<StatsStore.QueueBucket> prev =
                store.queueBuckets(w.prevFrom(), w.prevTo(), DashboardModel.DAY, overLength, overWaitMs);

        JSONObject o = new JSONObject();
        o.put("alerts", cfg != null);
        long first = store.firstQueueSample();
        o.put("first_ms", first == 0 ? JSONNull.getInstance() : (Object) first);
        o.put("bucket_ms", bucket);
        o.put("from", w.from());
        o.put("to", w.to());
        JSONArray points = new JSONArray();
        for (StatsStore.QueueBucket b : cur) {
            JSONObject p = new JSONObject();
            p.put("t", b.startMs());
            p.put("samples", b.samples());
            p.put("max", b.maxLength());
            p.put("avg", Math.round(b.avgLength() * 10) / 10.0);
            p.put("wait_max", b.maxWaitMs());
            p.put("agent_max", b.maxAgentLength());
            p.put("agent_avg", Math.round(b.avgAgentLength() * 10) / 10.0);
            p.put("agent_wait_max", b.maxAgentWaitMs());
            points.add(p);
        }
        o.put("points", points);
        JSONObject kpi = new JSONObject();
        JSONObject kc = totals(cur);
        JSONObject kp = totals(prev);
        kc.putAll(agentTotals(store.agentWaits(w.from(), w.to(), StatsStore.WAITED_MS)));
        kp.putAll(agentTotals(store.agentWaits(w.prevFrom(), w.prevTo(), StatsStore.WAITED_MS)));
        kpi.put("current", kc);
        kpi.put("previous", kp);
        o.put("kpi", kpi);

        long firstItem = store.firstQueueItem();
        o.put("items_first_ms", firstItem == 0 ? JSONNull.getInstance() : (Object) firstItem);
        o.put("waited_ms", StatsStore.WAITED_MS);
        JSONArray flow = new JSONArray();
        for (StatsStore.QueueFlow f : store.queueFlow(w.from(), w.to(), bucket)) {
            JSONObject x = new JSONObject();
            x.put("t", f.startMs());
            x.put("entered", f.entered());
            x.put("started", f.started());
            x.put("waited", f.waited());
            x.put("agent_wait_max", f.agentWaitMax());
            x.put("scans", f.scans());
            flow.add(x);
        }
        o.put("flow", flow);
        o.put(
                "labels",
                labels(
                        store.agentWaits(w.from(), w.to(), StatsStore.WAITED_MS),
                        store.queueItemsByLabel(w.from(), w.to())));
        o.put("wait_histogram", histogram(store.agentWaits(w.from(), w.to(), 0)));
        JSONArray longest = new JSONArray();
        for (StatsStore.QueueItemRow r : store.longestQueueItems(w.from(), w.to(), LONGEST * 3)) {
            String url = jobUrl.apply(r.job());
            if (url == null) {
                continue; // a job this viewer may not see
            }
            JSONObject x = new JSONObject();
            x.put("job", r.job());
            x.put("number", r.number() == null ? JSONNull.getInstance() : (Object) r.number());
            x.put(
                    "url",
                    url.isEmpty()
                            ? JSONNull.getInstance()
                            : (Object) (r.number() == null ? url : url + r.number() + "/"));
            x.put("kind", r.kind());
            x.put("label", r.label() == null ? JSONNull.getInstance() : (Object) r.label());
            x.put("entered_ms", r.enteredMs());
            x.put("agent_ms", r.agentMs());
            x.put("blocked_ms", r.blockedMs());
            x.put("started", r.started());
            x.put("why", r.why() == null ? JSONNull.getInstance() : (Object) r.why());
            longest.add(x);
            if (longest.size() >= LONGEST) {
                break;
            }
        }
        o.put("longest", longest);
        JSONObject t = new JSONObject();
        t.put("length", overLength);
        t.put("length_critical", cfg != null && len.isEnabled() && len.getCritical() > 0 ? len.getCritical() : 0);
        t.put("length_alert", cfg != null && len.isEnabled());
        t.put("wait_ms", overWaitMs);
        t.put(
                "wait_critical_ms",
                cfg != null && wait.isEnabled() && wait.getCriticalMinutes() > 0
                        ? wait.getCriticalMinutes() * 60_000L
                        : 0);
        t.put("wait_alert", cfg != null && wait.isEnabled());
        t.put("reasons", JSONArray.fromObject(cfg != null ? cfg.reasonSet() : java.util.Set.of("agent")));
        o.put("thresholds", t);
        return o;
    }

    /** Upper bounds (exclusive, minutes) of the wait histogram's classes; the last class is open. */
    static final int[] HISTOGRAM_MINUTES = {1, 2, 5, 15};

    /**
     * How long builds and node blocks waited for an agent, in classes: under 1m, 1–2m, 2–5m, 5–15m, 15m+ (5 and
     * 15 minutes are the queue wait alert's default levels). Each with its count.
     */
    @NonNull
    static JSONArray histogram(@NonNull List<StatsStore.AgentWait> waits) {
        return histogramOf(waits.stream().map(StatsStore.AgentWait::agentMs).toList());
    }

    /** The same classes over any waits (ms). */
    @NonNull
    static JSONArray histogramOf(@NonNull List<Long> waits) {
        int n = HISTOGRAM_MINUTES.length;
        int[] counts = new int[n + 1];
        for (long ms : waits) {
            int k = 0;
            while (k < n && ms >= HISTOGRAM_MINUTES[k] * 60_000L) {
                k++;
            }
            counts[k]++;
        }
        JSONArray out = new JSONArray();
        for (int k = 0; k <= n; k++) {
            JSONObject b = new JSONObject();
            b.put(
                    "label",
                    k == 0
                            ? "<" + HISTOGRAM_MINUTES[0] + "m"
                            : k == n
                                    ? HISTOGRAM_MINUTES[n - 1] + "m+"
                                    : HISTOGRAM_MINUTES[k - 1] + "–" + HISTOGRAM_MINUTES[k] + "m");
            b.put("from_ms", k == 0 ? 0 : HISTOGRAM_MINUTES[k - 1] * 60_000L);
            b.put("count", counts[k]);
            out.add(b);
        }
        return out;
    }

    /** Over the waits for an agent of at least {@link StatsStore#WAITED_MS}: how many, median, p90, longest, total. */
    @NonNull
    static JSONObject agentTotals(@NonNull List<StatsStore.AgentWait> waits) {
        List<Long> ms = new ArrayList<>();
        long sum = 0;
        for (StatsStore.AgentWait a : waits) {
            ms.add(a.agentMs());
            sum += a.agentMs();
        }
        ms.sort(Comparator.naturalOrder());
        boolean any = !ms.isEmpty();
        JSONObject o = new JSONObject();
        o.put("waited", ms.size());
        o.put("agent_median", any ? (Object) DashboardModel.median(ms) : JSONNull.getInstance());
        o.put("agent_p90", any ? (Object) DashboardModel.p90(ms) : JSONNull.getInstance());
        o.put("agent_max", any ? (Object) ms.get(ms.size() - 1) : JSONNull.getInstance());
        o.put("agent_total", sum);
        return o;
    }

    /**
     * Per label (most waiting first): items, those that waited for an agent, median / p90 / longest / total wait,
     * and the hour of the day (UTC) with the most waiting.
     */
    @NonNull
    static JSONArray labels(@NonNull List<StatsStore.AgentWait> waits, @NonNull Map<String, int[]> items) {
        Map<String, List<StatsStore.AgentWait>> by = new LinkedHashMap<>();
        for (StatsStore.AgentWait a : waits) {
            by.computeIfAbsent(a.label(), k -> new ArrayList<>()).add(a);
        }
        List<JSONObject> rows = new ArrayList<>();
        Map<String, int[]> all = new LinkedHashMap<>(items);
        by.keySet().forEach(k -> all.putIfAbsent(k, new int[3]));
        for (Map.Entry<String, int[]> e : all.entrySet()) {
            List<StatsStore.AgentWait> lw = by.getOrDefault(e.getKey(), List.of());
            List<Long> ms = new ArrayList<>();
            long sum = 0;
            long[] hours = new long[24];
            for (StatsStore.AgentWait a : lw) {
                ms.add(a.agentMs());
                sum += a.agentMs();
                hours[(int) ((a.leftMs() / HOUR) % 24)] += a.agentMs();
            }
            ms.sort(Comparator.naturalOrder());
            int busiest = -1;
            for (int h = 0; h < 24; h++) {
                if (hours[h] > 0 && (busiest < 0 || hours[h] > hours[busiest])) {
                    busiest = h;
                }
            }
            JSONObject r = new JSONObject();
            r.put("label", e.getKey());
            r.put("items", e.getValue()[0]);
            r.put("blocked", e.getValue()[2]);
            r.put("waited", ms.size());
            boolean any = !ms.isEmpty();
            r.put("median", any ? (Object) DashboardModel.median(ms) : JSONNull.getInstance());
            r.put("p90", any ? (Object) DashboardModel.p90(ms) : JSONNull.getInstance());
            r.put("max", any ? (Object) ms.get(ms.size() - 1) : JSONNull.getInstance());
            r.put("total", sum);
            r.put("busiest_hour", busiest < 0 ? JSONNull.getInstance() : (Object) busiest);
            rows.add(r);
        }
        rows.sort(Comparator.comparingLong((JSONObject r) -> r.getLong("total"))
                .reversed()
                .thenComparing(r -> -r.getInt("items")));
        JSONArray out = new JSONArray();
        out.addAll(rows);
        return out;
    }

    /** Over a list of buckets: peak, average, longest wait, minutes over the thresholds; nulls without samples. */
    @NonNull
    static JSONObject totals(@NonNull List<StatsStore.QueueBucket> buckets) {
        int samples = 0;
        int peak = 0;
        int agentPeak = 0;
        double sum = 0;
        long waitMax = 0;
        int overLength = 0;
        int overWait = 0;
        for (StatsStore.QueueBucket b : buckets) {
            samples += b.samples();
            peak = Math.max(peak, b.maxLength());
            agentPeak = Math.max(agentPeak, b.maxAgentLength());
            sum += b.avgLength() * b.samples();
            waitMax = Math.max(waitMax, b.maxWaitMs());
            overLength += b.overLength();
            overWait += b.overWait();
        }
        JSONObject o = new JSONObject();
        o.put("samples", samples);
        boolean any = samples > 0;
        o.put("peak", any ? (Object) peak : JSONNull.getInstance());
        o.put("agent_peak", any ? (Object) agentPeak : JSONNull.getInstance());
        o.put("avg", any ? (Object) (Math.round(sum / samples * 10) / 10.0) : JSONNull.getInstance());
        o.put("wait_max", any ? (Object) waitMax : JSONNull.getInstance());
        // a sample is a minute
        o.put("over_length_ms", any ? (Object) (overLength * 60_000L) : JSONNull.getInstance());
        o.put("over_wait_ms", any ? (Object) (overWait * 60_000L) : JSONNull.getInstance());
        return o;
    }
}
