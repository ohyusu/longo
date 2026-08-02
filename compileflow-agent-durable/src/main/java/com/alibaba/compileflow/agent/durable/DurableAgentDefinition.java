package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalRequest;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.runtime.AgentRequest;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.core.OfflineJsonSchemaValidator;
import com.alibaba.compileflow.durable.api.command.StartProcessRunCommand;
import com.alibaba.compileflow.durable.api.command.TriggerProcessRunCommand;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectBinding;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import com.alibaba.compileflow.durable.api.model.ProcessActor;
import com.alibaba.compileflow.durable.api.model.ProcessRunId;
import com.alibaba.compileflow.durable.spi.execution.SegmentExecutionContext;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessRef;
import com.alibaba.compileflow.engine.ProcessTrigger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable, publishable Durable Process artifact for one exact Agent version.
 *
 * <p>The generated topology keeps the Provider and every Tool in an
 * independently governed Effect occurrence. Only deterministic reducer
 * actions run inside replayable segments. The artifact contains no Worker,
 * store, scheduler, deployment, or lifecycle ownership.</p>
 */
public final class DurableAgentDefinition {

    /** Static exact Tool nodes are intentionally bounded below TBBPM limits. */
    public static final int MAX_TOOLS = 256;

    private static final String ACTION_BEAN_PREFIX = "compileflowAgentReducer_";
    private static final String ACTION_CLASS =
            DurableAgentExecutionContext.class.getName();

    private final ProcessRef.Version process;
    private final Agent agent;
    private final DurableProviderEffectBinding provider;
    private final List<DurableToolEffectBinding> toolBindings;
    private final List<ProcessEffectBinding> effectBindings;
    private final Set<String> grantedCapabilities;
    private final String contractDigest;
    private final String actionBean;
    private final Map<String, String> toolRoutes;
    private final ProcessDefinition.Inline definition;
    private final String sourceDigest;
    private final SegmentExecutionContext executionContext;

    /**
     * Creates one exact artifact. Bindings must cover every Agent Tool once.
     *
     * @param process immutable process identity used for publication/start
     * @param agent exact Agent definition
     * @param provider exact Provider Effect binding for the same Agent object
     * @param tools one exact Durable binding for every Agent Tool
     * @param grantedCapabilities immutable capability grant snapshot
     */
    public DurableAgentDefinition(
            ProcessRef.Version process,
            Agent agent,
            DurableProviderEffectBinding provider,
            List<DurableToolEffectBinding> tools,
            Set<String> grantedCapabilities) {
        this.process = Objects.requireNonNull(process, "process");
        this.agent = Objects.requireNonNull(agent, "agent");
        this.provider = Objects.requireNonNull(provider, "provider");
        this.grantedCapabilities = Set.copyOf(
                Objects.requireNonNull(
                        grantedCapabilities, "grantedCapabilities"));
        if (provider.agent() != agent) {
            throw new IllegalArgumentException(
                    "Provider binding must reference the exact Agent definition");
        }
        if (agent.tools().size() > MAX_TOOLS) {
            throw new IllegalArgumentException(
                    "Durable Agent supports at most " + MAX_TOOLS
                            + " exact Tool bindings per artifact");
        }
        OfflineJsonSchemaValidator jsonSchemas =
                new OfflineJsonSchemaValidator();
        agent.tools().forEach(tool ->
                jsonSchemas.validateToolSchema(tool.spec()));
        agent.outputSchema().ifPresent(jsonSchemas::validateOutputSchema);
        this.toolBindings = validateToolBindings(agent, tools);
        this.effectBindings = effectBindings(provider, this.toolBindings);
        this.contractDigest = contractDigest(
                process,
                agent,
                provider,
                this.toolBindings,
                this.grantedCapabilities);
        this.actionBean = ACTION_BEAN_PREFIX
                + contractDigest.substring(0, 24);
        this.toolRoutes = routes(agent.tools());
        String source = source();
        this.definition = ProcessDefinition.inline(process.code(), source);
        this.sourceDigest = digest(source);
        this.executionContext = new DurableAgentExecutionContext(
                agent,
                actionBean,
                toolRoutes,
                this.grantedCapabilities,
                jsonSchemas);
    }

