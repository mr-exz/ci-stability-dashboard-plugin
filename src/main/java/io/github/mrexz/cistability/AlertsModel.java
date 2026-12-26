package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.sql.SQLException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * The Alerts tab's history: the notifications of the period (newest first), and per alert — active or in that
 * history — what it measured over time with its thresholds, for a chart. At least the last 7 days of a measure are
 * shown, so a short period still has a line.
 */
final class AlertsModel {

    static final int MAX_EVENTS = 200;

    private AlertsModel() {}

    /**
     * @param activeKeys the keys of the active alerts the viewer may see
     * @param visible whether the viewer may see a project ("" — the build queue — is for everyone)
     */
    @NonNull
    static JSONObject compute(
            @NonNull StatsStore store,
            @NonNull Collection<String> activeKeys,
            @NonNull DashboardModel.Schedule schedule,
            long nowMs,
            @NonNull Predicate<String> visible)
            throws SQLException {
        DashboardModel.Window w = schedule.window(nowMs);
        JSONArray history = new JSONArray();
        Set<String> keys = new LinkedHashSet<>(activeKeys);
        for (StatsStore.AlertEvent e : store.alertEvents(w.from(), w.to(), MAX_EVENTS)) {
            if (!e.project().isEmpty() && !visible.test(e.project())) {
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("at_ms", e.atMs());
            o.put("key", e.key());
            o.put("kind", e.kind());
            o.put("previous", e.previous());
            o.put("rule", AlertEngine.ruleTitle(e.rule()));
            o.put("project", e.project());
            o.put("subject", e.subject());
            o.put("value", e.value());
            o.put("detail", e.detail());
            history.add(o);
            keys.add(e.key());
        }
        long from = Math.min(w.from(), nowMs - 7 * DashboardModel.DAY);
        Map<String, JSONObject> series = new LinkedHashMap<>();
        List<StatsStore.AlertSample> samples = store.alertSamples(keys, from, nowMs + 1);
        for (StatsStore.AlertSample a : samples) {
            JSONObject s = series.computeIfAbsent(a.key(), k -> {
                JSONObject o = new JSONObject();
                o.put("unit", a.unit());
                o.put("below", a.below());
                o.put("points", new JSONArray());
                return o;
            });
            JSONArray p = new JSONArray();
            p.add(a.atMs());
            p.add(round(a.value()));
            p.add(round(a.warning()));
            p.add(Double.isNaN(a.critical()) ? JSONNull.getInstance() : (Object) round(a.critical()));
            p.add(a.level());
            s.getJSONArray("points").add(p);
        }
        JSONObject o = new JSONObject();
        o.put("history", history);
        o.put("from", from);
        o.put("to", nowMs);
        JSONObject sj = new JSONObject();
        sj.putAll(series);
        o.put("series", sj);
        return o;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
