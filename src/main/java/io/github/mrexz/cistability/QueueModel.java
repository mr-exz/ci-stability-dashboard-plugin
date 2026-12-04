package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import io.github.mrexz.cistability.alert.QueueLengthRule;
import io.github.mrexz.cistability.alert.QueueWaitRule;
import io.github.mrexz.cistability.config.QueueAlerts;
import java.sql.SQLException;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * The Queue tab of the dashboard: the build queue over the period (sampled every minute by
 * {@link AlertService.QueueWatch}), in buckets sized to the period, and KPIs against the period before.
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

    @NonNull
    static JSONObject compute(
            @NonNull StatsStore store,
            @NonNull DashboardModel.Schedule schedule,
            long nowMs,
            @CheckForNull QueueAlerts cfg)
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
            points.add(p);
        }
        o.put("points", points);
        JSONObject kpi = new JSONObject();
        kpi.put("current", totals(cur));
        kpi.put("previous", totals(prev));
        o.put("kpi", kpi);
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
        o.put("thresholds", t);
        return o;
    }

    /** Over a list of buckets: peak, average, longest wait, minutes over the thresholds; nulls without samples. */
    @NonNull
    static JSONObject totals(@NonNull List<StatsStore.QueueBucket> buckets) {
        int samples = 0;
        int peak = 0;
        double sum = 0;
        long waitMax = 0;
        int overLength = 0;
        int overWait = 0;
        for (StatsStore.QueueBucket b : buckets) {
            samples += b.samples();
            peak = Math.max(peak, b.maxLength());
            sum += b.avgLength() * b.samples();
            waitMax = Math.max(waitMax, b.maxWaitMs());
            overLength += b.overLength();
            overWait += b.overWait();
        }
        JSONObject o = new JSONObject();
        o.put("samples", samples);
        boolean any = samples > 0;
        o.put("peak", any ? (Object) peak : JSONNull.getInstance());
        o.put("avg", any ? (Object) (Math.round(sum / samples * 10) / 10.0) : JSONNull.getInstance());
        o.put("wait_max", any ? (Object) waitMax : JSONNull.getInstance());
        // a sample is a minute
        o.put("over_length_ms", any ? (Object) (overLength * 60_000L) : JSONNull.getInstance());
        o.put("over_wait_ms", any ? (Object) (overWait * 60_000L) : JSONNull.getInstance());
        return o;
    }
}
