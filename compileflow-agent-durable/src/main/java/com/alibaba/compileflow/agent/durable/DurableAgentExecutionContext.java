package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalRequest;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState;
import com.alibaba.compileflow.agent.api.internal.AgentModelBudget;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.tool.EffectKind;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.core.OfflineJsonSchemaValidator;
import com.alibaba.compileflow.durable.spi.execution.PureActionBinding;
import com.alibaba.compileflow.durable.spi.execution.SegmentExecutionContext;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Deterministic actions used only by one immutable Durable Agent artifact. */
final class DurableAgentExecutionContext implements SegmentExecutionContext {

    static final String PREPARE_PROVIDER = "prepareProvider";
    static final String REDUCE_PROVIDER = "reduceProvider";
    static final String SELECT_TOOL = "selectTool";
    static final String VERIFY_APPROVAL = "verifyApproval";
    static final String STAGE_TOOL_RESULT = "stageToolResult";
    static final String COMPLETE_TOOL_BATCH = "completeToolBatch";
    static final String APPROVAL_EVENT = "agent.tool.approved";

    private static final String ACTION_CONTRACT_VERSION = "1";
    private static final String EMPTY_MAPPING_DIGEST = digest("actionMapping=1\n");
    private static final Set<String> METHODS = Set.of(
            PREPARE_PROVIDER,
            REDUCE_PROVIDER,
            SELECT_TOOL,
            VERIFY_APPROVAL,
            STAGE_TOOL_RESULT,
            COMPLETE_TOOL_BATCH);
    private static final Set<String> APPROVAL_ENVELOPE_FIELDS =
            Set.of("approval", "resumedAt");
    private static final Set<String> AGENT_FAILURE_FIELDS =
            Set.of("termination", "reasonCode", "reason");

    private final Agent agent;
    private final String beanName;
    private final Map<String, Tool> tools;
    private final List<ModelTool> modelTools;
    private final Map<String, String> toolRoutes;
    private final Set<String> grantedCapabilities;
    private final OfflineJsonSchemaValidator jsonSchemas;

    DurableAgentExecutionContext(
            Agent agent,
            String beanName,
            Map<String, String> toolRoutes,
            Set<String> grantedCapabilities,
            OfflineJsonSchemaValidator jsonSchemas) {
        this.agent = Objects.requireNonNull(agent, "agent");
        this.beanName = requireText(beanName, "beanName");
        Map<String, Tool> indexed = new LinkedHashMap<>();
        for (Tool tool : agent.tools()) {
            if (indexed.putIfAbsent(tool.spec().name(), tool) != null) {
                throw new IllegalArgumentException(
                        "Duplicate Tool: " + tool.spec().name());
            }
        }
        this.tools = Map.copyOf(indexed);
        this.modelTools = agent.tools().stream()
                .map(tool -> ModelTool.from(tool.spec()))
                .toList();
        this.toolRoutes = Map.copyOf(toolRoutes);
        this.grantedCapabilities = Set.copyOf(grantedCapabilities);
        this.jsonSchemas = Objects.requireNonNull(jsonSchemas, "jsonSchemas");
    }

    @Override
    public boolean supportsPureAction(PureActionBinding binding) {
        Objects.requireNonNull(binding, "binding");
        return beanName.equals(binding.beanName())
                && getClass().getName().equals(binding.declaredClass())
                && ACTION_CONTRACT_VERSION.equals(binding.contractVersion())
                && EMPTY_MAPPING_DIGEST.equals(binding.mappingDigest())
                && METHODS.contains(binding.method());
    }

