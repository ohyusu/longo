package io.github.ohyusu.longo.http;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.management.ManagementError;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Transport-only tests: endpoint doubles do not prove policy transactions or commit recovery.
 */
class ManagementHttpServerTest {
    private static final String POLICY = "/v1/management/release-admission-policy";
    private static final String COMMAND = "/v1/management/commands/";
    private static final IntentActor ACTOR = new IntentActor("issuer", "operator", ActorKind.HUMAN);
    private static final byte[] RESULT = utf8("{\"original\":\"exact-bytes\"}");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void routesPreserveOriginalKeyAndJsonBytesAndReturnEndpointBytesUnchanged() throws Exception {
        List<ManagementEndpoint.Request> calls = new CopyOnWriteArrayList<>();
        try (var server = server((principal, request, current) -> {
                    assertEquals(operator(), principal);
                    assertTrue(current.test(ManagementHttpHandler.permission(request.operation())));
                    calls.add(request);
                    return new ManagementEndpoint.Response(200, RESULT);
                }, token -> token.equals("operator") ? Optional.of(operator()) : Optional.empty())) {
            String original = " { \"expectedRevision\" : \"1\" } ";
            HttpResponse<byte[]> put = send(server, "PUT", POLICY, "operator", original, "Idempotency-Key",
                    "original-key", "Content-Type", "application/json; charset=utf-8");
            assertEquals(200, put.statusCode());
            assertArrayEquals(RESULT, put.body());
            assertEquals("no-store", put.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals("nosniff", put.headers().firstValue("X-Content-Type-Options").orElseThrow());
            assertEquals(ManagementEndpoint.Operation.REPLACE_POLICY, calls.get(0).operation());
            assertEquals(Optional.of("original-key"), calls.get(0).key());
            assertArrayEquals(utf8(original), calls.get(0).body().orElseThrow().bytes());
            assertEquals(200, send(server, "GET", POLICY, "operator", null).statusCode());
            assertEquals(200, send(server, "GET", COMMAND + "original-key", "operator", null).statusCode());
            assertEquals(ManagementEndpoint.Operation.CURRENT_POLICY, calls.get(1).operation());
            assertTrue(calls.get(1).key().isEmpty());
            assertEquals(ManagementEndpoint.Operation.COMMAND, calls.get(2).operation());
            assertEquals(Optional.of("original-key"), calls.get(2).key());
        }
    }

    @Test
    void managementRequiresItsOwnAuthenticatorAndActionWithoutBorrowingBusinessPermission() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ManagementEndpoint endpoint =
                (p, r, c) -> {
            calls.incrementAndGet();
            return new ManagementEndpoint.Response(200, RESULT);
        };
        var reader =
                new ManagementPrincipal("tenant", "app", ACTOR, Set.of(ManagementPrincipal.Permission.READ_OPERATIONS));
        try (var server = server(endpoint, token -> token.equals("reader") ? Optional.of(reader) : Optional.empty())) {
            assertError(send(server, "GET", POLICY, "business", null), 401, ManagementError.Code.UNAUTHENTICATED);
            assertEquals(200, send(server, "GET", POLICY, "reader", null).statusCode());
            assertError(send(server, "PUT", POLICY, "reader", "{}", "Idempotency-Key", "k", "Content-Type",
                            "application/json"), 403, ManagementError.Code.FORBIDDEN);
            assertEquals(1, calls.get());
        }
        SessionEndpoint business =
                (p, r, c) -> {
            fail("Management route reached business endpoint");
            return null;
        };
        try (var server = new SessionHttpServer(business, businessAuth(), address(), 2, 8)) {
            assertEquals(404, send(server, "GET", POLICY, "business", null).statusCode());
        }
        assertEquals(1, calls.get());
    }

    @Test
    void currentAuthorityRechecksPermissionAndExactStableIdentityAfterInitialAuthentication() throws Exception {
        AtomicReference<ManagementPrincipal> current = new AtomicReference<>(operator());
        List<ManagementPrincipal> replacements = new ArrayList<>();
        replacements.add(new ManagementPrincipal("tenant", "app", ACTOR, Set.of()));
        replacements.add(new ManagementPrincipal("other-tenant", "app", ACTOR, operator().permissions()));
        replacements.add(new ManagementPrincipal("tenant", "other-app", ACTOR, operator().permissions()));
        replacements.add(
                new ManagementPrincipal("tenant", "app", new IntentActor("issuer", "other", ActorKind.HUMAN),
                        operator().permissions()));
        for (var replacement : replacements) {
            current.set(operator());
            try (var server = server((p, r, authorization) -> {
                current.set(replacement);
                assertFalse(authorization.test(ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY));
                return new ManagementEndpoint.Response(403,
                        ManagementCodec
                            .error(
                                    new ManagementError(ManagementError.Code.FORBIDDEN,
                                            ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, r.key()))
                            .bytes());
            }, token -> Optional.of(current.get()))) {
                assertError(send(server, "PUT", POLICY, "operator", "{}", "Idempotency-Key", "k", "Content-Type",
                                "application/json"), 403, ManagementError.Code.FORBIDDEN);
            }
        }
    }

