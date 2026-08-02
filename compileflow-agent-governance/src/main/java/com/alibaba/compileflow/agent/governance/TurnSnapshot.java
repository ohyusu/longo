package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelTool;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Model, context and visible-tool facts frozen for one provider turn. */
public record TurnSnapshot(
        TurnId turnId,
        String runSnapshotDigest,
        String modelId,
        String messagesDigest,
        String modelOptionsDigest,
        Optional<String> outputSchemaDigest,
        Map<String, String> visibleToolDigests,
        List<String> contextSources,
        Instant createdAt,
        String digest) {

    public TurnSnapshot {
        turnId = Objects.requireNonNull(turnId, "turnId");
        CanonicalDigests.requireSha256(
                runSnapshotDigest, "runSnapshotDigest");
        modelId = AgentApiValues.requireText(modelId, "modelId", 256);
        CanonicalDigests.requireSha256(messagesDigest, "messagesDigest");
        CanonicalDigests.requireSha256(
                modelOptionsDigest, "modelOptionsDigest");
        outputSchemaDigest = Objects.requireNonNull(
                outputSchemaDigest, "outputSchemaDigest");
        outputSchemaDigest.ifPresent(value ->
                CanonicalDigests.requireSha256(value, "outputSchemaDigest"));
        visibleToolDigests = Map.copyOf(visibleToolDigests);
        visibleToolDigests.values().forEach(value ->
                CanonicalDigests.requireSha256(value, "visibleToolDigest"));
        contextSources = List.copyOf(contextSources);
        createdAt = Objects.requireNonNull(createdAt, "createdAt");
        CanonicalDigests.requireSha256(digest, "digest");
        String expected = computeDigest(
                turnId, runSnapshotDigest, modelId, messagesDigest,
                modelOptionsDigest, outputSchemaDigest,
                visibleToolDigests, contextSources);
        if (!expected.equals(digest)) {
            throw new IllegalArgumentException(
                    "digest does not match TurnSnapshot content");
        }
    }

    public static TurnSnapshot capture(
            TurnId turnId,
            RunSnapshot runSnapshot,
            String modelId,
            ModelRequest request,
            List<String> contextSources,
            Instant createdAt) {
        String messagesDigest = digestMessages(request.messages());
        String optionsDigest = CanonicalDigests.fields(request.options());
        Optional<String> outputSchemaDigest = request.outputSchema()
                .map(schema -> CanonicalDigests.fields(Map.of(
                        "name", schema.name(),
                        "description", schema.description(),
                        "schema", schema.schema(),
                        "dialect", schema.dialect().uri())));
        Map<String, String> tools = request.tools().stream().collect(
                java.util.stream.Collectors.toUnmodifiableMap(
                        ModelTool::name,
                        TurnSnapshot::digestTool,
                        (left, right) -> {
                            throw new IllegalArgumentException(
                                    "Duplicate visible tool name");
                        }));
        String digest = computeDigest(
                turnId,
                runSnapshot.digest(),
                modelId,
                messagesDigest,
                optionsDigest,
                outputSchemaDigest,
                tools,
                contextSources);
        return new TurnSnapshot(
                turnId,
                runSnapshot.digest(),
                modelId,
                messagesDigest,
                optionsDigest,
                outputSchemaDigest,
                tools,
                contextSources,
                createdAt,
                digest);
    }

    private static String digestMessages(List<AgentMessage> messages) {
        List<String> values = new ArrayList<>();
        for (AgentMessage message : messages) {
            List<String> calls = message.toolCalls().stream()
                    .map(call -> CanonicalDigests.encode(Map.of(
                            "id", call.id().value(),
                            "name", call.toolName(),
                            "arguments", call.argumentsJson())))
                    .toList();
            values.add(CanonicalDigests.encode(Map.of(
                    "id", message.id().value(),
                    "role", message.role().name(),
                    "text", message.text(),
                    "structuredJson", message.structuredJson().orElse(""),
                    "toolCalls", calls,
                    "inResponseTo", message.inResponseTo()
                            .map(value -> value.value()).orElse(""),
                    "metadata", message.metadata())));
        }
        return CanonicalDigests.fields(Map.of("messages", values));
    }

    private static String digestTool(ModelTool tool) {
        return CanonicalDigests.fields(Map.of(
                "name", tool.name(),
                "description", tool.description(),
                "schema", tool.inputJsonSchema(),
                "schemaDialect", tool.schemaDialect().uri(),
                "outputSchema", tool.outputJsonSchema().orElse(""),
                "metadata", tool.metadata()));
    }

    private static String computeDigest(
            TurnId turnId,
            String runSnapshotDigest,
            String modelId,
            String messagesDigest,
            String optionsDigest,
            Optional<String> outputSchemaDigest,
            Map<String, String> tools,
            List<String> contextSources) {
        return CanonicalDigests.fields(Map.of(
                "turnId", turnId.value(),
                "runSnapshotDigest", runSnapshotDigest,
                "modelId", modelId,
                "messagesDigest", messagesDigest,
                "optionsDigest", optionsDigest,
                "outputSchemaDigest", outputSchemaDigest.orElse(""),
                "tools", tools,
                "contextSources", contextSources));
    }
}