    @Override
    public Map<String, Object> invokePureAction(
            PureActionBinding binding,
            Map<String, Object> state,
            Map<String, Object> lexicalBindings) {
        if (!supportsPureAction(binding)) {
            throw new IllegalArgumentException(
                    "Unsupported Durable Agent pure action: "
                            + binding.capabilityId());
        }
        Map<String, Object> values = Objects.requireNonNull(state, "state");
        Map<String, Object> lexical = Objects.requireNonNull(
                lexicalBindings, "lexicalBindings");
        return switch (binding.method()) {
            case PREPARE_PROVIDER -> prepareProvider(values);
            case REDUCE_PROVIDER -> reduceProvider(values);
            case SELECT_TOOL -> selectTool(values, lexical);
            case VERIFY_APPROVAL -> verifyApproval(values, lexical);
            case STAGE_TOOL_RESULT -> stageToolResult(values, lexical);
            case COMPLETE_TOOL_BATCH -> completeToolBatch(values);
            default -> throw new IllegalStateException(
                    "Unhandled Durable Agent action: " + binding.method());
        };
    }

    @Override
    public Map<String, Object> mapWaitResult(
            String nodeId,
            WaitResult result,
            Map<String, Object> state,
            Map<String, Object> lexicalBindings) {
        if (!nodeId.startsWith("approveTool")) {
            throw new IllegalArgumentException(
                    "Unsupported Durable Agent Wait: " + nodeId);
        }
        if (!APPROVAL_EVENT.equals(result.event())) {
            throw new IllegalArgumentException(
                    "Durable Agent approval Wait requires event: "
                            + APPROVAL_EVENT);
        }
        Map<String, Object> envelope = DurableAgentCodec.exactMap(
                result.payload(),
                APPROVAL_ENVELOPE_FIELDS,
                "approval envelope");
        Map<String, Object> approval = DurableAgentCodec.map(
                envelope.get("approval"), "approval");
        Instant resumedAt = parseInstant(
                DurableAgentCodec.text(envelope, "resumedAt"),
                "resumedAt");
        return Map.of(
                "approvalPayload", approval,
                "approvalResumedAt", resumedAt.toString());
    }

    private Map<String, Object> prepareProvider(Map<String, Object> values) {
        AgentLoopState current = loop(values);
        AgentLoopState loop;
        try {
            current.enforceBudget(agent.budget());
            loop = current.beginProviderTurn(agent.budget());
        } catch (AgentLoopState.Failure failure) {
            return stopped(values, current, failure);
        }
        try {
            AgentModelBudget.enforceInput(
                    new ModelRequest(
                            loop.messages(),
                            modelTools,
                            agent.modelOptions(),
                            agent.outputSchema()),
                    agent.budget());
        } catch (AgentLoopState.Failure failure) {
            return stopped(values, loop, failure);
        }
        RunId runId = RunId.of(text(values, "agentRunId"));
        TurnId turnId = TurnId.of(
                runId.value() + "_turn_" + loop.providerTurns());
        return Map.of(
                "agentState", DurableAgentStateCodec.encode(loop),
                "turnId", turnId.value(),
                "messages", DurableAgentCodec.encodeMessages(loop.messages()));
    }

