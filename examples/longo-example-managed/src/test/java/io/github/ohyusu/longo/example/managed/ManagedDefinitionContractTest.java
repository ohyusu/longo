package io.github.ohyusu.longo.example.managed;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.material.CredentialRef;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Application contracts only. Actual JAR publication and SDK/HTTP consumption run in the installed package.
 */
class ManagedDefinitionContractTest {
    @Test
    void exactReadDefinitionRoundTripsWithoutLosingCatalogAndIsDefensive() {
        Map<String, ReadReleaseSpec.Document> input = new LinkedHashMap<>();
        input.put("intro", new ReadReleaseSpec.Document("指南", "Exact published text\n第二行"));
        ReadReleaseSpec original = read(input);
        byte[] bytes = original.bytes();
        input.clear();
        assertEquals(original, ReadReleaseSpec.read(bytes));
        assertArrayEquals(bytes, ReadReleaseSpec.read(bytes).bytes());
        assertEquals(1, original.documents().size());
        assertThrows(UnsupportedOperationException.class, () -> original.documents().clear());
    }

    @Test
    void strictSpecsRejectUnknownFieldsNoncanonicalAndNumericCounts() {
        ReadReleaseSpec original = read(Map.of("intro", new ReadReleaseSpec.Document("Title", "Text")));
        String json = new String(original.bytes(), StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> ReadReleaseSpec.read(utf8(" " + json)));
        assertThrows(IllegalArgumentException.class, () -> ReadReleaseSpec.read(
                utf8(json.replaceFirst("\\{", "{\"secret\":\"not-allowed\","))));
        assertThrows(IllegalArgumentException.class, () -> ReadReleaseSpec.read(
                utf8(json.replace("\"modelResponseWindowMillis\":\"30000\"", "\"modelResponseWindowMillis\":30000"))));
        assertThrows(IllegalArgumentException.class, () -> ReadReleaseSpec.read(
                utf8(json.replace("\"toolTimeoutMillis\":\"5000\"", "\"toolTimeoutMillis\":\"0\""))));
    }

    @Test
    void endpointContainsNoSecretLocatorAndHttpIsExplicitLoopbackOnly() {
        for (String endpoint :
                new String[] {"https://user:secret@example.test/v1", "https://example.test/v1?api_key=secret",
                "https://example.test/v1#secret", "http://example.test/v1",
                "file:///secret", "https://example.test/a/../v1"}) {
            assertThrows(IllegalArgumentException.class, () -> model(endpoint));
        }
        assertTrue(model("https://example.test/v1").usesHttps());
        assertFalse(model("http://127.0.0.1:8080/v1").usesHttps());
        assertFalse(model("http://[::1]:8080/v1").usesHttps());
    }

    @Test
    void reopeningTheSameReleaseKeepsModelIdentityWithoutSharingItAcrossPublications() {
        var endpoint = model("https://example.test/v1");
        var release = "sha256:" + "1".repeat(64);
        try (var first = ModelResources.open(endpoint, 30000, release, "fixture-first");
                var reopened = ModelResources.open(endpoint, 30000, release, "fixture-rotated");
                var other = ModelResources.open(endpoint, 30000, "sha256:" + "2".repeat(64), "fixture-first")) {
            var scope = first.model.executionScope().orElseThrow();
            assertEquals(scope, reopened.model.executionScope().orElseThrow());
            assertNotEquals(scope, other.model.executionScope().orElseThrow());
        }
    }

    @Test
    void ordersDefinitionRetainsExactTargetAndOriginalBusinessNamespaceWithoutSecrets() {
        OrdersReleaseSpec original = new OrdersReleaseSpec("1", "Use exact approval", source(),
                new ScopeContext("target", "tenant", "application"), "account", "refund",
                model("https://example.test/v1"), new CredentialRef("credentials", "target-broker"), 30000, 5000, 120000);
        assertEquals(original, OrdersReleaseSpec.read(original.bytes()));
        String json = new String(original.bytes(), StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> OrdersReleaseSpec.read(
                utf8(json.replace("\"approvalWindowMillis\":\"120000\"", "\"approvalWindowMillis\":\"86400001\""))));
        assertThrows(IllegalArgumentException.class, () -> OrdersReleaseSpec.read(
                utf8(json.replace("\"refund\"", "\"refund/other\""))));
    }

