package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import jenkins.branch.MultiBranchProject;
import jenkins.scm.api.SCMSource;
import net.sf.json.JSON;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/**
 * Pull requests of one repository from the Bitbucket Server / Data Center REST API ({@code /rest/api/1.0}) and
 * the Jira issues Bitbucket links to them ({@code /rest/jira/1.0}). Parsing is static, for tests.
 */
final class BitbucketClient {

    static final int PAGE = 50;
    static final int MAX_PR_PAGES = 40;
    static final int MAX_COMMIT_PAGES = 4;

    /** Where a multibranch project's Bitbucket branch source points. */
    record Repo(
            @NonNull String serverUrl,
            @NonNull String owner,
            @NonNull String slug,
            @CheckForNull String credentialsId) {}

    /**
     * The repository of a multibranch project with a Bitbucket Server branch source, else null (another SCM,
     * Bitbucket Cloud). Read by method name, so the Bitbucket branch source plugin is not a dependency.
     */
    @CheckForNull
    static Repo repo(@NonNull MultiBranchProject<?, ?> project) {
        for (SCMSource s : project.getSCMSources()) {
            if (!s.getClass().getName().endsWith("BitbucketSCMSource")) {
                continue;
            }
            String server = call(s, "getServerUrl");
            String owner = call(s, "getRepoOwner");
            String slug = call(s, "getRepository");
            if (server == null || owner == null || slug == null || server.contains("bitbucket.org")) {
                continue;
            }
            return new Repo(server, owner, slug, call(s, "getCredentialsId"));
        }
        return null;
    }

