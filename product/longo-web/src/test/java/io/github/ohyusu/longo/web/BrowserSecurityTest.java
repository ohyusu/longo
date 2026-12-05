package io.github.ohyusu.longo.web;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class BrowserSecurityTest {
    @Test
    void fencesHostOriginAndUnauthenticatedSession() throws Exception {
        try (LongoWebServer server = new LongoWebServer()) {
            URI root = server.start();
            String origin = origin(root);
            HttpClient client = HttpClient.newHttpClient();

            assertThat(rawGet(root, "evil.example")).startsWith("HTTP/1.1 403");
            assertThat(rawGet(root.resolve("bootstrap.js"), "evil.example")).startsWith("HTTP/1.1 403");
            assertThat(post(client, root.resolve("_bootstrap"), "https://evil.example", token(server), "text/plain"))
                .isEqualTo(403);
            assertThat(post(client, root.resolve("_bootstrap"), "null", token(server), "text/plain")).isEqualTo(403);
            assertThat(post(client, root.resolve("_session"), origin, "", null)).isEqualTo(401);
        }
    }

    @Test
    void rejectsDnsRebindingNamesEvenWhenTheyReachTheLoopbackSocket() throws Exception {
        try (LongoWebServer server = new LongoWebServer()) {
            URI root = server.start();
            String attackerHost = "127.0.0.1.attacker.example:" + root.getPort();
            String ambiguousLocalhost = "localhost:" + root.getPort();

            assertThat(rawGet(root, attackerHost)).startsWith("HTTP/1.1 403");
            assertThat(rawGet(root, ambiguousLocalhost)).startsWith("HTTP/1.1 403");
            assertThat(
                    post(HttpClient.newHttpClient(), root.resolve("_bootstrap"),
                            "http://127.0.0.1.attacker.example:" + root.getPort(), token(server), "text/plain"))
                .isEqualTo(403);
        }
    }

    @Test
    void consumesOneBootstrapAndIssuesStrictHttpOnlyProcessSession() throws Exception {
        try (LongoWebServer server = new LongoWebServer()) {
            URI root = server.start();
            String origin = origin(root);
            String token = token(server);
            assertThat(token).hasSize(43).matches("[A-Za-z0-9_-]+");
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();

            HttpResponse<String> bootstrap = send(browser, root.resolve("_bootstrap"), origin, token, "text/plain");
            assertThat(bootstrap.statusCode()).isEqualTo(204);
            assertThat(bootstrap.headers().firstValue("X-CompileFlow-Instance")).contains(server.epoch());
            assertThat(bootstrap.headers().firstValue("Set-Cookie"))
                .hasValueSatisfying(cookie -> assertThat(cookie)
                    .contains(BrowserSecurity.SESSION_COOKIE + "_" + root.getPort() + "=")
                    .contains("Path=/")
                    .contains("HttpOnly")
                    .contains("SameSite=Strict")
                    .doesNotContain(token));
            assertThat(post(browser, root.resolve("_session"), origin, "", null)).isEqualTo(204);
            // A lost bootstrap response is idempotent only for the browser that
            // already received the process-scoped HttpOnly cookie.
            assertThat(post(browser, root.resolve("_bootstrap"), origin, token, "text/plain")).isEqualTo(204);
            assertThat(post(HttpClient.newHttpClient(), root.resolve("_bootstrap"), origin, token, "text/plain")).isEqualTo(
                    403);
        }
    }

    @Test
    void concurrentHostsKeepIndependentBrowserSessionsAndWebSocketAccess() throws Exception {
        CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();
        try (LongoWebServer first = new LongoWebServer();
                LongoWebServer second = new LongoWebServer()) {
            URI firstRoot = first.start();
            URI secondRoot = second.start();
            assertThat(post(browser, firstRoot.resolve("_bootstrap"), origin(firstRoot), token(first), "text/plain"))
                .isEqualTo(204);
            assertThat(post(browser, firstRoot.resolve("_session"), origin(firstRoot), "", null)).isEqualTo(204);

            assertThat(post(browser, secondRoot.resolve("_bootstrap"), origin(secondRoot), token(second), "text/plain"))
                .isEqualTo(204);
            assertThat(post(browser, secondRoot.resolve("_session"), origin(secondRoot), "", null)).isEqualTo(204);
            assertThat(post(browser, firstRoot.resolve("_session"), origin(firstRoot), "", null))
                .as("first Host session after the second Host bootstrap")
                .isEqualTo(204);
            assertWebSocketAccess(browser, firstRoot);
            assertWebSocketAccess(browser, secondRoot);
        }
    }

    @Test
    void rejectsOversizedMalformedAndStaleBootstrapCredentials() throws Exception {
        String staleToken;
        CookieManager staleCookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        HttpClient staleBrowser = HttpClient.newBuilder().cookieHandler(staleCookies).build();
        try (LongoWebServer first = new LongoWebServer()) {
            URI firstRoot = first.start();
            staleToken = token(first);
            assertThat(post(staleBrowser, firstRoot.resolve("_bootstrap"), origin(firstRoot), staleToken, "text/plain"))
                .isEqualTo(204);
        }
        try (LongoWebServer second = new LongoWebServer()) {
            URI root = second.start();
            String origin = origin(root);
            HttpClient client = HttpClient.newHttpClient();
            assertThat(post(staleBrowser, root.resolve("_session"), origin, "", null)).isEqualTo(401);
            assertThat(post(client, root.resolve("_bootstrap"), origin, staleToken, "text/plain")).isEqualTo(403);
            assertThat(post(client, root.resolve("_bootstrap"), origin, token(second), "application/json")).isEqualTo(
                    415);
            assertThat(post(client, root.resolve("_bootstrap"), origin, "x".repeat(513), "text/plain")).isEqualTo(413);
        }
    }

    @Test
    void shipsSelfOnlyCspAndNoCorsOrInlineExecutableContent() throws Exception {
        try (LongoWebServer server = new LongoWebServer()) {
            URI root = server.start();
            HttpResponse<String> index = HttpClient
                .newHttpClient()
                .send(HttpRequest.newBuilder(root).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(index.headers().firstValue("Content-Security-Policy"))
                .hasValueSatisfying(csp -> assertThat(csp)
                    .contains("default-src 'self'", "script-src 'self'", "style-src 'self'",
                            "style-src-elem 'self' 'unsafe-inline'", "style-src-attr 'unsafe-inline'",
                            "object-src 'none'", "worker-src 'self'", "frame-ancestors 'none'", "ws://127.0.0.1:"));
            assertThat(index.headers().firstValue("Content-Security-Policy"))
                .hasValueSatisfying(csp -> assertThat(csp)
                    .doesNotContain("script-src 'self' 'unsafe-inline'", "style-src 'self' 'unsafe-inline'"));
            assertThat(index.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
            assertThat(index.body())
                .contains("src=\"/bootstrap.js\"")
                .contains("href=\"/app.css\"")
                .doesNotContain("<style>", "http://", "https://");
        }
    }

    private static void assertWebSocketAccess(HttpClient browser, URI root) throws Exception {
        CompletableFuture<String> firstMessage = new CompletableFuture<>();
        WebSocket socket = browser
            .newWebSocketBuilder()
            .header("Origin", origin(root))
            .connectTimeout(Duration.ofSeconds(2))
            .buildAsync(URI.create("ws://" + root.getHost() + ":" + root.getPort() + "/_app"), new WebSocket.Listener() {
                private final StringBuilder partial = new StringBuilder();

                @Override
                public void onOpen(WebSocket webSocket) {
                    webSocket.request(1);
                }

                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    partial.append(data);
                    if (last) {
                        firstMessage.complete(partial.toString());
                        partial.setLength(0);
                    }
                    webSocket.request(1);
                    return null;
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error) {
                    firstMessage.completeExceptionally(error);
                }
            })
            .get(5, TimeUnit.SECONDS);
        try {
            socket.sendText("""
                    {"type":"client_hello","protocolVersion":1,"epoch":"","cursor":null,"capability":""}
                    """, true).get(5, TimeUnit.SECONDS);
            assertThat(JsonMapper.builder().build().readTree(firstMessage.get(5, TimeUnit.SECONDS)).get("type").stringValue())
                .isEqualTo("server_hello");
        } finally {
            socket.abort();
        }
    }

    private static String rawGet(URI root, String host) throws Exception {
        try (Socket socket = new Socket(root.getHost(), root.getPort())) {
            socket.setSoTimeout(2_000);
            OutputStream output = socket.getOutputStream();
            output.write(("GET " + root.getRawPath() + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            output.flush();
            try (InputStream input = socket.getInputStream()) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    private static int post(HttpClient client, URI uri, String origin, String body, String contentType) throws Exception {
        return send(client, uri, origin, body, contentType).statusCode();
    }

    private static HttpResponse<String> send(HttpClient client, URI uri, String origin, String body, String contentType)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).header("Origin", origin);
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String token(LongoWebServer server) {
        return server.bootstrapUri().getRawFragment().substring("token=".length());
    }

    private static String origin(URI root) {
        return root.getScheme() + "://" + root.getHost() + ":" + root.getPort();
    }
}