    private Map<String, Object> reduceProvider(Map<String, Object> values) {
        AgentLoopState loop = loop(values);
        Map<String, Object> providerFailure = agentFailure(
                values, "providerFailure");
        if (!providerFailure.isEmpty()) {
            return stopped(values, loop, providerFailure);
        }
        ModelResponse response = DurableAgentCodec.decodeResponse(
                values.get("modelResult"), "modelResult");
        try {
            AgentLoopState.RecordedResponse recorded =
                    loop.recordProviderResponse(response);
            loop = recorded.usageAccounted();
            AgentLoopState.AccountedResponse accounted =
                    recorded.accountOutput(agent.budget());
            loop = accounted.state();
            accounted.enforceBudget(agent.budget());
            loop = accounted.admit();
        } catch (AgentLoopState.Failure failure) {
            return stopped(values, loop, failure);
        }
        if (loop.phase() == AgentLoopState.Phase.FINAL_PENDING) {
            if (agent.outputSchema().isPresent()) {
                OfflineJsonSchemaValidator.Validation validation =
                        jsonSchemas.validateOutput(
                                agent.outputSchema().orElseThrow(),
                                response.message().text());
                if (!validation.valid()) {
                    return stopped(
                            values,
                            loop,
                            RunTermination.MODEL_FAILURE,
                            "model.structured-output-invalid",
                            validation.explanation());
                }
            }
            AgentLoopState completed = loop.complete();
            return Map.of(
                    "agentState", DurableAgentStateCodec.encode(completed),
                    "done", true,
                    "result", outcome(
                            values,
                            completed,
                            RunTermination.COMPLETED,
                            "run.completed",
                            "Agent produced a final response"));
        }

        List<ToolCall> calls = response.message().toolCalls();
        Map<String, Object> immediateResults = new LinkedHashMap<>();
        boolean truncated = isTruncated(response.finishReason());
        int writes = 0;
        int approvals = 0;
        String deniedCapability = null;
        String deniedCallId = null;
        String firstWriteCallId = null;
        String firstApprovalCallId = null;
        for (ToolCall call : calls) {
            if (truncated) {
                continue;
            }
            Tool tool = tools.get(call.toolName());
            if (tool == null) {
                immediateResults.put(
                        call.id().value(),
                        DurableToolEffectBinding.encodeResult(
                                ToolResult.recoverableFailure(
                                        "TOOL_NOT_FOUND",
                                        "Unknown tool: " + call.toolName())));
                continue;
            }
            OfflineJsonSchemaValidator.Validation argumentValidation =
                    jsonSchemas.validateToolArguments(
                            tool.spec(), call.argumentsJson());
            if (!argumentValidation.valid()) {
                immediateResults.put(
                        call.id().value(),
                        DurableToolEffectBinding.encodeResult(
                                ToolResult.recoverableFailure(
                                        "TOOL_ARGUMENTS_INVALID",
                                        argumentValidation.explanation())));
                continue;
            }
            if (tool.spec().effect().kind() == EffectKind.WRITE) {
                if (firstWriteCallId == null) {
                    firstWriteCallId = call.id().value();
                }
                writes++;
            }
            if (tool.spec().effect().approvalPolicy().isPresent()) {
                if (firstApprovalCallId == null) {
                    firstApprovalCallId = call.id().value();
                }
                approvals++;
            }
            if (deniedCapability == null) {
                Set<String> missing = new java.util.TreeSet<>(
                        tool.spec().requiredCapabilities());
                missing.removeAll(grantedCapabilities);
                if (!missing.isEmpty()) {
                    deniedCapability = String.join(",", missing);
                    deniedCallId = call.id().value();
                }
            }
        }

        String stopCallId = null;
        RunTermination stopTermination = null;
        String stopReasonCode = null;
        String stopReason = null;
        try {
            loop = loop.reserveToolCalls(agent.budget());
        } catch (AgentLoopState.Failure failure) {
            stopCallId = calls.get(0).id().value();
            stopTermination = failure.termination();
            stopReasonCode = failure.reasonCode();
            stopReason = failure.getMessage();
        }
        if (stopTermination == null && !truncated) {
            try {
                loop = loop.reserveExternalWrites(writes, agent.budget());
            } catch (AgentLoopState.Failure failure) {
                stopCallId = firstWriteCallId;
                stopTermination = failure.termination();
                stopReasonCode = failure.reasonCode();
                stopReason = failure.getMessage();
            }
        }
        if (stopTermination == null && !truncated) {
            try {
                loop.requireApprovalCapacity(approvals, agent.budget());
            } catch (AgentLoopState.Failure failure) {
                stopCallId = firstApprovalCallId;
                stopTermination = failure.termination();
                stopReasonCode = failure.reasonCode();
                stopReason = failure.getMessage();
            }
        }
        if (stopTermination == null && deniedCapability != null) {
            stopCallId = deniedCallId;
            stopTermination = RunTermination.POLICY_DENIED;
            stopReasonCode = "capability.missing";
            stopReason = "Missing required capabilities: "
                    + deniedCapability;
        }

        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("agentState", DurableAgentStateCodec.encode(loop));
        updates.put("done", false);
        updates.put("toolCalls", calls.stream()
                .map(DurableAgentCodec::encodeToolCall)
                .toList());
        updates.put("toolCallFailures", Map.copyOf(immediateResults));
        updates.put("stagedToolResults", List.of());
        updates.put("rejectToolCalls", truncated);
        if (stopTermination != null) {
            updates.put("stopCallId", stopCallId);
            updates.put("stopTermination", stopTermination.name());
            updates.put("stopReasonCode", stopReasonCode);
            updates.put("stopReason", stopReason);
        }
        return Map.copyOf(updates);
    }

