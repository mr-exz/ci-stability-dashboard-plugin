package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FeatureModelTest {

    private static final long NOW = Instant.parse("2026-11-29T12:00:00Z").toEpochMilli();
    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;

    private static final Flow FLOW = new Flow(
            "component-to-image",
            "Component to image",
            List.of(
                    new Flow.Step("Merged & built", Pattern.compile("components/(?<name>.+)-build"), null, Set.of()),
                    new Flow.Step("Verified", Pattern.compile("promote-component"), null, Set.of("upstream"))));

    private final List<StatsStore.RunRow> runs = new ArrayList<>();
    private final List<StatsStore.LinkRow> links = new ArrayList<>();
    private final List<StatsStore.CommitRow> commits = new ArrayList<>();
    private final List<StatsStore.PullRequestRow> prs = new ArrayList<>();
    private final Map<String, StatsStore.IssueRow> issues = new HashMap<>();

    private StatsStore.RunRow master(int n, String revision, long startH, long durMin, String result) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "components/billing-build/master",
                n,
                "components/billing-build",
                "master",
                false,
                revision,
                NOW - startH * HOUR,
                durMin * MIN,
                result);
        runs.add(r);
        return r;
    }

    private StatsStore.RunRow verify(int n, StatsStore.RunRow upstream, long startH, long durMin, String result) {
        StatsStore.RunRow r = new StatsStore.RunRow(
                "promote-component",
                n,
                "promote-component",
                null,
                false,
                null,
                NOW - startH * HOUR,
                durMin * MIN,
                result);
        runs.add(r);
        links.add(new StatsStore.LinkRow(r.job(), r.number(), upstream.job(), upstream.number(), "upstream"));
        return r;
    }

    private StatsStore.PullRequestRow pr(
            int id, String state, long firstCommitH, long createdH, Long mergedH, String mergeSha, String... keys) {
        StatsStore.PullRequestRow p = new StatsStore.PullRequestRow(
                "components/billing-build",
                id,
                "Change " + id,
                "Jane",
                "feature/x-" + id,
                "master",
                state,
                NOW - createdH * HOUR,
                NOW - (mergedH != null ? mergedH : createdH) * HOUR,
                mergedH == null ? null : NOW - mergedH * HOUR,
                mergeSha,
                NOW - firstCommitH * HOUR,
                3,
                "https://bb/pr/" + id,
                List.of(keys));
        prs.add(p);
        return p;
    }

    private void issue(String key, long createdH) {
        issues.put(key, new StatsStore.IssueRow(key, "Task " + key, "Story", "Done", NOW - createdH * HOUR, null, NOW));
    }

    private List<FeatureModel.Feature> features() {
        return FeatureModel.features(FLOW, runs, links, new FeatureModel.Data(prs, issues, commits, true), 0, NOW);
    }

    @Test
    void mergedPullRequestFollowedToTheLastStep() {
        issue("PROJ-1", 100); // task created 100 h ago
        pr(1, "MERGED", 50, 40, 10L, "sha1", "PROJ-1"); // first commit -50 h, opened -40 h, merged -10 h
        StatsStore.RunRow m = master(7, "sha1", 9, 30, "SUCCESS"); // starts -9 h, 30 min
        verify(3, m, 8, 60, "SUCCESS"); // starts -8 h, 60 min: ends -7 h

        FeatureModel.Feature f = features().get(0);
        assertEquals("delivered", f.status());
        assertEquals("billing", f.row());
        List<FeatureModel.Phase> p = f.phases();
        assertEquals(50 * HOUR, p.get(0).ms(), "backlog: task -> first commit");
        assertEquals(10 * HOUR, p.get(1).ms(), "coding: first commit -> opened");
        assertEquals(30 * HOUR, p.get(2).ms(), "review: opened -> merged");
        assertEquals(HOUR + 30 * MIN, p.get(3).ms(), "merged -> master build end");
        assertEquals(30 * MIN + 60 * MIN, p.get(4).ms(), "verify: wait + run");
        assertEquals(43 * HOUR, f.leadMs(), "first commit (-50 h) -> verified (-7 h)");
        assertEquals(93 * HOUR, f.taskLeadMs(), "task created (-100 h) -> verified");
        assertEquals(30 * HOUR, f.reviewMs());
        assertEquals(40 * HOUR, f.branchLifeMs());
    }

    @Test
    void mergeCommitFoundInABatchedBuildsChangelog() {
        pr(2, "MERGED", 30, 20, 5L, "sha2");
        master(8, "sha-later", 4, 20, "SUCCESS"); // built a later head, sha2 only in its changelog
        commits.add(new StatsStore.CommitRow("components/billing-build/master", 8, "sha2"));
        commits.add(new StatsStore.CommitRow("components/billing-build/master", 8, "sha-later"));

        FeatureModel.Feature f = features().get(0);
        assertNotNull(f.chain());
        assertEquals(8, f.chain().hits().get(0).run().number());
        assertEquals("waiting", f.status(), "no verify run yet");
        assertTrue(f.phases().get(4).running());
        assertNull(f.leadMs());
    }

    @Test
    void openAndUnbuiltPullRequests() {
        pr(3, "OPEN", 10, 6, null, null, "UTF-8"); // a key Jira did not know
        issues.put("UTF-8", new StatsStore.IssueRow("UTF-8", null, null, null, 0, null, NOW));
        pr(4, "MERGED", 5, 4, 1L, "nobody-built-me");
        pr(5, "DECLINED", 5, 4, 1L, null);

        List<FeatureModel.Feature> fs = features();
        assertEquals(2, fs.size(), "declined ones are no features");
        FeatureModel.Feature merged = fs.get(0); // merged -1 h: the newest activity
        assertEquals("merged", merged.status());
        assertEquals(HOUR, merged.phases().get(3).ms());
        assertTrue(merged.phases().get(3).running());
        FeatureModel.Feature open = fs.get(1);
        assertEquals("in_review", open.status());
        assertEquals(6 * HOUR, open.phases().get(2).ms());
        assertTrue(open.phases().get(2).running());
        assertNull(open.phases().get(0), "no task known");
        assertTrue(open.issues().isEmpty(), "a key Jira does not know is dropped");
    }

    @Test
    void featuresJsonHasWhatThePageComputesPeriodsFrom() {
        pr(1, "MERGED", 50, 40, 10L, "sha1");
        StatsStore.RunRow m = master(7, "sha1", 9, 30, "SUCCESS");
        verify(3, m, 8, 60, "SUCCESS");
        pr(9, "OPEN", 3, 2, null, null);

        JSONObject o =
                FeatureModel.compute(FLOW, runs, links, new FeatureModel.Data(prs, issues, commits, false), 0, NOW);
        assertNotNull(o);
        assertEquals(List.of("Backlog", "Coding", "Review", "Merged & built", "Verified"), o.getJSONArray("phases"));
        assertEquals(2, o.getJSONArray("items").size());
        JSONObject open = o.getJSONArray("items").getJSONObject(0); // newest activity first
        assertEquals("in_review", open.getString("status"));
        JSONObject merged = o.getJSONArray("items").getJSONObject(1);
        assertEquals("delivered", merged.getString("status"));
        assertEquals(43 * HOUR, merged.getLong("lead_ms"));
        assertEquals(NOW - 10 * HOUR, merged.getJSONObject("pr").getLong("closed_ms"));
        assertEquals(NOW - 50 * HOUR, merged.getJSONObject("pr").getLong("first_commit_ms"));
        assertEquals(30 * HOUR, merged.getJSONArray("phases").getJSONObject(2).getLong("ms"), "review");
        assertNull(FeatureModel.compute(
                FLOW, runs, links, new FeatureModel.Data(List.of(), issues, commits, false), 0, NOW));
    }

    @Test
    void pullRequestValidationBuilds() {
        pr(1, "MERGED", 50, 40, 10L, "sha1"); // opened 40 h ago
        master(7, "sha1", 9, 30, "SUCCESS");
        prBuild(1, 1, 39, 20, "FAILURE");
        prBuild(1, 2, 38, 30, "ABORTED");
        prBuild(1, 3, 36, 60, "SUCCESS"); // ends 35 h ago: 5 h after the opening
        prBuild(2, 1, 30, 10, "SUCCESS"); // another pull request

        JSONObject o =
                FeatureModel.compute(FLOW, runs, links, new FeatureModel.Data(prs, issues, commits, false), 0, NOW);
        JSONObject v = o.getJSONArray("items").getJSONObject(0).getJSONObject("validation");
        assertEquals(3, v.getInt("builds"));
        assertEquals(1, v.getInt("failed"), "an aborted build is not a failed one");
        assertEquals(110 * MIN, v.getLong("total_ms"));
        assertEquals(5 * HOUR, v.getLong("first_green_ms"));
        assertEquals(1, v.getInt("passed"));
        assertEquals(60 * MIN, v.getLong("last_passed_ms"), "how fast CI is: the build that passed");
        assertEquals(60 * MIN, v.getLong("passed_median_ms"));
        assertEquals(3, v.getJSONArray("runs").getJSONObject(2).getInt("number"), "oldest first");
        assertEquals(
                "components/billing-build/PR-1",
                v.getJSONArray("runs").getJSONObject(0).getString("job"));
    }

    private void prBuild(int pr, int n, long startH, long durMin, String result) {
        runs.add(new StatsStore.RunRow(
                "components/billing-build/PR-" + pr,
                n,
                "components/billing-build",
                "PR-" + pr,
                true,
                "rev" + n,
                NOW - startH * HOUR,
                durMin * MIN,
                result));
    }

    @Test
    void pullRequestsAndIssuesAreStored(@TempDir Path tmp) throws Exception {
        StatsStore s = new StatsStore(tmp.resolve("s.db").toFile());
        try {
            StatsStore.PullRequestRow p = pr(1, "MERGED", 50, 40, 10L, "sha1", "PROJ-1", "PROJ-2");
            StatsStore.PullRequestRow open = pr(2, "OPEN", 5, 4, null, null);
            s.upsertPullRequests(List.of(p, open));
            assertEquals(List.of(p, open), s.allPullRequests());
            assertEquals(
                    Map.of(1, p.updatedMs(), 2, open.updatedMs()), s.pullRequestVersions("components/billing-build"));
            issue("PROJ-1", 100);
            s.upsertIssues(List.copyOf(issues.values()));
            assertEquals(issues, s.allIssues());

            StatsStore.RunRow m = master(7, "sha1", 9, 30, "SUCCESS");
            s.record(List.of(new StatsStore.Recorded(m, List.of(), List.of(), List.of("sha1", "sha0"))));
            assertEquals(2, s.allRunCommits().size());
            s.record(List.of(new StatsStore.Recorded(m, List.of(), List.of(), List.of("sha1"))));
            assertEquals(1, s.allRunCommits().size(), "replaced per run");
            assertFalse(s.allRunCommits().isEmpty());
        } finally {
            s.close();
        }
    }
}
