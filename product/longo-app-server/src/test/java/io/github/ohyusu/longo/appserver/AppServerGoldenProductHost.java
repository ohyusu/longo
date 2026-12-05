package io.github.ohyusu.longo.appserver;

import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptItem;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptToolCall;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionListPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListQuery;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.appserver.session.CodeSessionContinuation;
import io.github.ohyusu.longo.appserver.session.CodeSessionCompletion;
import io.github.ohyusu.longo.appserver.session.CodeExecutionEnvironmentKind;
import io.github.ohyusu.longo.appserver.session.CodeTaskOutcome;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.governance.policy.PolicyDecision;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import io.github.ohyusu.longo.harness.session.input.InMemorySessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import io.github.ohyusu.longo.governance.policy.ToolPolicyAdmissionGate;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Deterministic Product Host used by cross-language and distribution gates.
 */
public final class AppServerGoldenProductHost implements CodeProductHost {
    private static final String SESSION_ID_FILE = "golden-session-id.txt";
    private final AtomicInteger patchTasks = new AtomicInteger();
    private final InMemorySessionInputInbox retainedInputs = new InMemorySessionInputInbox();

    public AppServerGoldenProductHost() {
        if (scenario().equals("retained-input")) {
            retainedInputs.offer(SessionId.of("session-retained-golden"), RunId.of("run-retained-golden"),
                    SessionInputPlacement.FOLLOW_UP,
                    AgentMessage.user(MessageId.of("message-retained-golden"), "Run the targeted verification next."));
        }
        if (scenario().equals("transcript-input")) {
            seedTranscriptInputs();
        }
    }

    @Override
    public Optional<SessionInputInbox> sessionInputInbox() {
        return scenario().equals("retained-input") || controlDelayMillis() > 0
                ? Optional.of(retainedInputs)
                : Optional.empty();
    }

