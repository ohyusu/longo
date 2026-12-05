package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.management.ManagementError;
import io.github.ohyusu.longo.api.management.ManagementError.AdmissionKnowledge;
import io.github.ohyusu.longo.api.management.ManagementError.Code;
import io.github.ohyusu.longo.api.management.ManagementValues;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Bounded management routes with an independent authenticator; owns no policy or command state.
 */
final class ManagementHttpHandler {
    private static final String POLICY = "/v1/management/release-admission-policy";
    private static final String REVOCATIONS = "/v1/management/release-execution-revocations";
    private static final String ELIGIBILITY = "/execution-eligibility";
    private static final String COMMAND = "/v1/management/commands/";
    private static final String RELEASES = "/v1/management/releases/";
    private static final String DEPENDENCIES = "/dependencies";
    private final ManagementEndpoint endpoint;
    private final ManagementRequestAuthenticator authenticator;

    ManagementHttpHandler(ManagementEndpoint endpoint, ManagementRequestAuthenticator authenticator) {
        this.endpoint = Objects.requireNonNull(endpoint);
        this.authenticator = Objects.requireNonNull(authenticator);
    }

    /** Capacity selection preserves the original independent management authenticator and permissions. */
    static HttpRequestDispatcher.Kind requestKind(HttpExchange exchange) {
        try {
            return switch (route(exchange).operation()) {
                case REPLACE_POLICY, REVOKE_RELEASE_EXECUTION -> HttpRequestDispatcher.Kind.CONTROL;
                case CURRENT_POLICY, COMMAND, RELEASE_EXECUTION_ELIGIBILITY ->
                        HttpRequestDispatcher.Kind.RECOVERY_OBSERVATION;
                case RELEASE_DEPENDENCIES -> HttpRequestDispatcher.Kind.ORDINARY;
            };
        } catch (Problem | IllegalArgumentException invalidRoute) {
            return HttpRequestDispatcher.Kind.ORDINARY;
        }
    }

