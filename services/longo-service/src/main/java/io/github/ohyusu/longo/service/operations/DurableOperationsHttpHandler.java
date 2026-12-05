package io.github.ohyusu.longo.service.operations;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.http.ManagementPrincipal.Permission;
import io.github.ohyusu.longo.http.ManagementRequestAuthenticator;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.net.URI;
import java.util.*;
import java.util.function.Predicate;

/**
 * Mountable, authenticated operations API and same-origin operations page.
 *
 * <p>The enterprise gateway authenticates its existing session and supplies a
 * server-verified bearer token. The page never receives, stores or requests a token.
 * The borrowed authenticator is re-evaluated during each native operation. Mount
 * this handler on the exact configured path using a bounded enterprise HTTP
 * executor; the gateway owns connection, header, body and response deadlines.
 * This handler owns neither a server nor an executor and cannot close the Host.</p>
 *
 * <p>Only server-queried original business proof can settle a result. HTTP errors
 * after reconciliation begins report UNKNOWN; they do not prove non-admission.
 * Retry the same original effect/review revision, or inspect the authoritative Run.</p>
 */
public final class DurableOperationsHttpHandler implements HttpHandler {
    private final DurableAgentOperations operations;
    private final ManagementRequestAuthenticator authenticator;
    private final String path;
    private final String publicOrigin;
    private final Map<String, byte[]> assets;