    private Map<String, Object> selectTool(
            Map<String, Object> values,
            Map<String, Object> lexical) {
        ToolCall call = currentCall(lexical);
        Tool tool = tools.get(call.toolName());
        TurnId turnId = TurnId.of(text(values, "turnId"));
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("currentToolCall", DurableToolEffectBinding.input(
                call,
                RunId.of(text(values, "agentRunId")),
                turnId,
                parseInstant(text(values, "deadline"), "deadline"),
                stringMap(values, "requestContext"))
                .get("toolCall"));
        updates.put("toolFailure", Map.of());

        Object immediate = objectMap(values, "toolCallFailures")
                .get(call.id().value());
        if (immediate != null) {
            updates.put("toolRoute", 0);
            updates.put("toolResult", immediate);
            return Map.copyOf(updates);
        }
        if (values.containsKey("stopTermination")) {
            updates.put("toolRoute", 0);
            boolean failedCall = call.id().value().equals(
                    text(values, "stopCallId"));
            ToolResult result = failedCall
                    ? ToolResult.terminalFailure(
                            text(values, "stopReasonCode"),
                            text(values, "stopReason"))
                    : ToolResult.recoverableFailure(
                            "TOOL_BATCH_SKIPPED",
                            "Tool was not executed because batch preflight stopped");
            updates.put("toolResult",
                    DurableToolEffectBinding.encodeResult(result));
            return Map.copyOf(updates);
        }
        if (Boolean.TRUE.equals(values.get("rejectToolCalls"))) {
            updates.put("toolRoute", 0);
            updates.put("toolResult", DurableToolEffectBinding.encodeResult(
                    ToolResult.recoverableFailure(
                            "TOOL_ARGUMENTS_TRUNCATED",
                            "Tool call was not executed because the Provider response ended at its output limit")));
            return Map.copyOf(updates);
        }
        if (tool == null) {
            updates.put("toolRoute", 0);
            updates.put("toolResult", DurableToolEffectBinding.encodeResult(
                    ToolResult.recoverableFailure(
                            "TOOL_NOT_FOUND",
                            "Unknown tool: " + call.toolName())));
            return Map.copyOf(updates);
        }

        int route = routeCode(call.toolName());
        if (tool.spec().effect().approvalPolicy().isPresent()) {
            AgentLoopState loop = loop(values)
                    .recordApprovalRequest(agent.budget());
            updates.put("agentState", DurableAgentStateCodec.encode(loop));
            updates.put("toolRoute", -route);
        } else {
            updates.put("toolRoute", route);
        }
        return Map.copyOf(updates);
    }

    private Map<String, Object> verifyApproval(
            Map<String, Object> values,
            Map<String, Object> lexical) {
        ToolCall call = currentCall(lexical);
        TurnId turnId = TurnId.of(text(values, "turnId"));
        ApprovalRequest request = approvalRequest(values, turnId, call);
        ApprovalDecision decision = DurableToolApproval.verify(
                objectMap(values, "approvalPayload"),
                request,
                parseInstant(text(values, "approvalResumedAt"),
                        "approvalResumedAt"));
        if (decision.outcome() == ApprovalDecision.Outcome.APPROVED) {
            return Map.of("approvalGranted", true);
        }
        String outcome = decision.outcome().name();
        return Map.of(
                "approvalGranted", false,
                "toolResult", DurableToolEffectBinding.encodeResult(
                        ToolResult.terminalFailure(
                                "APPROVAL_" + outcome,
                                decision.reason())),
                "stopTermination", RunTermination.POLICY_DENIED.name(),
                "stopReasonCode", "approval."
                        + outcome.toLowerCase(java.util.Locale.ROOT),
                "stopReason", decision.reason());
    }