    void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            ManagementEndpoint.Response response;
            Invocation invocation = null;
            try {
                if (exchange.getRequestHeaders().containsKey("Origin")) {
                    throw problem(403, Code.FORBIDDEN);
                }
                String token = token(exchange);
                ManagementPrincipal principal =
                        authenticator
                    .authenticate(token)
                    .orElseThrow(() -> problem(401, Code.UNAUTHENTICATED));
                ManagementEndpoint.Request request = request(exchange);
                ManagementPrincipal.Permission permission = permission(request.operation());
                if (!principal.permissions().contains(permission)) {
                    throw problem(403, Code.FORBIDDEN);
                }
                Predicate<ManagementPrincipal.Permission> current =
                        action -> authenticator
                    .authenticate(token)
                    .filter(principal::sameIdentity)
                    .map(now -> now.permissions().contains(action))
                    .orElse(false);
                invocation = new Invocation(principal, request, current);
                response = null;
            } catch (Problem failure) {
                response = error(failure.status, failure.code, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,
                        Optional.empty());
            } catch (WireDecodeException failure) {
                boolean large = failure.reason() == WireDecodeException.Reason.BYTE_LIMIT;
                response = error(large ? 413 : 400, large ? Code.REQUEST_TOO_LARGE : Code.INVALID_REQUEST,
                        AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, Optional.empty());
            } catch (IllegalArgumentException failure) {
                response = error(400, Code.INVALID_REQUEST, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,
                        Optional.empty());
            } catch (RuntimeException failure) {
                response = error(503, Code.SERVICE_UNAVAILABLE, AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,
                        Optional.empty());
            }
            if (invocation != null) {
                try {
                    response = Objects.requireNonNull(endpoint.handle(invocation.principal(), invocation.request(),
                            invocation.current()));
                } catch (RuntimeException failure) {
                    // Authority may have committed before an exception or response formation failure.
                    response = error(500, Code.INTERNAL_ERROR, AdmissionKnowledge.UNKNOWN, invocation.request().key());
                }
            }
            byte[] bytes = Objects.requireNonNull(response).body();
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(response.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static ManagementEndpoint.Request request(HttpExchange exchange) throws IOException {
        if (exchange.getRequestURI().getRawQuery() != null
                || exchange.getRequestHeaders().containsKey("Content-Encoding")) {
            throw problem(400, Code.INVALID_REQUEST);
        }
        // Preserve GET framing validation before route errors; classification itself reads no body.
        if (exchange.getRequestMethod().equals("GET")
                && (exchange.getRequestHeaders().containsKey("Idempotency-Key") || exchange.getRequestBody().read() != -1)) {
            throw problem(400, Code.INVALID_REQUEST);
        }
        Route route = route(exchange);
        if (route.operation() == ManagementEndpoint.Operation.REPLACE_POLICY
                || route.operation() == ManagementEndpoint.Operation.REVOKE_RELEASE_EXECUTION) {
            String key = ManagementValues.commandKey(header(exchange, "Idempotency-Key"));
            String contentType = header(exchange, "Content-Type").toLowerCase(Locale.ROOT);
            if (!(contentType.equals("application/json") || contentType.matches("application/json;\\s*charset=utf-8"))) {
                throw problem(415, Code.UNSUPPORTED_MEDIA_TYPE);
            }
            byte[] body = exchange.getRequestBody().readNBytes(ManagementCodec.MAX_BYTES + 1);
            if (body.length > ManagementCodec.MAX_BYTES) {
                throw problem(413, Code.REQUEST_TOO_LARGE);
            }
            return new ManagementEndpoint.Request(route.operation(), Optional.of(key),
                    Optional.of(StrictJsonReader.read(body, ManagementCodec.MAX_BYTES)));
        }
        return new ManagementEndpoint.Request(route.operation(), route.commandKey(), Optional.empty(), route.releaseRef());
    }

    /** The dispatcher and authenticated decoder share the same method/path classification. */
    private static Route route(HttpExchange exchange) {
        String path = exchange.getRequestURI().getRawPath(), method = exchange.getRequestMethod();
        if (path.equals(POLICY) && method.equals("PUT"))
            return new Route(ManagementEndpoint.Operation.REPLACE_POLICY, Optional.empty(), Optional.empty());
        if (path.equals(REVOCATIONS) && method.equals("POST"))
            return new Route(ManagementEndpoint.Operation.REVOKE_RELEASE_EXECUTION, Optional.empty(), Optional.empty());
        if (!method.equals("GET")) throw problem(404, Code.NOT_FOUND);
        if (path.equals(POLICY))
            return new Route(ManagementEndpoint.Operation.CURRENT_POLICY, Optional.empty(), Optional.empty());
        if (path.startsWith(COMMAND))
            return new Route(ManagementEndpoint.Operation.COMMAND,
                    Optional.of(ManagementValues.commandKey(path.substring(COMMAND.length()))), Optional.empty());
        if (path.startsWith(RELEASES) && (path.endsWith(DEPENDENCIES) || path.endsWith(ELIGIBILITY))) {
            boolean eligibility = path.endsWith(ELIGIBILITY);
            String suffix = eligibility ? ELIGIBILITY : DEPENDENCIES;
            if (path.length() < RELEASES.length() + suffix.length()) throw problem(400, Code.INVALID_REQUEST);
            String releaseRef = path.substring(RELEASES.length(), path.length() - suffix.length());
            return new Route(eligibility ? ManagementEndpoint.Operation.RELEASE_EXECUTION_ELIGIBILITY
                    : ManagementEndpoint.Operation.RELEASE_DEPENDENCIES, Optional.empty(), Optional.of(releaseRef));
        }
        throw problem(404, Code.NOT_FOUND);
    }

    private record Route(ManagementEndpoint.Operation operation, Optional<String> commandKey, Optional<String> releaseRef) {}

    static ManagementPrincipal.Permission permission(ManagementEndpoint.Operation operation) {
        return switch (operation) {
            case REPLACE_POLICY -> ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY;
            case REVOKE_RELEASE_EXECUTION -> ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION;
            case CURRENT_POLICY, COMMAND, RELEASE_DEPENDENCIES, RELEASE_EXECUTION_ELIGIBILITY ->
                    ManagementPrincipal.Permission.READ_OPERATIONS;
        };
    }

    private static String token(HttpExchange exchange) {
        String authorization = header(exchange, "Authorization");
        if (!authorization.startsWith("Bearer ") || authorization.length() <= 7 || authorization.length() > 8192
                || authorization.substring(7).chars().anyMatch(c -> c <= 32 || c >= 127)) {
            throw problem(401, Code.UNAUTHENTICATED);
        }
        return authorization.substring(7);
    }

    private static String header(HttpExchange exchange, String name) {
        List<String> values = exchange.getRequestHeaders().get(name);
        if (values == null || values.size() != 1 || values.get(0).isEmpty()) {
            if (name.equals("Authorization")) {
                throw problem(401, Code.UNAUTHENTICATED);
            }
            throw problem(400, Code.INVALID_REQUEST);
        }
        return values.get(0);
    }

    private static ManagementEndpoint.Response error(int status, Code code, AdmissionKnowledge knowledge,
            Optional<String> key) {
        return new ManagementEndpoint.Response(status,
                ManagementCodec.error(new ManagementError(code, knowledge, key)).bytes());
    }

    private record Invocation(ManagementPrincipal principal, ManagementEndpoint.Request request,
            Predicate<ManagementPrincipal.Permission> current) {}

    private static Problem problem(int status, Code code) {
        return new Problem(status, code);
    }

    private static final class Problem extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int status;
        final Code code;

        Problem(int status, Code code) {
            super("Management request rejected", null, false, false);
            this.status = status;
            this.code = code;
        }
    }
}
