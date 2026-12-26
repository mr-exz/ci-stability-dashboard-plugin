package io.github.mrexz.cistability;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.ProxyConfiguration;
import hudson.model.Item;
import hudson.security.ACL;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSON;
import net.sf.json.JSONException;
import net.sf.json.JSONSerializer;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;

/**
 * Read-only JSON GETs against a REST API (Bitbucket, Jira), through the Jenkins proxy. Username with password is
 * sent as HTTP Basic authentication, Secret text as a Bearer token.
 */
final class RestClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** A 404: the resource (or the API, e.g. no Jira integration in Bitbucket) does not exist. */
    static final class NotFoundException extends IOException {
        private static final long serialVersionUID = 1L;

        NotFoundException(String message) {
            super(message);
        }
    }

    private final String base;

    @CheckForNull
    private final String authorization;

    RestClient(@NonNull String baseUrl, @CheckForNull StandardCredentials credentials) throws IOException {
        this.base = baseUrl.replaceAll("/+$", "");
        this.authorization = authorization(credentials);
    }

    @CheckForNull
    static String authorization(@CheckForNull StandardCredentials c) throws IOException {
        if (c == null) {
            return null;
        }
        if (c instanceof StandardUsernamePasswordCredentials up) {
            String pair = up.getUsername() + ":" + up.getPassword().getPlainText();
            return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
        }
        if (c instanceof StringCredentials s) {
            return "Bearer " + s.getSecret().getPlainText().trim();
        }
        throw new IOException("credentials '" + c.getId() + "' must be Username with password or Secret text");
    }

    /**
     * Credentials by id, as the item (e.g. a multibranch project: its folder credentials too) or, without an
     * item, Jenkins sees them. Null when there is no such id.
     */
    @CheckForNull
    static StandardCredentials lookup(@NonNull String id, @CheckForNull Item context) {
        List<StandardCredentials> all = context == null
                ? CredentialsProvider.lookupCredentialsInItemGroup(
                        StandardCredentials.class, Jenkins.get(), ACL.SYSTEM2, List.of())
                : CredentialsProvider.lookupCredentialsInItem(
                        StandardCredentials.class, context, ACL.SYSTEM2, List.of());
        return CredentialsMatchers.firstOrNull(all, CredentialsMatchers.withId(id));
    }

    @NonNull
    String base() {
        return base;
    }

    /** GET {@code base + path} (path with its query, already encoded) and parse the JSON answer. */
    @NonNull
    JSON get(@NonNull String path) throws IOException, InterruptedException {
        URI uri;
        try {
            uri = URI.create(base + path);
        } catch (IllegalArgumentException e) {
            throw new IOException("not a valid URL: " + base + path, e);
        }
        HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        if (authorization != null) {
            b.header("Authorization", authorization);
        }
        HttpResponse<String> rsp = ProxyConfiguration.newHttpClient()
                .send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (rsp.statusCode() == 404) {
            throw new NotFoundException("GET " + uri.getPath() + " -> HTTP 404");
        }
        String body = rsp.body() == null ? "" : rsp.body();
        if (rsp.statusCode() / 100 != 2) {
            throw new IOException("GET " + uri.getPath() + " -> HTTP " + rsp.statusCode() + ": "
                    + body.substring(0, Math.min(300, body.length())));
        }
        try {
            return JSONSerializer.toJSON(body);
        } catch (JSONException e) {
            throw new IOException("GET " + uri.getPath() + ": not JSON", e);
        }
    }

    /** URL path segment encoding (spaces as %20, not +). */
    @NonNull
    static String enc(@NonNull String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
