package io.github.ohyusu.longo.cli;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.lang.reflect.InvocationTargetException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.ServiceConfigurationError;
import java.util.Set;
import java.util.concurrent.CompletionException;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal developer CLI; production hosts embed the same APIs directly.
 */
public final class LongoCli {
    private final PrintStream output;
    private final PrintStream error;
    private final ClassLoader classLoader;

    /**
     * Creates an embeddable CLI without taking ownership of streams or loader.
     *
     * @param output normal command output
     * @param error diagnostics and usage failures
     * @param classLoader loader used for application discovery
     */
    public LongoCli(PrintStream output, PrintStream error, ClassLoader classLoader) {
        this.output = Objects.requireNonNull(output, "output");
        this.error = Objects.requireNonNull(error, "error");
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
    }

    /**
     * @param args command-line arguments
     */
    public static void main(String[] args) {
        int code = new LongoCli(System.out, System.err, Thread.currentThread().getContextClassLoader())
            .execute(List.of(args));
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * Executes one command without terminating the JVM.
     *
     * @param arguments command and arguments excluding the executable name
     * @return process-style exit code: zero success, one failure, two usage error
     */
    public int execute(List<String> arguments) {
        Objects.requireNonNull(arguments, "arguments");
        if (arguments.isEmpty() || arguments.get(0).equals("help") || arguments.get(0).equals("--help")) {
            usage();
            return 0;
        }
        try {
            return switch (arguments.get(0)) {
                case "doctor" -> doctor();
                case "explain" -> explain(arguments.subList(1, arguments.size()));
                case "run" -> run(arguments.subList(1, arguments.size()));
                default -> {
                    error.println("Unknown command: " + arguments.get(0));
                    usage();
                    yield 2;
                }
            };
        } catch (IllegalArgumentException invalid) {
            rethrowFatal(invalid);
            error.println("error: " + invalid.getMessage());
            return 2;
        } catch (RuntimeException failure) {
            rethrowFatal(failure);
            error.println("failure: " + safeMessage(failure));
            return 1;
        }
    }

    private int doctor() {
        String implementationVersion = LongoCli.class.getPackage().getImplementationVersion();
        output.println(
                "longo-cli="
                + (implementationVersion == null || implementationVersion.isBlank()
                ? "development"
                : implementationVersion));
        output.println("java.version=" + System.getProperty("java.version"));
        output.println("java.feature=" + Runtime.version().feature());
        output.println("runtime.compatible=" + (Runtime.version().feature() >= 17));
        return Runtime.version().feature() >= 17 ? 0 : 1;
    }

    private int explain(List<String> arguments) {
        ParsedArguments parsed = ParsedArguments.parse(arguments, false);
        AgentApplication application = loadApplication(parsed.applicationClass());
        Agent agent = application.agent();
        RunLimits limits = application.limits();
        output.println("agent=" + agent.id().value() + "@" + agent.version());
        output.println("model=" + agent.modelId());
        output.println("toolCalling=" + agent.modelCapabilities().toolCalling());
        output.println("structuredOutput=" + agent.outputSchema().map(schema -> schema.name()).orElse("none"));
        output.println(
                "structuredOutput.dialect=" + agent
                    .outputSchema()
                    .map(schema -> schema.dialect().uri())
                    .orElse("none"));
        output.println("tools=" + agent.tools().size());
        agent
            .tools()
            .forEach(tool -> output.println(
                    "tool=" + tool.spec().name() + ";effect=" + tool.effectKind() + ";timeout=" + tool.timeout()
                    + ";outputSchemaDialect=" + tool.spec().outputSchemaDialect().uri() + ";structuredOutput="
                    + tool.spec().outputJsonSchema().isPresent()));
        output.println("budget.providerTurns=" + limits.maxProviderTurns());
        output.println("budget.toolCalls=" + limits.maxToolCalls());
        output.println("budget.inputTokens=" + limits.maxInputTokens());
        output.println("budget.inputMessages=" + limits.maxInputMessages());
        output.println("budget.inputCharacters=" + limits.maxInputCharacters());
        output.println("budget.outputTokens=" + limits.maxOutputTokens());
        output.println("budget.usagePolicy=" + limits.usageEvidencePolicy());
        return 0;
    }

    private int run(List<String> arguments) {
        ParsedArguments parsed = ParsedArguments.parse(arguments, true);
        AgentApplication application = loadApplication(parsed.applicationClass());
        AgentRequest request = AgentRequest.text(parsed.prompt()).withLimits(application.limits());
        AgentRunner selected = parsed.sessionId() == null
                ? AgentRunners.create(application.runnerOptions())
                : new SessionAgentRunner(SessionId.of(parsed.sessionId()),
                        application
                            .sessionStore()
                            .orElseThrow(() -> new IllegalArgumentException(
                                    "--session requires AgentApplication.sessionStore()")), application.runnerOptions());
        try (AgentRunner runner = selected) {
            AgentRunHandle handle = runner.start(application.agent(), request);
            EventSubscriber events = parsed.events() ? new EventSubscriber(error) : null;
            if (events != null) {
                handle.events().subscribe(events);
            }
            AgentResult result = handle.await();
            if (events != null && !events.awaitCompletion()) {
                return 1;
            }
            if (!result.text().isEmpty()) {
                output.println(result.text());
                if (output.checkError()) {
                    error.println("failure: could not write the Agent result");
                    return 1;
                }
            }
            if (result.termination() != RunTermination.COMPLETED) {
                error.println("termination=" + result.termination());
                error.println(
                        "reasonCode=" + result
                            .terminalFailure()
                            .map(failure -> failure.reasonCode())
                            .orElse("unknown"));
                return 1;
            }
            return 0;
        }
    }

    private AgentApplication loadApplication(String className) {
        if (className != null) {
            try {
                Class<?> type = Class.forName(className, false, classLoader);
                if (!AgentApplication.class.isAssignableFrom(type)) {
                    throw new IllegalArgumentException(className + " does not implement AgentApplication");
                }
                return (AgentApplication) type.getDeclaredConstructor().newInstance();
            } catch (ReflectiveOperationException reflectionFailure) {
                rethrowFatal(reflectionFailure);
                throw new IllegalArgumentException("Could not create AgentApplication " + className, reflectionFailure);
            } catch (LinkageError failure) {
                rethrowFatal(failure);
                throw new IllegalStateException("Could not initialize AgentApplication " + className, failure);
            }
        }
        try {
            // Select one binding before running application constructors.
            List<ServiceLoader.Provider<AgentApplication>> discovered =
                    ServiceLoader.load(AgentApplication.class, classLoader).stream().toList();
            if (discovered.size() != 1) {
                throw new IllegalArgumentException(
                        "Expected exactly one AgentApplication service; found " + discovered.size()
                                + ". Use --app <class> to select one.");
            }
            return discovered.get(0).get();
        } catch (ServiceConfigurationError failure) {
            rethrowFatal(failure);
            throw new IllegalStateException("Could not load AgentApplication service: " + safeMessage(failure), failure);
        }
    }

    // Reflection and ServiceLoader can wrap provider failures; preserve the original fatal signal.
    private static void rethrowFatal(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof VirtualMachineError fatal) {
                throw fatal;
            }
            if (cause instanceof ThreadDeath death) {
                throw death;
            }
        }
    }

    private void usage() {
        output.println("Longo CLI");
        output.println("  doctor");
        output.println("  explain [--app <AgentApplication class>]");
        output.println("  run [--app <class>] [--session <id>] [--events] <prompt>");
        output.println("    --events writes one AgentEvent JSON object per stderr line");
    }

    private static String safeMessage(Throwable failure) {
        Throwable current = failure;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while ((current instanceof CompletionException
                || current instanceof InvocationTargetException) && current.getCause() != null
                && seen.add(current)) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? current.getClass().getSimpleName() : message;
    }

    private record ParsedArguments(String applicationClass, String sessionId, boolean events, String prompt) {
        private static ParsedArguments parse(List<String> arguments, boolean promptRequired) {
            String application = null;
            String session = null;
            boolean events = false;
            List<String> prompt = new ArrayList<>();
            for (int index = 0; index < arguments.size(); index++) {
                String argument = arguments.get(index);
                switch (argument) {
                    case "--app" -> {
                        if (++index >= arguments.size()) {
                            throw new IllegalArgumentException("--app requires a class name");
                        }
                        application = arguments.get(index);
                    }
                    case "--session" -> {
                        if (++index >= arguments.size()) {
                            throw new IllegalArgumentException("--session requires an ID");
                        }
                        session = arguments.get(index);
                    }
                    case "--events" -> events = true;
                    default -> prompt.add(argument);
                }
            }
            if (!promptRequired && (!prompt.isEmpty() || session != null || events)) {
                throw new IllegalArgumentException("explain accepts only --app");
            }
            String promptText = String.join(" ", prompt).trim();
            if (promptRequired && promptText.isEmpty()) {
                throw new IllegalArgumentException("run requires a prompt");
            }
            return new ParsedArguments(application, session, events, promptText);
        }
    }

    private static final class EventSubscriber implements Flow.Subscriber<AgentEvent> {
        private final PrintStream output;
        private final CountDownLatch complete = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        private EventSubscriber(PrintStream output) {
            this.output = output;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(AgentEvent event) {
            output.println(eventJson(event));
        }

        @Override
        public void onError(Throwable throwable) {
            failure.compareAndSet(null, throwable);
            output.println("event-stream-failure=" + safeMessage(throwable));
            complete.countDown();
        }

        @Override
        public void onComplete() {
            complete.countDown();
        }

        private boolean awaitCompletion() {
            try {
                if (!complete.await(5, TimeUnit.SECONDS)) {
                    output.println("event-stream-failure=completion timed out");
                    return false;
                }
                return failure.get() == null && !output.checkError();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                output.println("event-stream-failure=interrupted");
                return false;
            }
        }

        private static String eventJson(AgentEvent event) {
            StringBuilder json = new StringBuilder(256)
                .append('{')
                .append("\"schemaVersion\":")
                .append(event.schemaVersion())
                .append(",\"eventId\":")
                .append(jsonString(event.eventId()))
                .append(",\"runId\":")
                .append(jsonString(event.runId().value()))
                .append(",\"sequence\":")
                .append(event.sequence())
                .append(",\"occurredAt\":")
                .append(jsonString(event.occurredAt().toString()))
                .append(",\"code\":")
                .append(jsonString(event.code().value()))
                .append(",\"turnId\":")
                .append(event
                    .turnId()
                    .map(value -> jsonString(value.value()))
                    .orElse("null"))
                .append(",\"toolCallId\":")
                .append(event
                    .toolCallId()
                    .map(value -> jsonString(value.value()))
                    .orElse("null"))
                .append(",\"attributes\":{");
            boolean first = true;
            for (Map.Entry<String, String> attribute :
                    event.attributes().entrySet().stream().sorted(Comparator.comparing(Map.Entry::getKey)).toList()) {
                if (!first) {
                    json.append(',');
                }
                first = false;
                json.append(jsonString(attribute.getKey())).append(':').append(jsonString(attribute.getValue()));
            }
            return json.append("}}").toString();
        }

        private static String jsonString(String value) {
            StringBuilder result = new StringBuilder(value.length() + 2).append('"');
            for (int index = 0; index < value.length(); index++) {
                char character = value.charAt(index);
                switch (character) {
                    case '"' -> result.append("\\\"");
                    case '\\' -> result.append("\\\\");
                    case '\b' -> result.append("\\b");
                    case '\f' -> result.append("\\f");
                    case '\n' -> result.append("\\n");
                    case '\r' -> result.append("\\r");
                    case '\t' -> result.append("\\t");
                    default -> {
                        // Preserve accepted UTF-16 units across the stream's byte encoder.
                        if (character < 0x20 || Character.isSurrogate(character)) {
                            result.append(String.format(Locale.ROOT, "\\u%04x", (int) character));
                        } else {
                            result.append(character);
                        }
                    }
                }
            }
            return result.append('"').toString();
        }
    }
}