    @Test
    void invalidFramingNeverCallsEndpointAndCannotSelectDomainOrAuthority() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (var server = server((p, r, c) -> {
            calls.incrementAndGet();
            return new ManagementEndpoint.Response(200, RESULT);
        }, token -> Optional.of(operator()))) {
            assertError(send(server, "PUT", POLICY, "operator", "{}", "Content-Type", "application/json"), 400,
                    ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "PUT", POLICY, "operator", "{}", "Idempotency-Key", "one", "Idempotency-Key", "two",
                            "Content-Type", "application/json"), 400, ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "PUT", POLICY, "operator", "{}", "Idempotency-Key", "one", "Content-Type",
                            "text/plain"), 415, ManagementError.Code.UNSUPPORTED_MEDIA_TYPE);
            assertError(send(server, "PUT", POLICY, "operator", "{\"x\":1,\"x\":2}", "Idempotency-Key", "one",
                            "Content-Type", "application/json"), 400, ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "PUT", POLICY, "operator", " ".repeat(ManagementCodec.MAX_BYTES + 1),
                            "Idempotency-Key", "one", "Content-Type", "application/json"), 413,
                    ManagementError.Code.REQUEST_TOO_LARGE);
            assertError(send(server, "GET", POLICY + "?domain=other", "operator", null), 400,
                    ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "GET", POLICY, "operator", null, "Origin", "https://example.invalid"), 403,
                    ManagementError.Code.FORBIDDEN);
            assertError(send(server, "GET", POLICY, "operator", "{}"), 400, ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "GET", POLICY, "operator", null, "Idempotency-Key", "one"), 400,
                    ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "GET", COMMAND + "encoded%2Dkey", "operator", null), 400,
                    ManagementError.Code.INVALID_REQUEST);
            for (String dot : List.of(".", "..")) {
                assertError(send(server, "PUT", POLICY, "operator", "{}", "Idempotency-Key", dot, "Content-Type",
                                "application/json"), 400, ManagementError.Code.INVALID_REQUEST);
                assertThrows(IllegalArgumentException.class, () -> new ManagementEndpoint.Request(ManagementEndpoint.Operation.COMMAND,
                        Optional.of(dot), Optional.empty()));
            }
            assertEquals(0, calls.get());
        }
    }

    @Test
    void endpointFailureRetainsUnknownAdmissionAndOriginalKeyWithoutLeakingException() throws Exception {
        AtomicInteger invoked = new AtomicInteger();
        try (var server = server((p, r, c) -> {
            invoked.incrementAndGet();
            throw new IllegalStateException("secret-driver-material");
        }, token -> Optional.of(operator()))) {
            var response = send(server, "PUT", POLICY, "operator", "{}", "Idempotency-Key", "recover-me", "Content-Type",
                    "application/json");
            assertError(response, 500, ManagementError.Code.INTERNAL_ERROR);
            var failure = ManagementCodec.readError(response.body());
            assertEquals(ManagementError.AdmissionKnowledge.UNKNOWN, failure.admissionKnowledge());
            assertEquals(Optional.of("recover-me"), failure.commandKey());
            assertFalse(new String(response.body(), StandardCharsets.UTF_8).contains("secret-driver-material"));
            assertEquals(1, invoked.get());
        }
    }

    @Test
    void dependencyReadUsesAnExactReleaseAndIndependentReadPermissionWithoutACommandKey() throws Exception {
        String release = "sha256:" + "a".repeat(64);
        String route = "/v1/management/releases/" + release + "/dependencies";
        List<ManagementEndpoint.Request> requests = new CopyOnWriteArrayList<>();
        var reader =
                new ManagementPrincipal("tenant", "app", ACTOR, Set.of(ManagementPrincipal.Permission.READ_OPERATIONS));
        var updater = new ManagementPrincipal("tenant", "app", ACTOR,
                Set.of(ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY));
        try (var server = server((principal, request, current) -> {
                    assertEquals(reader, principal);
                    assertTrue(current.test(ManagementPrincipal.Permission.READ_OPERATIONS));
                    requests.add(request);
                    return new ManagementEndpoint.Response(200, RESULT);
                },
                token -> token.equals("reader")
                ? Optional.of(reader)
                : token.equals("updater") ? Optional.of(updater) : Optional.empty())) {
            assertError(send(server, "GET", route, "business", null), 401, ManagementError.Code.UNAUTHENTICATED);
            assertError(send(server, "GET", route, "updater", null), 403, ManagementError.Code.FORBIDDEN);
            var result = send(server, "GET", route, "reader", null);
            assertEquals(200, result.statusCode());
            assertArrayEquals(RESULT, result.body());
            assertEquals("no-store", result.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(1, requests.size());
            var request = requests.get(0);
            assertEquals(ManagementEndpoint.Operation.RELEASE_DEPENDENCIES, request.operation());
            assertEquals(Optional.of(release), request.releaseRef());
            assertTrue(request.key().isEmpty());
            assertTrue(request.body().isEmpty());
        }
    }

    @Test
    void dependencyReadRejectsRouteAliasesMixedCommandFramingAndMutationMethods() throws Exception {
        String release = "sha256:" + "a".repeat(64);
        String route = "/v1/management/releases/" + release + "/dependencies";
        AtomicInteger calls = new AtomicInteger();
        try (var server = server((p, r, c) -> {
            calls.incrementAndGet();
            return new ManagementEndpoint.Response(200, RESULT);
        }, token -> Optional.of(operator()))) {
            for (String malformed :
                    List.of(route.replace("sha256:", "sha256%3A"), route.replace("sha256:", "SHA256:"),
                            "/v1/management/releases/dependencies", "/v1/management/releases//dependencies",
                            "/v1/management/releases/sha256:short/dependencies", route + "?domain=other")) {
                assertError(send(server, "GET", malformed, "operator", null), 400, ManagementError.Code.INVALID_REQUEST);
            }
            assertError(send(server, "GET", route, "operator", "{}"), 400, ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "GET", route, "operator", null, "Idempotency-Key", "key"), 400,
                    ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "PUT", route, "operator", "{}", "Idempotency-Key", "key", "Content-Type",
                            "application/json"), 404, ManagementError.Code.NOT_FOUND);
            assertError(send(server, "GET", route + "/extra", "operator", null), 404, ManagementError.Code.NOT_FOUND);
            assertEquals(0, calls.get());
        }
        assertThrows(IllegalArgumentException.class, () -> new ManagementEndpoint.Request(ManagementEndpoint.Operation.RELEASE_DEPENDENCIES,
                Optional.empty(), Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> new ManagementEndpoint.Request(ManagementEndpoint.Operation.RELEASE_DEPENDENCIES,
                Optional.of("key"), Optional.empty(), Optional.of(release)));
        assertThrows(IllegalArgumentException.class, () -> new ManagementEndpoint.Request(ManagementEndpoint.Operation.CURRENT_POLICY,
                Optional.empty(), Optional.empty(), Optional.of(release)));
    }

    @Test
    void revocationAndEligibilityRoutesRetainTheirExactIndependentFraming() throws Exception {
        String release = "sha256:" + "c".repeat(64);
        String route = "/v1/management/release-execution-revocations";
        String eligibility = "/v1/management/releases/" + release + "/execution-eligibility";
        String original = " { \"schema\":\"compileflow-agent.release-execution-revocation-request/v1\","
                + "\"expectedExecutionRevision\":\"0\",\"releaseRef\":\"" + release + "\" } ";
        List<ManagementEndpoint.Request> calls = new CopyOnWriteArrayList<>();
        try (var server = server((principal, request, current) -> {
            assertTrue(current.test(ManagementHttpHandler.permission(request.operation())));
            calls.add(request);
            return new ManagementEndpoint.Response(200, RESULT);
        }, token -> Optional.of(operator()))) {
            var post = send(server, "POST", route, "operator", original,
                    "Idempotency-Key", "revoke-original", "Content-Type", "application/json");
            assertEquals(200, post.statusCode());
            assertArrayEquals(RESULT, post.body());
            var command = calls.get(0);
            assertEquals(ManagementEndpoint.Operation.REVOKE_RELEASE_EXECUTION, command.operation());
            assertEquals(Optional.of("revoke-original"), command.key());
            assertArrayEquals(utf8(original), command.body().orElseThrow().bytes());
            assertTrue(command.releaseRef().isEmpty());
            assertEquals(200, send(server, "GET", eligibility, "operator", null).statusCode());
            var read = calls.get(1);
            assertEquals(ManagementEndpoint.Operation.RELEASE_EXECUTION_ELIGIBILITY, read.operation());
            assertEquals(Optional.of(release), read.releaseRef());
            assertTrue(read.key().isEmpty());
            assertTrue(read.body().isEmpty());
            assertError(send(server, "POST", route, "operator", "{}", "Content-Type", "application/json"),
                    400, ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "GET", eligibility, "operator", "{}"),
                    400, ManagementError.Code.INVALID_REQUEST);
            assertError(send(server, "GET", eligibility.replace("sha256:", "sha256%3A"), "operator", null),
                    400, ManagementError.Code.INVALID_REQUEST);
            assertEquals(2, calls.size());
        }
    }

    @Test
    void revocationPermissionIsIndependentAndRecheckedAfterAuthentication() throws Exception {
        String route = "/v1/management/release-execution-revocations";
        var updater = new ManagementPrincipal("tenant", "app", ACTOR,
                Set.of(ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY));
        var revoker = new ManagementPrincipal("tenant", "app", ACTOR,
                Set.of(ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION));
        AtomicReference<ManagementPrincipal> current = new AtomicReference<>(updater);
        AtomicInteger calls = new AtomicInteger();
        try (var server = server((principal, request, authority) -> {
            calls.incrementAndGet();
            current.set(updater);
            assertFalse(authority.test(ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION));
            return new ManagementEndpoint.Response(403, ManagementCodec.error(new ManagementError(
                    ManagementError.Code.FORBIDDEN, ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,
                    request.key())).bytes());
        }, token -> Optional.of(current.get()))) {
            assertError(send(server, "POST", route, "operator", "{}", "Idempotency-Key", "k",
                    "Content-Type", "application/json"), 403, ManagementError.Code.FORBIDDEN);
            assertEquals(0, calls.get());
            current.set(revoker);
            assertError(send(server, "PUT", POLICY, "operator", "{}", "Idempotency-Key", "k",
                    "Content-Type", "application/json"), 403, ManagementError.Code.FORBIDDEN);
            assertError(send(server, "GET", COMMAND + "k", "operator", null), 403, ManagementError.Code.FORBIDDEN);
            assertEquals(0, calls.get());
            assertError(send(server, "POST", route, "operator", "{}", "Idempotency-Key", "k",
                    "Content-Type", "application/json"), 403, ManagementError.Code.FORBIDDEN);
            assertEquals(1, calls.get());
        }
    }

    @Test
    void revocationEndpointFailureLeavesUnknownOriginalKeyForLookup() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (var server = server((p, r, c) -> {
            calls.incrementAndGet();
            throw new IllegalStateException("must-not-leak");
        }, token -> Optional.of(operator()))) {
            var response = send(server, "POST", "/v1/management/release-execution-revocations", "operator", "{}",
                    "Idempotency-Key", "original-revocation", "Content-Type", "application/json");
            assertError(response, 500, ManagementError.Code.INTERNAL_ERROR);
            var error = ManagementCodec.readError(response.body());
            assertEquals(ManagementError.AdmissionKnowledge.UNKNOWN, error.admissionKnowledge());
            assertEquals(Optional.of("original-revocation"), error.commandKey());
            assertFalse(new String(response.body(), StandardCharsets.UTF_8).contains("must-not-leak"));
            assertEquals(1, calls.get());
        }
    }

    private static SessionHttpServer server(ManagementEndpoint endpoint, ManagementRequestAuthenticator authenticator)
            throws Exception {
        return new SessionHttpServer((p, r, c) -> new SessionEndpoint.Response(200, utf8("{}")), businessAuth(),
                endpoint, authenticator, address(), 2, 16);
    }

    private static SessionRequestAuthenticator businessAuth() {
        return token -> token.equals("business")
                ? Optional.of(
                        new SessionPrincipal("tenant", "app", ACTOR, "sha256:" + "a".repeat(64),
                                Set.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.CREATE_SESSION)))
                : Optional.empty();
    }

    private static InetSocketAddress address() throws Exception {
        return new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
    }

    private static ManagementPrincipal operator() {
        return new ManagementPrincipal("tenant", "app", ACTOR,
                Set.of(ManagementPrincipal.Permission.READ_OPERATIONS,
                        ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY,
                        ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION));
    }

    private HttpResponse<byte[]> send(SessionHttpServer server, String method, String path, String token, String body,
            String... headers) throws Exception {
        var builder = HttpRequest
            .newBuilder(server.uri().resolve(path))
            .timeout(Duration.ofSeconds(5))
            .header("Authorization", "Bearer " + token);
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        builder.method(method,
                body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static void assertError(HttpResponse<byte[]> response, int status, ManagementError.Code code) {
        assertEquals(status, response.statusCode());
        assertEquals(code, ManagementCodec.readError(response.body()).code());
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
