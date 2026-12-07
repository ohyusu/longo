package io.github.ohyusu.longo.appserver;

import java.lang.reflect.InvocationTargetException;
import java.util.ServiceConfigurationError;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.ProductHostStartupDiagnostic;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;

/**
 * Production stdio entry point for a host-bound first-party app server.
 *
 * <p>The launcher discovers exactly one trusted {@link CodeProductHost}, or
 * loads the class named by {@code longo.appserver.host}. It
 * never writes diagnostics to stdout because that stream is reserved for App
 * Protocol frames.</p>
 */
public final class LongoAppServerMain {
    /**
     * System property selecting an explicit {@link CodeProductHost} class.
     */
    public static final String HOST_PROPERTY = "longo.appserver.host";
    /**
     * Trusted read-only Host used for Provider diagnostics without starting execution authority.
     */
    public static final String STATUS_HOST_PROPERTY = "longo.appserver.statusHost";
    /**
     * Optional system property overriding the reported product version.
     */
    public static final String VERSION_PROPERTY = "longo.runtime.version";

    private LongoAppServerMain() {
    }

    /**
     * Starts the dedicated bounded multi-task protocol process.
     *
     * @param args no command-line arguments; host configuration uses bounded
     *             environment/system properties owned by its host
     */
    public static void main(String[] args) {
        int result = run(args, System.in, System.out, System.err, Thread.currentThread().getContextClassLoader());
        if (result != 0) {
            System.exit(result);
        }
    }

    static int run(String[] args, InputStream input, OutputStream output, PrintStream diagnostics, ClassLoader loader) {
        if (args.length != 0) {
            diagnostics.println("longo-runtime: positional arguments are not supported");
            return 2;
        }
        try {
            LongoAppServer server = configuredServer(loader);
            server.serve(input, output);
            return 0;
        } catch (Exception | ServiceConfigurationError failure) {
            diagnostics.println("longo-runtime: " + safeMessage(failure));
            return 1;
        }
    }

    /**
     * Creates the same trusted, host-configured protocol authority used by the
     * stdio entry point. Product transports may adapt bytes around this server;
     * they must not duplicate its lifecycle or execution semantics.
     *
     * @param loader trusted Product Host class loader
     * @return a fresh single-connection App Protocol server
     */
    public static LongoAppServer configuredServer(ClassLoader loader) {
        String version = runtimeVersion();
        CodeProductHost host = loadConfiguredProductHost(loader);
        try {
            return new LongoAppServer(version, host);
        } catch (RuntimeException | Error failure) {
            try {
                host.close();
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    /**
     * Performs the bounded Provider check on the separately selected diagnostic
     * Host. An explicit execution Host requires an explicit diagnostic Host so
     * that a diagnostic cannot accidentally acquire execution authority.
     *
     * @param loader trusted Product Host class loader
     * @return validated Java-authoritative Provider status
     */
    public static AppProtocol.ProviderStatusResult configuredProviderStatus(ClassLoader loader) {
        return configuredProviderStatus(System.getProperty(HOST_PROPERTY), System.getProperty(STATUS_HOST_PROPERTY),
                loader);
    }

    static AppProtocol.ProviderStatusResult configuredProviderStatus(String executionHost, String statusHost,
            ClassLoader loader) {
        if (executionHost != null && !executionHost.isBlank() && (statusHost == null || statusHost.isBlank())) {
            throw new IllegalStateException(
                    "An explicit Product Host requires -D" + STATUS_HOST_PROPERTY + "=<class> for read-only Provider diagnostics");
        }
        try (CodeProductHost host = loadHost(statusHost, loader)) {
            return validatedProviderStatus(host);
        }
    }

    static AppProtocol.ProviderStatusResult validatedProviderStatus(CodeProductHost host) {
        Objects.requireNonNull(host, "host");
        if (!host.capabilities().contains(CodeProductCapability.PROVIDER_STATUS)) {
            throw new IllegalStateException("The configured Product Host does not advertise Provider status");
        }
        AppProtocol.ProviderStatusResult result =
                Objects.requireNonNull(host.providerStatus(), "CodeProductHost returned null Provider status");
        AppProtocol.ProductHostInfo info =
                Objects.requireNonNull(host.productHostInfo(), "CodeProductHost returned null Product Host information");
        if (!info.available() || !result.provider().equals(info.provider()) || !result.model().equals(info.model())) {
            throw new IllegalStateException("CodeProductHost returned mismatched Provider status");
        }
        return result;
    }

    private static CodeProductHost loadConfiguredProductHost(ClassLoader loader) {
        return loadHost(System.getProperty(HOST_PROPERTY), loader);
    }

    static CodeProductHost loadHost(String selectedClass, ClassLoader loader) {
        if (selectedClass != null && !selectedClass.isBlank()) {
            try {
                Class<?> type = Class.forName(selectedClass.trim(), true, loader);
                if (!CodeProductHost.class.isAssignableFrom(type)) {
                    throw new IllegalArgumentException(selectedClass + " does not implement CodeProductHost");
                }
                return (CodeProductHost) type.getDeclaredConstructor().newInstance();
            } catch (InvocationTargetException failure) {
                throw hostConstructionFailure(selectedClass.trim(), failure);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalArgumentException("Could not create CodeProductHost " + selectedClass, failure);
            }
        }
        List<ServiceLoader.Provider<CodeProductHost>> discovered =
                ServiceLoader.load(CodeProductHost.class, loader).stream().toList();
        if (discovered.size() != 1) {
            throw new IllegalArgumentException(
                    "Expected exactly one CodeProductHost service; found " + discovered.size() + ". Set -D"
                    + HOST_PROPERTY + "=<class> to select one.");
        }
        ServiceLoader.Provider<CodeProductHost> provider = discovered.get(0);
        try {
            return provider.get();
        } catch (ServiceConfigurationError failure) {
            throw hostConstructionFailure(provider.type().getName(), failure);
        }
    }

    private static IllegalArgumentException hostConstructionFailure(String host, Throwable wrapper) {
        Throwable cause = wrapper.getCause();
        if (!(cause instanceof ProductHostStartupDiagnostic)
                && (cause instanceof IllegalArgumentException || cause instanceof IllegalStateException)) {
            cause = cause.getCause();
        }
        String message = cause instanceof ProductHostStartupDiagnostic diagnostic
                ? diagnostic.getMessage() : "Could not create CodeProductHost " + host;
        return new IllegalArgumentException(message, wrapper);
    }

    private static String runtimeVersion() {
        String configured = System.getProperty(VERSION_PROPERTY);
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("LONGO_RUNTIME_VERSION");
        }
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String implementation = LongoAppServerMain.class.getPackage().getImplementationVersion();
        return implementation == null || implementation.isBlank() ? "development" : implementation;
    }

    private static String safeMessage(Throwable failure) {
        String message = failure instanceof ServiceConfigurationError
                ? "Could not load the configured Product Host service" : failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        String sanitized = message.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]", "�");
        return sanitized.length() <= 1_536 ? sanitized : sanitized.substring(0, 1_536);
    }
}
