package com.alibaba.compileflow.agent.compileflow;

import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import com.alibaba.compileflow.agent.api.tool.ToolExecutionException;
import com.alibaba.compileflow.agent.api.tool.ToolFailureKind;
import com.alibaba.compileflow.agent.api.tool.ToolExecutionContext;
import com.alibaba.compileflow.agent.api.tool.ToolInvocation;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessEngine;
import com.alibaba.compileflow.engine.ProcessExecution;
import com.alibaba.compileflow.engine.ProcessExecutionOptions;
import com.alibaba.compileflow.engine.ProcessRef;
import com.alibaba.compileflow.engine.ProcessResult;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Creates Agent tools backed by a host-owned CompileFlow engine. Process
 * effects cannot be inferred, so every binding requires an explicit
 * {@link EffectDescriptor}.
 */
public final class CompileFlowTools {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> VARIABLES =
            new TypeReference<>() {
            };

    private CompileFlowTools() {
    }

    /**
     * Binds an existing process reference using a deterministic invocation ID
     * derived from the Agent run and tool-call identities.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effect explicit process side-effect semantics
     * @param engine host-owned process engine
     * @param process process selected by code, version, or alias
     * @param executor host-owned bounded executor for blocking process calls
     * @return executable Agent tool
     */
    public static Tool process(
            String name,
            String description,
            String inputJsonSchema,
            EffectDescriptor effect,
            ProcessEngine engine,
            ProcessRef process,
            ExecutorService executor) {
        return process(
                name,
                description,
                inputJsonSchema,
                effect,
                engine,
                process,
                executor,
                CompileFlowTools::defaultOptions);
    }

    /**
     * Binds an existing process reference with request-scoped execution
     * options supplied by the host.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effect explicit process side-effect semantics
     * @param engine host-owned process engine
     * @param process process selected by code, version, or alias
     * @param executor host-owned bounded executor for blocking process calls
     * @param options execution options for each tool invocation
     * @return executable Agent tool
     */
    public static Tool process(
            String name,
            String description,
            String inputJsonSchema,
            EffectDescriptor effect,
            ProcessEngine engine,
            ProcessRef process,
            ExecutorService executor,
            Function<ToolInvocation, ProcessExecutionOptions> options) {
        Objects.requireNonNull(process, "process");
        Objects.requireNonNull(engine, "engine");
        return build(
                name,
                description,
                inputJsonSchema,
                effect,
                (variables, executionOptions) -> engine.execute(
                        process, variables, executionOptions),
                executor,
                options);
    }

    /**
     * Binds an inline, file, or classpath process definition using a
     * deterministic invocation ID derived from the Agent invocation.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effect explicit process side-effect semantics
     * @param engine host-owned process engine
     * @param process process definition to execute
     * @param executor host-owned bounded executor for blocking process calls
     * @return executable Agent tool
     */
    public static Tool process(
            String name,
            String description,
            String inputJsonSchema,
            EffectDescriptor effect,
            ProcessEngine engine,
            ProcessDefinition process,
            ExecutorService executor) {
        return process(
                name,
                description,
                inputJsonSchema,
                effect,
                engine,
                process,
                executor,
                CompileFlowTools::defaultOptions);
    }

    /**
     * Binds an inline, file, or classpath process definition with
     * request-scoped execution options supplied by the host.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effect explicit process side-effect semantics
     * @param engine host-owned process engine
     * @param process process definition to execute
     * @param executor host-owned bounded executor for blocking process calls
     * @param options execution options for each tool invocation
     * @return executable Agent tool
     */
    public static Tool process(
            String name,
            String description,
            String inputJsonSchema,
            EffectDescriptor effect,
            ProcessEngine engine,
            ProcessDefinition process,
            ExecutorService executor,
            Function<ToolInvocation, ProcessExecutionOptions> options) {
        Objects.requireNonNull(process, "process");
        Objects.requireNonNull(engine, "engine");
        return build(
                name,
                description,
                inputJsonSchema,
                effect,
                (variables, executionOptions) -> engine.execute(
                        process, variables, executionOptions),
                executor,
                options);
    }