    @Test
    void ordersRejectMismatchedSourceAndTargetBeforePublication() {
        for (var target : new ScopeContext[]{new ScopeContext("target", "other", "application"),
                new ScopeContext("target", "tenant", "other")}) {
            assertThrows(IllegalArgumentException.class, () -> new OrdersReleaseSpec("1", "Approve", source(),
                    target, "account", "refund", model("https://example.test/v1"),
                    new CredentialRef("credentials", "target-broker"), 30000, 5000, 120000));
        }
    }

    @Test
    void connectionAcquisitionConsumesTheReadTimeout() {
        var spec = new OrdersReleaseSpec("1", "Approve", source(), new ScopeContext("target", "tenant", "application"),
                "account", "refund", model("https://example.test/v1"),
                new CredentialRef("credentials", "target-broker"), 30000, 100, 120000);
        var borrowed = new AtomicInteger();
        var connection = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                    if (method.getName().equals("abort") || method.getName().equals("close")) return null;
                    throw new AssertionError("Expired connection was used: " + method.getName());
                });
        var database = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[]{DataSource.class}, (proxy, method, args) -> {
                    assertEquals("getConnection", method.getName());
                    borrowed.incrementAndGet();
                    Thread.sleep(130);
                    return connection;
                });
        var invocation = new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"),
                OrdersDefinition.READ_TOOL, ToolInput.json("{\"orderId\":\"O1\"}"), Map.of());
        var result = OrdersDefinition.lookup(spec, database, null, null, invocation, Instant.now().plusSeconds(5));
        assertEquals(1, borrowed.get());
        assertEquals("order.deadline", result.errorCode());
    }

    @Test
    void actualReadToolReturnsOnlyExactPublishedDocumentAndNeverResolvesLocators() {
        ReadReleaseSpec spec = read(Map.of("intro", new ReadReleaseSpec.Document("Original title", "Original text")));
        ToolResult result = ReadDefinition.lookup(spec, invocation("{\"documentId\":\"intro\"}"));
        assertEquals(ToolResult.Outcome.SUCCEEDED, result.outcome());
        assertEquals("{\"documentId\":\"intro\",\"text\":\"Original text\",\"title\":" + "\"Original title\"}",
                result.structuredJson().orElseThrow());
        for (String id : new String[] {"missing", "../../private", "https://example.test/private"}) {
            ToolResult denied = ReadDefinition.lookup(spec, invocation("{\"documentId\":\"" + id + "\"}"));
            assertEquals(ToolResult.Outcome.KNOWN_FAILURE, denied.outcome());
            assertEquals("document.not-found", denied.errorCode());
            assertTrue(denied.structuredJson().isEmpty());
        }
    }

    @Test
    void actualReadToolRejectsExtraOrDuplicateInputAndNeverAcceptsCallerText() {
        ReadReleaseSpec spec = read(Map.of("intro", new ReadReleaseSpec.Document("Title", "Published")));
        for (String raw :
                new String[] {"{\"documentId\":\"intro\",\"text\":\"Injected\"}",
                "{\"documentId\":\"intro\",\"documentId\":\"other\"}", "{\"documentId\":7}",
                "[]", "{"}) {
            ToolResult result = ReadDefinition.lookup(spec, invocation(raw));
            assertEquals(ToolResult.Outcome.KNOWN_FAILURE, result.outcome());
            assertEquals("document.invalid-input", result.errorCode());
            assertTrue(result.structuredJson().isEmpty());
        }
    }

    private static ReadReleaseSpec read(Map<String, ReadReleaseSpec.Document> docs) {
        return new ReadReleaseSpec("1", "Read published documents", source(), model("https://example.test/v1"), docs,
                30000, 5000);
    }

    private static ScopeContext source() {
        return new ScopeContext("source", "tenant", "application");
    }

    private static ManagedModelSpec model(String endpoint) {
        return new ManagedModelSpec(endpoint, "model", "provider", "provider-account",
                new CredentialRef("credentials", "model-key"));
    }

    private static ToolInvocation invocation(String raw) {
        return new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), ReadDefinition.TOOL,
                ToolInput.json(raw), Map.of());
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
