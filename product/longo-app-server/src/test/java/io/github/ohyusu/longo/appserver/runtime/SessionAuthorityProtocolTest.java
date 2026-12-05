package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import io.github.ohyusu.longo.appserver.task.CodeSessionAuthority;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SessionAuthorityProtocolTest {
    @Test void modelProgressUsesTheOriginalTurnReadAuthorityAndRejectsForgedParameters() {
        var calls = new AtomicInteger();
        var authority = (CodeSessionAuthority) Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, args) -> {
                    assertEquals("modelProgress", method.getName());
                    var target = (AppSessionProtocol.TurnTargetParams) args[0];
                    assertEquals("original-scope", target.scope());
                    assertEquals("original-session", target.sessionId());
                    assertEquals("original-turn", target.turnId());
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of(
                            "apiVersion", "1", "turnRef", Map.of("sessionRef",
                                    Map.of("scope", target.scope(), "sessionId", target.sessionId()), "turnId", target.turnId()))));
                });
        var protocol = new SessionAuthorityProtocol(Optional.of(authority));
        String valid = "{\"jsonrpc\":\"2.0\",\"id\":\"preview\",\"method\":\"turn/modelProgress\",\"params\":{"
                + "\"scope\":\"original-scope\",\"sessionId\":\"original-session\",\"turnId\":\"original-turn\"}}";
        assertThrows(RuntimeException.class, () -> protocol.dispatch(ProtocolJson.request(
                valid.replace("\"turnId\":\"original-turn\"", "\"turnId\":\"original-turn\",\"actor\":\"admin\"")
                        .getBytes(StandardCharsets.UTF_8))));
        assertEquals(0, calls.get());
        byte[] response = protocol.dispatch(ProtocolJson.request(valid.getBytes(StandardCharsets.UTF_8))).toCompletableFuture().join();
        assertEquals(1, calls.get());
        String json = new String(response, StandardCharsets.UTF_8);
        assertTrue(json.contains("\"turnId\":\"original-turn\""));
        assertFalse(json.contains("\"preview\":"), "No preview remains a valid original-target observation");
        assertFalse(json.contains("\"status\""), "This observer cannot invent a terminal state");
    }

    @Test void contentReadRequiresExactBoundedOriginalReferenceBeforeAuthority() {
        var calls = new AtomicInteger();
        var authority = (CodeSessionAuthority)Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, args) -> {
                    assertEquals("content", method.getName());
                    var params = (AppSessionProtocol.SessionContentParams) args[0];
                    assertEquals("12", params.byteLength());
                    assertEquals("MESSAGE", params.kind());
                    calls.incrementAndGet();
                    return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of("observed", true)));
                });
        var protocol = new SessionAuthorityProtocol(Optional.of(authority));
        String valid = "{\"jsonrpc\":\"2.0\",\"id\":\"content\",\"method\":\"session/content\",\"params\":{"
                + "\"scope\":\"scope\",\"sessionId\":\"session\",\"kind\":\"MESSAGE\","
                + "\"contentRef\":\"sha256:" + "a".repeat(64) + "\",\"byteLength\":\"12\",\"maxBytes\":1024}}";
        for (String invalid : java.util.List.of(valid.replace("\"12\"", "12"), valid.replace("\"12\"", "\"012\""),
                valid.replace("\"12\"", "\"-1\""), valid.replace("MESSAGE", "PREPARED_CALL_VIEW"),
                valid.replace("1024", "0"), valid.replace("1024", "1048576"))) {
            assertThrows(RuntimeException.class, () -> protocol.dispatch(ProtocolJson.request(invalid.getBytes(StandardCharsets.UTF_8))));
        }
        assertEquals(0, calls.get());
        assertTrue(new String(protocol.dispatch(ProtocolJson.request(valid.getBytes(StandardCharsets.UTF_8))).toCompletableFuture().join(), StandardCharsets.UTF_8)
                .contains("\"observed\":true"));
        assertEquals(1, calls.get());
    }

    @Test void numericRevisionCannotBeCoercedIntoTheOriginalDecimalStringBeforeViewAuthority() {
        var calls = new AtomicInteger();
        var authority = (CodeSessionAuthority)Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, args) -> { calls.incrementAndGet(); throw new AssertionError("must reject before authority"); });
        var protocol = new SessionAuthorityProtocol(Optional.of(authority));
        var request = ProtocolJson.request(("{\"jsonrpc\":\"2.0\",\"id\":\"read\",\"method\":\"interaction/preparedView\",\"params\":{"
                + "\"scope\":\"scope\",\"sessionId\":\"session\",\"turnId\":\"turn\",\"interactionId\":\"interaction\","
                + "\"expectedRevision\":1,\"preparedCallRef\":\"sha256:" + "a".repeat(64)
                + "\",\"preparedCallViewRef\":\"sha256:" + "b".repeat(64) + "\"}}").getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () -> protocol.dispatch(request));
        assertEquals(0, calls.get());
    }
}
