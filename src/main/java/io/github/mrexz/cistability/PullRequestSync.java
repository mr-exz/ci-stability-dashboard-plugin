package io.github.mrexz.cistability;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.AsyncPeriodicWork;
import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.github.mrexz.cistability.config.BitbucketSource;
import io.github.mrexz.cistability.config.JiraSource;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import jenkins.branch.MultiBranchProject;
import jenkins.model.Jenkins;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;

/**
 * Reads the pull requests of the tracked multibranch projects from Bitbucket, then the Jira issues they refer to,
 * into the store: every {@link BitbucketSource#getRefreshMinutes()} minutes, and after a recalculation. Only
 * pull requests that changed since the last read are fetched in detail.
 *
 * <p>A failing project or issue is logged and skipped; the page shows the last error.
 */
@Extension
public class PullRequestSync extends AsyncPeriodicWork {

    private static final Logger LOGGER = Logger.getLogger(PullRequestSync.class.getName());
    static final long MIN = 60_000L;
    static final long DAY = 24 * 60 * MIN;
    static final int MAX_ISSUES_PER_SYNC = 300;

    private volatile long lastRunMs;
    private volatile boolean requested;
    private volatile long finishedMs;
    private volatile int projects;
    private volatile int pullRequests;
    private volatile int issues;

    @CheckForNull
    private volatile String error;

    public PullRequestSync() {
        super("CI stability: pull requests and issues");
    }

    @NonNull
    public static PullRequestSync get() {
        return ExtensionList.lookupSingleton(PullRequestSync.class);
    }

    @Override
    public long getRecurrencePeriod() {
        return MIN;
    }

    /** Read again on the next tick (within a minute), e.g. after a recalculation or a configuration change. */
    public void requestSync() {
        requested = true;
    }