    /**
     * Creates an adapter over an existing domain and existing identity service.
     * @param operations borrowed, domain-bound original recovery authority
     * @param authenticator current enterprise identity lookup; no cached permissions
     * @param mountPath exact path such as {@code /agent-operations}, without a trailing slash
     * @param publicOrigin externally visible HTTP(S) origin, without a path, query or fragment;
     *                     host case and default ports use the browser's origin serialization
     */
    public DurableOperationsHttpHandler(DurableAgentOperations operations,
            ManagementRequestAuthenticator authenticator, String mountPath, URI publicOrigin) {
        this.operations = Objects.requireNonNull(operations, "operations");
        this.authenticator = Objects.requireNonNull(authenticator, "authenticator");
        if (mountPath == null || mountPath.length() > 256
                || !mountPath.matches("/[A-Za-z0-9_-]+(?:/[A-Za-z0-9_-]+)*")) {
            throw new IllegalArgumentException("Exact operations mount path required");
        }
        this.path = mountPath;
        URI origin = Objects.requireNonNull(publicOrigin, "publicOrigin");
        if (!("https".equals(origin.getScheme()) || "http".equals(origin.getScheme()))
                || origin.getHost() == null || origin.getUserInfo() != null
                || !(origin.getRawPath() == null || origin.getRawPath().isEmpty())
                || origin.getRawQuery() != null || origin.getRawFragment() != null
                || origin.getPort() == 0 || origin.getPort() > 65_535) {
            throw new IllegalArgumentException("Exact public origin required");
        }
        int port = origin.getPort();
        int defaultPort = "https".equals(origin.getScheme()) ? 443 : 80;
        this.publicOrigin = origin.getScheme() + "://" + origin.getHost().toLowerCase(Locale.ROOT)
                + (port == -1 || port == defaultPort ? "" : ":" + port);
        this.assets = Map.of("/", asset("operations.html"), "/operations.js", asset("operations.js"),
                "/operations.css", asset("operations.css"));
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        boolean reconcileStarted = false;
        try {
            headers(exchange);
            transport(exchange);
            String token = bearer(exchange);
            if (token == null) { error(exchange, 401, "AUTHENTICATION_REQUIRED", false); return; }
            ManagementPrincipal principal = authenticator.authenticate(token).orElse(null);
            if (principal == null) { error(exchange, 401, "AUTHENTICATION_REQUIRED", false); return; }
            if (!sameDomain(principal)) throw new SecurityException("Domain denied");
            Predicate<Permission> current = permission -> authenticator.authenticate(token)
                    .filter(principal::sameIdentity).filter(this::sameDomain)
                    .map(value -> value.permissions().contains(permission)).orElse(false);
            String relative = relativePath(exchange);
            if (relative.isEmpty() && exchange.getRequestMethod().equals("GET")) {
                require(principal, current, Permission.READ_OPERATIONS);
                noBody(exchange);
                exchange.getResponseHeaders().set("Location", path + "/");
                exchange.sendResponseHeaders(307, -1);
                return;
            }
            if (assets.containsKey(relative) && exchange.getRequestMethod().equals("GET")) {
                require(principal, current, Permission.READ_OPERATIONS);
                noBody(exchange);
                String type = relative.endsWith(".js") ? "text/javascript; charset=utf-8"
                        : relative.endsWith(".css") ? "text/css; charset=utf-8" : "text/html; charset=utf-8";
                send(exchange, 200, type, assets.get(relative));
                return;
            }
            String[] segments = relative.split("/", -1);
            if (segments.length < 4 || !segments[1].equals("v1") || !segments[2].equals("runs")) {
                error(exchange, 404, "ROUTE_NOT_FOUND", false); return;
            }
            ProcessRunId nativeRun = new ProcessRunId(segments[3]);
            RunId run = new RunId(nativeRun.value());
            Map<String, Object> result;
            Permission permission;
            String method = exchange.getRequestMethod();
            if (segments.length == 4 && method.equals("GET")) {
                noBody(exchange);
                permission = Permission.READ_OPERATIONS;
                var found = operations.getRun(principal, run, current);
                if (found.isEmpty()) { error(exchange, 404, "RUN_NOT_FOUND", false); return; }
                result = DurableOperationsWire.run(found.orElseThrow());
            } else if (segments.length == 5 && segments[4].equals("work") && method.equals("POST")) {
                permission = Permission.READ_OPERATIONS;
                result = DurableOperationsWire.work(operations.listActiveWork(principal,
                        DurableOperationsWire.work(nativeRun, body(exchange)), current));
            } else if (segments.length == 5 && segments[4].equals("timeline") && method.equals("POST")) {
                permission = Permission.READ_OPERATIONS;
                result = DurableOperationsWire.timeline(operations.listTimeline(principal,
                        DurableOperationsWire.timeline(nativeRun, body(exchange)), current));
            } else if (segments.length == 7 && segments[4].equals("tools")
                    && segments[6].equals("inspection") && method.equals("GET")) {
                noBody(exchange);
                permission = Permission.INSPECT_RECOVERY_PAYLOAD;
                result = DurableOperationsWire.inspection(operations.inspectTool(principal, run,
                        DurableOperationsWire.effectId(segments[5]), current));
            } else if (segments.length == 7 && segments[4].equals("tools")
                    && segments[6].equals("reconcile") && method.equals("POST")) {
                permission = Permission.RECONCILE_TOOL_RESULT;
                var command = DurableOperationsWire.reconcile(run,
                        DurableOperationsWire.effectId(segments[5]), body(exchange));
                require(principal, current, permission);
                reconcileStarted = true;
                result = DurableOperationsWire.reconciliation(operations.reconcile(principal, command, current));
            } else { error(exchange, 404, "ROUTE_NOT_FOUND", false); return; }
            byte[] bytes = DurableOperationsWire.bytes(result);
            require(principal, current, permission);
            send(exchange, 200, "application/json; charset=utf-8", bytes);
        } catch (SecurityException denied) {
            error(exchange, 403, "ACCESS_DENIED", reconcileStarted);
        } catch (IllegalArgumentException malformed) {
            error(exchange, reconcileStarted ? 409 : 400,
                    reconcileStarted ? "RECONCILIATION_NOT_CONFIRMED" : "INVALID_REQUEST", reconcileStarted);
        } catch (RuntimeException unavailable) {
            error(exchange, 503, "OPERATIONS_UNAVAILABLE", reconcileStarted);
        } finally {
            exchange.close();
        }
    }