    public List<CodeSessionSummary> sessions(int limit) {
        if (!scenario().equals("session") || limit < 1) {
            return List.of();
        }
        Path directory = sessionDirectory();
        if (directory == null) {
            return List.of();
        }
        Path identity = directory.resolve(SESSION_ID_FILE);
        if (!Files.isRegularFile(identity)) {
            return List.of();
        }
        try {
            SessionId sessionId = SessionId.of(Files.readString(identity).trim());
            FileSessionStore store = new FileSessionStore(directory);
            SessionHead head = store.head(sessionId).toCompletableFuture().join();
            if (head.version() < 1) {
                return List.of();
            }
            SessionPage first = store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join();
            String title = first.entries().get(0).message().requireTextOnly().replaceAll("\\s+", " ").trim();
            return List.of(
                    new CodeSessionSummary(sessionId, title,
                            Files.getLastModifiedTime(dataPath(directory, sessionId)).toInstant(), head.version(),
                            "fixture", "fixture-model", "", 8_192, CodeSessionCompletion.COMPLETED,
                            CodeSessionContinuation.NORMAL, Optional.empty(), 0, CodeTaskOutcome.UNAVAILABLE,
                            CodeExecutionEnvironmentKind.LOCAL));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public CodeSessionListPage sessions(CodeSessionListQuery query) {
        if (query.archived() || !query.cursor().isEmpty()) {
            return new CodeSessionListPage(List.of(), "", 0);
        }
        List<CodeSessionSummary> sessions = sessions(query.limit());
        return new CodeSessionListPage(sessions, "", sessions.size());
    }

    @Override
    public Set<CodeProductCapability> capabilities() {
        return sessionDirectory() != null
                ? Set.of(CodeProductCapability.SESSION_TRANSCRIPT)
                : Set.of();
    }

    @Override
    public Optional<CodeSessionTranscriptPage> sessionTranscript(SessionId sessionId, long snapshotVersion,
            long beforeSequence, int maxItems) {
        Path directory = sessionDirectory();
        if (directory == null || !Files.isRegularFile(dataPath(directory, sessionId))) {
            return Optional.empty();
        }
        SessionCursor cursor =
                snapshotVersion == -1
                ? SessionCursor.start(sessionId)
                : new SessionCursor(sessionId, snapshotVersion, 1);
        SessionPage snapshot =
                new FileSessionStore(directory)
            .page(cursor, SessionStore.MAX_PAGE_ENTRIES)
            .toCompletableFuture()
            .join();
        if (snapshot.nextCursor().isPresent()) {
            throw new IllegalStateException("Golden transcript exceeds the bounded fixture page");
        }
        long resolvedBefore = snapshotVersion == -1 ? snapshot.head().version() + 1 : beforeSequence;
        boolean includeToolInputs = scenario().equals("transcript-input");
        List<CodeSessionTranscriptItem> newestFirst = new ArrayList<>();
        boolean hasMore = false;
        List<SessionEntry> entries = snapshot.entries();
        for (int index = entries.size() - 1; index >= 0; index--) {
            SessionEntry entry = entries.get(index);
            if (entry.sequence() >= resolvedBefore
                    || (entry.message().role() != MessageRole.USER
                    && (entry.message().role() != MessageRole.ASSISTANT
                    || !includeToolInputs && !entry.message().toolCalls().isEmpty()))) {
                continue;
            }
            if (newestFirst.size() >= maxItems) {
                hasMore = true;
                break;
            }
            DisplayText display = displayText(entry.message().requireTextOnly());
            newestFirst.add(
                    new CodeSessionTranscriptItem(entry.sequence(), entry.runId(), entry.message().id(),
                            entry.message().role(), display.content(), display.truncated(), display.replaced(),
                            List.of(), List.of(), false, entry.message().toolCalls().stream()
                                    .map(call -> new CodeSessionTranscriptToolCall(call.id(), call.toolName(),
                                            call.input().raw(), false)).toList(),
                            false, "", "", "", "", entry.createdAt()));
        }
        long nextBeforeSequence = hasMore ? newestFirst.get(newestFirst.size() - 1).sequence() : 0;
        Collections.reverse(newestFirst);
        return Optional.of(
                new CodeSessionTranscriptPage(sessionId, snapshot.head().version(), resolvedBefore, newestFirst, hasMore,
                        nextBeforeSequence));
    }

    @Override
    public Optional<CodeSessionInputOccurrence> committedSessionInput(SessionId sessionId, MessageId messageId) {
        Path directory = sessionDirectory();
        if (!scenario().equals("session") || directory == null || !Files.isRegularFile(dataPath(directory, sessionId))) {
            return Optional.empty();
        }
        SessionPage snapshot = new FileSessionStore(directory)
            .page(SessionCursor.start(sessionId), SessionStore.MAX_PAGE_ENTRIES)
            .toCompletableFuture()
            .join();
        if (snapshot.nextCursor().isPresent()) {
            throw new IllegalStateException("Golden task reconciliation exceeds the bounded fixture page");
        }
        CodeSessionInputOccurrence found = null;
        for (SessionEntry entry : snapshot.entries()) {
            if (!entry.message().id().equals(messageId)) {
                continue;
            }
            if (entry.message().role() != MessageRole.USER || found != null) {
                throw new IllegalStateException("Golden task input identity is not one unique USER occurrence");
            }
            found = new CodeSessionInputOccurrence(entry.runId(), entry.message());
        }
        return Optional.ofNullable(found);
    }

    @Override
    public void prepareSession(SessionId sessionId) {
        if (!scenario().equals("session")) {
            return;
        }
        Path directory = sessionDirectory();
        if (directory == null) {
            throw new IllegalArgumentException("Golden session scenario requires a session directory");
        }
        try {
            Files.createDirectories(directory);
            Files.writeString(directory.resolve(SESSION_ID_FILE), sessionId.value(), StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public CodeTask open(CodeTaskRequest request) {
        var approvals = request.approvals();
        Optional<SessionId> sessionId = request.sessionId();
        String configured = System.getProperty("longo.golden.workspace");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("LONGO_GOLDEN_WORKSPACE");
        }
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("LONGO_WORKSPACE");
        }
        if (configured == null || configured.isBlank()) {
            throw new IllegalArgumentException("longo.golden.workspace is required");
        }
        Path workspace = Path.of(configured).toAbsolutePath().normalize();
        try {
            Files.createDirectories(workspace);
            boolean patchScenario = scenario().equals("patch");
            Path artifactDirectory = patchScenario
                    ? Files.createTempDirectory("compileflow-golden-patch-artifacts-")
                    : workspace.resolve(".artifacts");
            CodeWorkspace codeWorkspace = CodeWorkspace
                .builder(workspace)
                .artifactDirectory(artifactDirectory)
                .build();
            AgentRunnerOptions.Builder runnerOptions = AgentRunnerOptions
                .builder()
                .toolAdmissionGate(
                        new ToolPolicyAdmissionGate(context -> CompletableFuture.completedFuture(
                                        patchScenario && context.effectKind() == EffectKind.WRITE
                                        ? PolicyDecision.requireApproval("golden.exact-write-approval",
                                                "Golden patch fixture requires exact review", "golden.patch")
                                        : PolicyDecision.allow("golden.allow", "Golden fixture allows this call")),
                                approvals,
                                Set.of(CodeWorkspace.READ_CAPABILITY, CodeWorkspace.WRITE_CAPABILITY,
                                        CodeWorkspace.COMMAND_CAPABILITY), Clock.systemUTC()));
            Path sessionDirectory = sessionDirectory();
            AgentRunner runner = sessionDirectory != null && sessionId.isPresent()
                    ? new SessionAgentRunner(sessionId.orElseThrow(), new FileSessionStore(sessionDirectory), null,
                            runnerOptions.build(), retainedInputs)
                    : AgentRunners.create(runnerOptions.build());
            AgentModel model = patchScenario
                    ? patchModel(workspace, artifactDirectory, patchTasks.incrementAndGet())
                    : model(workspace, artifactDirectory);
            CodeAgentService service = new CodeAgentService(runner, model, codeWorkspace);
            return new CodeTask() {
                @Override
                public CodeAgentService service() {
                    return service;
                }

                @Override
                public void close() {
                    runner.close();
                    codeWorkspace.close();
                }
            };
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static void seedTranscriptInputs() {
        Path directory = sessionDirectory();
        if (directory == null) {
            throw new IllegalArgumentException("Golden transcript-input scenario requires a session directory");
        }
        try {
            Files.createDirectories(directory);
            SessionId sessionId = SessionId.of("session-transcript-input-golden");
            FileSessionStore store = new FileSessionStore(directory);
            if (store.head(sessionId).toCompletableFuture().join().version() == 0) {
                List<ToolCall> calls = List.of(
                        new ToolCall(ToolCallId.of("whitespace-json"), "lookup", " \n{\"value\":1}\t "),
                        ToolCall.freeForm(ToolCallId.of("empty-free-form"), "lookup", "", Map.of()),
                        ToolCall.freeForm(ToolCallId.of("whitespace-free-form"), "lookup", " \t\n", Map.of()));
                RunId runId = RunId.of("run-transcript-input-golden");
                store.append(sessionId, 0, List.of(
                        new SessionEntry(1, runId,
                                AgentMessage.user(MessageId.of("transcript-input-user"), "Inspect exact Tool inputs"),
                                Instant.EPOCH, Map.of()),
                        new SessionEntry(2, runId,
                                AgentMessage.assistant(MessageId.of("transcript-input-proposal"), "", calls),
                                Instant.EPOCH.plusSeconds(1), Map.of()))).toCompletableFuture().join();
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static AgentModel model(Path workspace, Path artifactDirectory) throws IOException {
        if (scenario().equals("session")) {
            return new SessionResumeModel();
        }
        long delayMillis = controlDelayMillis();
        if (delayMillis > 0) {
            return new ControlBoundaryModel(delayMillis);
        }
        return new ScriptedModel("app-server-golden-main")
            .enqueue(response("golden-final", "Java→TypeScript final 😀"));
    }

    private static String scenario() {
        String configured = System.getProperty("longo.golden.scenario");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("LONGO_GOLDEN_SCENARIO");
        }
        if (configured == null || configured.isBlank()) {
            configured = "final";
        }
        configured = configured.trim();
        if (!configured.equals("final") && !configured.equals("patch") && !configured.equals("session")
                && !configured.equals("retained-input") && !configured.equals("transcript-input")) {
            throw new IllegalArgumentException("Golden scenario must be final, patch, session, retained-input or transcript-input");
        }
        return configured;
    }

    private static Path sessionDirectory() {
        String configured = System.getProperty("longo.golden.session.directory");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("LONGO_GOLDEN_SESSION_DIRECTORY");
        }
        return configured == null || configured.isBlank() ? null : Path.of(configured).toAbsolutePath().normalize();
    }

    private static AgentModel patchModel(Path workspace, Path artifactDirectory, int taskNumber) throws IOException {
        Path source = workspace.resolve("src/Calculator.java");
        Path classes = Files.createDirectories(artifactDirectory.resolve("classes"));
        String digest = sha256(Files.readAllBytes(source));
        String patchArguments = "{\"files\":[{\"path\":\"src/Calculator.java\"," + "\"expectedSha256\":\"" + digest
                + "\",\"replacements\":[{" + "\"oldText\":\"return left - right;\","
                + "\"newText\":\"return left + right;\"}]}]}";
        String javac = System.getenv().getOrDefault("LONGO_GOLDEN_JAVAC",
                Path.of(System.getProperty("java.home"), "bin", "javac").toString());
        String commandArguments = "{\"argv\":[\"" + jsonString(javac) + "\",\"-encoding\",\"UTF-8\",\"-d\",\""
                + jsonString(classes.toString()) + "\",\"src/Calculator.java\"," + "\"test/CalculatorTest.java\"]}";
        return new ScriptedModel("app-server-golden-patch")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("golden-patch-turn-" + taskNumber), "",
                    List.of(
                            new ToolCall(ToolCallId.of("golden-patch-call-" + taskNumber), "apply_patch", patchArguments)))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("golden-verify-turn-" + taskNumber), "",
                    List.of(
                            new ToolCall(ToolCallId.of("golden-verify-call-" + taskNumber), "run_command",
                                    commandArguments)))))
            .enqueue(
                    response("golden-patch-final-" + taskNumber,
                            "Golden patch compiled; independent verification remains authoritative"));
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required", impossible);
        }
    }

    private static Path dataPath(Path directory, SessionId sessionId) {
        return directory.resolve(sha256(sessionId.value().getBytes(StandardCharsets.UTF_8)) + ".jsonl");
    }

    private static String jsonString(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static DisplayText displayText(String source) {
        String normalized = source.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder result = new StringBuilder(normalized.length());
        int bytes = 0;
        boolean replaced = false;
        boolean truncated = false;
        for (int offset = 0; offset < normalized.length(); ) {
            int codePoint = normalized.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || (codePoint != '\n' && codePoint != '\t'
                    && (Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT))) {
                codePoint = '\uFFFD';
                replaced = true;
            }
            int encoded = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + encoded > 32 * 1_024) {
                truncated = true;
                break;
            }
            result.appendCodePoint(codePoint);
            bytes += encoded;
        }
        return new DisplayText(result.toString(), truncated, replaced);
    }

