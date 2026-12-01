package io.github.mrexz.cistability.notify;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ProxyConfiguration;
import hudson.Util;
import hudson.security.ACL;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * A Mattermost connection: posts notifications to a channel (the view target's, else this connection's default
 * {@code channel}). The credential type picks the way:
 *
 * <ul>
 *   <li><b>Username with password</b> (a service account, e.g. a Vault-backed one): logs in through
 *       {@code POST <url>/api/v4/users/login}, then posts as that user;
 *   <li><b>Secret text holding a token</b> (bot or personal access token): posts through {@code /api/v4/posts};
 *   <li><b>Secret text holding a URL</b> ({@code https://.../hooks/...}): an incoming webhook; the server URL and
 *       team are not used, the channel overrides the webhook's default when set.
 * </ul>
 *
 * <p>With the REST API the channel is found by team name + channel name; with no team, {@code channel} is taken
 * as a channel id.
 */
public class MattermostNotifier extends Notifier {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final String id;
    private final String url;
    private final String credentialsId;
    private final String team;
    private final String channel;

    @DataBoundConstructor
    public MattermostNotifier(String id, String url, String credentialsId, String team, String channel) {
        this.id = Util.fixEmptyAndTrim(id);
        this.url = Util.fixEmptyAndTrim(url);
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
        this.team = Util.fixEmptyAndTrim(team);
        this.channel = Util.fixEmptyAndTrim(channel);
    }

    @Override
    public String getId() {
        return id;
    }

    public String getUrl() {
        return url;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public String getTeam() {
        return team;
    }

    public String getChannel() {
        return channel;
    }

    @Override
    public void send(@NonNull Notification n, @CheckForNull String target) throws IOException, InterruptedException {
        String ch = Util.fixEmptyAndTrim(target);
        post(url, credentialsId, team, ch != null ? ch : channel, n.markdown());
    }

    static void post(
            @CheckForNull String url,
            @CheckForNull String credentialsId,
            @CheckForNull String team,
            @CheckForNull String channel,
            @NonNull String text)
            throws IOException, InterruptedException {
        StandardCredentials c = lookup(credentialsId);
        HttpClient http = ProxyConfiguration.newHttpClient();
        String token;
        if (c instanceof StringCredentials s) {
            String secret = s.getSecret().getPlainText().trim();
            if (secret.startsWith("https://") || secret.startsWith("http://")) {
                JSONObject body = new JSONObject();
                body.put("text", text);
                if (channel != null) {
                    body.put("channel", channel);
                }
                send(http, HttpRequest.newBuilder(URI.create(secret)), "POST", body, null);
                return;
            }
            token = secret;
        } else if (c instanceof StandardUsernamePasswordCredentials up) {
            token = login(http, base(url), up);
        } else {
            throw new IOException("credentials '" + credentialsId
                    + "' must be Secret text (token or webhook URL) or Username with password");
        }
        String base = base(url);
        String channelId = channelId(http, base, token, team, channel);
        JSONObject post = new JSONObject();
        post.put("channel_id", channelId);
        post.put("message", text);
        send(http, HttpRequest.newBuilder(URI.create(base + "/api/v4/posts")), "POST", post, token);
    }

    @NonNull
    private static StandardCredentials lookup(@CheckForNull String id) throws IOException {
        if (id == null) {
            throw new IOException("no credentials selected");
        }
        StandardCredentials c = CredentialsMatchers.firstOrNull(
                CredentialsProvider.lookupCredentialsInItemGroup(
                        StandardCredentials.class, Jenkins.get(), ACL.SYSTEM2, List.of()),
                CredentialsMatchers.withId(id));
        if (c == null) {
            throw new IOException("credentials '" + id + "' not found");
        }
        return c;
    }

    @NonNull
    private static String base(@CheckForNull String url) throws IOException {
        if (url == null) {
            throw new IOException("the Mattermost server URL is needed for a token or a username/password");
        }
        return url.replaceAll("/+$", "");
    }

    @NonNull
    private static String login(HttpClient http, String base, StandardUsernamePasswordCredentials up)
            throws IOException, InterruptedException {
        JSONObject body = new JSONObject();
        body.put("login_id", up.getUsername());
        body.put("password", up.getPassword().getPlainText());
        HttpResponse<String> rsp =
                send(http, HttpRequest.newBuilder(URI.create(base + "/api/v4/users/login")), "POST", body, null);
        return rsp.headers()
                .firstValue("Token")
                .orElseThrow(() -> new IOException("Mattermost login answered without a Token header"));
    }

    @NonNull
    private static String channelId(
            HttpClient http, String base, String token, @CheckForNull String team, @CheckForNull String channel)
            throws IOException, InterruptedException {
        if (channel == null) {
            throw new IOException("no channel set");
        }
        if (team == null) {
            return channel; // a channel id
        }
        String path = "/api/v4/teams/name/" + enc(team) + "/channels/name/" + enc(channel);
        HttpResponse<String> rsp = send(http, HttpRequest.newBuilder(URI.create(base + path)), "GET", null, token);
        String id = JSONObject.fromObject(rsp.body()).optString("id", "");
        if (id.isEmpty()) {
            throw new IOException("channel " + team + "/" + channel + " not found");
        }
        return id;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static HttpResponse<String> send(
            HttpClient http,
            HttpRequest.Builder b,
            String method,
            @CheckForNull JSONObject body,
            @CheckForNull String token)
            throws IOException, InterruptedException {
        b.timeout(TIMEOUT).header("Accept", "application/json");
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpRequest req = b.build();
        HttpResponse<String> rsp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (rsp.statusCode() / 100 != 2) {
            String text = rsp.body() == null ? "" : rsp.body();
            throw new IOException(method + " " + req.uri().getPath() + " -> HTTP " + rsp.statusCode() + ": "
                    + text.substring(0, Math.min(300, text.length())));
        }
        return rsp;
    }

    @Extension
    @Symbol("mattermost")
    public static class DescriptorImpl extends NotifierDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return "Mattermost";
        }

        @POST
        public ListBoxModel doFillCredentialsIdItems(@QueryParameter String credentialsId) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return new StandardListBoxModel().includeCurrentValue(credentialsId);
            }
            return new StandardListBoxModel()
                    .includeEmptyValue()
                    .includeMatchingAs(
                            ACL.SYSTEM2,
                            Jenkins.get(),
                            StandardCredentials.class,
                            List.of(),
                            CredentialsMatchers.anyOf(
                                    CredentialsMatchers.instanceOf(StringCredentials.class),
                                    CredentialsMatchers.instanceOf(StandardUsernamePasswordCredentials.class)))
                    .includeCurrentValue(credentialsId);
        }

        /** The "Send test message" button. */
        @POST
        public FormValidation doTestSend(
                @QueryParameter String url,
                @QueryParameter String credentialsId,
                @QueryParameter String team,
                @QueryParameter String channel) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            try {
                post(
                        Util.fixEmptyAndTrim(url),
                        Util.fixEmptyAndTrim(credentialsId),
                        Util.fixEmptyAndTrim(team),
                        Util.fixEmptyAndTrim(channel),
                        ":wave: CI Stability: test message from "
                                + Jenkins.get().getRootUrl());
                return FormValidation.ok("Sent.");
            } catch (IOException e) {
                return FormValidation.error("Not sent: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FormValidation.error("Interrupted");
            }
        }
    }
}
