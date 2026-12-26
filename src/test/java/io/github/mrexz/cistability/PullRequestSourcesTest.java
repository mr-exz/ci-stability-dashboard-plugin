package io.github.mrexz.cistability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.mrexz.cistability.config.JiraSource;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import net.sf.json.JSONObject;
import net.sf.json.JSONSerializer;
import org.junit.jupiter.api.Test;

/** Parsing of the Bitbucket and Jira answers, and issue keys in texts. */
class PullRequestSourcesTest {

    private static final Pattern KEYS = Pattern.compile(JiraSource.DEFAULT_KEY_PATTERN);

    @Test
    void issueKeysFromBranchTitleAndCommits() {
        assertEquals(
                List.of("PROJ-123", "PROJ-7", "TASK-9"),
                IssueKeys.find(
                        KEYS,
                        "feature/proj-123-retry",
                        List.of("PROJ-7: fix the gateway", "PROJ-123 again\n\nsee TASK-9")));
        assertEquals(List.of(), IssueKeys.find(KEYS, "master", List.of("no key here", "ABC-0 is no key")));
    }

    @Test
    void pullRequestPage() {
        JSONObject page = (JSONObject) JSONSerializer.toJSON("{\"isLastPage\":false,\"nextPageStart\":50,\"values\":[{"
                + "\"id\":57,\"title\":\"PROJ-1 Retry uploads\",\"state\":\"MERGED\","
                + "\"createdDate\":1000,\"updatedDate\":5000,\"closedDate\":4000,"
                + "\"fromRef\":{\"displayId\":\"feature/PROJ-1-retry\",\"latestCommit\":\"aaa111\"},"
                + "\"toRef\":{\"displayId\":\"master\"},"
                + "\"author\":{\"user\":{\"name\":\"jdoe\",\"displayName\":\"Jane Doe\"}},"
                + "\"properties\":{\"mergeCommit\":{\"id\":\"mmm999\"}},"
                + "\"links\":{\"self\":[{\"href\":\"https://bb/projects/P/repos/r/pull-requests/57\"}]}},"
                + "{\"id\":58,\"title\":\"WIP\",\"state\":\"OPEN\",\"createdDate\":6000,\"updatedDate\":7000,"
                + "\"fromRef\":{\"displayId\":\"dev\"},\"toRef\":{\"displayId\":\"master\"}}]}");
        BitbucketClient.Page p = BitbucketClient.parsePullRequests(page, "https://bb");
        assertEquals(false, p.last());
        assertEquals(50, p.nextStart());
        BitbucketClient.PullRequest pr = p.values().get(0);
        assertEquals(57, pr.id());
        assertEquals("Jane Doe", pr.author());
        assertEquals("feature/PROJ-1-retry", pr.fromBranch());
        assertEquals("master", pr.toBranch());
        assertEquals("aaa111", pr.fromSha());
        assertEquals("MERGED", pr.state());
        assertEquals(4000L, pr.closedMs());
        assertEquals("mmm999", pr.mergeSha());
        assertEquals("https://bb/projects/P/repos/r/pull-requests/57", pr.url());
        BitbucketClient.PullRequest open = p.values().get(1);
        assertNull(open.closedMs());
        assertNull(open.mergeSha());
        assertNull(open.author());
    }

    @Test
    void mergeCommitCommitsAndLinkedIssues() {
        JSONObject activities = (JSONObject) JSONSerializer.toJSON("{\"values\":["
                + "{\"action\":\"COMMENTED\"},{\"action\":\"MERGED\",\"commit\":{\"id\":\"squash42\"}}]}");
        assertEquals("squash42", BitbucketClient.parseMergeCommit(activities));
        assertNull(BitbucketClient.parseMergeCommit((JSONObject) JSONSerializer.toJSON("{\"values\":[]}")));

        JSONObject commits = (JSONObject) JSONSerializer.toJSON("{\"values\":["
                + "{\"id\":\"c3\",\"authorTimestamp\":3000,\"message\":\"PROJ-1 tests\"},"
                + "{\"id\":\"c1\",\"authorTimestamp\":1000,\"message\":\"start\"}]}");
        BitbucketClient.Commits c = BitbucketClient.parseCommits(List.of(commits));
        assertEquals(1000L, c.firstMs());
        assertEquals(2, c.count());
        assertEquals(List.of("PROJ-1 tests", "start"), c.messages());

        assertEquals(
                List.of("PROJ-1", "PROJ-2"),
                BitbucketClient.parseIssueKeys(JSONSerializer.toJSON(
                        "[{\"key\":\"PROJ-1\",\"url\":\"u\"},{\"key\":\"PROJ-2\"},{\"key\":\"PROJ-1\"}]")));
    }

    @Test
    void jiraIssue() {
        JSONObject o = (JSONObject) JSONSerializer.toJSON("{\"key\":\"PROJ-1\",\"fields\":{"
                + "\"summary\":\"Retry uploads\",\"created\":\"2026-11-20T10:15:30.000+0300\","
                + "\"issuetype\":{\"name\":\"Story\"},\"status\":{\"name\":\"In Progress\"}}}");
        StatsStore.IssueRow i = JiraClient.parseIssue("PROJ-1", o, "https://jira", 99);
        assertEquals("Retry uploads", i.summary());
        assertEquals("Story", i.type());
        assertEquals("In Progress", i.status());
        assertEquals(Instant.parse("2026-11-20T07:15:30Z").toEpochMilli(), i.createdMs());
        assertEquals("https://jira/browse/PROJ-1", i.url());
        assertEquals(99, i.fetchedMs());
        assertEquals(
                Instant.parse("2026-11-20T07:15:30Z").toEpochMilli(), JiraClient.time("2026-11-20T10:15:30+03:00"));
        assertNull(JiraClient.time("yesterday"));
    }
}
