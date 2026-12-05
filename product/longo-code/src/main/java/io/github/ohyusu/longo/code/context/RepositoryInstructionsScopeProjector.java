package io.github.ohyusu.longo.code.context;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Supplies nested repository instructions only after a completed workspace Tool touches their subtree.
 *
 * <p>Only {@code AGENTS.md} files along the path from the repository root to the touched directory apply.</p>
 */
public final class RepositoryInstructionsScopeProjector implements ContextProjector {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private final RepositoryInstructionsContextContributor instructions;

    public RepositoryInstructionsScopeProjector(RepositoryInstructionsContextContributor instructions) {
        this.instructions = Objects.requireNonNull(instructions, "instructions");
    }

    @Override
    public ContributionIdentity identity() {
        return ContributionIdentity.of("repository-instruction-scope", instructions.identity().revision());
    }

    @Override
    public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(context, "context");
        List<String> targets = completedToolTargets(messages);
        List<ContextItem> scoped = instructions.scopedItems(targets);
        if (scoped.isEmpty()) {
            return CompletableFuture.completedFuture(messages);
        }
        List<AgentMessage> projected = new ArrayList<>(messages.size() + scoped.size());
        projected.addAll(messages);
        for (ContextItem item : scoped) {
            Map<String, String> metadata = new LinkedHashMap<>(item.metadata());
            metadata.put("context.kind", "repository-instruction-scope");
            projected.add(AgentMessage.context(MessageId.of("product-repository-scope-" + item.id()), item.content(),
                    metadata));
        }
        return CompletableFuture.completedFuture(List.copyOf(projected));
    }

    private static List<String> completedToolTargets(List<AgentMessage> messages) {
        Map<ToolCallId, AgentMessage> completed = new LinkedHashMap<>();
        for (AgentMessage message : messages) {
            if (message.role() == MessageRole.TOOL) {
                message.inResponseTo().ifPresent(id -> completed.put(id, message));
            }
        }
        Set<String> targets = new LinkedHashSet<>();
        for (AgentMessage message : messages) {
            if (message.role() != MessageRole.ASSISTANT) {
                continue;
            }
            for (ToolCall call : message.toolCalls()) {
                AgentMessage result = completed.get(call.id());
                if (result != null) {
                    targets.addAll(targets(call, result));
                }
            }
        }
        return List.copyOf(targets);
    }

    private static List<String> targets(ToolCall call, AgentMessage result) {
        boolean freeFormPatch = call.input() instanceof ToolInput.FreeForm && call.toolName().equals("apply_patch");
        String raw;
        if (call.input() instanceof ToolInput.Json json) {
            raw = json.raw();
        } else if (freeFormPatch && result.toolResult()
            .filter(fact -> fact.toolName().equals(call.toolName()) && fact.outcome() == ToolResult.Outcome.SUCCEEDED
                    && fact.admission() != ToolResult.ResultAdmission.REJECTED)
            .isPresent()) {
            raw = result.toolResultPayload().flatMap(ToolResultPayload::structuredJson).orElse(null);
        } else {
            return List.of();
        }
        if (raw == null) {
            return List.of();
        }
        JsonNode input;
        try {
            input = JSON.readTree(raw);
        } catch (JacksonException invalid) {
            return List.of();
        }
        if (input == null || !input.isObject()) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        switch (call.toolName()) {
            case "read_file" -> addText(input, "path", values);
            case "read_files" -> {
                JsonNode files = input.get("files");
                if (files != null && files.isArray()) {
                    files.forEach(file -> addText(file, "path", values));
                }
            }
            case "list_files", "search_files" -> addOptionalRoot(input, values);
            case "edit_file", "write_file" -> addText(input, "path", values);
            case "apply_patch" -> {
                if (freeFormPatch) {
                    JsonNode changedPaths = input.get("changedPaths");
                    if (changedPaths != null && changedPaths.isArray()) {
                        changedPaths.forEach(path -> {
                            if (path.isString() && !path.stringValue().isBlank()) {
                                values.add(path.stringValue());
                            }
                        });
                    }
                } else {
                    JsonNode files = input.get("files");
                    if (files != null && files.isArray()) {
                        files.forEach(file -> {
                            addText(file, "path", values);
                            addText(file, "destination", values);
                        });
                    }
                }
            }
            case "run_command" -> addOptionalRootField(input, "cwd", values);
            default -> {
                return List.of();
            }
        }
        return values
            .stream()
            .map(RepositoryInstructionsScopeProjector::normalizeRelative)
            .filter(Objects::nonNull)
            .distinct()
            .toList();
    }

    private static void addOptionalRoot(JsonNode input, List<String> values) {
        addOptionalRootField(input, "path", values);
    }

    private static void addOptionalRootField(JsonNode input, String field, List<String> values) {
        JsonNode value = input.get(field);
        if (value == null || value.isNull() || value.isString() && value.stringValue().isEmpty()) {
            values.add(".");
            return;
        }
        addText(input, field, values);
    }

    private static void addText(JsonNode object, String field, List<String> values) {
        if (object == null || !object.isObject()) {
            return;
        }
        JsonNode value = object.get(field);
        if (value != null && value.isString() && !value.stringValue().isBlank()) {
            values.add(value.stringValue());
        }
    }

    private static String normalizeRelative(String value) {
        try {
            Path path = Path.of(value).normalize();
            if (path.isAbsolute() || path.startsWith("..")) {
                return null;
            }
            String normalized = path.toString().replace(path.getFileSystem().getSeparator(), "/");
            return normalized.equals(".") ? "" : normalized;
        } catch (InvalidPathException invalid) {
            return null;
        }
    }
}
