package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.LongoAppServerMain;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolSchema;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

/**
 * Foreground entry point used by {@code longo code --web}.
 */
public final class LongoWebMain {
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private LongoWebMain() {
    }

    /**
     * Starts the loopback server, opens the system browser, and remains in the
     * foreground until the process is interrupted.
     *
     * @param args supports {@code --no-open}, {@code --startup-frame=json},
     *             {@code --parent-pid=<pid>}, {@code --provider-status=json},
     *             and {@code --help}
     */
    public static void main(String[] args) {
        int result = run(args, System.out, System.err, new SystemBrowser());
        if (result != 0) {
            System.exit(result);
        }
    }

    static int run(String[] args, PrintStream output, PrintStream diagnostics, Browser browser) {
        return run(args, output, diagnostics, browser, () -> LongoAppServerMain.configuredProviderStatus(Thread
            .currentThread()
            .getContextClassLoader()));
    }

    static int run(String[] args, PrintStream output, PrintStream diagnostics, Browser browser,
            Supplier<AppProtocol.ProviderStatusResult> providerStatus) {
        Objects.requireNonNull(args, "args");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(diagnostics, "diagnostics");
        Objects.requireNonNull(browser, "browser");
        WebArguments arguments;
        try {
            arguments = WebArguments.parse(List.of(args));
        } catch (IllegalArgumentException invalid) {
            diagnostics.println("longo-web: " + invalid.getMessage());
            usage(diagnostics);
            return 2;
        }
        if (arguments.help()) {
            usage(output);
            return 0;
        }
        if (arguments.providerStatusJson()) {
            try {
                output.println(providerStatusJson(providerStatus.get()));
                return 0;
            } catch (RuntimeException failure) {
                diagnostics.println("longo-web: " + safeMessage(failure));
                return 1;
            }
        }

        CountDownLatch stopped = new CountDownLatch(1);
        LongoWebServer server = new LongoWebServer();
        ParentProcessWatchdog ownerWatchdog = null;
        try {
            URI uri = server.start();
            URI bootstrapUri = server.bootstrapUri();
            Thread shutdown = new Thread(() -> {
                server.close();
                stopped.countDown();
            }, "longo-web-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            if (arguments.parentPid() > 0) {
                ownerWatchdog = ParentProcessWatchdog.start(arguments.parentPid(), () -> {
                    server.close();
                    stopped.countDown();
                    // The Desktop owner is gone, so there is no remaining process that can
                    // reuse this Host. Explicit process termination is required here: Javalin
                    // owns a non-daemon WebSocket ping scheduler that can otherwise keep an
                    // already-closed loopback server alive as an orphan JVM.
                    System.exit(0);
                });
            }
            if (arguments.startupFrameJson()) {
                output.println(startupFrame(uri, bootstrapUri, server.epoch(), ProcessHandle.current().pid()));
                output.flush();
            } else {
                output.println("Longo Code Web: " + uri);
            }
            if (arguments.startupFrameJson()) {
                // Desktop consumes the exact first stdout frame and owns UI.
            } else if (arguments.noOpen()) {
                output.println("Open this one-time URL: " + bootstrapUri);
            } else {
                try {
                    browser.open(bootstrapUri);
                } catch (IOException launchFailure) {
                    diagnostics.println(
                            "longo-web: could not open the browser; " + "open this one-time URL manually: "
                            + bootstrapUri + " (" + safeMessage(launchFailure) + ")");
                }
            }
            try {
                stopped.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return 130;
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException shuttingDown) {
                    // The registered hook owns server closure during JVM exit.
                }
            }
            return 0;
        } catch (RuntimeException failure) {
            diagnostics.println("longo-web: " + safeMessage(failure));
            return 1;
        } finally {
            if (ownerWatchdog != null) {
                ownerWatchdog.close();
            }
            server.close();
        }
    }

    private static void usage(PrintStream output) {
        output.println("Usage: longo code --web [--no-open] [--startup-frame=json]");
        output.println("  --no-open  Start the foreground loopback server without opening a browser");
        output.println("  --startup-frame=json  Emit one machine-readable Host startup frame");
        output.println("  --parent-pid=<pid>  Exit when the exact Desktop owner process exits");
        output.println(
                "  --provider-status=json  Check configured Provider/model availability without generating a response");
    }

    static String startupFrame(URI origin, URI bootstrapUri, String epoch, long pid) {
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(bootstrapUri, "bootstrapUri");
        Objects.requireNonNull(epoch, "epoch");
        if (pid < 1) {
            throw new IllegalArgumentException("pid must be positive");
        }
        String capability = bootstrapUri.getRawFragment().substring("token=".length());
        return "{\"protocolVersion\":1,\"pid\":" + pid + ",\"port\":" + origin.getPort() + ",\"epoch\":\"" + epoch
                + "\",\"appProtocolSha256\":\"" + AppProtocolSchema.sha256() + "\",\"capability\":\"" + capability
                + "\"}";
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        String sanitized = message.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]", "�");
        return sanitized.length() <= 1_536 ? sanitized : sanitized.substring(0, 1_536);
    }

    static String providerStatusJson(AppProtocol.ProviderStatusResult result) {
        Objects.requireNonNull(result, "result");
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("provider", result.provider());
        value.put("model", result.model());
        value.put("status", result.status());
        value.put("checkedAt", result.checkedAt());
        try {
            return JSON.writeValueAsString(value);
        } catch (JacksonException impossible) {
            throw new IllegalStateException("Could not encode Provider status", impossible);
        }
    }

    record WebArguments(boolean noOpen, boolean startupFrameJson, long parentPid, boolean providerStatusJson,
            boolean help) {
        private static WebArguments parse(List<String> arguments) {
            boolean noOpen = false;
            boolean startupFrameJson = false;
            long parentPid = 0;
            boolean providerStatusJson = false;
            boolean help = false;
            for (String argument : arguments) {
                switch (argument) {
                    case "--no-open" -> noOpen = true;
                    case "--startup-frame=json" -> startupFrameJson = true;
                    case "--provider-status=json" -> providerStatusJson = true;
                    case "--help", "-h" -> help = true;
                    default -> {
                        if (!argument.startsWith("--parent-pid=")) {
                            throw new IllegalArgumentException("unknown argument: " + argument);
                        }
                        if (parentPid != 0) {
                            throw new IllegalArgumentException("--parent-pid may be specified only once");
                        }
                        try {
                            parentPid = Long.parseLong(argument.substring("--parent-pid=".length()));
                        } catch (NumberFormatException invalid) {
                            throw new IllegalArgumentException("--parent-pid must be a positive integer", invalid);
                        }
                        if (parentPid < 1) {
                            throw new IllegalArgumentException("--parent-pid must be a positive integer");
                        }
                    }
                }
            }
            if (help && (noOpen || startupFrameJson || parentPid != 0 || providerStatusJson || arguments.size() > 1)) {
                throw new IllegalArgumentException("--help cannot be combined with other arguments");
            }
            if (providerStatusJson && (noOpen || startupFrameJson || parentPid != 0 || arguments.size() > 1)) {
                throw new IllegalArgumentException("--provider-status=json cannot be combined with server arguments");
            }
            if (parentPid != 0 && (!noOpen || !startupFrameJson)) {
                throw new IllegalArgumentException("--parent-pid requires --no-open and --startup-frame=json");
            }
            return new WebArguments(noOpen, startupFrameJson, parentPid, providerStatusJson, help);
        }
    }

    @FunctionalInterface
    interface Browser {
        void open(URI uri) throws IOException;
    }

    static final class SystemBrowser implements Browser {
        private final ProcessStarter starter;

        SystemBrowser() {
            this(ProcessBuilder::start);
        }

        SystemBrowser(ProcessStarter starter) {
            this.starter = Objects.requireNonNull(starter, "starter");
        }

        @Override
        public void open(URI uri) throws IOException {
            List<String> command = commandFor(System.getProperty("os.name", ""), uri);
            Process process = starter.start(new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD));
            process.getOutputStream().close();
        }

        @FunctionalInterface
        interface ProcessStarter {
            Process start(ProcessBuilder builder) throws IOException;
        }

        static List<String> commandFor(String operatingSystem, URI uri) {
            Objects.requireNonNull(operatingSystem, "operatingSystem");
            Objects.requireNonNull(uri, "uri");
            String normalized = operatingSystem.toLowerCase(Locale.ROOT);
            if (normalized.contains("mac")) {
                return List.of("open", uri.toASCIIString());
            }
            if (normalized.contains("win")) {
                return List.of("rundll32", "url.dll,FileProtocolHandler", uri.toASCIIString());
            }
            return List.of("xdg-open", uri.toASCIIString());
        }
    }
}
