package com.alibaba.compileflow.agent.cli;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.api.runtime.AgentRunHandle;
import com.alibaba.compileflow.agent.core.AgentRunners;
import com.alibaba.compileflow.agent.api.runtime.AgentRunner;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/** Minimal developer CLI; production hosts embed the same APIs directly. */
public final class CompileFlowAgentCli {

    private final PrintStream output;
    private final PrintStream error;
    private final ClassLoader classLoader;

    public CompileFlowAgentCli(
            PrintStream output,
            PrintStream error,
            ClassLoader classLoader) {
        this.output = Objects.requireNonNull(output, "output");
        this.error = Objects.requireNonNull(error, "error");
        this.classLoader = Objects.requireNonNull(classLoader, "classLoader");
    }

    public static void main(String[] args) {
        int code = new CompileFlowAgentCli(
                System.out,
                System.err,
                Thread.currentThread().getContextClassLoader())
                .execute(List.of(args));
        if (code != 0) {
            System.exit(code);
        }
    }

    public int execute(List<String> arguments) {
        Objects.requireNonNull(arguments, "arguments");
        if (arguments.isEmpty()
                || arguments.get(0).equals("help")
                || arguments.get(0).equals("--help")) {
            usage();
            return 0;
        }
        try {
            return switch (arguments.get(0)) {
                case "doctor" -> doctor();
                case "explain" -> explain(arguments.subList(
                        1, arguments.size()));
                case "run" -> run(arguments.subList(1, arguments.size()));
                default -> {
                    error.println("Unknown command: " + arguments.get(0));
                    usage();
                    yield 2;
                }
            };
        } catch (IllegalArgumentException invalid) {
            error.println("error: " + invalid.getMessage());
            return 2;
        } catch (RuntimeException failure) {
            error.println("failure: " + safeMessage(failure));
            return 1;
        }
    }

    private int doctor() {
        output.println("compileflow-agent-cli=0.1.0-SNAPSHOT");
        output.println("java.version=" + System.getProperty("java.version"));
        output.println("java.feature=" + Runtime.version().feature());
        output.println("runtime.compatible="
                + (Runtime.version().feature() >= 17));
        return Runtime.version().feature() >= 17 ? 0 : 1;
    }

    private int explain(List<String> arguments) {
        ParsedArguments parsed = ParsedArguments.parse(arguments, false);
        AgentApplication application = loadApplication(parsed.applicationClass());
        Agent agent = application.agent();
        output.println("agent=" + agent.id().value() + "@" + agent.version());
        output.println("model=" + agent.modelId());
        output.println("toolCalling="
                + agent.modelCapabilities().toolCalling());
        output.println("structuredOutput="
                + agent.outputSchema().map(schema -> schema.name())
                .orElse("none"));
        output.println("structuredOutput.dialect="
                + agent.outputSchema()
                .map(schema -> schema.dialect().uri())
                .orElse("none"));
        output.println("tools=" + agent.tools().size());
        agent.tools().forEach(tool -> output.println(
                "tool=" + tool.spec().name()
                        + ";effect=" + tool.spec().effect().kind()
                        + ";risk=" + tool.spec().effect().risk()
                        + ";recovery=" + tool.spec().effect().recovery()
                        + ";schemaDialect="
                        + tool.spec().schemaDialect().uri()
                        + ";structuredOutput="
                        + tool.spec().outputJsonSchema().isPresent()
                        + ";capabilities="
                        + String.join(",", tool.spec().requiredCapabilities())));
        output.println("budget.providerTurns="
                + agent.budget().maxProviderTurns());
        output.println("budget.toolCalls=" + agent.budget().maxToolCalls());
        output.println("budget.externalWrites="
                + agent.budget().maxExternalWrites());
        output.println("budget.approvalRequests="
                + agent.budget().maxApprovalRequests());
        output.println("budget.inputTokens="
                + agent.budget().maxInputTokens());
        output.println("budget.inputMessages="
                + agent.budget().maxInputMessages());
        output.println("budget.inputCharacters="
                + agent.budget().maxInputCharacters());
        output.println("budget.outputTokens="
                + agent.budget().maxOutputTokens());
        output.println("budget.events=" + agent.budget().maxEvents());
        output.println("budget.usagePolicy="
                + agent.budget().usageBudgetPolicy());
        return 0;
    }