    @CheckForNull
    private static String call(Object o, String method) {
        try {
            Method m = o.getClass().getMethod(method);
            Object v = m.invoke(o);
            return v instanceof String s && !s.isBlank() ? s : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** A pull request as listed. */
    record PullRequest(
            int id,
            @NonNull String title,
            @CheckForNull String author,
            @CheckForNull String fromBranch,
            @CheckForNull String toBranch,
            @CheckForNull String fromSha,
            @NonNull String state,
            long createdMs,
            long updatedMs,
            @CheckForNull Long closedMs,
            @CheckForNull String mergeSha,
            @CheckForNull String url) {}

    record Page(@NonNull List<PullRequest> values, boolean last, int nextStart) {}

    /** The commits of a pull request: the oldest author time, how many, their messages. */
    record Commits(
            @CheckForNull Long firstMs, int count, @NonNull List<String> messages) {}

    private final RestClient rest;
    private final String repoPath;
    private final String jiraPath;

    BitbucketClient(@NonNull RestClient rest, @NonNull String owner, @NonNull String slug) {
        this.rest = rest;
        this.repoPath = "/rest/api/1.0/projects/" + RestClient.enc(owner) + "/repos/" + RestClient.enc(slug);
        this.jiraPath = "/rest/jira/1.0/projects/" + RestClient.enc(owner) + "/repos/" + RestClient.enc(slug);
    }

    /**
     * Pull requests in every state, newest first, until a page holds none created or updated after
     * {@code sinceMs}.
     */
    @NonNull
    List<PullRequest> pullRequests(long sinceMs) throws IOException, InterruptedException {
        List<PullRequest> out = new ArrayList<>();
        int start = 0;
        for (int page = 0; page < MAX_PR_PAGES; page++) {
            JSON j = rest.get(repoPath + "/pull-requests?state=ALL&order=NEWEST&limit=" + PAGE + "&start=" + start);
            Page p = parsePullRequests((JSONObject) j, rest.base());
            boolean recent = false;
            for (PullRequest pr : p.values()) {
                if (pr.createdMs() >= sinceMs || pr.updatedMs() >= sinceMs) {
                    out.add(pr);
                    recent = true;
                }
            }
            if (p.last() || !recent) {
                break;
            }
            start = p.nextStart();
        }
        return out;
    }

    /** The merge commit from the activities (older Bitbucket versions do not put it on the pull request). */
    @CheckForNull
    String mergeCommit(int id) throws IOException, InterruptedException {
        JSON j = rest.get(repoPath + "/pull-requests/" + id + "/activities?limit=" + PAGE);
        return parseMergeCommit((JSONObject) j);
    }

    /**
     * The commits of a pull request. None (first commit unknown) when Bitbucket has them no more (HTTP 404: e.g. a
     * declined pull request whose branch was deleted): one such pull request must not stop the others.
     */
    @NonNull
    Commits commits(int id) throws IOException, InterruptedException {
        List<JSONObject> pages = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < MAX_COMMIT_PAGES; i++) {
            JSONObject o;
            try {
                o = (JSONObject) rest.get(repoPath + "/pull-requests/" + id + "/commits?limit=250&start=" + start);
            } catch (RestClient.NotFoundException e) {
                break;
            }
            pages.add(o);
            if (o.optBoolean("isLastPage", true)) {
                break;
            }
            start = o.optInt("nextPageStart", start + 250);
        }
        return parseCommits(pages);
    }

    /** The Jira issues linked to a pull request; empty when Bitbucket has no Jira integration. */
    @NonNull
    List<String> issueKeys(int id) throws IOException, InterruptedException {
        try {
            return parseIssueKeys(rest.get(jiraPath + "/pull-requests/" + id + "/issues"));
        } catch (IOException e) {
            return List.of(); // no Jira integration (404), or it fails: keys come from the texts then
        }
    }

    /** A pull request with its details, as stored. */
    @NonNull
    StatsStore.PullRequestRow details(@NonNull String project, @NonNull PullRequest pr, @NonNull Pattern keyRegex)
            throws IOException, InterruptedException {
        String mergeSha = pr.mergeSha();
        if ("MERGED".equals(pr.state()) && mergeSha == null) {
            mergeSha = mergeCommit(pr.id());
            if (mergeSha == null) {
                mergeSha = pr.fromSha(); // fast-forward: the head itself lands on the target
            }
        }
        Commits c = commits(pr.id());
        List<String> keys = issueKeys(pr.id());
        if (keys.isEmpty()) {
            List<String> texts = new ArrayList<>();
            texts.add(pr.title());
            texts.addAll(c.messages());
            keys = IssueKeys.find(keyRegex, pr.fromBranch(), texts);
        }
        return new StatsStore.PullRequestRow(
                project,
                pr.id(),
                pr.title(),
                pr.author(),
                pr.fromBranch(),
                pr.toBranch(),
                pr.state(),
                pr.createdMs(),
                pr.updatedMs(),
                pr.closedMs(),
                mergeSha,
                c.firstMs(),
                c.count(),
                pr.url(),
                keys);
    }

    // --- parsing ---------------------------------------------------------------------------------------------

    @NonNull
    static Page parsePullRequests(@NonNull JSONObject o, @NonNull String serverUrl) {
        List<PullRequest> out = new ArrayList<>();
        JSONArray values = o.optJSONArray("values");
        if (values != null) {
            for (Object v : values) {
                if (v instanceof JSONObject pr && pr.has("id")) {
                    out.add(parsePullRequest(pr, serverUrl));
                }
            }
        }
        return new Page(out, o.optBoolean("isLastPage", true), o.optInt("nextPageStart", 0));
    }

    @NonNull
    static PullRequest parsePullRequest(@NonNull JSONObject pr, @NonNull String serverUrl) {
        JSONObject from = pr.optJSONObject("fromRef");
        JSONObject to = pr.optJSONObject("toRef");
        String author = null;
        JSONObject a = pr.optJSONObject("author");
        if (a != null && a.optJSONObject("user") != null) {
            JSONObject u = a.getJSONObject("user");
            author = str(u, "displayName");
            if (author == null) {
                author = str(u, "name");
            }
        }
        String url = null;
        JSONObject links = pr.optJSONObject("links");
        if (links != null
                && links.optJSONArray("self") != null
                && !links.getJSONArray("self").isEmpty()) {
            url = str(links.getJSONArray("self").getJSONObject(0), "href");
        }
        String mergeSha = null;
        JSONObject props = pr.optJSONObject("properties");
        if (props != null && props.optJSONObject("mergeCommit") != null) {
            mergeSha = str(props.getJSONObject("mergeCommit"), "id");
        }
        long created = pr.optLong("createdDate", 0);
        long closed = pr.optLong("closedDate", 0);
        String state = str(pr, "state");
        String title = str(pr, "title");
        return new PullRequest(
                pr.getInt("id"),
                title == null ? "" : title,
                author,
                from == null ? null : str(from, "displayId"),
                to == null ? null : str(to, "displayId"),
                from == null ? null : str(from, "latestCommit"),
                state == null ? "OPEN" : state,
                created,
                pr.optLong("updatedDate", created),
                closed > 0 ? closed : null,
                mergeSha,
                url);
    }

    @CheckForNull
    static String parseMergeCommit(@NonNull JSONObject activities) {
        JSONArray values = activities.optJSONArray("values");
        if (values == null) {
            return null;
        }
        for (Object v : values) {
            if (v instanceof JSONObject a && "MERGED".equals(str(a, "action"))) {
                JSONObject c = a.optJSONObject("commit");
                if (c != null) {
                    return str(c, "id");
                }
            }
        }
        return null;
    }

    @NonNull
    static Commits parseCommits(@NonNull List<JSONObject> pages) {
        Long first = null;
        int n = 0;
        List<String> messages = new ArrayList<>();
        for (JSONObject p : pages) {
            JSONArray values = p.optJSONArray("values");
            if (values == null) {
                continue;
            }
            for (Object v : values) {
                if (!(v instanceof JSONObject c)) {
                    continue;
                }
                n++;
                long t = c.optLong("authorTimestamp", 0);
                if (t > 0 && (first == null || t < first)) {
                    first = t;
                }
                String m = str(c, "message");
                if (m != null) {
                    messages.add(m);
                }
            }
        }
        return new Commits(first, n, messages);
    }

    @NonNull
    static List<String> parseIssueKeys(@NonNull JSON j) {
        List<String> out = new ArrayList<>();
        if (j instanceof JSONArray a) {
            for (Object v : a) {
                if (v instanceof JSONObject o && str(o, "key") != null && !out.contains(str(o, "key"))) {
                    out.add(str(o, "key"));
                }
            }
        }
        return out;
    }

    /** A string field; null when missing, JSON null or blank. */
    @CheckForNull
    static String str(@NonNull JSONObject o, @NonNull String key) {
        Object v = o.opt(key);
        if (v instanceof String s && !s.isBlank()) {
            return s;
        }
        return null;
    }
}
