package io.github.ohyusu.longo.process;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionException;
import io.github.ohyusu.longo.api.tool.ToolFailureKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import com.alibaba.compileflow.engine.ErrorCode;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessEngine;
import com.alibaba.compileflow.engine.ProcessExecution;
import com.alibaba.compileflow.engine.ProcessExecutionOptions;
import com.alibaba.compileflow.engine.ProcessRef;
import com.alibaba.compileflow.engine.ProcessResult;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Creates Agent tools backed by a host-owned CompileFlow engine. Process
 * effects cannot be inferred, so every binding requires an explicit minimal
 * mutation classification and timeout. The tool's success boundary is normal
 * process completion, not merely the end of a ProcessEngine invocation at a
 * trigger entry. This adapter does not own a continuation or business state.
 */
public final class ProcessTools {
    // Preserve the model's decimal value at the process boundary, including nested variables.
    private static final ObjectMapper JSON = JsonMapper.builder()
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .build();
    private static final TypeReference<Map<String, Object>> VARIABLES = new TypeReference<>() {
    };

    private ProcessTools() {
    }

    /**
     * Binds an existing process reference using a deterministic invocation ID
     * derived from the Agent run and tool-call identities.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effectKind explicit business-mutation classification
     * @param timeout maximum execution duration
     * @param engine host-owned process engine
     * @param process process selected by code, version, or alias
     * @param executor host-owned bounded executor for blocking process calls
     * @return executable Agent tool
     */
    public static Tool process(String name, String description, String inputJsonSchema, EffectKind effectKind,
            Duration timeout, ProcessEngine engine, ProcessRef process, ExecutorService executor) {
        return process(name, description, inputJsonSchema, effectKind, timeout, engine, process, executor,
                ProcessTools::defaultOptions);
    }

    /**
     * Binds an existing process reference with request-scoped execution
     * options supplied by the host.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effectKind explicit business-mutation classification
     * @param timeout maximum execution duration
     * @param engine host-owned process engine
     * @param process process selected by code, version, or alias
     * @param executor host-owned bounded executor for blocking process calls
     * @param options execution options for each tool invocation
     * @return executable Agent tool
     */
    public static Tool process(String name, String description, String inputJsonSchema, EffectKind effectKind,
            Duration timeout, ProcessEngine engine, ProcessRef process, ExecutorService executor,
            Function<ToolInvocation, ProcessExecutionOptions> options) {
        Objects.requireNonNull(process, "process");
        Objects.requireNonNull(engine, "engine");
        return build(name, description, inputJsonSchema, effectKind, timeout,
                (variables, executionOptions) -> engine.execute(process, variables, executionOptions), executor, options);
    }

    /**
     * Binds an inline, file, or classpath process definition using a
     * deterministic invocation ID derived from the Agent invocation.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effectKind explicit business-mutation classification
     * @param timeout maximum execution duration
     * @param engine host-owned process engine
     * @param process process definition to execute
     * @param executor host-owned bounded executor for blocking process calls
     * @return executable Agent tool
     */
    public static Tool process(String name, String description, String inputJsonSchema, EffectKind effectKind,
            Duration timeout, ProcessEngine engine, ProcessDefinition process, ExecutorService executor) {
        return process(name, description, inputJsonSchema, effectKind, timeout, engine, process, executor,
                ProcessTools::defaultOptions);
    }

    /**
     * Binds an inline, file, or classpath process definition with
     * request-scoped execution options supplied by the host.
     *
     * @param name model-visible tool name
     * @param description model-visible description
     * @param inputJsonSchema JSON-object input contract
     * @param effectKind explicit business-mutation classification
     * @param timeout maximum execution duration
     * @param engine host-owned process engine
     * @param process process definition to execute
     * @param executor host-owned bounded executor for blocking process calls
     * @param options execution options for each tool invocation
     * @return executable Agent tool
     */
    public static Tool process(String name, String description, String inputJsonSchema, EffectKind effectKind,
            Duration timeout, ProcessEngine engine, ProcessDefinition process, ExecutorService executor,
            Function<ToolInvocation, ProcessExecutionOptions> options) {
        Objects.requireNonNull(process, "process");
        Objects.requireNonNull(engine, "engine");
        return build(name, description, inputJsonSchema, effectKind, timeout,
                (variables, executionOptions) -> engine.execute(process, variables, executionOptions), executor, options);
    }

