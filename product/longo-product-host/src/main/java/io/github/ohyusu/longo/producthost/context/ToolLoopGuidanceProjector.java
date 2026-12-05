package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Adds bounded Provider guidance after host-observed no-progress Tool rounds.
 */
public final class ToolLoopGuidanceProjector implements ContextProjector {
    private static final int NUDGE_STREAK = 3;
    private static final int STOP_STREAK = 5;
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private final List<ToolSpec> workspaceTools;

    /**
     * Creates a conservative projector without authoritative tool bindings.
     */
    public ToolLoopGuidanceProjector() {
        this(List.of());
    }

    /**
     * Captures the workspace contracts retained in this Host's advertised tool table.
     *
     * @param workspaceTools exact immutable workspace tool contracts for the run
     */
    public ToolLoopGuidanceProjector(List<ToolSpec> workspaceTools) {
        this.workspaceTools = List.copyOf(Objects.requireNonNull(workspaceTools, "workspaceTools"));
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("tool-loop-guidance", "2");
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        Detection detection = detect(messages).orElse(null);
        if (detection == null || detection.streak() < nudgeStreak(detection)) {
            return CompletableFuture.completedFuture(messages);
        }

        String instruction = detection.invalidWorkspaceWriteArguments()
                ? workspaceWriteRecovery(detection)
                : detection.streak() >= stopStreak(detection)
                ? "Host-observed progress guard: the last " + detection.streak() + " model turns repeated tool `"
                + detection.toolName() + "` with semantically identical "
                + "arguments and returned an identical known result. Stop "
                + "this loop. Produce the best evidence-backed final answer "
                + "now unless one materially different tool call can add "
                + "evidence; state any remaining uncertainty explicitly."
                : "Host-observed progress guard: the last " + detection.streak() + " model turns repeated tool `"
                + detection.toolName() + "` with semantically identical "
                + "arguments and returned an identical known result. That "
                + "call added no new evidence. Do not issue it again "
                + "unchanged; reuse the result, materially change strategy "
                + "or arguments, or finish with an explicit statement of " + "remaining uncertainty.";
        List<AgentMessage> effective = new ArrayList<>(messages.size() + 1);
        effective.addAll(messages);
        effective.add(AgentMessage.context(MessageId.of(
                        "product-loop-" + digestText(context.runId().value(), context.turnId().value())), instruction,
                Map.of("context.kind", "tool-loop-guidance", "context.streak", Integer.toString(detection.streak()),
                        "context.call-sha256", detection.callFingerprint())));
        return CompletableFuture.completedFuture(List.copyOf(effective));
    }

    private String workspaceWriteRecovery(Detection detection) {
        String prefix = "Host-observed file-write recovery: the last " + detection.streak() + " `"
                + detection.toolName() + "` calls failed the same input contract. ";
        ToolInputContract failedContract = inputContract(detection.toolName());
        if (failedContract instanceof ToolInputContract.FreeForm) {
            return prefix + "Use the available free-form `" + detection.toolName()
                    + "` tool. Send raw text directly according to its declared input contract and tool"
                    + " description; do not wrap it in JSON, an `arguments` field, or a shell command."
                    + " Keep each call small and complete.";
        }
        if (failedContract instanceof ToolInputContract.JsonSchema
                && inputContract("write_file") instanceof ToolInputContract.JsonSchema) {
            return prefix + "Do not wrap the tool input in an `arguments` field."
                    + " For one new file, or an existing file with the latest SHA-256 and complete current"
                    + " content still present in this model request, switch to `write_file` with exactly"
                    + " `path`, `expectedSha256`, and `content`; use `expectedSha256=absent` only for creation."
                    + " Existing content must come from a full read_file/read_files result or your"
                    + " successful complete write. Partial windows and search matches are not"
                    + " complete replacement evidence. Without that evidence, do not retry a full replacement;"
                    + " obtain complete content or use an available targeted-edit tool."
                    + " Keep each call small and complete.";
        }
        return prefix + "Use only the tools supplied in this request and match the selected tool's"
                + " declared input contract. Do not repeat the rejected call unchanged."
                + " Keep each call small and complete.";
    }

    private ToolInputContract inputContract(String toolName) {
        return workspaceTools.stream()
            .filter(tool -> tool.name().equals(toolName))
            .map(ToolSpec::inputContract)
            .findFirst()
            .orElse(null);
    }

    private static int nudgeStreak(Detection detection) {
        return detection.repeatedPatchFailure() ? 2 : NUDGE_STREAK;
    }

    private static int stopStreak(Detection detection) {
        return detection.repeatedPatchFailure() ? 3 : STOP_STREAK;
    }

    private static Optional<Detection> detect(List<AgentMessage> messages) {
        int index = messages.size() - 1;
        while (index >= 0 && messages.get(index).role() == MessageRole.CONTEXT) {
            index--;
        }
        Exchange latest = exchangeAt(messages, index).orElse(null);
        if (latest == null) {
            return Optional.empty();
        }
        int streak = 1;
        index = latest.previousIndex();
        while (index >= 0) {
            Exchange previous = exchangeAt(messages, index).orElse(null);
            if (previous == null || !latest.callFingerprint().equals(previous.callFingerprint())
                    || !latest.resultFingerprint().equals(previous.resultFingerprint())) {
                break;
            }
            streak++;
            index = previous.previousIndex();
        }
        return Optional.of(
                new Detection(latest.toolName(), latest.callFingerprint(), streak,
                        isWorkspaceWrite(latest.toolName()) && latest.outcome().equals("KNOWN_FAILURE"),
                        latest.invalidWorkspaceWriteArguments()));
    }

