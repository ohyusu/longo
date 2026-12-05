package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.http.SessionHttpServer;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Named Managed service process entry point over trusted host configuration and the existing CF runtime. @hidden
 */
public final class ManagedServiceMain {
    private ManagedServiceMain() {
    }

    /**
     * Launches a trusted class already installed on the process classpath. Arguments are class name and local config path.
     * Never prints a provider exception, path, token, JDBC URL or source configuration.
     * @param arguments exactly the bootstrap class and local configuration path
     */
    public static void main(String[] arguments) {
        try {
            if (arguments.length != 2 || !arguments[0]
                .matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
                throw new IllegalArgumentException();
            }
            Class<?> type = Class.forName(arguments[0], false, ManagedServiceMain.class.getClassLoader());
            ManagedServiceBootstrap bootstrap =
                    type.asSubclass(ManagedServiceBootstrap.class).getDeclaredConstructor().newInstance();
            run(bootstrap.create(Path.of(arguments[1])));
        } catch (Exception failure) {
            System.err.println("Managed service launch failed");
            diagnostic(failure);
            System.exit(1);
        }
    }

    /**
     * Runs the prepared launch until shutdown or interruption, closing HTTP, applications and owned host resources in order.
     * The ready line contains only the actual listener URI, suitable for process supervision.
     * @param launch complete trusted static assembly
     * @throws Exception if startup, interruption or resource cleanup fails
     */
    public static void run(ManagedServiceLaunch launch) throws Exception {
        Objects.requireNonNull(launch, "launch");
        Owner owner = new Owner(launch.resources());
        Thread hook = new Thread(owner::shutdown, "longo-managed-shutdown");
        boolean hookAdded = false;
        try {
            owner.service = ManagedAgentService.assemble(launch.domains(), launch.maximumDomains());
            owner.service.start();
            if (launch.managementAuthenticator().isPresent()) {
                owner.http = new SessionHttpServer(owner.service, launch.authenticator(), owner.service,
                        launch.managementAuthenticator().orElseThrow(), launch.bindAddress(), launch.httpWorkers(),
                        launch.httpQueueCapacity());
            } else {
                owner.http = new SessionHttpServer(owner.service, launch.authenticator(), launch.bindAddress(),
                        launch.httpWorkers(), launch.httpQueueCapacity());
            }
            Runtime.getRuntime().addShutdownHook(hook);
            hookAdded = true;
            System.out.println("READY " + owner.http.uri());
            owner.stopped.await();
            if (owner.failed) {
                throw new IllegalStateException("Managed service shutdown unconfirmed");
            }
        } finally {
            owner.shutdown();
            if (hookAdded) {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException shuttingDown) {
                    /* the already running hook performs the same idempotent close */
                }
            }
        }
    }

    /**
     * Static first-party locations only: never exception messages, provider frames, configuration or credentials.
     */
    private static void diagnostic(Throwable failure) {
        for (int depth = 0; failure != null && depth < 8; depth++, failure = failure.getCause()) {
            for (StackTraceElement frame : failure.getStackTrace()) {
                if (frame.getClassName().startsWith("io.github.ohyusu.longo.")
                        || frame.getClassName().startsWith("com.alibaba.compileflow.")) {
                    System.err.println("Failure location " + frame.getClassName() + ":" + frame.getLineNumber());
                    break;
                }
            }
        }
    }

    private static final class Owner {
        private final AutoCloseable resources;
        private final AtomicBoolean closing = new AtomicBoolean();
        private final CountDownLatch stopped = new CountDownLatch(1);
        private volatile ManagedAgentService service;
        private volatile SessionHttpServer http;
        private volatile boolean failed;

        private Owner(AutoCloseable resources) {
            this.resources = resources;
        }

        private void shutdown() {
            if (!closing.compareAndSet(false, true)) {
                return;
            }
            try {
                if (http != null) {
                    try {
                        http.close();
                    } catch (RuntimeException failure) {
                        failed = true;
                    }
                }
                if (service != null) {
                    try {
                        service.close();
                    } catch (RuntimeException failure) {
                        failed = true;
                    }
                }
                if (failed) {
                    // An unconfirmed borrower shutdown cannot release its live dependencies.
                    return;
                }
                try {
                    resources.close();
                } catch (Exception failure) {
                    failed = true;
                }
            } catch (Error failure) {
                failed = true;
                throw failure;
            } finally {
                stopped.countDown();
            }
        }
    }
}