    public ProcessRef.Version process() {
        return process;
    }

    public Agent agent() {
        return agent;
    }

    public ProcessDefinition.Inline processDefinition() {
        return definition;
    }

    public String sourceDigest() {
        return sourceDigest;
    }

    public String contractDigest() {
        return contractDigest;
    }

    public List<ProcessEffectBinding> effectBindings() {
        return effectBindings;
    }

    public SegmentExecutionContext executionContext() {
        return executionContext;
    }

    private Map<String, Object> input(
            AgentRequest request, RunId runId, Instant deadline) {
        AgentRequest value = Objects.requireNonNull(request, "request");
        if (value.sessionId().isPresent()) {
            throw new IllegalArgumentException(
                    "Durable Agent does not yet support Session-bound requests");
        }
        RunId logicalRunId = Objects.requireNonNull(runId, "runId");
        Instant runDeadline = Objects.requireNonNull(deadline, "deadline");
        List<AgentMessage> messages = new ArrayList<>(
                value.messages().size() + 1);
        messages.add(AgentMessage.system(
                systemMessageId(), agent.instructions()));
        messages.addAll(value.messages());
        AgentLoopState loop = AgentLoopState.start(messages);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("agentState", DurableAgentStateCodec.encode(loop));
        input.put("agentRunId", logicalRunId.value());
        input.put("deadline", runDeadline.toString());
        input.put("requestContext", value.metadata());
        // The Durable compiler evaluates the outer while condition before
        // executing its first node; the initial loop guard is therefore an
        // explicit portable fact rather than a Java-field default.
        input.put("done", false);
        return Map.copyOf(input);
    }

    /**
     * Freezes one idempotent Start command. The run deadline is derived from
     * {@code startedAt + RunBudget.maxDuration}; retry the returned value
     * unchanged after an ambiguous service response.
     */
    public StartProcessRunCommand startCommand(
            AgentRequest request,
            RunId runId,
            Instant startedAt,
            String idempotencyKey,
            ProcessActor actor) {
        Instant deadline;
        try {
            deadline = Objects.requireNonNull(startedAt, "startedAt")
                    .plus(agent.budget().maxDuration());
        } catch (DateTimeException | ArithmeticException invalid) {
            throw new IllegalArgumentException(
                    "Agent run deadline exceeds the Instant range", invalid);
        }
        return new StartProcessRunCommand(
                process,
                input(request, runId, deadline),
                idempotencyKey,
                actor);
    }

    /**
     * Freezes one authenticated Trigger for the exact approved Tool call.
     * Transport authentication and authorization remain host responsibilities.
     */
    public TriggerProcessRunCommand approvalCommand(
            ProcessRunId processRunId,
            String waitToken,
            ApprovalRequest request,
            ApprovalDecision decision,
            Instant resumedAt,
            String idempotencyKey,
            ProcessActor actor) {
        ApprovalRequest supplied = Objects.requireNonNull(request, "request");
        ApprovalRequest expected = approvalRequest(
                supplied.runId(),
                supplied.turnId(),
                supplied.call(),
                supplied.expiresAt());
        if (!expected.equals(supplied)) {
            throw new IllegalArgumentException(
                    "ApprovalRequest does not match this Agent artifact");
        }
        String route = toolRoutes.get(expected.tool().name());
        return new TriggerProcessRunCommand(
                processRunId,
                waitToken,
                ProcessTrigger.on(
                        "approveTool" + route,
                        DurableAgentExecutionContext.APPROVAL_EVENT),
                approvalPayload(expected, decision, resumedAt),
                idempotencyKey,
                actor);
    }

    /**
     * Creates the only valid parameter-bound approval request for one Tool
     * call in this artifact. Its identity is stable across replay.
     */
    public ApprovalRequest approvalRequest(
            RunId runId,
            TurnId turnId,
            ToolCall call,
            Instant expiresAt) {
        return approvalRequest(agent, runId, turnId, call, expiresAt);
    }

