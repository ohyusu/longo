package io.github.ohyusu.longo.web;

import org.junit.jupiter.api.Test;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LongoWebServerTest {
    @Test
    void servesBundledSurfaceAndHealthFromIpv4Loopback() throws Exception {
        try (LongoWebServer server = new LongoWebServer()) {
            URI uri = server.start();
            assertThat(uri.getHost()).isEqualTo(LongoWebServer.LOOPBACK_HOST);
            assertThat(InetAddress.getByName(uri.getHost()).isLoopbackAddress()).isTrue();
            assertThat(uri.getPort()).isPositive();

            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> index =
                    client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(index.statusCode()).isEqualTo(HttpURLConnection.HTTP_OK);
            assertThat(index.body()).contains("Longo Code").contains("id=\"root\"").contains(
                    "src=\"/bootstrap.js\"");
            assertThat(index.headers().firstValue("Content-Security-Policy"))
                .hasValueSatisfying(value -> assertThat(value)
                    .contains("default-src 'self'", "script-src 'self'", "style-src 'self'",
                            "style-src-elem 'self' 'unsafe-inline'", "style-src-attr 'unsafe-inline'",
                            "frame-ancestors 'none'"));

            HttpResponse<String> renderer = client.send(HttpRequest
                        .newBuilder(uri.resolve("bootstrap.js")).timeout(Duration.ofSeconds(5))
                        .GET()
                        .build(), HttpResponse.BodyHandlers.ofString());
            assertThat(renderer.statusCode()).isEqualTo(HttpURLConnection.HTTP_OK);
            assertThat(renderer.body()).contains("Longo Code");

            HttpResponse<String> health = client.send(HttpRequest.newBuilder(uri.resolve("health")).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(health.statusCode()).isEqualTo(HttpURLConnection.HTTP_OK);
            assertThat(health.body()).isEqualTo("{\"status\":\"ok\",\"surface\":\"web\"}");
        }
    }

    @Test
    void servesCurrentBundledBytesWhenBrowsersSendCachedValidators() throws Exception {
        try (LongoWebServer server = new LongoWebServer()) {
            URI root = server.start();
            URI script = root.resolve("bootstrap.js");
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<byte[]> original = client.send(
                    HttpRequest.newBuilder(script).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            String previousTag = original.headers().firstValue("ETag").orElseThrow();
            String futureDate = "Tue, 01 Jan 2030 00:00:00 GMT";
            for (String method : List.of("GET", "HEAD")) {
                for (var validators : List.of(
                        Map.of("If-None-Match", previousTag),
                        Map.of("If-Modified-Since", futureDate),
                        Map.of("If-None-Match", previousTag, "If-Modified-Since", futureDate))) {
                    var request = HttpRequest.newBuilder(script).timeout(Duration.ofSeconds(5))
                            .method(method, HttpRequest.BodyPublishers.noBody());
                    validators.forEach(request::header);
                    var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    assertThat(response.statusCode()).isEqualTo(HttpURLConnection.HTTP_OK);
                    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
                    assertThat(response.body()).isEqualTo(method.equals("HEAD") ? new byte[0] : original.body());
                }
            }
        }
    }

    @Test
    void cannotStartTwiceOrRestartAfterClose() {
        LongoWebServer server = new LongoWebServer();
        try (server) {
            server.start();
            assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class).hasMessageContaining(
                    "already started");
        }
        assertThatThrownBy(server::start).isInstanceOf(IllegalStateException.class).hasMessageContaining(
                "already started");
    }

    @Test
    void appProtocolFailureSummaryRetainsBoundedSanitizedLocalEvidence() {
        IllegalStateException root = new IllegalStateException("retained\u0000root reason");
        IllegalArgumentException outer = new IllegalArgumentException("factory failed", root);

        assertThat(LongoWebServer.appProtocolFailureSummary(outer))
            .isEqualTo(
                    "java.lang.IllegalArgumentException: factory failed <- " + "java.lang.IllegalStateException: retained�root reason");

        String bounded =
                LongoWebServer.appProtocolFailureSummary(new IllegalStateException("x".repeat(2_000)));
        assertThat(bounded).hasSize(1_536).doesNotContain("\u0000");
    }
}
