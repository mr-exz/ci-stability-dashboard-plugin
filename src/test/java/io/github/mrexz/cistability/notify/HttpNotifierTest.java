package io.github.mrexz.cistability.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.sun.net.httpserver.HttpServer;
import hudson.util.Secret;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Against a fake relay: URL placeholders, Basic / Bearer / no authentication, the message field. */
@WithJenkins
class HttpNotifierTest {

    private HttpServer server;
    private String base;
    private final List<String> calls = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI().getRawPath() + " "
                    + ex.getRequestHeaders().getFirst("Authorization") + " " + body);
            int status = ex.getRequestURI().getPath().contains("denied") ? 403 : 200;
            byte[] b = (status == 200 ? "ok" : "{\"error\":\"denied\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(b);
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private static Notification note() {
        return new Notification(Notification.Kind.WARNING, "OK", "billing · Main — Build time: 45m 00s", "", null);
    }

    private HttpNotifier relay(String credentialsId) {
        HttpNotifier n = new HttpNotifier("relay", base + "/v1/team/{team}/channel/{channel}");
        n.setCredentialsId(credentialsId);
        n.setTeam("acme");
        n.setChannel("ci-notifications");
        return n;
    }

    @Test
    void basicAuthAndPlaceholders(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "relay-up", "", "ci-bot", "s3cret"));
        relay("relay-up").send(note(), null); // the default channel
        relay("relay-up").send(note(), "team alerts"); // the target's channel, encoded
        String basic = "Basic " + Base64.getEncoder().encodeToString("ci-bot:s3cret".getBytes(StandardCharsets.UTF_8));
        assertTrue(calls.get(0).startsWith("POST /v1/team/acme/channel/ci-notifications " + basic + " "), calls.get(0));
        JSONObject body =
                JSONObject.fromObject(calls.get(0).substring(calls.get(0).indexOf('{')));
        assertTrue(body.getString("text").startsWith(":warning: **WARNING**"), body.toString());
        assertTrue(calls.get(1).startsWith("POST /v1/team/acme/channel/team%20alerts "), calls.get(1));
    }

    @Test
    void bearerTokenNoAuthAndTheMessageField(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new StringCredentialsImpl(CredentialsScope.GLOBAL, "relay-tok", "", Secret.fromString("tok")));
        relay("relay-tok").send(note(), null);
        assertTrue(calls.get(0).contains(" Bearer tok "), calls.get(0));

        HttpNotifier plain = new HttpNotifier("hook", base + "/hook");
        plain.setTextField("message");
        plain.send(note(), null);
        assertTrue(calls.get(1).startsWith("POST /hook null {\"message\":"), calls.get(1));
    }

    @Test
    void clearErrors(JenkinsRule j) throws Exception {
        IOException e =
                assertThrows(IOException.class, () -> new HttpNotifier("x", base + "/denied").send(note(), null));
        assertTrue(e.getMessage().contains("HTTP 403"), e.getMessage());
        HttpNotifier noChannel = new HttpNotifier("x", base + "/c/{channel}");
        e = assertThrows(IOException.class, () -> noChannel.send(note(), null));
        assertEquals("the URL has {channel} but no channel is set", e.getMessage());
        e = assertThrows(IOException.class, () -> relay("missing").send(note(), null));
        assertTrue(e.getMessage().contains("not found"), e.getMessage());
    }
}
