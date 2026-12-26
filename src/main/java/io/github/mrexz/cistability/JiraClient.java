package io.github.mrexz.cistability;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import net.sf.json.JSONObject;

/** Issues from the Jira REST API ({@code /rest/api/2}, Server, Data Center and Cloud). */
final class JiraClient {

    /** Jira's timestamps: {@code 2026-11-20T10:15:30.000+0300}. */
    private static final DateTimeFormatter JIRA_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ");

    private final RestClient rest;

    JiraClient(@NonNull RestClient rest) {
        this.rest = rest;
    }

    /**
     * An issue; a key Jira does not know (or this user may not see) is stored with no creation time, so it is not
     * asked for again and is not shown.
     */
    @NonNull
    StatsStore.IssueRow issue(@NonNull String key, long nowMs) throws IOException, InterruptedException {
        try {
            JSONObject o = (JSONObject)
                    rest.get("/rest/api/2/issue/" + RestClient.enc(key) + "?fields=created,summary,issuetype,status");
            return parseIssue(key, o, rest.base(), nowMs);
        } catch (RestClient.NotFoundException e) {
            return new StatsStore.IssueRow(key, null, null, null, 0, null, nowMs);
        }
    }

    @NonNull
    static StatsStore.IssueRow parseIssue(
            @NonNull String key, @NonNull JSONObject o, @NonNull String baseUrl, long nowMs) {
        JSONObject f = o.optJSONObject("fields");
        String k = BitbucketClient.str(o, "key");
        if (k == null) {
            k = key;
        }
        String summary = null;
        String type = null;
        String status = null;
        long created = 0;
        if (f != null) {
            summary = BitbucketClient.str(f, "summary");
            if (f.optJSONObject("issuetype") != null) {
                type = BitbucketClient.str(f.getJSONObject("issuetype"), "name");
            }
            if (f.optJSONObject("status") != null) {
                status = BitbucketClient.str(f.getJSONObject("status"), "name");
            }
            Long t = time(BitbucketClient.str(f, "created"));
            created = t == null ? 0 : t;
        }
        return new StatsStore.IssueRow(k, summary, type, status, created, baseUrl + "/browse/" + k, nowMs);
    }

    @CheckForNull
    static Long time(@CheckForNull String s) {
        if (s == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s, JIRA_TIME).toInstant().toEpochMilli();
        } catch (DateTimeParseException e) {
            try {
                return OffsetDateTime.parse(s).toInstant().toEpochMilli(); // ISO with a colon in the offset
            } catch (DateTimeParseException e2) {
                return null;
            }
        }
    }
}
