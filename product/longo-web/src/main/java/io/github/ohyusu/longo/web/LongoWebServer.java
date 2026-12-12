package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.LongoAppServer;
import io.github.ohyusu.longo.appserver.LongoAppServerMain;
import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;

/**
 * Foreground, loopback-only HTTP host for the Longo Code Web surface.
 *
 * <p>This boundary owns HTTP mechanics and bundled assets only. It does not
 * own Agent, Session, approval, verification, or workspace state.</p>
 */
public final class LongoWebServer implements AutoCloseable {
    /**
     * The only address accepted by the first-party local Web host.
     */
    public static final String LOOPBACK_HOST = "127.0.0.1";
    private static final int MAX_DIAGNOSTIC_CHARACTERS = 1_536;
    private static final String INDEX_HTML = load("/web/index.html");
    private final BrowserSecurity security = new BrowserSecurity();
    private final AppWebSocketGateway websocket;
    private final Javalin application;
    private boolean closed;
    private volatile URI uri;

    /**
     * Creates an unstarted server with all routes fixed up front.
     */
    public LongoWebServer() {
        this(() -> LongoAppServerMain.configuredServer(Thread.currentThread().getContextClassLoader()),
                LongoWebServer::reportAppProtocolFailure);
    }

    LongoWebServer(Supplier<LongoAppServer> appServers) {
        this(appServers, ignored -> {
            // Tests and embedded hosts own their diagnostic sink.
        });
    }

    LongoWebServer(Supplier<LongoAppServer> appServers,
            Consumer<Throwable> appProtocolFailures) {
        websocket = new AppWebSocketGateway(security, appServers, appProtocolFailures);
        this.application = Javalin.create(configuration -> {
            configuration.http.maxRequestSize = 4_096L;
            configuration.jetty.modifyHttpConfiguration(http -> http.addCustomizer(
                    (request, responseHeaders) -> withoutBundledAssetValidators(request)));
            configuration.staticFiles.add(staticFiles -> {
                staticFiles.hostedPath = "/";
                staticFiles.directory = "/web";
                staticFiles.location = Location.CLASSPATH;
                staticFiles.headers = Map.of("Cache-Control", "no-store");
            });
            configuration.routes.before(security::before);
            configuration.routes.get("/", context -> {
                context.contentType("text/html; charset=utf-8");
                context.result(INDEX_HTML);
            });
            configuration.routes.get("/health", context -> {
                context.contentType("application/json; charset=utf-8");
                context.result("{\"status\":\"ok\",\"surface\":\"web\"}");
            });
            configuration.routes.post("/_bootstrap", security::bootstrap);
            configuration.routes.post("/_session", security::session);
            configuration.routes.post("/_idle-shutdown-status", context -> {
                if (security.requireSession(context)) {
                    context.status(websocket.idleShutdownStatus());
                }
            });
            configuration.routes.post("/_shutdown-if-idle", context -> {
                if (!security.requireSession(context)) {
                    return;
                }
                try {
                    context.status(websocket.shutdownIfIdle() ? 204 : 409);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    context.status(503);
                } catch (IOException failure) {
                    context.status(503);
                }
            });
            configuration.routes.wsBeforeUpgrade("/_app", security::beforeWebSocket);
            configuration.routes.ws("/_app", websocket::configure);
        });
    }

    /**
     * Starts on an operating-system-selected port bound to IPv4 loopback.
     *
     * @return the browser URI for this process
     */
    public synchronized URI start() {
        if (uri != null) {
            throw new IllegalStateException("Web server has already started");
        }
        if (closed) {
            throw new IllegalStateException("Web server is already closed");
        }
        application.start(LOOPBACK_HOST, 0);
        uri = URI.create("http://" + LOOPBACK_HOST + ":" + application.port() + "/");
        security.bind(uri);
        return uri;
    }

    /**
     * @return the bound browser URI after {@link #start()}
     */
    public URI uri() {
        return Objects.requireNonNull(uri, "Web server has not started");
    }

    /**
     * @return the per-process one-time browser bootstrap URI
     */
    public URI bootstrapUri() {
        return security.bootstrapUri(uri());
    }

    /**
     * @return the unique authority epoch for this Java Host process
     */
    public String epoch() {
        return security.epoch();
    }

    /** Stops owned resources after any concurrent startup has finished publishing them. */
    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            websocket.close();
            if (uri != null) {
                application.stop();
            }
        }
        security.close();
    }

    private static Request withoutBundledAssetValidators(Request request) {
        HttpFields headers = request.getHeaders();
        if (!("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
                || !(headers.contains(HttpHeader.IF_NONE_MATCH) || headers.contains(HttpHeader.IF_MODIFIED_SINCE))) {
            return request;
        }
        String path = request.getHttpURI().getDecodedPath();
        if (path == null || !path.startsWith("/") || path.contains("..") || path.contains("\\")
                || !("/".equals(path) || LongoWebServer.class.getResource("/web" + path) != null)) {
            return request;
        }
        // Bundled builds may retain a path, size and timestamp across different contents.
        // An older browser cache can still send Jetty's metadata-based validators after an upgrade.
        HttpFields current = HttpFields.build(headers)
                .remove(HttpHeader.IF_NONE_MATCH).remove(HttpHeader.IF_MODIFIED_SINCE).asImmutable();
        return new Request.Wrapper(request) {
            @Override
            public HttpFields getHeaders() {
                return current;
            }
        };
    }

    private static String load(String path) {
        try (InputStream resource = LongoWebServer.class.getResourceAsStream(path)) {
            if (resource == null) {
                throw new IllegalStateException("Bundled Web asset is missing: " + path);
            }
            return new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static void reportAppProtocolFailure(Throwable failure) {
        System.err.println(
                "longo-web: Java App Protocol unavailable (" + appProtocolFailureSummary(failure) + ")");
    }

    static String appProtocolFailureSummary(Throwable failure) {
        Objects.requireNonNull(failure, "failure");
        StringBuilder summary = new StringBuilder();
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 8 && summary.length() < MAX_DIAGNOSTIC_CHARACTERS; depth++) {
            if (summary.length() > 0) {
                appendDiagnosticText(summary, " <- ");
            }
            appendDiagnosticText(summary, current.getClass().getName());
            String message = current.getMessage();
            if (message != null && !message.isBlank()) {
                appendDiagnosticText(summary, ": ");
                appendDiagnosticText(summary, message);
            }
            current = current.getCause();
        }
        return summary.toString();
    }

    private static void appendDiagnosticText(StringBuilder target, String value) {
        for (int index = 0; index < value.length() && target.length() < MAX_DIAGNOSTIC_CHARACTERS; index++) {
            char character = value.charAt(index);
            target.append(character < 0x20 && character != '\t' || character == 0x7f ? '�' : character);
        }
    }
}