    private record DisplayText(String content, boolean truncated, boolean replaced) {}

    private static long controlDelayMillis() {
        String configured = System.getProperty("longo.golden.control.delay.millis");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("LONGO_GOLDEN_CONTROL_DELAY_MILLIS");
        }
        if (configured == null || configured.isBlank()) {
            return 0;
        }
        long delay;
        try {
            delay = Long.parseLong(configured);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Golden control delay must be an integer", failure);
        }
        if (delay < 1 || delay > 10_000) {
            throw new IllegalArgumentException("Golden control delay must be between 1 and 10000 ms");
        }
        return delay;
    }

    private static ModelResponse response(String id, String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), text, List.of()));
    }

    /**
     * Fails unless a fresh task receives the exact committed Session history.
     */
    private static final class SessionResumeModel implements AgentModel {
        @Override
        public String id() {
            return "app-server-golden-session-resume";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            List<String> conversation = request
                .messages()
                .stream()
                .filter(message -> message.role() == MessageRole.USER || message.role() == MessageRole.ASSISTANT)
                .map(AgentMessage::requireTextOnly)
                .toList();
            if (conversation.equals(List.of("Persist this first task message."))) {
                return CompletableFuture.completedFuture(
                        response("golden-session-first-answer", "First task answer persisted."));
            }
            if (conversation.equals(List.of("Persist this first task message.", "First task answer persisted.",
                    "Resume this exact history in the next task."))) {
                return CompletableFuture.completedFuture(
                        response("golden-session-resumed-answer",
                                "Session history verified across fresh task resources."));
            }
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Golden session history mismatch: " + conversation));
        }
    }

    /**
     * Delays control boundaries so the process gate can exercise both queues.
     */
    private static final class ControlBoundaryModel implements AgentModel {
        private final long boundaryDelayMillis;
        private final AtomicInteger requests = new AtomicInteger();

        private ControlBoundaryModel(long boundaryDelayMillis) {
            this.boundaryDelayMillis = boundaryDelayMillis;
        }

        @Override
        public String id() {
            return "app-server-golden-control";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            int requestNumber = requests.incrementAndGet();
            ModelResponse result = switch (requestNumber) {
                case 1 -> response("golden-candidate", "candidate");
                case 2 -> response("golden-steered", "steering consumed");
                case 3 -> response("golden-controlled-final", "Java→TypeScript controlled final 😀");
                default -> throw new IllegalStateException("Unexpected golden model request " + requestNumber);
            };
            if (requestNumber >= 3) {
                return CompletableFuture.completedFuture(result);
            }
            return CompletableFuture.supplyAsync(() -> result,
                    CompletableFuture.delayedExecutor(boundaryDelayMillis, TimeUnit.MILLISECONDS));
        }
    }
}
