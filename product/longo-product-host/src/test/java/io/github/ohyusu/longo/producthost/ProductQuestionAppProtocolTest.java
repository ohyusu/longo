package io.github.ohyusu.longo.producthost;

import java.io.UncheckedIOException;
import java.util.Base64;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.appserver.LongoAppServer;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import static org.assertj.core.api.Assertions.assertThat;

class ProductQuestionAppProtocolTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    @TempDir
    Path workspace;
    @TempDir
    Path runtimeRoot;

    @Test
    @Timeout(30)
    void reviewsAndForksCompletedWorkWhileAnotherAuthoritativeRunWaitsForAnAnswer() throws Exception {
        Path reviewed = workspace.resolve("Reviewed.java");
        Files.createDirectories(workspace.resolve("target/classes"));
        Files.writeString(reviewed, "final class Reviewed { int value() { return 1; } }\n");
        String patchArguments = JSON.writeValueAsString(Map.of("files",
                List.of(Map.of("path", "Reviewed.java", "expectedSha256", sha256(Files.readAllBytes(reviewed)),
                        "replacements", List.of(Map.of("oldText", "return 1", "newText", "return 2"))))));
        String verificationArguments = JSON.writeValueAsString(Map.of("argv",
                List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(), "-d", "target/classes",
                        "Reviewed.java")));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_"
                        + "PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY",
                        "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        String questionCallId = "q".repeat(160);
        String arguments = JSON.writeValueAsString(Map.of("question", "Which retry policy should this task preserve?",
                "options", List.of("Keep 3 attempts", "Raise to 5 attempts"), "allowFreeText", false));
        ScriptedModel model = new ScriptedModel("product-question-protocol")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("source-patch"), "",
                    List.of(new ToolCall(ToolCallId.of("source-patch-call"), "apply_patch", patchArguments)))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("source-verification"), "",
                    List.of(
                            new ToolCall(ToolCallId.of("source-verification-call"), "run_command", verificationArguments)))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("source-final"),
                    "The completed source is ready to branch", List.of())))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("question-turn"), "",
                    List.of(new ToolCall(ToolCallId.of(questionCallId), "ask_user", arguments)))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("question-final"),
                    "The task will keep 3 attempts", List.of())));
        LongoAppServer server =
                new LongoAppServer("question-runtime", new LongoCodeProductHost(configuration, model));

        try (Connection connection = new Connection(server)) {
            connection.send(
                    request("init", "initialize",
                            "{\"protocolVersion\":\"2\"," + "\"clientVersion\":\"question-e2e\",\"capabilities\":{" + capabilities() + "}}"));
            JsonNode initialized = connection.response("init");
            assertThat(initialized.at("/result/negotiated/questionRequests").booleanValue()).isTrue();
            assertThat(initialized.at("/result/capabilities/questionRequests").booleanValue()).isTrue();
            connection.event("initialized");

            connection.send(
                    request("source", "run/start",
                            "{\"prompt\":" + promptJson("Create one completed source task")
                            + ",\"inputId\":\"source-input\",\"sessionId\":\"completed-source\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                            + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            JsonNode sourceResponse = connection.response("source");
            assertThat(sourceResponse.get("error")).describedAs(sourceResponse.toString()).isNull();
            String sourceRunId = sourceResponse.at("/result/runId").stringValue();
            assertThat(sourceRunId).isNotBlank();
            String approvalId = connection.event("approval/requested").at("/params/data/approvalId").stringValue();
            connection.send(
                    request("approve-source", "approval/respond",
                            "{\"approvalId\":\"" + approvalId + "\",\"outcome\":\"APPROVED\",\"scope\":\"ONCE\","
                            + "\"actor\":\"test-user\",\"reason\":\"Reviewed exact source patch\"}"));
            assertThat(connection.response("approve-source").at("/result/accepted").booleanValue()).isTrue();
            connection.resetEvents();
            String verificationApprovalId =
                    connection.event("approval/requested").at("/params/data/approvalId").stringValue();
            connection.send(
                    request("approve-verification", "approval/respond",
                            "{\"approvalId\":\"" + verificationApprovalId
                            + "\",\"outcome\":\"APPROVED\",\"scope\":\"ONCE\","
                            + "\"actor\":\"test-user\",\"reason\":\"Run exact verification\"}"));
            assertThat(connection.response("approve-verification").at("/result/accepted").booleanValue()).isTrue();
            connection.event("run/completed");
            assertThat(Files.readString(reviewed)).contains("return 2");
            connection.send(
                    request("source-evidence", "session/run/evidence",
                            "{\"sessionId\":\"completed-source\",\"snapshotVersion\":-1," + "\"beforeVersion\":0,\"maxItems\":8}"));
            JsonNode sourceEvidence = connection.response("source-evidence").get("result");
            assertThat(sourceEvidence.get("found").booleanValue()).isTrue();
            long sourceVersion = sourceEvidence.get("snapshotVersion").longValue();
            assertThat(sourceEvidence.get("items"))
                .extracting(item -> item.get("runId").stringValue())
                .contains(sourceRunId);
            connection.resetEvents();

            connection.send(
                    request("start", "run/start",
                            "{\"prompt\":" + promptJson("Resolve the retry policy before editing")
                            + ",\"inputId\":\"question-input\",\"sessionId\":\"active-question\",\"intent\":\"NORMAL\","
                            + "\"approvalPolicy\":\"REQUEST_APPROVAL\",\"collaborationMode\":\"DEFAULT\","
                            + "\"modelProfileId\":\"\",\"metadata\":{}}"));
            String activeRunId = connection.response("start").at("/result/runId").stringValue();
            assertThat(activeRunId).isNotBlank();

            JsonNode requested = connection.event("question/requested");
            JsonNode question = requested.at("/params/data");
            String interactionId = question.get("interactionId").stringValue();
            assertThat(interactionId).matches("question:[0-9a-f]{64}");
            assertThat(question.get("question").stringValue()).isEqualTo(
                    "Which retry policy should this task preserve?");
            assertThat(question.get("options"))
                .extracting(JsonNode::stringValue)
                .containsExactly("Keep 3 attempts", "Raise to 5 attempts");
            assertThat(question.get("allowFreeText").booleanValue()).isFalse();
            assertThat(requested.at("/params/toolCallId").stringValue()).isEqualTo(questionCallId);

            connection.send(
                    request("source-diff", "session/run/diff",
                            "{\"sessionId\":\"completed-source\",\"sessionVersion\":" + sourceVersion + ",\"runId\":\""
                            + sourceRunId + "\",\"cursor\":0,\"maxEntries\":8}"));
            JsonNode sourceDiff = connection.response("source-diff").get("result");
            assertThat(sourceDiff.get("found").booleanValue()).isTrue();
            JsonNode reviewedDiff = sourceDiff
                .get("entries")
                .values()
                .stream()
                .filter(entry -> entry.get("path").stringValue().equals("Reviewed.java"))
                .findFirst()
                .orElseThrow();
            assertThat(reviewedDiff.get("patchAvailable").booleanValue()).isTrue();
            String patchUri = reviewedDiff.get("patchUri").stringValue();
            connection.send(
                    request("source-patch-artifact", "artifact/read",
                            "{\"uri\":\"" + patchUri + "\",\"offset\":0,\"maxBytes\":65536}"));
            byte[] patch = Base64
                .getDecoder()
                .decode(connection.response("source-patch-artifact").at("/result/data").stringValue());
            assertThat(new String(patch, StandardCharsets.UTF_8))
                .contains("-final class Reviewed { int value() { return 1; } }")
                .contains("+final class Reviewed { int value() { return 2; } }");
            connection.send(
                    request("active-snapshot", "runtime/snapshot",
                            "{\"runId\":\"" + activeRunId + "\",\"snapshotSequence\":0,\"cursor\":0,\"maxEvents\":128}"));
            JsonNode activeSnapshot = connection.response("active-snapshot").get("result");
            assertThat(activeSnapshot.get("lifecycle").stringValue()).isEqualTo("RUNNING");
            assertThat(activeSnapshot.get("runId").stringValue()).isEqualTo(activeRunId);
            assertThat(activeSnapshot.get("events"))
                .extracting(event -> event.get("type").stringValue())
                .contains("question/requested");

            connection.send(
                    request("fork", "session/fork",
                            "{\"sourceSessionId\":\"completed-source\",\"targetSessionId\":\"source-branch\","
                            + "\"sourceVersion\":-1,\"modelProfile\":\"INHERIT\"}"));
            JsonNode forked = connection.response("fork").get("result");
            assertThat(forked.get("sourceSessionId").stringValue()).isEqualTo("completed-source");
            assertThat(forked.get("targetSessionId").stringValue()).isEqualTo("source-branch");
            assertThat(forked.get("sourceVersion").longValue()).isPositive();
            assertThat(model.requests()).hasSize(4);

            connection.send(
                    request("answer", "question/answer",
                            "{\"interactionId\":\"" + interactionId + "\",\"answer\":\"Keep 3 attempts\"}"));
            assertThat(connection.response("answer").at("/result/accepted").booleanValue()).isTrue();

            JsonNode answered = connection.event("question/answered");
            assertThat(answered.at("/params/data/interactionId").stringValue()).isEqualTo(interactionId);
            assertThat(answered.at("/params/data/answer").stringValue()).isEqualTo("Keep 3 attempts");
            connection.event("run/completed");

            assertThat(connection.eventIndex("question/requested")).isLessThan(connection.eventIndex(
                    "question/answered"));
            assertThat(connection.eventIndex("question/answered")).isLessThan(connection.eventIndex("tool/finished"));
            assertThat(connection.eventIndex("tool/finished")).isLessThan(connection.eventIndex("run/completed"));
        }

        assertThat(model.requests()).hasSize(5);
        assertThat(model.requests().get(4).messages())
            .filteredOn(message -> message.role() == MessageRole.TOOL)
            .singleElement()
            .satisfies(message -> assertThat(message.toolResultPayload().orElseThrow().requireTextOnly())
                .isEqualTo("{\"answer\":\"Keep 3 attempts\"}"));
    }

    @Test
    @Timeout(20)
    void preservesExactWhitespaceInOfferedQuestionOptions() throws Exception {
        roundTripsExactQuestionAnswer("  Keep 3 attempts  ", List.of("  Keep 3 attempts  "), false);
    }

    @Test
    @Timeout(20)
    void preservesMultilineOfferedQuestionOptions() throws Exception {
        roundTripsExactQuestionAnswer("Keep 3\nattempts", List.of("Keep 3\nattempts"), false);
    }

    @Test
    @Timeout(20)
    void preservesMultilineHumanQuestionContent() throws Exception {
        roundTripsExactQuestionAnswer("\tKeep 3 attempts\nthen stop  ", List.of(), true);
    }

    @Test
    @Timeout(20)
    void ordinaryQuestionAnswerStillRoundTrips() throws Exception {
        roundTripsExactQuestionAnswer("Keep 3 attempts", List.of("Keep 3 attempts"), false);
    }

    private void roundTripsExactQuestionAnswer(String answer, List<String> options, boolean allowFreeText)
            throws Exception {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model",
                "OPENAI_API_KEY", "fixture-secret", "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        String arguments = JSON.writeValueAsString(Map.of("question", "Which exact policy should be retained?",
                "options", options, "allowFreeText", allowFreeText));
        ScriptedModel model = new ScriptedModel("exact-question-content")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("question"), "",
                    List.of(new ToolCall(ToolCallId.of("question-call"), "ask_user", arguments)))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer-observed"),
                    "The user's policy has been recorded", List.of())));
        LongoAppServer server = new LongoAppServer("exact-question-runtime",
                new LongoCodeProductHost(configuration, model));
        try (Connection connection = new Connection(server)) {
            connection.send(request("init", "initialize",
                    "{\"protocolVersion\":\"2\",\"clientVersion\":\"exact-question-e2e\",\"capabilities\":{"
                            + capabilities() + "}}"));
            assertThat(connection.response("init").get("error")).isNull();
            connection.event("initialized");
            connection.send(request("start", "run/start",
                    "{\"prompt\":" + promptJson("Ask which exact policy to retain")
                            + ",\"inputId\":\"question-input\",\"sessionId\":\"question-content\","
                            + "\"intent\":\"NORMAL\",\"approvalPolicy\":\"REQUEST_APPROVAL\","
                            + "\"collaborationMode\":\"DEFAULT\",\"modelProfileId\":\"\",\"metadata\":{}}"));
            assertThat(connection.response("start").get("error")).isNull();
            JsonNode requested = connection.event("question/requested").at("/params/data");
            assertThat(requested.get("options")).extracting(JsonNode::stringValue).containsExactlyElementsOf(options);
            String interactionId = requested.get("interactionId").stringValue();
            connection.send(request("answer", "question/answer",
                    JSON.writeValueAsString(Map.of("interactionId", interactionId, "answer", answer))));
            JsonNode response = connection.response("answer");
            assertThat(response.get("error")).describedAs(response.toString()).isNull();
            assertThat(response.at("/result/accepted").booleanValue()).isTrue();
            assertThat(connection.event("question/answered").at("/params/data/answer").stringValue())
                .isEqualTo(answer);
            connection.event("run/completed");
        }
        assertThat(model.requests()).hasSize(2);
        assertThat(model.requests().get(1).messages())
            .filteredOn(message -> message.role() == MessageRole.TOOL)
            .singleElement()
            .satisfies(message -> assertThat(message.toolResultPayload().orElseThrow().requireTextOnly())
                .isEqualTo(JSON.writeValueAsString(Map.of("answer", answer))));
    }

    @ParameterizedTest
    @CsvSource({"run/steer,false", "run/followUp,true"})
    @Timeout(45)
    void queuedAndEditedControlEventsPreserveTheSubmittedDisplayPreview(String method, boolean truncated)
            throws Exception {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        String question = JSON.writeValueAsString(Map.of("question", "Continue?", "options", List.of("Yes", "No"),
                "allowFreeText", false));
        ScriptedModel model = new ScriptedModel("control-preview")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("ask"), "",
                    List.of(new ToolCall(ToolCallId.of("wait"), "ask_user", question)))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("done"), "Done.", List.of())))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("followed"), "Done.", List.of())));
        String preview = "界".repeat(1_023) + "🙂";
        String text = truncated ? preview + "好" : preview;
        try (Connection connection = new Connection(new LongoAppServer("control-preview",
                new LongoCodeProductHost(configuration, model)))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"preview\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            assertThat(connection.response("init").get("error")).isNull();
            connection.event("initialized");
            connection.send(request("start", "run/start", JSON.writeValueAsString(Map.of("prompt",
                    JSON.readTree(promptJson("Ask before continuing")), "inputId", "start-input",
                    "sessionId", "preview-session", "intent", "NORMAL", "approvalPolicy", "REQUEST_APPROVAL",
                    "collaborationMode", "DEFAULT", "modelProfileId", "", "metadata", Map.of()))));
            String runId = connection.response("start").at("/result/runId").stringValue();
            String interaction = connection.event("question/requested").at("/params/data/interactionId").stringValue();
            connection.send(request("brief", "task/brief/update", JSON.writeValueAsString(Map.of(
                    "sessionId", "preview-session", "expectedRevision", 1, "objective", "Retain the task context",
                    "successCriteria", List.of(), "constraints", List.of()))));
            assertThat(connection.response("brief").at("/result/applied").booleanValue()).isTrue();
            connection.send(request("control", method, JSON.writeValueAsString(Map.of(
                    "runId", runId, "inputId", "preview-input", "prompt", JSON.readTree(promptJson(text))))));
            assertThat(connection.response("control").at("/result/accepted").booleanValue()).isTrue();
            JsonNode queued = connection.event("run/input-queued").at("/params/data");
            assertThat(queued.get("preview").stringValue()).isEqualTo(preview);
            assertThat(queued.get("truncated").stringValue()).isEqualTo(Boolean.toString(truncated));
            connection.send(request("read", "session/input/read", JSON.writeValueAsString(Map.of(
                    "sessionId", "preview-session", "inputId", "preview-input"))));
            assertThat(connection.response("read").at("/result/prompt/parts/0/text").stringValue()).isEqualTo(text);

            String edited = "Use the edited guidance.";
            connection.send(request("edit", "session/input/replace", JSON.writeValueAsString(Map.of(
                    "sessionId", "preview-session", "inputId", "preview-input", "expectedRevision", 1,
                    "prompt", JSON.readTree(promptJson(edited))))));
            assertThat(connection.response("edit").at("/result/current/0/preview").stringValue()).isEqualTo(edited);
            connection.send(request("answer", "question/answer", JSON.writeValueAsString(Map.of(
                    "interactionId", interaction, "answer", "Yes"))));
            assertThat(connection.response("answer").at("/result/accepted").booleanValue()).isTrue();
            JsonNode consumed = connection.event("run/input-consumed").at("/params/data");
            assertThat(consumed.get("preview").stringValue()).isEqualTo(edited);
            assertThat(consumed.get("truncated").stringValue()).isEqualTo("false");
            connection.event("run/completed");
            assertThat(model.requests()).anySatisfy(call -> assertThat(call.messages())
                .anySatisfy(message -> {
                    assertThat(message.id().value()).isEqualTo("preview-input");
                    assertThat(message.requireTextOnly()).contains(edited, "Retain the task context");
                }));
        }
    }

    @ParameterizedTest
    @CsvSource({"run/steer,STEERING,false", "run/followUp,FOLLOW_UP,true"})
    @Timeout(45)
    void retryAcknowledgesAcceptedReferenceAfterWorkspaceChange(String method, String placement, boolean rename)
            throws Exception {
        Path file = workspace.resolve("Review.txt");
        Files.writeString(file, "first version");
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        String question = JSON.writeValueAsString(Map.of("question", "Continue?", "options", List.of("Yes", "No"),
                "allowFreeText", false));
        ScriptedModel model = new ScriptedModel("retry-reference")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("ask"), "",
                    List.of(new ToolCall(ToolCallId.of("wait"), "ask_user", question)))));
        try (Connection connection = new Connection(new LongoAppServer("retry-reference",
                new LongoCodeProductHost(configuration, model)))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"retry\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            assertThat(connection.response("init").get("error")).isNull();
            connection.event("initialized");
            connection.send(request("start", "run/start", JSON.writeValueAsString(Map.of("prompt",
                    JSON.readTree(promptJson("Ask before continuing")), "inputId", "start-input",
                    "sessionId", "retry-session", "intent", "NORMAL", "approvalPolicy", "REQUEST_APPROVAL",
                    "collaborationMode", "DEFAULT", "modelProfileId", "", "metadata", Map.of()))));
            String runId = connection.response("start").at("/result/runId").stringValue();
            connection.event("question/requested");

            connection.send(request("search", "workspace/reference/search", JSON.writeValueAsString(Map.of(
                    "sessionId", "retry-session", "query", "Review.txt", "kinds", List.of("FILE"), "limit", 1))));
            JsonNode candidate = connection.response("search").at("/result/candidates/0");
            Map<String, Object> reference = Map.of("kind", "REFERENCE", "text", "", "referenceType", "file",
                    "referenceId", candidate.get("id").stringValue(), "referenceLabel", candidate.get("label").stringValue(),
                    "attributes", Map.of("path", candidate.get("path").stringValue()));
            Map<String, Object> prompt = Map.of("version", 1, "parts", List.of(reference), "attachments", List.of(),
                    "metadata", Map.of());
            String control = JSON.writeValueAsString(Map.of("runId", runId, "inputId", "review-input", "prompt", prompt));
            connection.send(request("first", method, control));
            JsonNode first = connection.response("first");
            assertThat(first.at("/result/accepted").booleanValue()).isTrue();
            assertThat(first.at("/result/placement").stringValue()).isEqualTo(placement);
            if (rename) {
                connection.send(request("promote", "session/input/promote", JSON.writeValueAsString(Map.of(
                        "sessionId", "retry-session", "inputId", "review-input", "expectedRevision", 1))));
                assertThat(connection.response("promote").at("/result/outcome").stringValue()).isEqualTo("APPLIED");
                Files.move(file, workspace.resolve("Review-renamed.txt"));
            } else {
                Files.writeString(file, "second version");
            }

            connection.send(request("retry", method, control));
            JsonNode retry = connection.response("retry");
            assertThat(retry.get("error")).as(retry.toString()).isNull();
            assertThat(retry.at("/result/accepted").booleanValue()).isTrue();
            assertThat(retry.at("/result/placement").stringValue()).isEqualTo("STEERING");
            connection.send(request("list", "session/input/list", "{\"sessionId\":\"retry-session\"}"));
            JsonNode items = connection.response("list").at("/result/items");
            assertThat(items).hasSize(1);
            assertThat(items.get(0).get("inputId").stringValue()).isEqualTo("review-input");
            assertThat(items.get(0).get("revision").longValue()).isEqualTo(rename ? 2 : 1);

            connection.send(request("conflict", method, JSON.writeValueAsString(Map.of("runId", runId,
                    "inputId", "review-input", "prompt", JSON.readTree(promptJson("Different content"))))));
            assertThat(connection.response("conflict").at("/error/data/reasonCode").stringValue())
                .isEqualTo("protocol.session-input-id-reused");
            connection.send(request("fresh", method, JSON.writeValueAsString(Map.of("runId", runId,
                    "inputId", "fresh-input", "prompt", prompt))));
            JsonNode fresh = connection.response("fresh");
            if (rename) {
                assertThat(fresh.at("/error/data/reasonCode").stringValue()).isEqualTo("protocol.invalid-params");
            } else {
                assertThat(fresh.at("/result/accepted").booleanValue()).isTrue();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"DEFAULT,true,false", "PLAN,true,false", "DEFAULT,false,false", "DEFAULT,true,true"})
    @Timeout(45)
    void runStartHonorsExplicitDeliveryOnlyWhenWorkspaceChangesAreAllowed(String mode, boolean requestChange,
            boolean steer) throws Exception {
        Path file = workspace.resolve("Value.txt");
        Files.writeString(file, "before\n");
        boolean expectEdit = requestChange && mode.equals("DEFAULT") && !steer;
        ScriptedModel model = new ScriptedModel("delivery-protocol");
        if (steer) {
            String question = JSON.writeValueAsString(Map.of("question", "Which value should the edit use?",
                    "options", List.of("after", "keep"), "allowFreeText", false));
            model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("clarify"), "", List.of(
                    new ToolCall(ToolCallId.of("question"), "ask_user", question)))));
        }
        model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("early"), "Done", List.of())));
        if (expectEdit) {
            String arguments = JSON.writeValueAsString(Map.of("files", List.of(Map.of("path", "Value.txt",
                    "expectedSha256", sha256(Files.readAllBytes(file)),
                    "replacements", List.of(Map.of("oldText", "before", "newText", "after"))))));
            model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("edit"), "", List.of(
                    new ToolCall(ToolCallId.of("patch"), "apply_patch", arguments)))))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("delivered"),
                        "Updated Value.txt; not verified.", List.of())));
        }
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(),
                "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        try (Connection connection = new Connection(new LongoAppServer("delivery-protocol",
                new LongoCodeProductHost(configuration, model)))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"delivery-e2e\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            assertThat(connection.response("init").get("error")).isNull();
            connection.event("initialized");
            String params = JSON.writeValueAsString(Map.of("prompt", JSON.readTree(promptJson("Make Value.txt contain after.")),
                    "inputId", "original-input", "sessionId", "delivery-session", "intent", "NORMAL",
                    "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", mode, "modelProfileId", "",
                    "metadata", requestChange ? Map.of("code.delivery", "workspace-change") : Map.of()));
            connection.send(request("start", "run/start", params));
            String runId = connection.response("start").at("/result/runId").stringValue();
            assertThat(runId).isNotBlank();
            if (steer) {
                String interaction = connection.event("question/requested").at("/params/data/interactionId").stringValue();
                connection.send(request("replace", "run/steer", JSON.writeValueAsString(Map.of("runId", runId,
                        "inputId", "new-user-input", "prompt", JSON.readTree(promptJson("Only explain. Leave Value.txt alone."))))));
                assertThat(connection.response("replace").get("error")).isNull();
                connection.send(request("answer", "question/answer", JSON.writeValueAsString(Map.of(
                        "interactionId", interaction, "answer", "keep"))));
                assertThat(connection.response("answer").at("/result/accepted").booleanValue()).isTrue();
            }
            if (expectEdit) {
                String approval = connection.event("approval/requested").at("/params/data/approvalId").stringValue();
                assertThat(Files.readString(file)).isEqualTo("before\n");
                connection.send(request("approve", "approval/respond", JSON.writeValueAsString(Map.of(
                        "approvalId", approval, "outcome", "APPROVED", "scope", "ONCE", "actor", "test-user",
                        "reason", "Reviewed exact edit"))));
                assertThat(connection.response("approve").get("error")).isNull();
            }
            var terminal = connection.event("run/completed").at("/params/data");
            assertThat(terminal.path("status").stringValue()).isEqualTo(expectEdit ? "PARTIAL" : "ANSWERED");
            assertThat(terminal.path("reasonCode").stringValue()).isEqualTo(expectEdit ? "code.verification-required" : "code.answered");
        }
        assertThat(Files.readString(file)).isEqualTo(expectEdit ? "after\n" : "before\n");
        int expectedCalls = steer ? 2 : 1;
        assertThat(model.requests()).hasSize(expectEdit ? 3 : expectedCalls);
        if (steer) {
            assertThat(model.requests().get(1).messages()).anySatisfy(message ->
                    assertThat(message.id().value()).isEqualTo("new-user-input"));
        }
        if (expectEdit) {
            assertThat(model.requests().get(1).messages()).anySatisfy(message -> assertThat(message.metadata())
                    .containsEntry("finalization.reason-code", "code.workspace-change-before-final"));
            assertThat(model.requests().get(2).messages()).anySatisfy(message ->
                    assertThat(message.toolResult()).hasValueSatisfying(fact ->
                        assertThat(fact.outcome().name()).isEqualTo("SUCCEEDED")));
        }
    }

    @ParameterizedTest
    @CsvSource({"none,before", "check,after", "check,before"})
    @Timeout(45)
    void unchangedImplementationRequestExposesTheActualCheckAndPreservesTheModelReply(String check, String original)
            throws Exception {
        Path file = workspace.resolve("Value.txt");
        Files.writeString(file, original + "\n");
        Path verifier = workspace.resolve("verify.sh");
        Files.writeString(verifier, "#!/bin/sh\ngrep -qx after Value.txt\n");
        assertThat(verifier.toFile().setExecutable(true)).isTrue();
        boolean runCheck = check.equals("check");
        ScriptedModel model = new ScriptedModel("unchanged-delivery")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("early"), "Done", List.of())));
        if (runCheck) {
            model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("verify"), "", List.of(
                    new ToolCall(ToolCallId.of("verify"), "run_command",
                            JSON.writeValueAsString(Map.of("argv", List.of("./verify.sh"))))))));
        }
        String reply = original.equals("after") ? "The requested value already exists." : "The fix works.";
        model.enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("final"), reply, List.of())));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        try (Connection connection = new Connection(new LongoAppServer("unchanged-delivery", new LongoCodeProductHost(configuration, model)))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"delivery-e2e\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            assertThat(connection.response("init").get("error")).isNull();
            connection.event("initialized");
            String params = JSON.writeValueAsString(Map.of("prompt", JSON.readTree(promptJson("Make Value.txt contain after. Check ./verify.sh.")),
                    "inputId", "initial-input", "sessionId", "check-session", "intent", "NORMAL",
                    "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", "DEFAULT", "modelProfileId", "",
                    "metadata", Map.of("code.delivery", "workspace-change")));
            connection.send(request("start", "run/start", params));
            assertThat(connection.response("start").at("/result/runId").stringValue()).isNotBlank();
            if (runCheck) {
                String approval = connection.event("approval/requested").at("/params/data/approvalId").stringValue();
                connection.send(request("approve", "approval/respond", JSON.writeValueAsString(Map.of(
                        "approvalId", approval, "outcome", "APPROVED", "scope", "ONCE", "actor", "test-user",
                        "reason", "Run the existing check"))));
                assertThat(connection.response("approve").get("error")).isNull();
            }
            var terminal = connection.event("run/completed").at("/params/data");
            assertThat(terminal.path("status").stringValue()).isEqualTo("ANSWERED");
            assertThat(terminal.path("changeCount").intValue()).isZero();
            assertThat(terminal.path("finalTextSha256").stringValue()).isEqualTo(sha256(reply.getBytes(StandardCharsets.UTF_8)));
            var attempts = terminal.at("/verification/attempts");
            assertThat(attempts.size()).isEqualTo(runCheck ? 1 : 0);
            if (runCheck) {
                assertThat(attempts.get(0).path("exitCode").intValue()).isEqualTo(original.equals("after") ? 0 : 1);
            }
            assertThat(terminal.path("reasonCode").stringValue()).isEqualTo("code.requested-change-not-observed");
        }
        assertThat(model.requests()).hasSize(runCheck ? 3 : 2);
        assertThat(model.requests().get(1).messages()).anySatisfy(message ->
                assertThat(message.requireTextOnly()).contains("reproducer", "exit status", "output"));
        assertThat(Files.readString(file)).isEqualTo(original + "\n");
    }

    @ParameterizedTest
    @CsvSource({"zero,0", "nonzero,3", "timeout,0", "denied,0"})
    @Timeout(45)
    void ordinaryCommandExposesItsObservedExitSeparatelyFromSettlementAndVerification(String scenario, int exitCode)
            throws Exception {
        Files.createDirectories(workspace.resolve("target"));
        Files.writeString(workspace.resolve(".gitignore"), "target/\n");
        Path marker = workspace.resolve("target/executed");
        boolean denied = scenario.equals("denied");
        boolean timeout = scenario.equals("timeout");
        Path classes = Path.of(OrdinaryCommand.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        List<String> argv = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classes.toString(), OrdinaryCommand.class.getName(), scenario, String.valueOf(exitCode));
        String arguments = JSON.writeValueAsString(Map.of("argv", argv, "timeoutSeconds", timeout ? 5 : 20));
        ScriptedModel model = new ScriptedModel("ordinary-command")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("inspect"), "",
                    List.of(new ToolCall(ToolCallId.of("ordinary-call"), "run_command", arguments)))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("reply"), "Command finished.", List.of())));
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY", runtimeRoot.resolve("sessions").toString()), workspace);
        try (Connection connection = new Connection(new LongoAppServer("ordinary-command", new LongoCodeProductHost(configuration, model)))) {
            connection.send(request("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"command-e2e\","
                    + "\"capabilities\":{" + capabilities() + "}}"));
            assertThat(connection.response("init").get("error")).isNull();
            connection.event("initialized");
            String params = JSON.writeValueAsString(Map.of("prompt", JSON.readTree(promptJson("Run the requested command.")),
                    "inputId", "request", "sessionId", "ordinary-" + scenario, "intent", "NORMAL",
                    "approvalPolicy", "REQUEST_APPROVAL", "collaborationMode", "DEFAULT", "modelProfileId", "", "metadata", Map.of()));
            connection.send(request("start", "run/start", params));
            assertThat(connection.response("start").at("/result/runId").stringValue()).isNotBlank();
            String approval = connection.event("approval/requested").at("/params/data/approvalId").stringValue();
            assertThat(marker).doesNotExist();
            connection.send(request("approve", "approval/respond", JSON.writeValueAsString(Map.of(
                    "approvalId", approval, "outcome", denied ? "DENIED" : "APPROVED", "scope", "ONCE",
                    "actor", "test-user", "reason", "Reviewed exact command"))));
            assertThat(connection.response("approve").get("error")).isNull();
            var terminal = connection.event(denied || timeout ? "run/failed" : "run/completed").at("/params/data");
            assertThat(terminal.at("/verification/attempts").size()).isZero();
            var occurrences = terminal.at("/execution/commandOccurrences");
            assertThat(occurrences.size()).isEqualTo(denied ? 0 : 1);
            if (denied) {
                assertThat(terminal.path("runtimeTermination").stringValue()).isEqualTo("REJECTED");
                assertThat(marker).doesNotExist();
                return;
            }
            assertThat(Files.readString(marker)).isEqualTo("started");
            var occurrence = occurrences.get(0);
            assertThat(occurrence.path("toolCallId").stringValue()).isEqualTo("ordinary-call");
            assertThat(occurrence.path("commandDigest").stringValue()).matches("[0-9a-f]{64}");
            assertThat(occurrence.has("command") || occurrence.has("argv") || occurrence.has("stdin")).isFalse();
            assertThat(occurrence.at("/settlement/dispatchStatus").stringValue()).isEqualTo("DISPATCHED");
            assertThat(occurrence.at("/settlement/rootExited").booleanValue()).isTrue();
            assertThat(occurrence.path("exitCode").isIntegralNumber()).isTrue();
            if (timeout) {
                assertThat(terminal.path("status").stringValue()).isEqualTo("UNKNOWN");
                assertThat(occurrence.at("/settlement/stage").stringValue()).isEqualTo("UNKNOWN_AFTER_DISPATCH");
                assertThat(occurrence.at("/settlement/complete").booleanValue()).isFalse();
            } else {
                assertThat(occurrence.at("/settlement/stage").stringValue()).isEqualTo("SETTLED");
                assertThat(occurrence.path("exitCode").intValue()).isEqualTo(exitCode);
            }
        }
    }

    public static class OrdinaryCommand {
        public static void main(String[] arguments) throws Exception {
            Files.writeString(Path.of("target/executed"), "started");
            System.out.println("ordinary command output");
            if (arguments[0].equals("timeout")) Thread.sleep(60_000);
            System.exit(Integer.parseInt(arguments[1]));
        }
    }

    private static String request(String id, String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"method\":\"" + method + "\",\"params\":" + params + "}\n";
    }

    private static String promptJson(String text) {
        return "{\"version\":1,\"parts\":[{\"kind\":\"TEXT\",\"text\":\"" + text
                + "\",\"referenceType\":\"\",\"referenceId\":\"\",\"referenceLabel\":\"\","
                + "\"attributes\":{}}],\"attachments\":[],\"metadata\":{}}";
    }

    private static String capabilities() {
        return "\"assistantDeltas\":true,\"approvalRequests\":true,\"questionRequests\":true,"
                + "\"artifactRanges\":true,\"workspaceDiffPages\":true";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class Connection implements AutoCloseable {
        private final PipedOutputStream requests = new PipedOutputStream();
        private final PipedInputStream serverInput;
        private final PipedOutputStream serverOutput = new PipedOutputStream();
        private final PipedInputStream responses;
        private final BufferedWriter requestWriter;
        private final BufferedReader responseReader;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Future<?> server;
        private final List<JsonNode> events = new ArrayList<>();

        private Connection(LongoAppServer appServer) throws IOException {
            serverInput = new PipedInputStream(requests, 1_048_576);
            responses = new PipedInputStream(serverOutput, 1_048_576);
            requestWriter = new BufferedWriter(new OutputStreamWriter(requests, StandardCharsets.UTF_8));
            responseReader = new BufferedReader(new InputStreamReader(responses, StandardCharsets.UTF_8));
            server = executor.submit(() -> {
                try {
                    appServer.serve(serverInput, serverOutput);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            });
        }

        private void send(String frame) throws IOException {
            requestWriter.write(frame);
            requestWriter.flush();
        }

        private JsonNode response(String id) throws Exception {
            for (int index = 0; index < 2_048; index++) {
                JsonNode frame = next();
                observe(frame);
                JsonNode frameId = frame.get("id");
                if (frameId != null && frameId.isString() && frameId.stringValue().equals(id)) {
                    return frame;
                }
            }
            throw new AssertionError("Response not observed: " + id);
        }

        private JsonNode event(String type) throws Exception {
            for (int index = 0; index < 4_096; index++) {
                int observed = eventIndex(type);
                if (observed >= 0) {
                    return events.get(observed);
                }
                JsonNode frame = next();
                observe(frame);
            }
            throw new AssertionError("Event not observed: " + type);
        }

        private int eventIndex(String type) {
            for (int index = 0; index < events.size(); index++) {
                if (events.get(index).at("/params/type").stringValue().equals(type)) {
                    return index;
                }
            }
            return -1;
        }

        private void resetEvents() {
            events.clear();
        }

        private JsonNode next() throws Exception {
            String line = responseReader.readLine();
            if (line == null) {
                server.get(5, TimeUnit.SECONDS);
                throw new AssertionError("Protocol output closed unexpectedly");
            }
            return JSON.readTree(line);
        }

        private void observe(JsonNode frame) {
            JsonNode method = frame.get("method");
            if (method != null && method.isString() && method.stringValue().equals("run/event")) {
                events.add(frame);
            }
        }

        @Override
        public void close() throws IOException {
            try {
                requestWriter.close();
                responses.close();
                awaitServer();
            } finally {
                serverInput.close();
                serverOutput.close();
                executor.shutdownNow();
                try {
                    if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                        throw new IOException("Protocol server executor did not terminate");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while closing test connection", interrupted);
                }
            }
        }

        private void awaitServer() throws IOException {
            try {
                server.get(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while awaiting protocol server", interrupted);
            } catch (ExecutionException | TimeoutException failure) {
                throw new IOException("Protocol server did not close cleanly", failure);
            }
        }
    }
}