    private static Tool build(
            String name,
            String description,
            String inputJsonSchema,
            EffectDescriptor effect,
            BiFunction<Map<String, Object>, ProcessExecutionOptions,
                    ProcessResult<Map<String, Object>>> execution,
            ExecutorService executor,
            Function<ToolInvocation, ProcessExecutionOptions> options) {
        Objects.requireNonNull(executor, "executor");
        Objects.requireNonNull(options, "options");
        return Tool.builder(name)
                .description(description)
                .inputSchema(inputJsonSchema)
                .effect(Objects.requireNonNull(effect, "effect"))
                .handler((invocation, context) -> {
                    Map<String, Object> variables;
                    try {
                        context.cancellationToken()
                                .throwIfCancellationRequested();
                        variables = readVariables(
                                invocation.argumentsJson());
                    } catch (RuntimeException failure) {
                        return CompletableFuture.failedFuture(failure);
                    }
                    ProcessExecutionOptions executionOptions;
                    try {
                        executionOptions = Objects.requireNonNull(
                                options.apply(invocation),
                                "CompileFlow execution options");
                    } catch (RuntimeException invalidOptions) {
                        return CompletableFuture.failedFuture(
                                new ToolExecutionException(
                                        ToolFailureKind.TERMINAL,
                                        "COMPILEFLOW_INVALID_OPTIONS",
                                        "CompileFlow execution options are invalid",
                                        invalidOptions));
                    }
                    try {
                        context.cancellationToken()
                                .throwIfCancellationRequested();
                        return submit(
                                executor,
                                execution,
                                variables,
                                executionOptions,
                                context);
                    } catch (RuntimeException failure) {
                        return CompletableFuture.failedFuture(failure);
                    }
                })
                .build();
    }

    private static CompletableFuture<ToolResult> submit(
            ExecutorService executor,
            BiFunction<Map<String, Object>, ProcessExecutionOptions,
                    ProcessResult<Map<String, Object>>> execution,
            Map<String, Object> variables,
            ProcessExecutionOptions options,
            ToolExecutionContext context) {
        CompletableFuture<ToolResult> result = new CompletableFuture<>();
        Future<?> task;
        try {
            task = executor.submit(() -> {
                try {
                    context.cancellationToken()
                            .throwIfCancellationRequested();
                    ProcessResult<Map<String, Object>> processResult =
                            Objects.requireNonNull(
                                    execution.apply(variables, options),
                                    "CompileFlow returned no result");
                    result.complete(toToolResult(processResult));
                } catch (RuntimeException | Error failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException rejected) {
            return CompletableFuture.failedFuture(new ToolExecutionException(
                    ToolFailureKind.TERMINAL,
                    "COMPILEFLOW_EXECUTOR_REJECTED",
                    "CompileFlow process executor rejected the invocation",
                    rejected));
        }
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled()) {
                task.cancel(true);
            }
        });
        return result;
    }

    private static Map<String, Object> readVariables(String json) {
        try {
            Map<String, Object> values = JSON.readValue(json, VARIABLES);
            if (values == null) {
                throw new IllegalArgumentException(
                        "CompileFlow variables must be a JSON object");
            }
            return new LinkedHashMap<>(values);
        } catch (RuntimeException failure) {
            throw new ToolExecutionException(
                    ToolFailureKind.TERMINAL,
                    "COMPILEFLOW_INVALID_VARIABLES",
                    "CompileFlow tool arguments must be a JSON object",
                    failure);
        }
    }

    private static ToolResult toToolResult(
            ProcessResult<Map<String, Object>> result) {
        ProcessExecution execution = result.getExecution();
        Map<String, String> metadata = executionMetadata(execution);
        if (result.isFailure()) {
            return new ToolResult(
                    ToolResult.Status.TERMINAL_FAILURE,
                    result.getError().getMessage(),
                    result.getError().getCode(),
                    metadata);
        }
        try {
            return new ToolResult(
                    ToolResult.Status.SUCCESS,
                    JSON.writeValueAsString(result.getData()),
                    "",
                    metadata);
        } catch (RuntimeException failure) {
            throw new IllegalStateException(
                    "CompileFlow result could not be encoded as JSON", failure);
        }
    }

    private static Map<String, String> executionMetadata(
            ProcessExecution execution) {
        LinkedHashMap<String, String> metadata = new LinkedHashMap<>();
        metadata.put("compileflow.trace-id", execution.getTraceId());
        metadata.put("compileflow.invocation-id", execution.getInvocationId());
        metadata.put("compileflow.process-code", execution.getProcessCode());
        metadata.put("compileflow.model-type", execution.getModelType().name());
        if (execution.getSourceDigest() != null) {
            metadata.put("compileflow.source-digest", execution.getSourceDigest());
        }
        if (execution.getEffectiveVersion() != null) {
            metadata.put("compileflow.version", execution.getEffectiveVersion());
        }
        if (execution.getEffectiveAlias() != null) {
            metadata.put("compileflow.alias", execution.getEffectiveAlias());
        }
        return Map.copyOf(metadata);
    }

    private static ProcessExecutionOptions defaultOptions(
            ToolInvocation invocation) {
        return ProcessExecutionOptions.builder()
                .invocationId("agent-" + sha256(
                        invocation.runId().value()
                                + '\u0000'
                                + invocation.callId().value()))
                .build();
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }
}
