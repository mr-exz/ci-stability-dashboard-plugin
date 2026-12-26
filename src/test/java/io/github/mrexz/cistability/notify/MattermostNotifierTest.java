package io.github.mrexz.cistability.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import hudson.util.Secret;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Against a fake Mattermost server: the three credential modes. */
@WithJenkins
class MattermostNotifierTest {

    private HttpServer server;
    private String base;
    private final List<String> calls = new CopyOnWriteArrayList<>();

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream o = ex.getResponseBody()) {
            o.write(b);
        }
    }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v4/users/login", ex -> {
            JSONObject b =
                    JSONObject.fromObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            calls.add("login " + b.getString("login_id"));
            if (!"s3cret".equals(b.getString("password"))) {
                reply(ex, 401, "{\"message\":\"bad login\"}");
                return;
            }
            ex.getResponseHeaders().add("Token", "session-token");
            reply(ex, 200, "{}");
        });
        server.createContext("/api/v4/teams/name/acme/channels/name/ci", ex -> {
            calls.add("channel " + ex.getRequestHeaders().getFirst("Authorization"));
            reply(ex, 200, "{\"id\":\"chan123\"}");
        });
        server.createContext("/api/v4/posts", ex -> {
            JSONObject b =
                    JSONObject.fromObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            calls.add("post " + ex.getRequestHeaders().getFirst("Authorization") + " " + b.getString("channel_id") + " "
                    + b.getString("message"));
            reply(ex, 201, "{}");
        });
        server.createContext("/hooks/abc", ex -> {
            JSONObject b =
                    JSONObject.fromObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            calls.add("hook " + b.optString("channel") + " " + b.getString("text"));
            reply(ex, 200, "ok");
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private static Notification note() {
        return new Notification(Notification.Kind.CRITICAL, "OK", "billing · Main — Red streak: 3", "", null);
    }

    @Test
    void usernamePasswordLogsInThenPosts(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "mm-user", "", "ci-bot", "s3cret"));
        new MattermostNotifier("mm", base + "/", "mm-user", "acme", "default").send(note(), "ci");
        assertEquals("login ci-bot", calls.get(0));
        assertEquals("channel Bearer session-token", calls.get(1));
        assertTrue(
                calls.get(2).startsWith("post Bearer session-token chan123 :red_circle: **CRITICAL**"), calls.get(2));
    }

    @Test
    void tokenPostsThroughTheApi(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new StringCredentialsImpl(CredentialsScope.GLOBAL, "mm-token", "", Secret.fromString("bot-tok")));
        new MattermostNotifier("mm", base, "mm-token", null, "chan999").send(note(), null); // no team: an id; default
        assertEquals(1, calls.size(), calls.toString());
        assertTrue(calls.get(0).startsWith("post Bearer bot-tok chan999 "), calls.get(0));
    }

    @Test
    void webhookUrlInTheSecret(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new StringCredentialsImpl(
                        CredentialsScope.GLOBAL, "mm-hook", "", Secret.fromString(base + "/hooks/abc")));
        new MattermostNotifier("mm", null, "mm-hook", null, null).send(note(), "town-square");
        assertTrue(calls.get(0).startsWith("hook town-square :red_circle:"), calls.toString());
    }

    @Test
    void clearErrors(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "bad", "", "ci-bot", "nope"));
        IOException e = assertThrows(
                IOException.class, () -> new MattermostNotifier("mm", base, "bad", "acme", "ci").send(note(), null));
        assertTrue(e.getMessage().contains("HTTP 401"), e.getMessage());
        e = assertThrows(
                IOException.class,
                () -> new MattermostNotifier("mm", base, "missing", "acme", "ci").send(note(), null));
        assertTrue(e.getMessage().contains("not found"), e.getMessage());
    }
}