    private static Tool build(String name, String description, String inputJsonSchema, EffectKind effectKind,
            Duration timeout,
            BiFunction<Map<String, Object>, ProcessExecutionOptions, ProcessResult<Map<String, Object>>> execution,
            ExecutorService executor, Function<ToolInvocation, ProcessExecutionOptions> options) {
        Objects.requireNonNull(executor, "executor");
        Objects.requireNonNull(options, "options");
        return Tool
            .builder(name)
            .description(description)
            .inputSchema(inputJsonSchema)
            .effect(Objects.requireNonNull(effectKind, "effectKind"))
            .timeout(Objects.requireNonNull(timeout, "timeout"))
            .handler((invocation, context) -> {
                Map<String, Object> variables;
                try {
                    context.cancellationToken().throwIfCancellationRequested();
                    variables = readVariables(invocation.input().raw());
                } catch (RuntimeException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
                ProcessExecutionOptions executionOptions;
                try {
                    executionOptions = Objects.requireNonNull(options.apply(invocation), "CompileFlow execution options");
                } catch (RuntimeException invalidOptions) {
                    return CompletableFuture.failedFuture(
                            new ToolExecutionException(ToolFailureKind.KNOWN_FAILURE, "COMPILEFLOW_INVALID_OPTIONS",
                                    "CompileFlow execution options are invalid", invalidOptions));
                }
                try {
                    context.cancellationToken().throwIfCancellationRequested();
                    return submit(executor, execution, variables, executionOptions, context, effectKind);
                } catch (RuntimeException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            })
            .build();
    }

    private static CompletableFuture<ToolResult> submit(ExecutorService executor,
            BiFunction<Map<String, Object>, ProcessExecutionOptions, ProcessResult<Map<String, Object>>> execution,
            Map<String, Object> variables, ProcessExecutionOptions options, ToolExecutionContext context,
            EffectKind effectKind) {
        ProcessFuture result = new ProcessFuture();
        Future<?> task;
        try {
            task = executor.submit(() -> {
                try {
                    context.cancellationToken().throwIfCancellationRequested();
                    ProcessResult<Map<String, Object>> processResult =
                            Objects.requireNonNull(execution.apply(variables, options), "CompileFlow returned no result");
                    result.complete(toToolResult(processResult, effectKind));
                } catch (RuntimeException | Error failure) {
                    result.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException rejected) {
            return CompletableFuture.failedFuture(
                    new ToolExecutionException(ToolFailureKind.KNOWN_FAILURE, "COMPILEFLOW_EXECUTOR_REJECTED",
                            "CompileFlow process executor rejected the invocation", rejected));
        }
        result.attach(task);
        return result;
    }

    private static final class ProcessFuture extends CompletableFuture<ToolResult> {
        private final CompletableFuture<ToolResult> terminal = new CompletableFuture<>();
        private final AtomicReference<Future<?>> task = new AtomicReference<>();

        @Override
        public boolean complete(ToolResult value) {
            if (!terminal.complete(value)) return false;
            task.set(null);
            return super.complete(value);
        }

        @Override
        public boolean completeExceptionally(Throwable failure) {
            if (!terminal.completeExceptionally(failure)) return false;
            task.set(null);
            return super.completeExceptionally(failure);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            if (!terminal.completeExceptionally(new CancellationException())) return isCancelled();
            try {
                Future<?> owned = task.getAndSet(null);
                // Preserve the Tool's existing cooperative interruption of its owned task.
                if (owned != null) owned.cancel(true);
            } finally {
                // Consumer callbacks cannot delay propagation to the executor task.
                super.cancel(mayInterruptIfRunning);
            }
            return true;
        }

        private void attach(Future<?> admitted) {
            task.set(admitted);
            if (terminal.isDone()) {
                Future<?> owned = task.getAndSet(null);
                if (owned != null && terminal.isCancelled()) owned.cancel(true);
            }
        }
    }

    private static Map<String, Object> readVariables(String json) {
        try {
            Map<String, Object> values = JSON.readValue(json, VARIABLES);
            if (values == null) {
                throw new IllegalArgumentException("CompileFlow variables must be a JSON object");
            }
            return new LinkedHashMap<>(values);
        } catch (RuntimeException failure) {
            throw new ToolExecutionException(ToolFailureKind.KNOWN_FAILURE, "COMPILEFLOW_INVALID_VARIABLES",
                    "CompileFlow tool arguments must be a JSON object", failure);
        }
    }

    private static ToolResult toToolResult(ProcessResult<Map<String, Object>> result, EffectKind effectKind) {
        ProcessExecution execution = result.getExecution();
        Map<String, String> metadata = executionMetadata(execution);
        if (result.isFailure()) {
            // CF_EXEC_007 does not confirm that an interrupted action has stopped.
            ToolResult.Outcome outcome = effectKind == EffectKind.WRITE
                    && ErrorCode.CF_EXEC_007.getCode().equals(result.getError().getCode())
                    ? ToolResult.Outcome.UNKNOWN
                    : ToolResult.Outcome.KNOWN_FAILURE;
            return new ToolResult(outcome, ToolResult.Disposition.STOP, result.getError().getMessage(),
                    result.getError().getCode(), metadata);
        }
        if (execution.getReachedTrigger().isPresent()) {
            return new ToolResult(ToolResult.Outcome.KNOWN_FAILURE, ToolResult.Disposition.STOP,
                    "Process stopped at a trigger entry before completing the tool. Earlier actions may have executed; "
                            + "the host owns any further invocation.",
                    "COMPILEFLOW_PROCESS_INCOMPLETE", metadata);
        }
        try {
            return new ToolResult(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE,
                    JSON.writeValueAsString(result.getOutput()), "", metadata);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("CompileFlow result could not be encoded as JSON", failure);
        }
    }

    private static Map<String, String> executionMetadata(ProcessExecution execution) {
        LinkedHashMap<String, String> metadata = new LinkedHashMap<>();
        metadata.put("compileflow.trace-id", execution.getTraceId());
        metadata.put("compileflow.invocation-id", execution.getInvocationId());
        metadata.put("compileflow.namespace", execution.getNamespace());
        metadata.put("compileflow.process-code", execution.getProcessCode());
        ProcessRef.Version processVersion = execution.getProcessVersion();
        if (processVersion != null) {
            metadata.put("compileflow.version", processVersion.version());
        }
        execution.getReachedTrigger().ifPresent(trigger -> {
            metadata.put("compileflow.reached-trigger-node-id", trigger.nodeId());
            if (trigger.event() != null) {
                metadata.put("compileflow.reached-trigger-event", trigger.event());
            }
        });
        return Map.copyOf(metadata);
    }

    private static ProcessExecutionOptions defaultOptions(ToolInvocation invocation) {
        return ProcessExecutionOptions
            .builder()
            .invocationId("agent-" + invocationDigest(invocation))
            .build();
    }

    private static String invocationDigest(ToolInvocation invocation) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ExactTextDigests.updateFramed(digest, invocation.runId().value());
            ExactTextDigests.updateFramed(digest, invocation.callId().value());
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }
}