    private Map<String, Object> stageToolResult(
            Map<String, Object> values,
            Map<String, Object> lexical) {
        ToolCall call = currentCall(lexical);
        ToolResult result = DurableToolEffectBinding.decodeResult(
                values.get("toolResult"));
        Map<String, Object> toolFailure = agentFailure(
                values, "toolFailure");
        Tool tool = tools.get(call.toolName());
        if (result.status() == ToolResult.Status.SUCCESS && tool != null) {
            OfflineJsonSchemaValidator.Validation validation =
                    jsonSchemas.validateToolResult(
                            tool.spec(), result.structuredJson());
            if (!validation.valid()) {
                result = new ToolResult(
                        ToolResult.Status.TERMINAL_FAILURE,
                        validation.explanation(),
                        result.structuredJson().isEmpty()
                                ? "TOOL_OUTPUT_MISSING"
                                : "TOOL_OUTPUT_INVALID",
                        Map.of("tool.handler-status", "SUCCESS"));
            }
        }
        Map<String, String> metadata = new LinkedHashMap<>(result.metadata());
        metadata.put("tool.name", call.toolName());
        metadata.put("tool.status", result.status().name());
        metadata.put("tool.error-code", result.errorCode());
        MessageId messageId = MessageId.of(
                "tool_" + digest(call.id().value()));
        AgentMessage message = result.structuredJson().isPresent()
                ? AgentMessage.toolStructured(
                        messageId,
                        call.id(),
                        result.content(),
                        result.structuredJson().orElseThrow(),
                        metadata)
                : AgentMessage.tool(
                        messageId,
                        call.id(),
                        result.content(),
                        metadata);
        List<Map<String, Object>> staged = new ArrayList<>(
                mapList(values, "stagedToolResults"));
        staged.add(DurableAgentCodec.encodeMessage(message));
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("stagedToolResults", List.copyOf(staged));
        if (!toolFailure.isEmpty()) {
            updates.put("stopTermination",
                    text(toolFailure, "termination"));
            updates.put("stopReasonCode",
                    text(toolFailure, "reasonCode"));
            updates.put("stopReason", text(toolFailure, "reason"));
        } else if (result.status() == ToolResult.Status.TERMINAL_FAILURE
                && !values.containsKey("stopTermination")) {
            updates.put(
                    "stopTermination", RunTermination.TOOL_FAILURE.name());
            updates.put("stopReasonCode", result.errorCode());
            updates.put("stopReason", result.content());
        }
        return Map.copyOf(updates);
    }

    private Map<String, Object> completeToolBatch(Map<String, Object> values) {
        List<AgentMessage> messages = mapList(values, "stagedToolResults")
                .stream()
                .map(DurableAgentCodec::decodeMessage)
                .toList();
        AgentLoopState loop = loop(values).completeToolBatch(messages);
        Map<String, Object> updates = new LinkedHashMap<>();
        updates.put("agentState", DurableAgentStateCodec.encode(loop));
        updates.put("stagedToolResults", List.of());
        boolean stopped = values.containsKey("stopTermination");
        updates.put("done", stopped);
        if (stopped) {
            RunTermination termination = RunTermination.valueOf(
                    text(values, "stopTermination"));
            updates.put("result", outcome(
                    values,
                    loop,
                    termination,
                    text(values, "stopReasonCode"),
                    text(values, "stopReason")));
        }
        return Map.copyOf(updates);
    }

    private ApprovalRequest approvalRequest(
            Map<String, Object> values,
            TurnId turnId,
            ToolCall call) {
        return DurableAgentDefinition.approvalRequest(
                agent,
                RunId.of(text(values, "agentRunId")),
                turnId,
                call,
                parseInstant(text(values, "deadline"), "deadline"));
    }