    private io.github.ohyusu.longo.protocol.json.RawJsonValue.ObjectValue body(HttpExchange exchange)
            throws IOException {
        if (!single(exchange, "X-CFA-Operations", "1")) throw invalid();
        List<String> types = exchange.getRequestHeaders().get("Content-Type");
        if (types == null || types.size() != 1 || !types.get(0).matches(
                "(?i)application/json(?:\\s*;\\s*charset=utf-8)?")) throw invalid();
        return StrictJsonReader.read(exchange.getRequestBody(), DurableOperationsWire.REQUEST_BYTES).root();
    }

    private void transport(HttpExchange exchange) {
        URI uri = exchange.getRequestURI();
        if (uri.isAbsolute() || uri.getRawQuery() != null || uri.getRawFragment() != null
                || exchange.getRequestHeaders().containsKey("Content-Encoding")) throw invalid();
        List<String> origin = exchange.getRequestHeaders().get("Origin");
        if (origin != null && (origin.size() != 1 || !publicOrigin.equals(origin.get(0)))) {
            throw new SecurityException("Origin denied");
        }
        List<String> fetch = exchange.getRequestHeaders().get("Sec-Fetch-Site");
        if (fetch != null && (fetch.size() != 1 || !(fetch.get(0).equals("same-origin")
                || fetch.get(0).equals("none")))) throw new SecurityException("Cross-site request denied");
    }

    private String relativePath(HttpExchange exchange) {
        String raw = exchange.getRequestURI().getRawPath();
        if (!(raw.equals(path) || raw.startsWith(path + "/")) || raw.contains("%")) throw invalid();
        return raw.substring(path.length());
    }

    private boolean sameDomain(ManagementPrincipal principal) {
        return principal.tenant().equals(operations.domain().tenant())
                && principal.application().equals(operations.domain().application());
    }

    private static void require(ManagementPrincipal principal, Predicate<Permission> current, Permission permission) {
        if (!principal.permissions().contains(permission) || !current.test(permission)) throw new SecurityException("Denied");
    }

    private static void noBody(HttpExchange exchange) throws IOException {
        if (exchange.getRequestBody().read() != -1) throw invalid();
    }

    private static boolean single(HttpExchange exchange, String name, String expected) {
        List<String> values = exchange.getRequestHeaders().get(name);
        return values != null && values.size() == 1 && expected.equals(values.get(0));
    }

    private static String bearer(HttpExchange exchange) {
        List<String> values = exchange.getRequestHeaders().get("Authorization");
        if (values == null || values.size() != 1) return null;
        String value = values.get(0);
        if (!value.startsWith("Bearer ") || value.length() <= 7 || value.length() > 8_199) return null;
        String token = value.substring(7);
        return token.chars().allMatch(c -> c > 32 && c < 127) ? token : null;
    }

    private static void headers(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; "
                + "connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
    }

    private static void error(HttpExchange exchange, int status, String code, boolean started) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", DurableOperationsWire.bytes(Map.of(
                "code", code, "reconciliationOutcome", started ? "UNKNOWN" : "NOT_ATTEMPTED",
                "nextAction", started ? "INSPECT_OR_RETRY_SAME_ORIGINAL_REQUEST" : "CORRECT_REQUEST_OR_AUTHORITY")));
    }

    private static void send(HttpExchange exchange, int status, String type, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static byte[] asset(String name) {
        try (var input = DurableOperationsHttpHandler.class.getResourceAsStream("/operations/" + name)) {
            if (input == null) throw new IllegalStateException("Operations resource missing");
            byte[] bytes = input.readNBytes(1024 * 1024 + 1);
            if (bytes.length > 1024 * 1024) throw new IllegalStateException("Operations resource exceeds bound");
            return bytes;
        } catch (IOException unavailable) { throw new IllegalStateException("Operations resource unavailable"); }
    }

    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid operations request"); }
}
