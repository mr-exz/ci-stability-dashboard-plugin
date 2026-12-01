package io.github.mrexz.cistability.notify;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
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
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.verb.POST;

/**
 * A generic HTTP connection: {@code POST <url>} with the JSON body {@code {"text": "<message in Markdown>"}}, for
 * chat relays, proxies in front of a chat service, and webhook receivers that take a text field.
 *
 * <p>The URL may hold {@code {team}} and {@code {channel}}: they are replaced (URL-encoded) by this connection's
 * team and by the target's channel, else this connection's default channel. The credential is optional:
 * <b>Username with password</b> is sent as HTTP Basic authentication, <b>Secret text</b> as a Bearer token. Any
 * 2xx answer is a success.
 */
public class HttpNotifier extends Notifier {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    static final String DEFAULT_TEXT_FIELD = "text";

    private final String id;
    private final String url;
    private String credentialsId;
    private String team;
    private String channel;
    private String textField = DEFAULT_TEXT_FIELD;

    /**
     * @param url e.g. {@code https://relay.example.com/v1/team/{team}/channel/{channel}}
     */
    @DataBoundConstructor
    public HttpNotifier(String id, String url) {
        this.id = Util.fixEmptyAndTrim(id);
        this.url = Util.fixEmptyAndTrim(url);
    }

    protected Object readResolve() {
        if (textField == null) {
            textField = DEFAULT_TEXT_FIELD;
        }
        return this;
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

    /** Empty: no authentication. */
    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = Util.fixEmptyAndTrim(credentialsId);
    }

    public String getTeam() {
        return team;
    }

    /** Replaces {@code {team}} in the URL. */
    @DataBoundSetter
    public void setTeam(String team) {
        this.team = Util.fixEmptyAndTrim(team);
    }

    public String getChannel() {
        return channel;
    }

    /** Replaces {@code {channel}} in the URL when a view's target names no channel; used by the test message. */
    @DataBoundSetter
    public void setChannel(String channel) {
        this.channel = Util.fixEmptyAndTrim(channel);
    }

    public String getTextField() {
        return textField;
    }

    /** The JSON field that carries the message; default {@code text}. */
    @DataBoundSetter
    public void setTextField(String textField) {
        String v = Util.fixEmptyAndTrim(textField);
        this.textField = v == null ? DEFAULT_TEXT_FIELD : v;
    }

    @Override
    public void send(@NonNull Notification n, @CheckForNull String target) throws IOException, InterruptedException {
        String ch = Util.fixEmptyAndTrim(target);
        post(url, credentialsId, team, ch != null ? ch : channel, textField, n.markdown());
    }

    /** The URL with its placeholders filled in. */
    @NonNull
    static String resolve(@CheckForNull String url, @CheckForNull String team, @CheckForNull String channel)
            throws IOException {
        if (url == null) {
            throw new IOException("no URL set");
        }
        String out = url;
        if (out.contains("{team}")) {
            if (team == null) {
                throw new IOException("the URL has {team} but no team is set");
            }
            out = out.replace("{team}", MattermostNotifier.enc(team));
        }
        if (out.contains("{channel}")) {
            if (channel == null) {
                throw new IOException("the URL has {channel} but no channel is set");
            }
            out = out.replace("{channel}", MattermostNotifier.enc(channel));
        }
        return out;
    }

    static void post(
            @CheckForNull String url,
            @CheckForNull String credentialsId,
            @CheckForNull String team,
            @CheckForNull String channel,
            @CheckForNull String textField,
            @NonNull String text)
            throws IOException, InterruptedException {
        URI uri;
        try {
            uri = URI.create(resolve(url, team, channel));
        } catch (IllegalArgumentException e) {
            throw new IOException("not a valid URL: " + url, e);
        }
        JSONObject body = new JSONObject();
        body.put(textField == null ? DEFAULT_TEXT_FIELD : textField, text);
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        if (credentialsId != null) {
            StandardCredentials c = MattermostNotifier.lookup(credentialsId);
            if (c instanceof StandardUsernamePasswordCredentials up) {
                String pair = up.getUsername() + ":" + up.getPassword().getPlainText();
                b.header(
                        "Authorization",
                        "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)));
            } else if (c instanceof StringCredentials s) {
                b.header(
                        "Authorization",
                        "Bearer " + s.getSecret().getPlainText().trim());
            } else {
                throw new IOException(
                        "credentials '" + credentialsId + "' must be Username with password or Secret text");
            }
        }
        HttpResponse<String> rsp = ProxyConfiguration.newHttpClient()
                .send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (rsp.statusCode() / 100 != 2) {
            String t = rsp.body() == null ? "" : rsp.body();
            throw new IOException("POST " + uri.getPath() + " -> HTTP " + rsp.statusCode() + ": "
                    + t.substring(0, Math.min(300, t.length())));
        }
    }

    @Extension
    @Symbol("http")
    public static class DescriptorImpl extends NotifierDescriptor {

        @NonNull
        @Override
        public String getDisplayName() {
            return "HTTP POST (JSON)";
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

        public FormValidation doCheckUrl(@QueryParameter String value) {
            String v = Util.fixEmptyAndTrim(value);
            if (v == null) {
                return FormValidation.error("The URL to post to");
            }
            if (!v.startsWith("https://") && !v.startsWith("http://")) {
                return FormValidation.error("An http:// or https:// URL");
            }
            return FormValidation.ok();
        }

        /** The "Send test message" button. */
        @POST
        public FormValidation doTestSend(
                @QueryParameter String url,
                @QueryParameter String credentialsId,
                @QueryParameter String team,
                @QueryParameter String channel,
                @QueryParameter String textField) {
            Jenkins.get().checkPermission(Jenkins.ADMINISTER);
            try {
                post(
                        Util.fixEmptyAndTrim(url),
                        Util.fixEmptyAndTrim(credentialsId),
                        Util.fixEmptyAndTrim(team),
                        Util.fixEmptyAndTrim(channel),
                        Util.fixEmptyAndTrim(textField),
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