    @Override
    protected void execute(TaskListener listener) {
        CiStabilityConfiguration cfg = CiStabilityConfiguration.get();
        BitbucketSource bb = cfg.getBitbucket();
        if (bb == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!requested && now - lastRunMs < bb.getRefreshMinutes() * MIN) {
            return;
        }
        requested = false;
        lastRunMs = now;
        try (ACLContext ctx = ACL.as2(ACL.SYSTEM2)) {
            sync(cfg, bb, now);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (SQLException | RuntimeException e) {
            error = e.toString();
            LOGGER.log(Level.WARNING, "CI stability: pull request sync failed", e);
            ActivityLog.error("pull requests", ActivityLog.withCause("read failed", e));
        } finally {
            finishedMs = System.currentTimeMillis();
        }
    }

    private void sync(CiStabilityConfiguration cfg, BitbucketSource bb, long now)
            throws SQLException, InterruptedException {
        StatsStore store = StatsStore.get();
        JiraSource jira = cfg.getJira();
        Pattern keyRegex = jira != null ? jira.keyRegex() : Pattern.compile(JiraSource.DEFAULT_KEY_PATTERN);
        long since = now - bb.getLookbackDays() * DAY;
        String lastError = null;
        int nProjects = 0;
        int nPrs = 0;
        for (MultiBranchProject<?, ?> p : Jenkins.get().allItems(MultiBranchProject.class)) {
            if (!cfg.tracks(p.getFullName())) {
                continue;
            }
            BitbucketClient.Repo repo = BitbucketClient.repo(p);
            if (repo == null) {
                continue;
            }
            try {
                String override = bb.getCredentialsId();
                String credId = override != null ? override : repo.credentialsId();
                StandardCredentials creds = credId == null ? null : RestClient.lookup(credId, p);
                if (credId != null && creds == null) {
                    throw new IOException("no credentials '" + credId + "' visible to " + p.getFullName());
                }
                BitbucketClient client =
                        new BitbucketClient(new RestClient(repo.serverUrl(), creds), repo.owner(), repo.slug());
                Map<Integer, Long> known = store.pullRequestVersions(p.getFullName());
                List<StatsStore.PullRequestRow> rows = new ArrayList<>();
                for (BitbucketClient.PullRequest pr : client.pullRequests(since)) {
                    Long v = known.get(pr.id());
                    if (v != null && v == pr.updatedMs()) {
                        continue; // unchanged since the last read
                    }
                    rows.add(client.details(p.getFullName(), pr, keyRegex));
                }
                store.upsertPullRequests(rows);
                nProjects++;
                nPrs += rows.size();
            } catch (IOException | RuntimeException e) {
                lastError = p.getFullName() + ": " + e.getMessage();
                LOGGER.log(Level.WARNING, "CI stability: pull requests of " + p.getFullName(), e);
                ActivityLog.warning("pull requests", ActivityLog.withCause(p.getFullName(), e));
            }
        }
        int nIssues = 0;
        if (jira != null) {
            try {
                nIssues = syncIssues(store, jira, since, now);
            } catch (IOException | RuntimeException e) {
                lastError = "Jira: " + e.getMessage();
                LOGGER.log(Level.WARNING, "CI stability: Jira issues", e);
                ActivityLog.warning("jira", ActivityLog.withCause("issues", e));
            }
        }
        projects = nProjects;
        pullRequests = nPrs;
        issues = nIssues;
        error = lastError;
        LOGGER.log(Level.FINE, "CI stability: {0} projects, {1} pull requests, {2} issues read", new Object[] {
            nProjects, nPrs, nIssues
        });
        ActivityLog.info(
                "pull requests",
                "read " + nProjects + " projects: " + nPrs + " new or changed pull requests"
                        + (jira != null ? ", " + nIssues + " issues" : "") + " in "
                        + (System.currentTimeMillis() - now) / 1000 + " s (look-back " + bb.getLookbackDays()
                        + " days)"
                        + (lastError != null ? ", with errors" : ""));
    }

    /** Fetch the issues of recent pull requests that are not stored yet, or were read over a day ago. */
    private static int syncIssues(StatsStore store, JiraSource jira, long since, long now)
            throws SQLException, IOException, InterruptedException {
        Set<String> wanted = new LinkedHashSet<>();
        for (StatsStore.PullRequestRow pr : store.allPullRequests()) {
            if (pr.updatedMs() >= since) {
                wanted.addAll(pr.issueKeys());
            }
        }
        Map<String, StatsStore.IssueRow> have = store.allIssues();
        StandardCredentials creds = null;
        String credId = jira.getCredentialsId();
        if (credId != null) {
            creds = RestClient.lookup(credId, null);
            if (creds == null) {
                throw new IOException("no credentials '" + credId + "'");
            }
        }
        String url = jira.getUrl();
        if (url == null) {
            throw new IOException("no Jira URL set");
        }
        JiraClient client = new JiraClient(new RestClient(url, creds));
        List<StatsStore.IssueRow> rows = new ArrayList<>();
        for (String key : wanted) {
            StatsStore.IssueRow h = have.get(key);
            if (h != null && now - h.fetchedMs() < DAY) {
                continue;
            }
            if (rows.size() >= MAX_ISSUES_PER_SYNC) {
                break; // the rest on the next read
            }
            rows.add(client.issue(key, now));
        }
        store.upsertIssues(rows);
        return rows.size();
    }

    /** For the page: when the last read finished, what it read, its last error. */
    @NonNull
    JSONObject status() {
        JSONObject o = new JSONObject();
        o.put("enabled", CiStabilityConfiguration.get().getBitbucket() != null);
        o.put("jira", CiStabilityConfiguration.get().getJira() != null);
        o.put("finished_ms", finishedMs == 0 ? JSONNull.getInstance() : (Object) finishedMs);
        o.put("projects", projects);
        o.put("pull_requests", pullRequests);
        o.put("issues", issues);
        String e = error;
        o.put("error", e == null ? JSONNull.getInstance() : e);
        return o;
    }
}
