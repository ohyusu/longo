package io.github.ohyusu.longo.appserver.protocol;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppProtocolContractTest {
    @Test
    void terminalOpenCursorCoversOnlyOutputDeliveredOrExplicitlyTruncated() {
        var terminal = new AppProtocol.TerminalSnapshot("terminal", "session", "shell",
                AppProtocol.TerminalStatus.RUNNING, 8, -1);
        assertThat(new AppProtocol.TerminalOpenResult(terminal, "", 0, false).nextCursor()).isZero();
        assertThat(new AppProtocol.TerminalOpenResult(terminal, "abc", 3, false).nextCursor()).isEqualTo(3);
        assertThat(new AppProtocol.TerminalOpenResult(terminal, "abc", 8, true).truncated()).isTrue();
        assertThatThrownBy(() -> new AppProtocol.TerminalOpenResult(terminal, "", 8, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AppProtocol.TerminalOpenResult(terminal, "abc", 2, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preparationFailureRequiresSettledNotReadyAndCannotAttachToQueuedRequests() throws Exception {
        var failure = new AppSessionProtocol.SessionWorkspacePreparationFailure(
                "11111111-1111-1111-1111-111111111111", "22222222-2222-2222-2222-222222222222",
                AppSessionProtocol.SessionWorkspacePreparationFailureReason.VOLUME_SPACE_BUDGET_EXCEEDED);
        var value = new AppSessionProtocol.SessionWorkspaceReadinessResult("scope", "session",
                AppSessionProtocol.SessionWorkspaceReadinessState.NOT_READY, List.of(failure));
        var json = JsonMapper.builder().build().readTree(ProtocolJson.result("readiness", value)).get("result");
        assertThat(json.propertyNames()).containsExactlyInAnyOrder("scope", "sessionId", "state", "preparationFailure");
        assertThat(json.get("preparationFailure").size()).isEqualTo(1);
        assertThat(json.get("preparationFailure").get(0).get("attemptId").stringValue()).isEqualTo(failure.attemptId());
        for (var state : AppSessionProtocol.SessionWorkspaceReadinessState.values()) {
            var empty = new AppSessionProtocol.SessionWorkspaceReadinessResult("scope", "session", state);
            var observed = JsonMapper.builder().build().readTree(ProtocolJson.result("empty", empty)).get("result");
            assertThat(observed.get("state").stringValue()).isEqualTo(state.name());
            assertThat(observed.get("preparationFailure").size()).isZero();
            if (state != AppSessionProtocol.SessionWorkspaceReadinessState.NOT_READY)
                assertThatThrownBy(() -> new AppSessionProtocol.SessionWorkspaceReadinessResult("scope", "session", state, List.of(failure)))
                        .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new AppSessionProtocol.SessionWorkspaceReadinessResult("scope", "session",
                AppSessionProtocol.SessionWorkspaceReadinessState.NOT_READY, List.of(failure, failure))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AppSessionProtocol.SessionWorkspacePreparationFailure("1-1-1-1-1", failure.attemptId(), failure.reasonCode()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AppSessionProtocol.SessionWorkspacePreparationFailure(failure.operationId(),
                "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA", failure.reasonCode())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void modelCatalogFactsRemainCompleteOrExplicitlyUnavailable() {
        assertThatThrownBy(() -> new AppProtocol.ProductModelPricing(true, "USD", "0.14", "0.0028", "0.14", "0.28",
                "catalog-v1", "http://pricing.example.invalid", AppProtocol.ProductPricingMode.FIXED))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("HTTPS");
        assertThatThrownBy(() -> new AppProtocol.ProductModelPricing(false, "USD", "", "", "", "", "", "",
                AppProtocol.ProductPricingMode.UNKNOWN))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must be empty");
        assertThatThrownBy(() -> new AppProtocol.ProductModelPricing(true, "USD", "0.44", "0.014", "0.44", "1.32",
                "catalog-v1", "https://pricing.example.invalid", AppProtocol.ProductPricingMode.UNKNOWN))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("known rate mode");
        assertThatThrownBy(() -> new AppProtocol.ProductModelPricing(false, "", "", "", "", "", "", "",
                AppProtocol.ProductPricingMode.FIXED))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must be empty");
        assertThatThrownBy(() -> new AppProtocol.ProductModelCapabilities(0, AppProtocol.ProductContextWindowMode.SHARED,
                AppProtocol.ProductPromptCacheMode.AUTOMATIC_PREFIX))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unknown context windows");
        assertThatThrownBy(() -> new AppProtocol.ProductModelCapabilities(1_000_000,
                AppProtocol.ProductContextWindowMode.SHARED, AppProtocol.ProductPromptCacheMode.AUTOMATIC_PREFIX,
                List.of(AppProtocol.ProductInputModality.IMAGE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("include TEXT");
        assertThatThrownBy(() -> new AppProtocol.ProductModelCapabilities(1_000_000,
                AppProtocol.ProductContextWindowMode.SHARED, AppProtocol.ProductPromptCacheMode.AUTOMATIC_PREFIX,
                List.of(AppProtocol.ProductInputModality.TEXT, AppProtocol.ProductInputModality.TEXT)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("distinct");
    }

    @Test
    void rejectsDuplicateAndUnknownJsonFields() {
        assertThatThrownBy(() -> new AppProtocol.SessionTranscriptItem(1, "run-safe", "unsafe-message",
                AppProtocol.SessionTranscriptRole.USER, "unsafe\u202Edisplay", false, false, List.of(),
                List.of(), false, List.of(), false, "", "", "", "", "2026-08-09T10:00:00Z"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unsafe to display");
        assertThatThrownBy(() -> new AppProtocol.SessionTranscriptItem(1, "run-safe", "isolated-surrogate-message",
                AppProtocol.SessionTranscriptRole.USER, "isolated\uD800surrogate", false, false, List.of(),
                List.of(), false, List.of(), false, "", "", "", "", "2026-08-09T10:00:00Z"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("unsafe to display");
        assertThatThrownBy(() -> new AppProtocol.SessionSummary("session-safe", "unsafe\u001b[31m title",
                "2026-08-09T10:00:00Z", 1, "deepseek", "deepseek-v4-pro", "max", 131_072,
                AppProtocol.SessionCompletion.COMPLETED, AppProtocol.SessionContinuation.NORMAL, "", 0,
                AppProtocol.ProductTaskOutcome.UNAVAILABLE, AppProtocol.ExecutionEnvironmentKind.LOCAL))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("control or format");
        assertThatThrownBy(() -> new AppProtocol.SessionSummary("session-safe", "Safe title", "2026-08-09T10:00:00Z", 1,
                "deepseek", "unsafe\u202Emodel", "max", 131_072, AppProtocol.SessionCompletion.COMPLETED,
                AppProtocol.SessionContinuation.NORMAL, "", 0, AppProtocol.ProductTaskOutcome.UNAVAILABLE,
                AppProtocol.ExecutionEnvironmentKind.LOCAL))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("display-safe");
        assertThatThrownBy(() -> ProtocolJson.request(("""
                {"jsonrpc":"2.0","id":"one","id":"two",
                 "method":"initialize","params":{}}
                """)
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(ProtocolJson.ProtocolFailure.class)
            .hasMessageContaining("strict JSON");

        ProtocolJson.Request request = ProtocolJson.request(("""
                {"jsonrpc":"2.0","id":"one",
                 "method":"initialize",
                 "params":{"protocolVersion":"2","clientVersion":"test",
                   "capabilities":{"assistantDeltas":true,
                     "approvalRequests":true,"questionRequests":false,"artifactRanges":true,
                     "workspaceDiffPages":true},"unknown":true}}
                """)
            .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> ProtocolJson.params(request, AppProtocol.InitializeParams.class))
            .isInstanceOf(ProtocolJson.ProtocolFailure.class)
            .hasMessageContaining("Unknown params field");

        ProtocolJson.Request opaqueIdentity = ProtocolJson.request(("""
                {"jsonrpc":"2.0","id":" exact identity ",
                 "method":"initialize","params":{}}
                """)
            .getBytes(StandardCharsets.UTF_8));
        assertThat(opaqueIdentity.id()).isEqualTo(" exact identity ");
        assertThat(new String(ProtocolJson.result(opaqueIdentity.id(), Map.of()), StandardCharsets.UTF_8))
            .contains("\"id\":\" exact identity \"");

        assertThatThrownBy(() -> ProtocolJson.request(("""
                {"jsonrpc":"2.0","id":"one",
                 "method":" initialize ","params":{}}
                """)
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(ProtocolJson.ProtocolFailure.class)
            .hasMessageContaining("Invalid request method");

        ProtocolJson.Request fractional = ProtocolJson.request(("""
                {"jsonrpc":"2.0","id":"fractional",
                 "method":"session/list","params":{"limit":1.5,"archived":false,"cursor":""}}
                """)
            .getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> ProtocolJson.params(fractional, AppProtocol.SessionListParams.class))
            .isInstanceOf(ProtocolJson.ProtocolFailure.class);
    }

    @Test
    void knownCommitReceiptDoesNotInventAnUnavailableCurrentHead() {
        String operationId = "123e4567-e89b-42d3-a456-426614174000";
        var receipt = new AppProtocol.GitCommitReceipt(operationId, "session", "run", "a".repeat(40), "b".repeat(40),
                "c".repeat(40), "main", "Commit", "2026-10-25T01:00:00Z");
        for (var outcome :
                List.of(AppProtocol.GitDeliveryCommitOutcome.COMMITTED,
                        AppProtocol.GitDeliveryCommitOutcome.ALREADY_COMMITTED)) {
            var result = new AppProtocol.GitDeliveryCommitResult(outcome, operationId, "session", "run", "",
                    List.of(receipt), "", "", AppProtocol.GitTargetHandoff.local(), AppProtocol.GitTargetVerification.local(), true);
            assertThat(result.currentHeadOid()).isEmpty();
            assertThat(result.receipt()).containsExactly(receipt);
        }
        assertThatThrownBy(() -> new AppProtocol.GitDeliveryCommitResult(AppProtocol.GitDeliveryCommitOutcome.UNKNOWN,
                operationId, "session", "run", "", List.of(receipt), "git.outcome-unknown", "Unconfirmed", AppProtocol.GitTargetHandoff.local(), AppProtocol.GitTargetVerification.local(), true))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void attemptedTargetVerificationRequiresConfirmedOrUnknownHandoff() {
        String operation = "123e4567-e89b-42d3-a456-426614174000";
        var receipt = new AppProtocol.GitCommitReceipt(operation, "session", "run", "a".repeat(40), "b".repeat(40),
                "c".repeat(40), "main", "Commit", "2026-10-25T01:00:00Z");
        var passed = new AppProtocol.GitTargetVerification(AppProtocol.GitTargetVerificationStatus.PASSED,
                "attempt", "d".repeat(64), "e".repeat(64), receipt.treeOid(), "f".repeat(64), "f".repeat(64), "a".repeat(64), "", "");
        for (var status : List.of(AppProtocol.GitTargetHandoffStatus.NOT_STARTED, AppProtocol.GitTargetHandoffStatus.OBJECTS_IMPORTED)) {
            var handoff = new AppProtocol.GitTargetHandoff(AppProtocol.GitDeliveryTargetKind.MANAGED, status, "main", "", "", "", "");
            assertThatThrownBy(() -> new AppProtocol.GitDeliveryCommitResult(AppProtocol.GitDeliveryCommitOutcome.COMMITTED,
                    operation, "session", "run", receipt.commitOid(), List.of(receipt), "", "", handoff, passed, false))
                .isInstanceOf(IllegalArgumentException.class);
        }
        var drift = new AppProtocol.GitTargetHandoff(AppProtocol.GitDeliveryTargetKind.MANAGED,
                AppProtocol.GitTargetHandoffStatus.UNKNOWN, "main", "", "", "git.target-drift", "Target changed");
        var result = new AppProtocol.GitDeliveryCommitResult(AppProtocol.GitDeliveryCommitOutcome.COMMITTED,
                operation, "session", "run", receipt.commitOid(), List.of(receipt), "", "", drift, passed, false);
        assertThat(result.targetVerification()).isEqualTo(passed);
        assertThat(result.deliveryComplete()).isFalse();
    }

    @Test
    void everyRegisteredMethodPassesTheRequestSyntaxBoundary() {
        for (AppProtocolSchema.MethodSpec method : AppProtocolSchema.methods()) {
            byte[] frame = ("""
                    {"jsonrpc":"2.0","id":"registered-method","method":"%s","params":{}}
                    """)
                .formatted(method.name())
                .getBytes(StandardCharsets.UTF_8);
            assertThat(ProtocolJson.request(frame).method()).as("registered method %s", method.name()).isEqualTo(method.name());
        }
    }

    @Test
    void malformedMethodSegmentsRemainInvalid() {
        for (String method :
                List.of("delivery//git", "delivery/git pull-request", "delivery/git/../commit",
                        "delivery/git/-commit")) {
            byte[] frame = ("""
                    {"jsonrpc":"2.0","id":"invalid-method","method":"%s","params":{}}
                    """)
                .formatted(method)
                .getBytes(StandardCharsets.UTF_8);
            assertThatThrownBy(() -> ProtocolJson.request(frame))
                .isInstanceOf(ProtocolJson.ProtocolFailure.class)
                .hasMessageContaining("Invalid request method");
        }
    }

    @Test
    void drainsOneOversizedFrameWithoutDesynchronizingTheNext() throws Exception {
        byte[] oversized = ("x".repeat(AppProtocolLimits.MAX_FRAME_BYTES + 1) + "\n{}\n").getBytes(StandardCharsets.UTF_8);
        try (ProtocolTransport.Reader reader = new ProtocolTransport.Reader(new ByteArrayInputStream(oversized))) {
            ProtocolTransport.Frame first = reader.next();
            ProtocolTransport.Frame second = reader.next();
            assertThat(first.tooLarge()).isTrue();
            assertThat(second.tooLarge()).isFalse();
            assertThat(new String(second.bytes(), StandardCharsets.UTF_8)).isEqualTo("{}");
        }
    }

    @Test
    void committedClientArtifactsMatchTheJavaSourceOfTruth() throws Exception {
        Path root = repositoryRoot();
        assertThat(Files.readString(root.resolve("docs/protocol/app-protocol-v2.schema.json")))
            .isEqualTo(AppProtocolSchema.jsonSchema());
        assertThat(Files.readString(root.resolve("product/clients/protocol/generated/app-protocol.ts")))
            .isEqualTo(AppProtocolSchema.typeScript());
        assertThat(Files.readString(root.resolve("product/clients/protocol/golden/app-protocol-v2-corpus.json")))
            .isEqualTo(AppProtocolSchema.goldenCorpus());
        try (var digest = AppProtocolSchema.class.getResourceAsStream("app-protocol.sha256")) {
            assertThat(digest).isNotNull();
            assertThat(java.util.HexFormat.of().formatHex(digest.readAllBytes())).isEqualTo(AppProtocolSchema.sha256());
        }
        assertThat(AppProtocolSchema.method("initialize")).isPresent();
        assertThat(AppProtocolSchema.method("runtime/initialize")).isEmpty();
    }

    @Test
    void javaConsumesTheCommittedCrossLanguageGoldenCorpus() throws Exception {
        Path root = repositoryRoot();
        JsonNode corpus = JsonMapper
            .builder()
            .build()
            .readTree(Files.readAllBytes(root.resolve("product/clients/protocol/golden/app-protocol-v2-corpus.json")));
        assertThat(corpus.get("protocolVersion").stringValue()).isEqualTo(AppProtocol.VERSION);
        assertThat(corpus.get("maxFrameBytes").intValue()).isEqualTo(AppProtocolLimits.MAX_FRAME_BYTES);
        assertThat(corpus.get("methods").values().stream().map(JsonNode::stringValue).toList())
            .containsExactlyElementsOf(AppProtocolSchema
                .methods()
                .stream()
                .map(AppProtocolSchema.MethodSpec::name)
                .toList());
        assertThat(corpus.get("errorReasons").values().stream().map(JsonNode::stringValue).toList())
            .containsExactlyElementsOf(Arrays
                .stream(AppProtocol.AppErrorReason.values())
                .map(AppProtocol.AppErrorReason::code)
                .toList());

        JsonNode frames = corpus.get("frames");
        ProtocolJson.Request initialize = ProtocolJson.request(bytes(frames, "validInitializeRequest"));
        AppProtocol.InitializeParams params = ProtocolJson.params(initialize, AppProtocol.InitializeParams.class);
        assertThat(initialize.id()).isEqualTo(" exact identity ");
        assertThat(params.clientVersion()).isEqualTo("golden-😀");

        ProtocolJson.ProtocolFailure duplicate = catchThrowableOfType(ProtocolJson.ProtocolFailure.class, () -> ProtocolJson.request(
                bytes(frames, "duplicateKeyRequest")));
        assertThat(duplicate.reason()).isEqualTo(AppProtocol.AppErrorReason.PARSE_ERROR);
        ProtocolJson.ProtocolFailure unknownRequest = catchThrowableOfType(ProtocolJson.ProtocolFailure.class, () -> ProtocolJson.request(
                bytes(frames, "unknownRequestField")));
        assertThat(unknownRequest.reason()).isEqualTo(AppProtocol.AppErrorReason.INVALID_REQUEST);
        ProtocolJson.Request unknownParams = ProtocolJson.request(bytes(frames, "unknownInitializeParam"));
        ProtocolJson.ProtocolFailure invalidParams = catchThrowableOfType(ProtocolJson.ProtocolFailure.class, () -> ProtocolJson.params(unknownParams,
                AppProtocol.InitializeParams.class));
        assertThat(invalidParams.reason()).isEqualTo(AppProtocol.AppErrorReason.INVALID_PARAMS);
        byte[] invalidUtf8 = Base64.getDecoder().decode(frames.get("invalidUtf8Base64").stringValue());
        ProtocolJson.ProtocolFailure invalidEncoding =
                catchThrowableOfType(ProtocolJson.ProtocolFailure.class, () -> ProtocolJson.request(invalidUtf8));
        assertThat(invalidEncoding.reason()).isEqualTo(AppProtocol.AppErrorReason.PARSE_ERROR);

        byte[] notification =
                (frames.get("validUnicodeNotification").stringValue() + "\r\n").getBytes(StandardCharsets.UTF_8);
        try (ProtocolTransport.Reader reader = new ProtocolTransport.Reader(new ByteArrayInputStream(notification))) {
            assertThat(new String(reader.next().bytes(), StandardCharsets.UTF_8))
                .isEqualTo(frames.get("validUnicodeNotification").stringValue());
        }

        assertThat(corpus
            .get("errorFrames")
            .values()
            .stream()
            .map(value -> value.get("frame").stringValue())
            .map(value -> {
                try {
                    return JsonMapper
                        .builder()
                        .build()
                        .readTree(value)
                        .get("error")
                        .get("data")
                        .get("reasonCode")
                        .stringValue();
                } catch (Exception invalid) {
                    throw new AssertionError(invalid);
                }
            })
            .toList())
            .containsExactlyElementsOf(Arrays
                .stream(AppProtocol.AppErrorReason.values())
                .map(AppProtocol.AppErrorReason::code)
                .toList());
    }

    private static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath().normalize();
        while (candidate != null) {
            if (Files.isRegularFile(candidate.resolve("mvnw")) && Files.isRegularFile(candidate.resolve("pom.xml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("Could not locate the Longo repository root");
    }

    private static byte[] bytes(JsonNode frames, String name) {
        return frames.get(name).stringValue().getBytes(StandardCharsets.UTF_8);
    }
}
