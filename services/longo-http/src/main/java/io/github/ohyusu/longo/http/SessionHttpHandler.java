package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared bounded JDK transport adapter; no domain or execution ownership.
 */
final class SessionHttpHandler {
    private static final int MAX_BODY = 1_048_576;
    private final SessionEndpoint endpoint;
    private final SessionRequestAuthenticator authenticator;
    private final JsonMapper json = JsonMapper.builder().build();

    SessionHttpHandler(SessionEndpoint endpoint, SessionRequestAuthenticator authenticator) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
    }

    /** Route classification grants no authority and never reads an untrusted request body. */
    static HttpRequestDispatcher.Kind requestKind(HttpExchange exchange) {
        try {
            return switch (route(exchange).operation()) {
                case CANCEL_CONTEXT_WORK, CANCEL_TURN, PAUSE_TURN, RESUME_TURN, RESPOND,
                        SETTLE_CHILD_WORK, REVOKE_MEMORY_SOURCE, CLOSE_NEW_WORK, SEAL_COMMANDS ->
                        HttpRequestDispatcher.Kind.CONTROL;
                // These original-object reads can wait on authority state. They must not occupy
                // the workers that admit cancellation or approval, or share the ordinary backlog.
                case CREATION_COMMAND, COMMAND, PAUSE_STATE, TURN, INTERACTION, CONTEXT_WORK, CHILD_WORK ->
                        HttpRequestDispatcher.Kind.RECOVERY_OBSERVATION;
                case CREATION_SCOPE, CREATE_SESSION, FORK_SESSION, SUBMIT, CONTRIBUTE_MEMORY, PREPARE_CONTEXT,
                        CONTEXT_STATE, MEMORY, SUBMIT_CHILD, UPDATE_SESSION, CONFIGURATION, MODEL_PROGRESS,
                        SNAPSHOT, SNAPSHOT_PAGE, EVENTS, OUTPUTS, EFFECTS, MATERIAL ->
                        HttpRequestDispatcher.Kind.ORDINARY;
            };
        } catch (Problem | IllegalArgumentException invalidRoute) {
            // The original authenticated decoder remains responsible for the exact error response.
            return HttpRequestDispatcher.Kind.ORDINARY;
        }
    }

    void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            SessionEndpoint.Response response = null;
            Invocation invocation = null;
            try {
                if (exchange.getRequestHeaders().containsKey("Origin")) {
                    throw problem(403, "FORBIDDEN");
                }
                String token = token(exchange);
                SessionPrincipal principal =
                        authenticator
                    .authenticate(token)
                    .orElseThrow(() -> problem(401, "UNAUTHENTICATED"));
                SessionEndpoint.Request request;
                try {
                    request = request(exchange);
                } catch (WireDecodeException invalidJson) {
                    throw invalidJson;
                } catch (IllegalArgumentException invalidFraming) {
                    throw problem(400, "INVALID_REQUEST");
                }
                SessionPrincipal.Permission required = permission(request.operation());
                if (!principal.permissions().contains(required)) {
                    throw problem(403, "FORBIDDEN");
                }
                Predicate<SessionPrincipal.Permission> current =
                        action -> authenticator
                    .authenticate(token)
                    .filter(principal::sameOwner)
                    .map(now -> now.permissions().contains(action))
                    .orElse(false);
                invocation = new Invocation(principal, request, current);
            } catch (Problem failure) {
                response = error(failure.status, failure.code);
            } catch (WireDecodeException failure) {
                response = error(failure.reason() == WireDecodeException.Reason.BYTE_LIMIT ? 413 : 400,
                        failure.reason() == WireDecodeException.Reason.BYTE_LIMIT ? "REQUEST_TOO_LARGE" : "INVALID_JSON");
            } catch (RuntimeException failure) {
                response = error(500, "INTERNAL_ERROR");
            }
            if (invocation != null) {
                try {
                    response = Objects.requireNonNull(endpoint.handle(invocation.principal(), invocation.request(),
                                    invocation.currentAuthority()), "response");
                    int maximum = invocation.request().operation() == SessionEndpoint.Operation.MATERIAL
                            ? 16 * 1024 * 1024
                            : 4 * 1024 * 1024;
                    if (response.body().length > maximum) {
                        throw new IllegalStateException("Response bound exceeded");
                    }
                } catch (RuntimeException failure) {
                    // The endpoint may already have committed. Neither serialization nor any
                    // other unexpected endpoint failure can establish non-admission.
                    response = error(500, "INTERNAL_ERROR");
                }
            }
            // A disconnected response does not call the authority again or cancel admitted work.
            byte[] bytes = Objects.requireNonNull(response, "response").body();
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            exchange.sendResponseHeaders(response.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private record Invocation(SessionPrincipal principal, SessionEndpoint.Request request,
            Predicate<SessionPrincipal.Permission> currentAuthority) {}

    private static Route route(HttpExchange exchange) {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getRawPath();
        String[] p = path.split("/", -1);
        SessionEndpoint.Operation op;
        String session = null, turn = null, interaction = null, material = null, snapshot = null, page = null, childCommand = null, contextCommand = null;
        if (method.equals("GET") && path.equals("/v1/session-scope")) {
            op = SessionEndpoint.Operation.CREATION_SCOPE;
        } else if (method.equals("POST") && path.equals("/v1/sessions")) {
            op = SessionEndpoint.Operation.CREATE_SESSION;
        } else if (method.equals("POST") && path.equals("/v1/session-forks")) {
            op = SessionEndpoint.Operation.FORK_SESSION;
        } else if (method.equals("GET") && path.equals("/v1/session-creations/commands")) {
            op = SessionEndpoint.Operation.CREATION_COMMAND;
        } else if (p.length >= 4 && p[1].equals("v1") && p[2].equals("sessions")) {
            session = WireScalars.opaqueRef(p[3], "sessionId");
            if (method.equals("POST") && p.length == 5 && p[4].equals("turns")) {
                op = SessionEndpoint.Operation.SUBMIT;
            } else if (method.equals("GET") && p.length == 5 && p[4].equals("context")) {
                op = SessionEndpoint.Operation.CONTEXT_STATE;
            } else if (method.equals("POST") && p.length == 6 && p[4].equals("context") && p[5].equals("preparations")) {
                op = SessionEndpoint.Operation.PREPARE_CONTEXT;
            } else if (method.equals("POST") && p.length == 6 && p[4].equals("context") && p[5].equals("cancellations")) {
                op = SessionEndpoint.Operation.CANCEL_CONTEXT_WORK;
            } else if (method.equals("GET") && p.length == 7 && p[4].equals("context") && p[5].equals("work")) {
                contextCommand = WireScalars.opaqueRef(p[6], "contextCommandId");
                op = SessionEndpoint.Operation.CONTEXT_WORK;
            } else if (method.equals("GET") && p.length == 5 && p[4].equals("memory")) {
                op = SessionEndpoint.Operation.MEMORY;
            } else if (method.equals("POST") && p.length == 6 && p[4].equals("memory") && p[5].equals("claims")) {
                op = SessionEndpoint.Operation.CONTRIBUTE_MEMORY;
            } else if (method.equals("POST") && p.length == 6 && p[4].equals("memory") && p[5].equals("source-revocations")) {
                op = SessionEndpoint.Operation.REVOKE_MEMORY_SOURCE;
            } else if (method.equals("PATCH") && p.length == 5 && p[4].equals("configuration")) {
                op = SessionEndpoint.Operation.UPDATE_SESSION;
            } else if (method.equals("GET") && p.length == 5 && p[4].equals("configuration")) {
                op = SessionEndpoint.Operation.CONFIGURATION;
            } else if (method.equals("GET") && p.length == 5 && p[4].equals("commands")) {
                op = SessionEndpoint.Operation.COMMAND;
            } else if (method.equals("GET") && p.length == 6 && p[4].equals("child-work")) {
                childCommand = WireScalars.opaqueRef(p[5], "childCommandId");
                op = SessionEndpoint.Operation.CHILD_WORK;
            } else if (method.equals("GET") && p.length == 4) {
                op = SessionEndpoint.Operation.SNAPSHOT;
            } else if (method.equals("GET") && p.length == 8 && p[4].equals("snapshots") && p[6].equals("pages")) {
                snapshot = WireScalars.opaqueRef(p[5], "snapshotId");
                page = WireScalars.opaqueRef(p[7], "pageId");
                op = SessionEndpoint.Operation.SNAPSHOT_PAGE;
            } else if (method.equals("GET") && p.length == 5 && p[4].equals("events")) {
                op = SessionEndpoint.Operation.EVENTS;
            } else if (method.equals("POST") && p.length == 5 && p[4].equals("close-new-work")) {
                op = SessionEndpoint.Operation.CLOSE_NEW_WORK;
            } else if (method.equals("POST") && p.length == 5 && p[4].equals("seal-commands")) {
                op = SessionEndpoint.Operation.SEAL_COMMANDS;
            } else if (p.length >= 6 && p[4].equals("turns")) {
                turn = WireScalars.opaqueRef(p[5], "turnId");
                if (method.equals("GET") && p.length == 6) {
                    op = SessionEndpoint.Operation.TURN;
                } else if (method.equals("GET") && p.length == 7 && p[6].equals("model-progress")) {
                    op = SessionEndpoint.Operation.MODEL_PROGRESS;
                } else if (method.equals("POST") && p.length == 7 && p[6].equals("child-work")) {
                    op = SessionEndpoint.Operation.SUBMIT_CHILD;
                } else if (method.equals("POST") && p.length == 8 && p[6].equals("child-work")
                        && p[7].equals("settlements")) {
                    op = SessionEndpoint.Operation.SETTLE_CHILD_WORK;
                } else if (method.equals("POST") && p.length == 7 && p[6].equals("cancel")) {
                    op = SessionEndpoint.Operation.CANCEL_TURN;
                } else if (method.equals("POST") && p.length == 7 && p[6].equals("pause")) {
                    op = SessionEndpoint.Operation.PAUSE_TURN;
                } else if (method.equals("POST") && p.length == 7 && p[6].equals("resume")) {
                    op = SessionEndpoint.Operation.RESUME_TURN;
                } else if (method.equals("GET") && p.length == 7 && p[6].equals("pause")) {
                    op = SessionEndpoint.Operation.PAUSE_STATE;
                } else if (method.equals("GET") && p.length == 8 && p[6].equals("interactions")) {
                    interaction = WireScalars.opaqueRef(p[7], "interactionId");
                    op = SessionEndpoint.Operation.INTERACTION;
                } else if (method.equals("POST") && p.length == 9 && p[6].equals("interactions")
                        && p[8].equals("responses")) {
                    interaction = WireScalars.opaqueRef(p[7], "interactionId");
                    op = SessionEndpoint.Operation.RESPOND;
                } else if (method.equals("GET") && p.length == 7 && p[6].equals("outputs")) {
                    op = SessionEndpoint.Operation.OUTPUTS;
                } else if (method.equals("GET") && p.length == 7 && p[6].equals("effects")) {
                    op = SessionEndpoint.Operation.EFFECTS;
                } else {
                    throw problem(404, "NOT_FOUND");
                }
            } else {
                throw problem(404, "NOT_FOUND");
            }
        } else if (method.equals("GET") && p.length == 4 && p[1].equals("v1") && p[2].equals("materials")) {
            // The service validates this digest only against its authorized public-material index.
            String decoded = exchange.getRequestURI().getPath().substring("/v1/materials/".length());
            material = WireScalars.digest(decoded, "contentRef");
            op = SessionEndpoint.Operation.MATERIAL;
        } else {
            throw problem(404, "NOT_FOUND");
        }
        return new Route(op, session, turn, interaction, material, snapshot, page, childCommand, contextCommand);
    }

    private SessionEndpoint.Request request(HttpExchange exchange) throws IOException {
        Route route = route(exchange);
        SessionEndpoint.Operation op = route.operation();
        String method = exchange.getRequestMethod();
        Optional<String> scope = op == SessionEndpoint.Operation.CREATION_SCOPE
                ? Optional.empty()
                : Optional.of(WireScalars.opaqueRef(single(exchange, "CFA-Command-Scope"), "scope"));
        boolean keyed = method.equals("POST") || method.equals("PATCH") || op == SessionEndpoint.Operation.CREATION_COMMAND
                || op == SessionEndpoint.Operation.COMMAND;
        Optional<String> key =
                keyed
                ? Optional.of(WireScalars.opaqueRef(single(exchange, "Idempotency-Key"), "key"))
                : Optional.empty();
        Optional<RawJsonDocument> body = Optional.empty();
        if (method.equals("POST") || method.equals("PATCH")) {
            String contentType = single(exchange, "Content-Type");
            if (!contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
                throw problem(415, "JSON_REQUIRED");
            }
            body = Optional.of(StrictJsonReader.read(exchange.getRequestBody(), MAX_BODY));
        } else if (exchange.getRequestBody().read() != -1) {
            throw problem(400, "INVALID_REQUEST");
        }
        String query = exchange.getRequestURI().getRawQuery();
        if (query != null
                && (query.length() > 8192
                || !(op == SessionEndpoint.Operation.EVENTS || op == SessionEndpoint.Operation.OUTPUTS
                || op == SessionEndpoint.Operation.EFFECTS))) {
            throw problem(400, "INVALID_REQUEST");
        }
        return new SessionEndpoint.Request(op, scope, key, Optional.ofNullable(route.session()),
                Optional.ofNullable(route.turn()), Optional.ofNullable(route.interaction()), Optional.ofNullable(route.snapshot()),
                Optional.ofNullable(route.page()), Optional.ofNullable(route.material()), body, Optional.ofNullable(query),
                Optional.ofNullable(route.childCommand()), Optional.ofNullable(route.contextCommand()));
    }

    private record Route(SessionEndpoint.Operation operation, String session, String turn, String interaction,
            String material, String snapshot, String page, String childCommand, String contextCommand) {}

    private static SessionPrincipal.Permission permission(SessionEndpoint.Operation op) {
        return switch (op) {
            case CREATE_SESSION -> SessionPrincipal.Permission.CREATE_SESSION;
            case FORK_SESSION -> SessionPrincipal.Permission.FORK_SESSION;
            case SUBMIT -> SessionPrincipal.Permission.SUBMIT;
            case PREPARE_CONTEXT -> SessionPrincipal.Permission.PREPARE_CONTEXT;
            case CANCEL_CONTEXT_WORK -> SessionPrincipal.Permission.CANCEL_CONTEXT_WORK;
            case CONTRIBUTE_MEMORY -> SessionPrincipal.Permission.CONTRIBUTE_MEMORY;
            case REVOKE_MEMORY_SOURCE -> SessionPrincipal.Permission.REVOKE_MEMORY_SOURCE;
            case SUBMIT_CHILD -> SessionPrincipal.Permission.SUBMIT_CHILD;
            case SETTLE_CHILD_WORK -> SessionPrincipal.Permission.SETTLE_CHILD_WORK;
            case UPDATE_SESSION -> SessionPrincipal.Permission.UPDATE_SESSION;
            case CANCEL_TURN -> SessionPrincipal.Permission.CANCEL_TURN;
            case PAUSE_TURN -> SessionPrincipal.Permission.PAUSE_TURN;
            case RESUME_TURN -> SessionPrincipal.Permission.RESUME_TURN;
            case RESPOND -> SessionPrincipal.Permission.RESPOND;
            case CLOSE_NEW_WORK -> SessionPrincipal.Permission.CLOSE_NEW_WORK;
            case SEAL_COMMANDS -> SessionPrincipal.Permission.SEAL_COMMANDS;
            default -> SessionPrincipal.Permission.READ;
        };
    }

    private static String token(HttpExchange exchange) {
        var values = exchange.getRequestHeaders().get("Authorization");
        if (values == null || values.size() != 1 || !values.get(0).startsWith("Bearer ")) {
            throw problem(401, "UNAUTHENTICATED");
        }
        String token = values.get(0).substring(7);
        if (token.isBlank() || token.length() > 8192) {
            throw problem(401, "UNAUTHENTICATED");
        }
        return token;
    }

    private static String single(HttpExchange exchange, String name) {
        var values = exchange.getRequestHeaders().get(name);
        if (values == null || values.size() != 1) {
            throw problem(400, "INVALID_REQUEST");
        }
        return values.get(0);
    }

    private SessionEndpoint.Response error(int status, String code) {
        String phase = status == 401
                ? "AUTHENTICATE"
                : status == 403 ? "AUTHORIZE" : status == 404 ? "RESOLVE" : status == 500 ? "UNKNOWN" : "DECODE";
        String knowledge = status == 401 || status == 403 || status == 404
                ? "UNDISCLOSED"
                : status == 500 ? "UNDETERMINED" : "NOT_ACCEPTED_THIS_ATTEMPT";
        byte[] bytes = json.writeValueAsBytes(Map.of("apiVersion", "1", "reply", "error", "error",
                Map.of("code", code, "phase", phase, "admissionKnowledge", knowledge, "recovery", List.of())));
        return new SessionEndpoint.Response(status, bytes);
    }

    private static Problem problem(int status, String code) {
        return new Problem(status, code);
    }

    private static final class Problem extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;
        private final String code;

        private Problem(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }
}
