package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * The pull requests a chain went through after its first step: a delivery that opens a pull request in another
 * repository (the image's, a deployment's) and merges it. Found from what is stored, nothing is configured:
 *
 * <ol>
 *   <li>a later step's run built the commit a pull request was merged with;
 *   <li>a pull request build is linked with a run of the chain: directly, or a run that links to the chain's run
 *       also links to it (a test run started by the step, with the pull request's build as a parameter).
 * </ol>
 *
 * <p>A pull request of the first step's own project is not one of them: that is the chain's feature.
 */
final class ChainPulls {

    /** How many builds of a pull request are listed (the newest). */
    static final int MAX_RUNS = 5;

    private ChainPulls() {}

    private record Found(@NonNull String project, int id, int step) {}

    private static String key(String job, int number) {
        return job + "\n" + number;
    }

    private static String prKey(String project, int id) {
        return project + "\n" + id;
    }

    /** Adds {@code pulls} to every chain of the flows that has such pull requests. */
    static void attach(
            @NonNull JSONArray flowsJson,
            @NonNull List<StatsStore.RunRow> runs,
            @NonNull List<StatsStore.LinkRow> links,
            @NonNull List<StatsStore.PullRequestRow> pulls) {
        Map<String, StatsStore.RunRow> byKey = new HashMap<>();
        Map<String, List<StatsStore.RunRow>> prRuns = new HashMap<>();
        for (StatsStore.RunRow r : runs) {
            byKey.put(key(r.job(), r.number()), r);
            Integer id = FeatureModel.pullRequestId(r);
            if (id != null) {
                prRuns.computeIfAbsent(prKey(r.project(), id), k -> new ArrayList<>())
                        .add(r);
            }
        }
        if (prRuns.isEmpty() && pulls.isEmpty()) {
            return;
        }
        Map<String, List<StatsStore.LinkRow>> out = new HashMap<>();
        Map<String, List<StatsStore.LinkRow>> in = new HashMap<>();
        for (StatsStore.LinkRow l : links) {
            out.computeIfAbsent(key(l.job(), l.number()), k -> new ArrayList<>())
                    .add(l);
            in.computeIfAbsent(key(l.toJob(), l.toNumber()), k -> new ArrayList<>())
                    .add(l);
        }
        Map<String, StatsStore.PullRequestRow> pullOf = new HashMap<>();
        Map<String, StatsStore.PullRequestRow> merged = new HashMap<>();
        for (StatsStore.PullRequestRow p : pulls) {
            pullOf.put(prKey(p.project(), p.id()), p);
            String sha = p.mergeSha();
            if (sha != null && !sha.isBlank()) {
                merged.put(p.project() + "\n" + sha.toLowerCase(Locale.ROOT), p);
            }
        }
        for (Object fo : flowsJson) {
            JSONArray chains = ((JSONObject) fo).optJSONArray("chains");
            if (chains == null) {
                continue;
            }
            for (Object co : chains) {
                JSONObject cj = (JSONObject) co;
                JSONArray found = of(cj, byKey, out, in, merged, pullOf, prRuns);
                if (!found.isEmpty()) {
                    cj.put("pulls", found);
                }
            }
        }
    }

    private static JSONArray of(
            JSONObject cj,
            Map<String, StatsStore.RunRow> byKey,
            Map<String, List<StatsStore.LinkRow>> out,
            Map<String, List<StatsStore.LinkRow>> in,
            Map<String, StatsStore.PullRequestRow> merged,
            Map<String, StatsStore.PullRequestRow> pullOf,
            Map<String, List<StatsStore.RunRow>> prRuns) {
        JSONArray hits = cj.getJSONArray("hits");
        if (hits.isEmpty()) {
            return new JSONArray();
        }
        JSONObject first = hits.getJSONObject(0);
        StatsStore.RunRow firstRun = byKey.get(key(first.getString("job"), first.getInt("number")));
        String own = firstRun == null ? null : firstRun.project();
        Map<String, Found> found = new LinkedHashMap<>();
        for (int i = 0; i < hits.size(); i++) {
            JSONObject h = hits.getJSONObject(i);
            String k = key(h.getString("job"), h.getInt("number"));
            StatsStore.RunRow run = byKey.get(k);
            String revision = run == null ? null : run.revision();
            if (i > 0 && revision != null) {
                StatsStore.PullRequestRow p = merged.get(run.project() + "\n" + revision.toLowerCase(Locale.ROOT));
                if (p != null) {
                    add(found, p.project(), p.id(), i, own);
                }
            }
            if (i > 0) { // the first step's run is where the chain starts: what links to it is not after it
                linked(found, k, i, own, byKey, out, in);
            }
        }
        JSONObject live = cj.optJSONObject("live");
        if (live != null && !live.isNullObject() && live.optInt("number", 0) > 0) {
            linked(found, key(live.getString("job"), live.getInt("number")), hits.size(), own, byKey, out, in);
        }
        JSONArray arr = new JSONArray();
        for (Found f : found.values()) {
            arr.add(json(f, pullOf.get(prKey(f.project(), f.id())), prRuns.get(prKey(f.project(), f.id()))));
        }
        return arr;
    }

    /** The pull request builds linked with a run: by it, to it, or by a run that links to it. */
    private static void linked(
            Map<String, Found> found,
            String k,
            int step,
            @CheckForNull String own,
            Map<String, StatsStore.RunRow> byKey,
            Map<String, List<StatsStore.LinkRow>> out,
            Map<String, List<StatsStore.LinkRow>> in) {
        for (StatsStore.LinkRow l : out.getOrDefault(k, List.of())) {
            add(found, byKey.get(key(l.toJob(), l.toNumber())), step, own);
        }
        for (StatsStore.LinkRow l : in.getOrDefault(k, List.of())) {
            String from = key(l.job(), l.number());
            add(found, byKey.get(from), step, own);
            for (StatsStore.LinkRow l2 : out.getOrDefault(from, List.of())) {
                add(found, byKey.get(key(l2.toJob(), l2.toNumber())), step, own);
            }
        }
    }

    private static void add(
            Map<String, Found> found, @CheckForNull StatsStore.RunRow run, int step, @CheckForNull String own) {
        Integer id = run == null ? null : FeatureModel.pullRequestId(run);
        if (id != null) {
            add(found, run.project(), id, step, own);
        }
    }

    private static void add(Map<String, Found> found, String project, int id, int step, @CheckForNull String own) {
        if (!project.equals(own)) {
            found.putIfAbsent(prKey(project, id), new Found(project, id, step));
        }
    }

    private static Object nul(@CheckForNull Object v) {
        return v == null ? JSONNull.getInstance() : v;
    }

    private static JSONObject json(
            Found f, @CheckForNull StatsStore.PullRequestRow p, @CheckForNull List<StatsStore.RunRow> builds) {
        JSONObject o = new JSONObject();
        o.put("project", f.project());
        o.put("id", f.id());
        o.put("step", f.step());
        o.put("title", nul(p == null ? null : p.title()));
        o.put("url", nul(p == null ? null : p.url()));
        o.put("state", nul(p == null ? null : p.state()));
        o.put("from", nul(p == null ? null : p.fromBranch()));
        o.put("to", nul(p == null ? null : p.toBranch()));
        o.put("created_ms", nul(p == null ? null : p.createdMs()));
        o.put("closed_ms", nul(p == null ? null : p.closedMs()));
        JSONArray runs = new JSONArray();
        if (builds != null) {
            List<StatsStore.RunRow> sorted = new ArrayList<>(builds);
            sorted.sort(Comparator.comparingLong(StatsStore.RunRow::startedMs));
            for (StatsStore.RunRow r : sorted.subList(Math.max(0, sorted.size() - MAX_RUNS), sorted.size())) {
                JSONObject ro = new JSONObject();
                ro.put("job", r.job());
                ro.put("number", r.number());
                ro.put("result", r.result());
                ro.put("start_ms", r.startedMs());
                runs.add(ro);
            }
        }
        o.put("runs", runs);
        return o;
    }
}