    private int run(List<String> arguments) {
        ParsedArguments parsed = ParsedArguments.parse(arguments, true);
        AgentApplication application = loadApplication(parsed.applicationClass());
        AgentRequest request = AgentRequest.text(parsed.prompt());
        if (parsed.sessionId() != null) {
            request = request.inSession(SessionId.of(parsed.sessionId()));
        }
        try (AgentRunner runner = AgentRunners.local(
                application.runnerOptions())) {
            AgentRunHandle handle = runner.start(application.agent(), request);
            EventSubscriber events = parsed.events()
                    ? new EventSubscriber(error)
                    : null;
            if (events != null) {
                handle.events().subscribe(events);
            }
            AgentResult result = handle.await();
            if (events != null) {
                events.awaitCompletion();
            }
            if (!result.text().isEmpty()) {
                output.println(result.text());
            }
            if (result.termination()
                    != com.alibaba.compileflow.agent.api.runtime.RunTermination.COMPLETED) {
                error.println("termination=" + result.termination());
                error.println("reasonCode="
                        + result.metadata().getOrDefault("reasonCode", "unknown"));
                return 1;
            }
            return 0;
        }
    }

    private AgentApplication loadApplication(String className) {
        if (className != null) {
            try {
                Class<?> type = Class.forName(className, true, classLoader);
                if (!AgentApplication.class.isAssignableFrom(type)) {
                    throw new IllegalArgumentException(
                            className + " does not implement AgentApplication");
                }
                return (AgentApplication) type.getDeclaredConstructor()
                        .newInstance();
            } catch (ReflectiveOperationException reflectionFailure) {
                throw new IllegalArgumentException(
                        "Could not create AgentApplication " + className,
                        reflectionFailure);
            }
        }
        List<AgentApplication> discovered = ServiceLoader.load(
                        AgentApplication.class, classLoader)
                .stream()
                .map(ServiceLoader.Provider::get)
                .toList();
        if (discovered.size() != 1) {
            throw new IllegalArgumentException(
                    "Expected exactly one AgentApplication service; found "
                            + discovered.size()
                            + ". Use --app <class> to select one.");
        }
        return discovered.get(0);
    }

    private void usage() {
        output.println("CompileFlow Agent CLI");
        output.println("  doctor");
        output.println("  explain [--app <AgentApplication class>]");
        output.println("  run [--app <class>] [--session <id>] [--events] <prompt>");
    }

    private static String safeMessage(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.lang.reflect.InvocationTargetException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank()
                ? current.getClass().getSimpleName()
                : message;
    }

    private record ParsedArguments(
            String applicationClass,
            String sessionId,
            boolean events,
            String prompt) {

        private static ParsedArguments parse(
                List<String> arguments, boolean promptRequired) {
            String application = null;
            String session = null;
            boolean events = false;
            List<String> prompt = new ArrayList<>();
            for (int index = 0; index < arguments.size(); index++) {
                String argument = arguments.get(index);
                switch (argument) {
                    case "--app" -> {
                        if (++index >= arguments.size()) {
                            throw new IllegalArgumentException(
                                    "--app requires a class name");
                        }
                        application = arguments.get(index);
                    }
                    case "--session" -> {
                        if (++index >= arguments.size()) {
                            throw new IllegalArgumentException(
                                    "--session requires an ID");
                        }
                        session = arguments.get(index);
                    }
                    case "--events" -> events = true;
                    default -> prompt.add(argument);
                }
            }
            if (!promptRequired && (!prompt.isEmpty()
                    || session != null || events)) {
                throw new IllegalArgumentException(
                        "explain accepts only --app");
            }
            String promptText = String.join(" ", prompt).trim();
            if (promptRequired && promptText.isEmpty()) {
                throw new IllegalArgumentException("run requires a prompt");
            }
            return new ParsedArguments(
                    application, session, events, promptText);
        }
    }

    private static final class EventSubscriber
            implements Flow.Subscriber<AgentEvent> {

        private final PrintStream output;
        private final CountDownLatch complete = new CountDownLatch(1);

        private EventSubscriber(PrintStream output) {
            this.output = output;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(AgentEvent event) {
            output.println("event schema=" + event.schemaVersion()
                    + " sequence=" + event.sequence()
                    + " code=" + event.code().value());
        }

        @Override
        public void onError(Throwable throwable) {
            output.println("event-stream-failure=" + safeMessage(throwable));
            complete.countDown();
        }

        @Override
        public void onComplete() {
            complete.countDown();
        }

        private void awaitCompletion() {
            try {
                complete.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
