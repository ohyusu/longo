package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Product-owned ask-user Tool; it grants no execution authority.
 */
public final class ProductQuestionToolProvider implements ToolProvider {
    public static final String TOOL_NAME = "ask_user";
    private static final Duration TOOL_TIMEOUT = Duration.ofHours(1);
    private static final Duration ANSWER_WINDOW = Duration.ofMinutes(55);
    private static final ContributionIdentity IDENTITY = ContributionIdentity.of("product-question-interaction", "1");
    private static final JsonFactory JSON = JsonFactory
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .streamReadConstraints(StreamReadConstraints
            .builder()
            .maxNestingDepth(4)
            .maxDocumentLength(16_384)
            .maxTokenCount(128)
            .maxStringLength(4_096)
            .maxNameLength(64)
            .build())
        .build();
    private static final ObjectMapper MAPPER = JsonMapper.builder(JSON).build();
    private static final String INPUT_SCHEMA =
            """
            {"type":"object","additionalProperties":false,"required":["question"],
             "properties":{
               "question":{"type":"string","minLength":1,"maxLength":4096},
               "options":{"type":"array","maxItems":8,"uniqueItems":true,
                 "items":{"type":"string","minLength":1,"maxLength":256}},
               "allowFreeText":{"type":"boolean","default":true}
             }}
            """;
    private static final String OUTPUT_SCHEMA =
            """
            {"type":"object","additionalProperties":false,"required":["answer"],
             "properties":{"answer":{"type":"string","minLength":1,"maxLength":4096}}}
            """;
    private final CodeQuestionProvider questions;
    private final Clock clock;

    public ProductQuestionToolProvider(CodeQuestionProvider questions, Clock clock) {
        this.questions = Objects.requireNonNull(questions, "questions");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public ContributionIdentity identity() {
        return IDENTITY;
    }

    @Override
    public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
        Objects.requireNonNull(context, "context");
        Tool tool = Tool
            .builder(TOOL_NAME)
            .description(
                    "Ask the user one blocking clarification when a material decision cannot be inferred safely. "
                    + "Do not use this for routine status updates or facts available from workspace tools.")
            .inputSchema(INPUT_SCHEMA)
            .outputSchema(OUTPUT_SCHEMA)
            .effect(EffectKind.READ_ONLY)
            .timeout(TOOL_TIMEOUT)
            .handler((invocation, execution) -> {
                try {
                    JsonNode input = MAPPER.readTree(invocation.input().raw());
                    if (input == null || !input.isObject()) {
                        return CompletableFuture.completedFuture(ToolResult.failure("question.invalid-input",
                                "Question input must be an object"));
                    }
                    String question = requiredText(input.path("question"), "question", 4_096);
                    List<String> options = options(input.path("options"));
                    boolean allowFreeText =
                            input.has("allowFreeText") ? input.path("allowFreeText").booleanValue() : true;
                    if (!allowFreeText && options.isEmpty()) {
                        return CompletableFuture.completedFuture(ToolResult.failure("question.invalid-input",
                                "A question without free text must provide at least one option"));
                    }
                    String interactionId = "question:" + AgentDefinitionDigests.canonical(Map.of(
                            "runId", invocation.runId().value(), "turnId", invocation.turnId().value(),
                            "toolCallId", invocation.callId().value()));
                    CodeQuestionProvider.Request request = new CodeQuestionProvider.Request(interactionId,
                            invocation.runId(), invocation.turnId(), invocation.callId(), question, options,
                            allowFreeText, clock.instant().plus(ANSWER_WINDOW));
                    return questions.ask(request).handle((answer, failure) -> {
                        if (failure != null) {
                            return ToolResult.failure("question.unanswered",
                                    "The user question was not answered because the interaction closed or became unavailable.");
                        }
                        try {
                            return ToolResult.successJson(MAPPER.writeValueAsString(Map.of("answer", answer.value())));
                        } catch (Exception impossible) {
                            return ToolResult.terminalFailure("question.result-encoding",
                                    "The accepted answer could not be encoded");
                        }
                    });
                } catch (Exception invalid) {
                    return CompletableFuture.completedFuture(ToolResult.failure("question.invalid-input",
                            "Question input was invalid"));
                }
            })
            .build();
        return CompletableFuture.completedFuture(List.of(tool));
    }

    private static List<String> options(JsonNode node) {
        if (node.isMissingNode()) {
            return List.of();
        }
        if (!node.isArray() || node.size() > 8) {
            throw new IllegalArgumentException("options must be an array of at most 8 values");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode value : node) {
            String option = requiredText(value, "option", 256);
            if (result.contains(option)) {
                throw new IllegalArgumentException("options must be unique");
            }
            result.add(option);
        }
        return List.copyOf(result);
    }

    private static String requiredText(JsonNode node, String name, int maximum) {
        if (!node.isString()) {
            throw new IllegalArgumentException(name + " must be text");
        }
        String value = node.stringValue();
        if (value.isBlank() || value.length() > maximum || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(name + " is outside its bound");
        }
        return value;
    }
}