    static ApprovalRequest approvalRequest(
            Agent agent,
            RunId runId,
            TurnId turnId,
            ToolCall call,
            Instant expiresAt) {
        Objects.requireNonNull(agent, "agent");
        RunId logicalRunId = Objects.requireNonNull(runId, "runId");
        var logicalTurnId = Objects.requireNonNull(turnId, "turnId");
        var proposedCall = Objects.requireNonNull(call, "call");
        Tool tool = agent.findTool(proposedCall.toolName())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Approval Tool is not declared by this Agent artifact"));
        String policy = tool.spec().effect().approvalPolicy()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Tool does not require approval: "
                                + proposedCall.toolName()));
        StringBuilder identity = new StringBuilder(
                "compileflow-agent-durable/approval-id/v1\n");
        DurableAgentContracts.append(
                identity, "runId", logicalRunId.value());
        DurableAgentContracts.append(
                identity, "turnId", logicalTurnId.value());
        DurableAgentContracts.append(
                identity, "callId", proposedCall.id().value());
        DurableAgentContracts.append(
                identity, "toolName", proposedCall.toolName());
        DurableAgentContracts.append(
                identity, "argumentsJson", proposedCall.argumentsJson());
        DurableAgentContracts.append(identity, "policy", policy);
        return new ApprovalRequest(
                "approval_" + digest(identity.toString()),
                logicalRunId,
                logicalTurnId,
                proposedCall,
                tool.spec(),
                policy,
                Objects.requireNonNull(expiresAt, "expiresAt"));
    }

    /**
     * Creates the exact Wait Trigger payload. Retain and retry this immutable
     * value with the same Durable idempotency key after an ambiguous response.
     */
    public static Map<String, Object> approvalPayload(
            ApprovalRequest request,
            ApprovalDecision decision,
            Instant resumedAt) {
        Instant observed = Objects.requireNonNull(resumedAt, "resumedAt");
        Map<String, Object> approval = DurableToolApproval.payload(
                request, decision);
        DurableToolApproval.verify(approval, request, observed);
        return Map.of(
                "approval", approval,
                "resumedAt", observed.toString());
    }

    private MessageId systemMessageId() {
        return MessageId.of("system_" + digest(
                agent.id().value() + '\n'
                        + agent.version() + '\n'
                        + agent.instructions()));
    }

    private String source() {
        StringBuilder xml = new StringBuilder(32_768);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<bpm code=\"").append(attribute(process.code()))
                .append("\" name=\"Durable Agent ")
                .append(attribute(agent.id().value())).append("\">\n");
        variable(xml, "agentState", "java.util.Map", "param", null);
        variable(xml, "agentRunId", "java.lang.String", "param", null);
        variable(xml, "deadline", "java.lang.String", "param", null);
        variable(xml, "requestContext", "java.util.Map", "param", null);
        variable(xml, "turnId", "java.lang.String", "inner", null);
        variable(xml, "messages", "java.util.List", "inner", null);
        variable(xml, "modelResult", "java.util.Map", "inner", null);
        variable(xml, "providerFailure", "java.util.Map", "inner", null);
        variable(xml, "toolCalls", "java.util.List", "inner", null);
        variable(xml, "toolCallFailures", "java.util.Map", "inner", null);
        variable(xml, "currentToolCall", "java.util.Map", "inner", null);
        variable(xml, "toolResult", "java.util.Map", "inner", null);
        variable(xml, "toolFailure", "java.util.Map", "inner", null);
        variable(xml, "stagedToolResults", "java.util.List", "inner", null);
        variable(xml, "toolRoute", "java.lang.Integer", "inner", null);
        variable(xml, "rejectToolCalls", "java.lang.Boolean", "inner", "false");
        variable(xml, "approvalPayload", "java.util.Map", "inner", null);
        variable(xml, "approvalResumedAt", "java.lang.String", "inner", null);
        variable(xml, "approvalGranted", "java.lang.Boolean", "inner", "false");
        variable(xml, "stopTermination", "java.lang.String", "inner", null);
        variable(xml, "stopCallId", "java.lang.String", "inner", null);
        variable(xml, "stopReasonCode", "java.lang.String", "inner", null);
        variable(xml, "stopReason", "java.lang.String", "inner", null);
        variable(xml, "done", "java.lang.Boolean", "inner", "false");
        variable(xml, "result", "java.util.Map", "return", null);

        xml.append("  <start id=\"start\" g=\"0,0,32,32\">\n")
                .append("    <transition to=\"agentLoop\"/>\n")
                .append("  </start>\n")
                .append("  <loopProcess id=\"agentLoop\" name=\"Agent Loop\"")
                .append(" loopType=\"while\" whileExpression=\"!done\"")
                .append(" maxIterations=\"")
                .append(agent.budget().maxProviderTurns() + 1)
                .append("\" indexVarName=\"turnIndex\"")
                .append(" startNodeId=\"prepareProvider\"")
                .append(" endNodeId=\"completeToolBatch\" g=\"80,0,120,48\">\n")
                .append("    <transition to=\"end\"/>\n");
        action(xml, "prepareProvider", DurableAgentExecutionContext.PREPARE_PROVIDER,
                "providerRoute");
        xml.append("    <decision id=\"providerRoute\" g=\"260,20,100,40\">\n")
                .append("      <transition to=\"finishAgent\" expression=\"done\"/>\n")
                .append("      <transition to=\"providerTurn\"/>\n")
                .append("    </decision>\n");
        effect(xml, "providerTurn", provider.definition().ref(),
                List.of(
                        mapping("runId", "java.lang.String", "agentRunId", "param"),
                        mapping("turnId", "java.lang.String", "turnId", "param"),
                        mapping("deadline", "java.lang.String", "deadline", "param"),
                        mapping("messages", "java.util.List", "messages", "param"),
                        mapping("modelResult", "java.util.Map", "modelResult", "return"),
                        mapping("agentFailure", "java.util.Map", "providerFailure", "return")),
                "reduceProvider");
        action(xml, "reduceProvider", DurableAgentExecutionContext.REDUCE_PROVIDER,
                "modelRoute");
        xml.append("    <decision id=\"modelRoute\" g=\"440,20,100,40\">\n")
                .append("      <transition to=\"finishAgent\" expression=\"done\"/>\n")
                .append("      <transition to=\"toolLoop\"/>\n")
                .append("    </decision>\n")
                .append("    <break id=\"finishAgent\" g=\"560,0,80,40\"/>\n")
                .append("    <loopProcess id=\"toolLoop\" name=\"Tool Calls\"")
                .append(" loopType=\"forEach\" collectionVarName=\"toolCalls\"")
                .append(" variableName=\"proposedToolCall\"")
                .append(" variableClass=\"java.util.Map\"")
                .append(" indexVarName=\"toolIndex\"")
                .append(" startNodeId=\"selectTool\"")
                .append(" endNodeId=\"stageToolResult\" g=\"560,80,120,48\">\n")
                .append("      <transition to=\"completeToolBatch\"/>\n");
        action(xml, "selectTool", DurableAgentExecutionContext.SELECT_TOOL,
                "toolRoute");
        xml.append("      <decision id=\"toolRoute\" g=\"800,80,100,40\">\n");
        for (int index = 0; index < toolBindings.size(); index++) {
            DurableToolEffectBinding binding = toolBindings.get(index);
            String route = toolRoutes.get(binding.tool().spec().name());
            boolean approval = binding.tool().spec().effect()
                    .approvalPolicy().isPresent();
            xml.append("        <transition to=\"")
                    .append(approval ? "approveTool" : "executeTool")
                    .append(route)
                    .append("\" expression=\"toolRoute == ")
                    .append(approval ? -(index + 1) : index + 1)
                    .append("\"/>\n");
        }
        xml.append("        <transition to=\"stageToolResult\"/>\n")
                .append("      </decision>\n");
        for (DurableToolEffectBinding binding : toolBindings) {
            appendToolBranch(xml, binding);
        }
        action(xml, "stageToolResult",
                DurableAgentExecutionContext.STAGE_TOOL_RESULT, null);
        xml.append("    </loopProcess>\n");
        action(xml, "completeToolBatch",
                DurableAgentExecutionContext.COMPLETE_TOOL_BATCH, null);
        xml.append("  </loopProcess>\n")
                .append("  <end id=\"end\" g=\"1200,0,32,32\"/>\n")
                .append("</bpm>\n");
        byte[] bytes = xml.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 4 * 1024 * 1024) {
            throw new IllegalArgumentException(
                    "Generated Durable Agent definition exceeds 4 MiB");
        }
        return xml.toString();
    }

    private void appendToolBranch(
            StringBuilder xml, DurableToolEffectBinding binding) {
        String route = toolRoutes.get(binding.tool().spec().name());
        if (binding.tool().spec().effect().approvalPolicy().isPresent()) {
            xml.append("      <waitEventTask id=\"approveTool")
                    .append(route)
                    .append("\" event=\"")
                    .append(DurableAgentExecutionContext.APPROVAL_EVENT)
                    .append("\" g=\"920,160,120,48\">\n")
                    .append("        <transition to=\"verifyApproval")
                    .append(route).append("\"/>\n")
                    .append("      </waitEventTask>\n");
            action(xml, "verifyApproval" + route,
                    DurableAgentExecutionContext.VERIFY_APPROVAL,
                    "approvalRoute" + route);
            xml.append("      <decision id=\"approvalRoute")
                    .append(route).append("\" g=\"1040,160,100,40\">\n")
                    .append("        <transition to=\"executeTool")
                    .append(route)
                    .append("\" expression=\"approvalGranted\"/>\n")
                    .append("        <transition to=\"stageToolResult\"/>\n")
                    .append("      </decision>\n");
        }
        effect(xml, "executeTool" + route, binding.definition().ref(),
                List.of(
                        mapping("toolCall", "java.util.Map",
                                "currentToolCall", "param"),
                        mapping("toolResult", "java.util.Map",
                                "toolResult", "return"),
                        mapping("agentFailure", "java.util.Map",
                                "toolFailure", "return")),
                "stageToolResult");
    }

    private void action(
            StringBuilder xml,
            String id,
            String method,
            String transition) {
        xml.append("      <autoTask id=\"").append(id)
                .append("\" g=\"680,80,100,40\">\n")
                .append("        <action type=\"spring-bean\">\n")
                .append("          <actionHandle bean=\"")
                .append(attribute(actionBean))
                .append("\" clazz=\"").append(attribute(ACTION_CLASS))
                .append("\" method=\"").append(attribute(method))
                .append("\" effect=\"pure\"/>\n")
                .append("        </action>\n");
        if (transition != null) {
            xml.append("        <transition to=\"")
                    .append(transition).append("\"/>\n");
        }
        xml.append("      </autoTask>\n");
    }

    private static void effect(
            StringBuilder xml,
            String id,
            ProcessEffectRef ref,
            List<String> mappings,
            String transition) {
        xml.append("      <effectTask id=\"").append(id)
                .append("\" effect=\"").append(attribute(ref.name()))
                .append("\" effectVersion=\"")
                .append(attribute(ref.version()))
                .append("\" g=\"920,80,120,48\">\n");
        mappings.forEach(xml::append);
        if (transition != null) {
            xml.append("        <transition to=\"")
                    .append(transition).append("\"/>\n");
        }
        xml.append("      </effectTask>\n");
    }

    private static String mapping(
            String name,
            String type,
            String context,
            String direction) {
        return "        <var name=\"" + name
                + "\" dataType=\"" + type
                + "\" contextVarName=\"" + context
                + "\" inOutType=\"" + direction + "\"/>\n";
    }

    private static void variable(
            StringBuilder xml,
            String name,
            String type,
            String direction,
            String defaultValue) {
        xml.append("  <var name=\"").append(name)
                .append("\" dataType=\"").append(type)
                .append("\" inOutType=\"").append(direction).append('"');
        if (defaultValue != null) {
            xml.append(" defaultValue=\"").append(defaultValue).append('"');
        }
        xml.append("/>\n");
    }

    private static List<DurableToolEffectBinding> validateToolBindings(
            Agent agent, List<DurableToolEffectBinding> bindings) {
        Map<String, DurableToolEffectBinding> indexed = new LinkedHashMap<>();
        for (DurableToolEffectBinding binding : List.copyOf(bindings)) {
            String name = binding.tool().spec().name();
            if (indexed.putIfAbsent(name, binding) != null) {
                throw new IllegalArgumentException(
                        "Duplicate Durable Tool binding: " + name);
            }
        }
        List<DurableToolEffectBinding> ordered = new ArrayList<>();
        for (Tool tool : agent.tools()) {
            DurableToolEffectBinding binding = indexed.remove(
                    tool.spec().name());
            if (binding == null) {
                throw new IllegalArgumentException(
                        "Missing Durable binding for Tool: "
                                + tool.spec().name());
            }
            if (!tool.spec().equals(binding.tool().spec())) {
                throw new IllegalArgumentException(
                        "Durable binding contract differs for Tool: "
                                + tool.spec().name());
            }
            ordered.add(binding);
        }
        if (!indexed.isEmpty()) {
            throw new IllegalArgumentException(
                    "Durable bindings contain undeclared Tools: "
                            + indexed.keySet());
        }
        return List.copyOf(ordered);
    }

    private static List<ProcessEffectBinding> effectBindings(
            DurableProviderEffectBinding provider,
            List<DurableToolEffectBinding> tools) {
        Set<ProcessEffectRef> refs = new java.util.HashSet<>();
        if (!refs.add(provider.definition().ref())) {
            throw new IllegalArgumentException("Duplicate Provider Effect ref");
        }
        List<ProcessEffectBinding> result = new ArrayList<>(tools.size() + 1);
        result.add(provider);
        for (DurableToolEffectBinding tool : tools) {
            if (!refs.add(tool.definition().ref())) {
                throw new IllegalArgumentException(
                        "Durable Effect ref is reused: "
                                + tool.definition().ref());
            }
            result.add(tool);
        }
        return List.copyOf(result);
    }

    private static Map<String, String> routes(List<Tool> tools) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int index = 0; index < tools.size(); index++) {
            result.put(tools.get(index).spec().name(), "T" + index);
        }
        return Map.copyOf(result);
    }

    private static String contractDigest(
            ProcessRef.Version process,
            Agent agent,
            DurableProviderEffectBinding provider,
            List<DurableToolEffectBinding> tools,
            Set<String> grants) {
        StringBuilder canonical = new StringBuilder(
                "compileflow-agent-durable/artifact/v1\n");
        DurableAgentContracts.append(canonical, "process.namespace",
                process.namespace());
        DurableAgentContracts.append(canonical, "process.code", process.code());
        DurableAgentContracts.append(canonical, "process.version",
                process.version());
        DurableAgentContracts.append(canonical, "agent.id", agent.id().value());
        DurableAgentContracts.append(canonical, "agent.version", agent.version());
        DurableAgentContracts.append(canonical, "provider.ref.name",
                provider.definition().ref().name());
        DurableAgentContracts.append(canonical, "provider.ref.version",
                provider.definition().ref().version());
        DurableAgentContracts.append(canonical, "provider.contract",
                provider.definition().contractDigest());
        for (DurableToolEffectBinding tool : tools) {
            DurableAgentContracts.append(canonical, "tool.name",
                    tool.tool().spec().name());
            DurableAgentContracts.append(canonical, "tool.ref.name",
                    tool.definition().ref().name());
            DurableAgentContracts.append(canonical, "tool.ref.version",
                    tool.definition().ref().version());
            DurableAgentContracts.append(canonical, "tool.contract",
                    tool.definition().contractDigest());
        }
        grants.stream().sorted().forEach(grant ->
                DurableAgentContracts.append(
                        canonical, "capability.grant", grant));
        return digest(canonical.toString());
    }

    private static String attribute(String value) {
        return value.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("'", "&apos;");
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
