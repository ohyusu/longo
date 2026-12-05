package io.github.ohyusu.longo.web;

import io.javalin.http.Context;
import io.javalin.http.Cookie;
import io.javalin.http.SameSite;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-process Host/Origin/bootstrap/session security boundary.
 */
final class BrowserSecurity implements AutoCloseable {
    static final String SESSION_COOKIE = "longo_browser_session";
    private static final int SECRET_BYTES = 32;
    private static final int INSTANCE_BYTES = 16;
    private static final int MAX_BOOTSTRAP_BYTES = 512;
    private static final String CONTENT_TYPE = "text/plain";
    private final SecureRandom random = new SecureRandom();
    private final AtomicReference<String> bootstrapSecret = new AtomicReference<>(randomToken(SECRET_BYTES));
    private final AtomicReference<String> browserSession = new AtomicReference<>();
    private final String instanceId = randomToken(INSTANCE_BYTES);
    private volatile String sessionCookieName;
    private volatile String expectedHost;
    private volatile String expectedOrigin;

    void bind(URI root) {
        Objects.requireNonNull(root, "root");
        if (expectedOrigin != null) {
            throw new IllegalStateException("Browser security is already bound");
        }
        if (!root.getScheme().equals("http") || !root.getHost().equals(LongoWebServer.LOOPBACK_HOST)
                || root.getPort() < 1) {
            throw new IllegalArgumentException("Browser security requires the exact loopback HTTP origin");
        }
        // Cookies ignore ports; distinguish concurrently running loopback Hosts.
        sessionCookieName = SESSION_COOKIE + "_" + root.getPort();
        expectedHost = root.getHost() + ":" + root.getPort();
        expectedOrigin = root.getScheme() + "://" + expectedHost;
    }

    URI bootstrapUri(URI root) {
        String secret = bootstrapSecret.get();
        if (secret == null) {
            throw new IllegalStateException("The one-time browser bootstrap has already been consumed");
        }
        return URI.create(root.toASCIIString() + "#token=" + secret);
    }

    void before(Context context) {
        securityHeaders(context);
        String host = context.header("Host");
        String origin = context.header("Origin");
        if (!isLoopbackPeer(context.ip()) || !constantTimeEquals(expectedHost, host)
                || (origin != null && !constantTimeEquals(expectedOrigin, origin))) {
            reject(context, 403, "Request origin is not allowed");
            context.skipRemainingHandlers();
        }
    }

    void bootstrap(Context context) {
        if (!requireOrigin(context)) {
            return;
        }
        if (authenticated(context)) {
            context.status(204);
            return;
        }
        long length = context.contentLength();
        if (length > MAX_BOOTSTRAP_BYTES) {
            reject(context, 413, "Bootstrap request is too large");
            return;
        }
        String contentType = context.contentType();
        if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase(CONTENT_TYPE)) {
            reject(context, 415, "Bootstrap requires text/plain");
            return;
        }
        String presented = context.body();
        if (presented.getBytes(StandardCharsets.UTF_8).length > MAX_BOOTSTRAP_BYTES) {
            reject(context, 413, "Bootstrap request is too large");
            return;
        }
        String expected = bootstrapSecret.get();
        if (expected == null || !constantTimeEquals(expected, presented)
                || !bootstrapSecret.compareAndSet(expected, null)) {
            reject(context, 403, "Browser bootstrap was rejected");
            return;
        }

        String session = randomToken(SECRET_BYTES);
        browserSession.set(session);
        Cookie cookie = new Cookie(sessionCookieName, session);
        cookie.setPath("/");
        cookie.setMaxAge(-1);
        cookie.setSecure(false);
        cookie.setHttpOnly(true);
        cookie.setSameSite(SameSite.STRICT);
        context.cookie(cookie);
        context.status(204);
    }

    void session(Context context) {
        if (requireSession(context)) {
            context.status(204);
        }
    }

    boolean requireSession(Context context) {
        if (!requireOrigin(context)) {
            return false;
        }
        if (!authenticated(context)) {
            reject(context, 401, "Authenticated browser session required");
            return false;
        }
        return true;
    }

    /**
     * Fences the HTTP upgrade before Jetty creates a WebSocket Session.
     */
    void beforeWebSocket(Context context) {
        securityHeaders(context);
        String host = context.header("Host");
        String origin = context.header("Origin");
        boolean browser = constantTimeEquals(expectedOrigin, origin) && authenticated(context);
        if (!isLoopbackPeer(context.ip()) || !constantTimeEquals(expectedHost, host) || !browser) {
            reject(context, 403, "WebSocket upgrade is not allowed");
            context.skipRemainingHandlers();
        }
    }

    /**
     * The authenticated same-origin browser transport never carries secrets in protocol frames.
     */
    boolean authenticateWebSocketHello(String capability) {
        return capability == null || capability.isEmpty();
    }

    String origin() {
        return Objects.requireNonNull(expectedOrigin, "Browser security is not bound");
    }

    String epoch() {
        return instanceId;
    }

    private boolean requireOrigin(Context context) {
        String origin = context.header("Origin");
        if (!constantTimeEquals(expectedOrigin, origin)) {
            reject(context, 403, "Exact browser Origin required");
            return false;
        }
        return true;
    }

    private boolean authenticated(Context context) {
        String cookieName = sessionCookieName;
        return cookieName != null && constantTimeEquals(browserSession.get(), context.cookie(cookieName));
    }

    private void securityHeaders(Context context) {
        String origin = expectedOrigin;
        String websocketOrigin = origin == null ? "'none'" : "ws" + origin.substring("http".length());
        context.header("Cache-Control", "no-store");
        // Pierre renders trusted, bundled diff themes inside Shadow DOM style elements and uses inline
        // CSSOM layout values. Keep executable code self-only and scope the exception to CSS elements
        // and attributes instead of weakening script-src or the style-src fallback.
        context.header("Content-Security-Policy",
                "default-src 'self'; script-src 'self'; style-src 'self'; "
                + "style-src-elem 'self' 'unsafe-inline'; style-src-attr 'unsafe-inline'; "
                + "img-src 'self' data: blob:; connect-src 'self' " + websocketOrigin + "; frame-ancestors 'none'; "
                + "worker-src 'self'; " + "object-src 'none'; base-uri 'none'; " + "form-action 'self'");
        context.header("Cross-Origin-Opener-Policy", "same-origin");
        context.header("Cross-Origin-Resource-Policy", "same-origin");
        context.header("Permissions-Policy", "camera=(), microphone=(), geolocation=(), usb=()");
        context.header("Referrer-Policy", "no-referrer");
        context.header("X-Content-Type-Options", "nosniff");
        context.header("X-Frame-Options", "DENY");
        // Stable wire identity: existing clients use this header to fence Host ownership.
        context.header("X-CompileFlow-Instance", instanceId);
    }

    private boolean isLoopbackPeer(String peer) {
        try {
            return peer != null && InetAddress.getByName(peer).isLoopbackAddress();
        } catch (UnknownHostException invalid) {
            return false;
        }
    }

    private static void reject(Context context, int status, String message) {
        context.status(status);
        context.contentType("text/plain; charset=utf-8");
        context.result(message);
    }

    private String randomToken(int bytes) {
        byte[] entropy = new byte[bytes];
        random.nextBytes(entropy);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                actual.getBytes(StandardCharsets.US_ASCII));
    }

    @Override
    public void close() {
        bootstrapSecret.set(null);
        browserSession.set(null);
    }
}