    private static Optional<Exchange> exchangeAt(List<AgentMessage> messages, int resultIndex) {
        if (resultIndex < 1) {
            return Optional.empty();
        }
        AgentMessage result = messages.get(resultIndex);
        AgentMessage assistant = messages.get(resultIndex - 1);
        if (result.role() != MessageRole.TOOL || assistant.role() != MessageRole.ASSISTANT
                || assistant.toolCalls().size() != 1) {
            return Optional.empty();
        }
        ToolCall call = assistant.toolCalls().get(0);
        if (!result.inResponseTo().orElseThrow().equals(call.id())) {
            return Optional.empty();
        }
        var fact = result.toolResult().orElseThrow();
        String outcome = fact.outcome().name();
        if (fact.outcome() == ToolResult.Outcome.UNKNOWN) {
            return Optional.empty();
        }
        if (!(call.input() instanceof ToolInput.Json jsonInput)) {
            return Optional.empty();
        }
        boolean invalidWorkspaceWriteArguments =
                isWorkspaceWrite(call.toolName()) && fact.errorCode().equals("TOOL_ARGUMENTS_INVALID");
        String arguments = invalidWorkspaceWriteArguments
                ? "invalid-workspace-write-arguments"
                : jsonFingerprint(jsonInput.raw()).orElse(null);
        if (arguments == null) {
            return Optional.empty();
        }
        String callFingerprint = digestText(call.toolName(), arguments);
        String resultValue;
        if (invalidWorkspaceWriteArguments) {
            resultValue = "same-invalid-workspace-write-contract";
        } else if (result.toolResultPayload().orElseThrow().structuredJson().isPresent()) {
            resultValue = result
                .toolResultPayload()
                .orElseThrow()
                .structuredJson()
                .flatMap(ToolLoopGuidanceProjector::jsonFingerprint)
                .orElse(null);
        } else {
            try {
                resultValue = digestText(result.toolResultPayload().orElseThrow().requireTextOnly());
            } catch (IllegalStateException nonText) {
                return Optional.empty();
            }
        }
        if (resultValue == null) {
            return Optional.empty();
        }
        String resultFingerprint = digestText(outcome, fact.disposition().name(), fact.errorCode(), resultValue);
        return Optional.of(
                new Exchange(call.toolName(), callFingerprint, resultFingerprint, outcome,
                        invalidWorkspaceWriteArguments, resultIndex - 2));
    }

    private static boolean isWorkspaceWrite(String toolName) {
        return toolName.equals("edit_file") || toolName.equals("write_file") || toolName.equals("apply_patch");
    }

    private static Optional<String> jsonFingerprint(String value) {
        try {
            JsonNode node = JSON.readTree(value);
            if (node == null) {
                return Optional.empty();
            }
            MessageDigest digest = sha256();
            updateCanonical(digest, node);
            return Optional.of(HexFormat.of().formatHex(digest.digest()));
        } catch (JacksonException invalidJson) {
            return Optional.empty();
        }
    }

    private static void updateCanonical(MessageDigest digest, JsonNode value) {
        if (value.isObject()) {
            digest.update((byte) '{');
            List<String> names = new ArrayList<>();
            value.propertyNames().forEach(names::add);
            names.sort(String::compareTo);
            for (String name : names) {
                updateText(digest, name);
                updateCanonical(digest, value.get(name));
            }
            digest.update((byte) '}');
            return;
        }
        if (value.isArray()) {
            digest.update((byte) '[');
            for (JsonNode item : value) {
                updateCanonical(digest, item);
            }
            digest.update((byte) ']');
            return;
        }
        if (value.isString()) {
            digest.update((byte) 's');
            updateText(digest, value.stringValue());
            return;
        }
        if (value.isBoolean()) {
            digest.update((byte) (value.booleanValue() ? 't' : 'f'));
            return;
        }
        if (value.isNull()) {
            digest.update((byte) 'n');
            return;
        }
        if (value.isNumber()) {
            digest.update((byte) 'd');
            updateText(digest, value.toString());
            return;
        }
        throw new IllegalArgumentException("Tool JSON contains an unsupported value");
    }

    private static String digestText(String... values) {
        MessageDigest digest = sha256();
        for (String value : values) {
            updateText(digest, value);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void updateText(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update((byte) (bytes.length >>> 24));
        digest.update((byte) (bytes.length >>> 16));
        digest.update((byte) (bytes.length >>> 8));
        digest.update((byte) bytes.length);
        digest.update(bytes);
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private record Exchange(String toolName, String callFingerprint, String resultFingerprint, String outcome,
            boolean invalidWorkspaceWriteArguments, int previousIndex) {}

    private record Detection(String toolName, String callFingerprint, int streak, boolean repeatedPatchFailure,
            boolean invalidWorkspaceWriteArguments) {}
}
