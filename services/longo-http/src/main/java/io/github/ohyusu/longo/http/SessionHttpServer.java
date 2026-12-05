package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.harness.HarnessAgent;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Bounded HTTP transport over existing Session authorities. Endpoints borrow their
 * authority and own only transport resources; disconnects never cancel work.
 * Local listeners bind loopback and do not claim durable or distributed execution.
 * Ordinary exchanges, controls and original-object recovery observations have independent bounded workers and queues. The
 * JDK ingress workers only parse headers and transfer exchange ownership; public
 * deployments still require connection and request-header bounds at their ingress.
 */
public final class SessionHttpServer implements AutoCloseable {
    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final HttpRequestDispatcher dispatcher;
    private final String boundHost;
    private final Object closeLock = new Object();

    /**
     * Starts the version-one Local protocol over the agent's original process-local authority.
     * HTTP owns only its listener and workers; closing it never closes the agent or its Sessions.
     * @param agent borrowed Harness authority
     * @param authenticator current credential, stable actor and permission resolver
     * @param tenant exact trusted tenant routing identity
     * @param application exact trusted application routing identity
     * @param port loopback port, or zero for an available port
     * @param workerThreads bounded ordinary request workers; control and ingress workers are reserved separately
     * @param queueCapacity bounded pending ordinary request count
     * @return started Local version-one listener
     * @throws IOException when the listener cannot start
     */
    public static SessionHttpServer localV1(HarnessAgent agent, SessionRequestAuthenticator authenticator,
            String tenant, String application, int port, int workerThreads, int queueCapacity) throws IOException {
        return new SessionHttpServer(new LocalSessionEndpoint(agent, tenant, application), authenticator,
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), workerThreads, queueCapacity);
    }

    /**
     * Starts the Managed protocol on an explicitly configured interface.
     * The endpoint and its applications are borrowed; closing HTTP never cancels business work.
     * This first-party Host assembly seam accepts an existing registered-domain
     * adapter and does not define an application endpoint extension SPI.
     *
     * @param endpoint first-party registered-domain adapter
     * @param authenticator current credential and stable actor resolver
     * @param bindAddress explicit resolved listen address, with port zero allowed
     * @param workerThreads ordinary request worker count, from 1 through 256; controls have separate workers
     * @param queueCapacity pending ordinary requests, from 1 through 65536; controls have a separate queue
     * @throws IOException if the HTTP listener cannot be created
     * @hidden
     */
    public SessionHttpServer(SessionEndpoint endpoint, SessionRequestAuthenticator authenticator,
            InetSocketAddress bindAddress, int workerThreads, int queueCapacity) throws IOException {
        this(endpoint, authenticator, null, null, bindAddress, workerThreads, queueCapacity);
    }

    /**
     * Starts business and explicitly authorized management routes on the same bounded listener.
     * Management requires its own authenticator and never inherits business permissions.
     * This first-party Host assembly seam borrows the original registered
     * endpoints; it does not define an application endpoint extension SPI.
     *
     * @param endpoint borrowed business endpoint
     * @param authenticator current business authentication
     * @param management borrowed management endpoint, paired with its independent authenticator
     * @param managementAuthenticator independent current management authentication
     * @param bindAddress explicitly configured listener
     * @param workerThreads bounded ordinary request worker count
     * @param queueCapacity bounded pending ordinary request queue
     * @throws IOException when the listener cannot start
     * @hidden
     */
    public SessionHttpServer(SessionEndpoint endpoint, SessionRequestAuthenticator authenticator,
            ManagementEndpoint management, ManagementRequestAuthenticator managementAuthenticator,
            InetSocketAddress bindAddress, int workerThreads, int queueCapacity) throws IOException {
        if ((management == null) != (managementAuthenticator == null)) {
            throw new IllegalArgumentException("Management endpoint requires its own authenticator");
        }
        SessionHttpHandler handler = new SessionHttpHandler(endpoint, authenticator);
        ManagementHttpHandler managementHandler =
                management == null ? null : new ManagementHttpHandler(management, managementAuthenticator);
        Objects.requireNonNull(bindAddress, "bindAddress");
        if (bindAddress.isUnresolved() || workerThreads < 1 || workerThreads > 256 || queueCapacity < 1
                || queueCapacity > 65_536) {
            throw new IllegalArgumentException("Invalid Managed HTTP bounds or listen address");
        }
        this.boundHost = bindAddress.getAddress().getHostAddress();
        int ingressCapacity = Math.min(128, queueCapacity
                + HttpRequestDispatcher.CONTROL_QUEUE_CAPACITY + HttpRequestDispatcher.RECOVERY_OBSERVATION_QUEUE_CAPACITY);
        server = HttpServer.create(bindAddress, ingressCapacity);
        int ingressWorkers = Math.max(2, Math.min(workerThreads, 4));
        executor = new ThreadPoolExecutor(ingressWorkers, ingressWorkers, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(ingressCapacity),
                task -> {
                    Thread thread = new Thread(task, "longo-managed-http-ingress");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        dispatcher = new HttpRequestDispatcher(workerThreads, queueCapacity);
        try {
            server.setExecutor(executor);
            server.createContext("/", exchange -> dispatcher.dispatch(exchange, handler::handle,
                    SessionHttpHandler.requestKind(exchange)));
            if (managementHandler != null) {
                server.createContext("/v1/management", exchange -> dispatcher.dispatch(exchange, managementHandler::handle,
                        ManagementHttpHandler.requestKind(exchange)));
            }
            server.start();
        } catch (RuntimeException failure) {
            server.stop(0);
            dispatcher.retire();
            executor.shutdownNow();
            throw failure;
        }
    }

    /**
     * Returns the address on which this server was started.
     *
     * @return HTTP base URI with the actual listening port
     */
    public URI uri() {
        return URI.create(
                "http://" + (boundHost.contains(":") ? "[" + boundHost + "]" : boundHost) + ":" + server
                    .getAddress()
                    .getPort());
    }

    /**
     * Stops admission and confirms HTTP handler termination.
     * A timeout or interruption leaves closure unconfirmed; a later call can finish cleanup.
     * Borrowed agents, endpoints and their resources remain owned by their caller.
     *
     * @throws IllegalStateException if HTTP handler termination is unconfirmed
     */
    @Override
    public void close() {
        synchronized (closeLock) {
            dispatcher.retire();
            boolean interruptedBeforeStop = Thread.currentThread().isInterrupted();
            try {
                server.stop(0);
            } finally {
                // Some JDK implementations consume the caller's interruption while stopping HTTP.
                if (interruptedBeforeStop) {
                    Thread.currentThread().interrupt();
                }
            }
            executor.shutdownNow();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            try {
                boolean ingressStopped = executor.awaitTermination(Math.max(0L, deadline - System.nanoTime()),
                        TimeUnit.NANOSECONDS);
                boolean handlersStopped = dispatcher.awaitTermination(deadline);
                if (!ingressStopped || !handlersStopped) {
                    throw new IllegalStateException("HTTP handler shutdown unconfirmed");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                if (!executor.isTerminated() || !dispatcher.isTerminated()) {
                    throw new IllegalStateException("HTTP handler shutdown unconfirmed");
                }
            }
        }
    }
}