    private AgentLoopState loop(Map<String, Object> values) {
        return DurableAgentStateCodec.decode(
                objectMap(values, "agentState"), agent.budget());
    }

    private int routeCode(String toolName) {
        String route = toolRoutes.get(toolName);
        if (route == null || route.length() < 2 || route.charAt(0) != 'T') {
            throw new IllegalArgumentException(
                    "Unknown Durable Tool route: " + toolName);
        }
        return Integer.parseInt(route.substring(1)) + 1;
    }

    private static ToolCall currentCall(Map<String, Object> lexical) {
        return DurableAgentCodec.decodeToolCall(
                lexical.get("proposedToolCall"));
    }

    private static Map<String, Object> stopped(
            Map<String, Object> values,
            AgentLoopState loop,
            AgentLoopState.Failure failure) {
        return stopped(
                values,
                loop,
                failure.termination(),
                failure.reasonCode(),
                failure.getMessage());
    }

    private static Map<String, Object> stopped(
            Map<String, Object> values,
            AgentLoopState loop,
            RunTermination termination,
            String reasonCode,
            String reason) {
        return Map.of(
                "agentState", DurableAgentStateCodec.encode(loop),
                "done", true,
                "result", outcome(
                        values, loop, termination, reasonCode, reason));
    }

    private static Map<String, Object> stopped(
            Map<String, Object> values,
            AgentLoopState loop,
            Map<String, Object> failure) {
        return stopped(
                values,
                loop,
                RunTermination.valueOf(text(failure, "termination")),
                text(failure, "reasonCode"),
                text(failure, "reason"));
    }

    private static Map<String, Object> outcome(
            Map<String, Object> values,
            AgentLoopState loop,
            RunTermination termination,
            String reasonCode,
            String reason) {
        String finalText = "";
        if (termination == RunTermination.COMPLETED) {
            finalText = loop.messages().get(loop.messages().size() - 1).text();
        }
        return Map.of(
                "schemaVersion", 1,
                "runId", text(values, "agentRunId"),
                "termination", termination.name(),
                "reasonCode", reasonCode,
                "reason", reason,
                "finalText", finalText,
                "agentState", DurableAgentStateCodec.encode(loop));
    }

    private static boolean isTruncated(String finishReason) {
        String normalized = finishReason
                .trim()
                .toLowerCase(java.util.Locale.ROOT)
                .replace('-', '_');
        return normalized.equals("length")
                || normalized.equals("max_tokens")
                || normalized.equals("max_output_tokens");
    }

    private static Map<String, Object> objectMap(
            Map<String, Object> values, String name) {
        Object value = values.get(name);
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(name + " must be a Map");
        }
        return DurableAgentCodec.map(value, name);
    }

    private static Map<String, Object> agentFailure(
            Map<String, Object> values, String name) {
        Map<String, Object> failure = objectMap(values, name);
        if (failure.isEmpty()) {
            return failure;
        }
        return DurableAgentCodec.exactMap(
                failure, AGENT_FAILURE_FIELDS, name);
    }

    private static List<Map<String, Object>> mapList(
            Map<String, Object> values, String name) {
        Object value = values.get(name);
        if (!(value instanceof List<?> list)) {
            throw new IllegalArgumentException(name + " must be a List");
        }
        return list.stream()
                .map(item -> DurableAgentCodec.map(item, name + " item"))
                .toList();
    }

    private static Map<String, String> stringMap(
            Map<String, Object> values, String name) {
        return DurableAgentCodec.stringMap(values.get(name), name);
    }

    private static String text(Map<String, Object> values, String name) {
        return DurableAgentCodec.text(values, name);
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static Instant parseInstant(String value, String name) {
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new IllegalArgumentException(
                    name + " must be an ISO-8601 Instant", invalid);
        }
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(
                            value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(
                    "SHA-256 is required by Java", impossible);
        }
    }
}
