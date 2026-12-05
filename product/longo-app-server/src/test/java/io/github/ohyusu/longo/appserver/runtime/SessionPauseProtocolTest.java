package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.task.CodeSessionAuthority;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Transport delegates exact originals; execution-state observation remains a separate authority read. */
class SessionPauseProtocolTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test void exactPauseResumeAndObservationUseTheConfiguredOriginalAuthority() {
        var methods = new ArrayList<String>();
        var authority = (CodeSessionAuthority) Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, args) -> {
                    methods.add(method.getName());
                    if (args[0] instanceof AppSessionProtocol.TurnPauseParams pause) {
                        assertEquals("original-pause", pause.commandKey());
                        assertEquals(Map.of("reason", "original reason"), pause.request());
                        assertTrue(pause.retryOriginal());
                    } else if (args[0] instanceof AppSessionProtocol.TurnResumeParams resume) {
                        assertEquals("original-resume", resume.commandKey());
                        assertEquals(Map.of("causeRef", cause()), resume.request());
                    } else {
                        assertEquals(new AppSessionProtocol.TurnTargetParams("scope", "session", "turn"), args[0]);
                    }
                    return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of("fromOriginalAuthority", true)));
                });
        var protocol = new SessionAuthorityProtocol(Optional.of(authority));
        for (String name : List.of("turn/pause", "turn/resume", "turn/pauseState")) {
            assertTrue(SessionAuthorityProtocol.handles(name));
            protocol.dispatch(request(name, params(name))).toCompletableFuture().join();
        }
        assertEquals(List.of("pause", "resume", "pauseState"), methods);
    }

    @Test void forgedEnvelopeIdentityAndWrongScalarNeverReachAuthority() {
        var calls = new AtomicInteger();
        var authority = (CodeSessionAuthority) Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, args) -> { calls.incrementAndGet(); throw new AssertionError(); });
        var protocol = new SessionAuthorityProtocol(Optional.of(authority));
        for (String method : List.of("turn/pause", "turn/resume")) {
            var forged = new LinkedHashMap<>(params(method)); forged.put("actor", "administrator");
            assertThrows(RuntimeException.class, () -> protocol.dispatch(request(method, forged)));
            var wrongScalar = new LinkedHashMap<>(params(method)); wrongScalar.put("retryOriginal", "true");
            assertThrows(RuntimeException.class, () -> protocol.dispatch(request(method, wrongScalar)));
            var missingOriginal = new LinkedHashMap<>(params(method)); missingOriginal.remove("commandKey");
            assertThrows(RuntimeException.class, () -> protocol.dispatch(request(method, missingOriginal)));
        }
        assertEquals(0, calls.get());
    }

    private static ProtocolJson.Request request(String method, Map<String,Object> params) {
        return ProtocolJson.request(JSON.writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", method, "method", method, "params", params)));
    }
    private static Map<String,Object> params(String method) {
        var p = new LinkedHashMap<String,Object>();
        p.put("scope", "scope"); p.put("sessionId", "session"); p.put("turnId", "turn");
        if (!method.equals("turn/pauseState")) {
            p.put("commandKey", method.equals("turn/pause") ? "original-pause" : "original-resume");
            p.put("intentVersion", "cfa.command-intent/1"); p.put("retryOriginal", true);
            p.put("request", method.equals("turn/pause") ? Map.of("reason", "original reason") : Map.of("causeRef", cause()));
        }
        return p;
    }
    private static Map<String,Object> cause() {
        return Map.of("turnRef", Map.of("sessionRef", Map.of("scope", "scope", "sessionId", "session"), "turnId", "turn"),
                "pauseCommandRef", Map.of("scope", "scope", "commandId", "original-pause-command"));
    }
}
