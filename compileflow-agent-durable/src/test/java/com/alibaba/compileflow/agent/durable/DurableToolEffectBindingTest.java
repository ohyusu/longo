package com.alibaba.compileflow.agent.durable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.durable.api.application.ApplicationIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectAttemptSemantics;
import com.alibaba.compileflow.durable.api.effect.EffectExecutionKind;
import com.alibaba.compileflow.durable.api.effect.EffectIdempotencyMode;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryContext;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryResult;
import com.alibaba.compileflow.durable.api.effect.EffectRetryDefinition;
import com.alibaba.compileflow.durable.api.effect.KnownEffectFailureException;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectContext;
import com.alibaba.compileflow.durable.api.effect.UnknownOutcomeStrategy;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import com.alibaba.compileflow.durable.api.model.ProcessRunId;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DurableToolEffectBindingTest {

    private static final ApplicationIdentity APPLICATION =
            new ApplicationIdentity("build-1", "a".repeat(64));
    private static final Instant RUN_DEADLINE =
            Instant.parse("2100-01-01T00:00:00Z");

    @Test
    void retryableWriteUsesTheSameExplicitProviderKey() throws Exception {
        AtomicReference<String> observedKey = new AtomicReference<>();
        DurableToolEffectBinding binding =
                new DurableToolEffectBinding(
                        new ProcessEffectRef("agent.order.create", "1"),
                        keyedTool(),
                        new EffectRetryDefinition(
                                3, 0, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                        (invocation, context) -> {
                            observedKey.set(context.idempotencyKey());
                            return ToolResult.successJson("{\"orderId\":\"order-7\"}");
                        });

        Map<String, Object> output = binding.execute(input(), execution("1", "provider-key-7"));

        assertThat(observedKey).hasValue("provider-key-7");
        assertThat(DurableToolEffectBinding.result(output))
                .isEqualTo(ToolResult.successJson("{\"orderId\":\"order-7\"}"));
        assertThat(binding.definition().attemptSemantics())
                .isEqualTo(EffectAttemptSemantics.AT_LEAST_ONCE);
        assertThat(binding.definition().idempotency())
                .isEqualTo(EffectIdempotencyMode.KEYED);
        assertThat(binding.definition().unknownOutcome())
                .isEqualTo(UnknownOutcomeStrategy.RETRY_SAME_KEY);
        assertThat(binding.supportsRecovery()).isFalse();
    }

    @Test
    void reconciliationFindsACommittedLostResponseWithoutASecondWrite() throws Exception {
        OrderLedger ledger = new OrderLedger();
        DurableToolEffectBinding binding =
                new DurableToolEffectBinding(
                        new ProcessEffectRef("agent.order.create", "2"),
                        reconcilableTool(),
                        new EffectRetryDefinition(
                                2, 3, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                        (invocation, context) -> {
                            ToolResult committed = ledger.create(context.idempotencyKey());
                            throw new IOException("response lost after provider commit: "
                                    + committed.status());
                        },
                        context -> ledger.find(context.idempotencyKey()));

        assertThatThrownBy(() -> binding.execute(input(), execution("2", "provider-key-7")))
                .isInstanceOf(IOException.class);

        EffectRecoveryResult recovered = binding.recover(recovery("2", "provider-key-7"));

        assertThat(recovered).isInstanceOf(EffectRecoveryResult.Succeeded.class);
        EffectRecoveryResult.Succeeded succeeded =
                (EffectRecoveryResult.Succeeded) recovered;
        assertThat(DurableToolEffectBinding.result(succeeded.output()).status())
                .isEqualTo(ToolResult.Status.SUCCESS);
        assertThat(ledger.committedWrites()).isEqualTo(1);
        assertThat(binding.definition().unknownOutcome())
                .isEqualTo(UnknownOutcomeStrategy.RECONCILE);
        assertThat(binding.supportsRecovery()).isTrue();
    }

    @Test
    void recoveryNeverGuessesAnUnknownOutcome() throws Exception {
        DurableToolEffectBinding binding =
                new DurableToolEffectBinding(
                        new ProcessEffectRef("agent.order.create", "3"),
                        reconcilableTool(),
                        new EffectRetryDefinition(
                                2, 3, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                        (invocation, context) -> ToolResult.success("created"),
                        context -> ToolResult.unknown(
                                "ORDER_NOT_VISIBLE", "Provider evidence is inconclusive"));

        assertThat(binding.recover(recovery("3", "provider-key-missing")))
                .isInstanceOf(EffectRecoveryResult.StillUnknown.class);
    }

    @Test
    void failsClosedForAKeyedBindingWithoutARuntimeKey() {
        DurableToolEffectBinding binding =
                new DurableToolEffectBinding(
                        new ProcessEffectRef("agent.order.create", "4"),
                        keyedTool(),
                        new EffectRetryDefinition(
                                3, 0, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                        (invocation, context) -> ToolResult.success("created"));

        assertThatThrownBy(() -> binding.execute(input(), execution("4", null)))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("AGENT_TOOL_INPUT_INVALID");
    }

    @Test
    void contextMismatchIsKnownBeforeTheExecutorCanRun() {
        AtomicReference<String> invoked = new AtomicReference<>();
        DurableToolEffectBinding binding = new DurableToolEffectBinding(
                new ProcessEffectRef("agent.order.create", "7"),
                keyedTool(),
                new EffectRetryDefinition(
                        3, 0, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                (invocation, context) -> {
                    invoked.set(invocation.toolName());
                    return ToolResult.success("created");
                });

        assertThatThrownBy(() -> binding.execute(
                        input(), execution("different", "provider-key-7")))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("AGENT_TOOL_CONTEXT_MISMATCH");
        assertThat(invoked.get()).isNull();

        assertThatThrownBy(() -> binding.execute(
                        null, execution("7", "provider-key-7")))
                .isInstanceOf(KnownEffectFailureException.class)
                .extracting(failure -> ((KnownEffectFailureException) failure)
                        .getErrorCode())
                .isEqualTo("AGENT_TOOL_INPUT_INVALID");
        assertThat(invoked.get()).isNull();
    }

    @Test
    void explicitUnknownResultCannotBeCommittedAsSuccess() {
        DurableToolEffectBinding binding =
                new DurableToolEffectBinding(
                        new ProcessEffectRef("agent.order.create", "5"),
                        keyedTool(),
                        new EffectRetryDefinition(
                                3, 0, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                        (invocation, context) -> ToolResult.unknown(
                                "PROVIDER_RESPONSE_LOST", "Outcome is not authoritative"));

        assertThatThrownBy(
                        () -> binding.execute(input(), execution("5", "provider-key-7")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("uncertain external outcome");
    }

    @Test
    void terminalProviderResultRemainsARecordedAgentResult() throws Exception {
        DurableToolEffectBinding binding =
                new DurableToolEffectBinding(
                        new ProcessEffectRef("agent.order.create", "6"),
                        keyedTool(),
                        new EffectRetryDefinition(
                                3, 0, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                        (invocation, context) -> ToolResult.terminalFailure(
                                "ORDER_REJECTED", "Order violates a business rule"));

        ToolResult result = DurableToolEffectBinding.result(
                binding.execute(input(), execution("6", "provider-key-7")));

        assertThat(result.status()).isEqualTo(ToolResult.Status.TERMINAL_FAILURE);
        assertThat(result.errorCode()).isEqualTo("ORDER_REJECTED");
    }

    @Test
    void readToolsUseRecordedSafeReexecutionWithoutAProviderKey()
            throws Exception {
        Tool read = Tool.builder("order.lookup")
                .description("Looks up an order")
                .inputSchema("{\"type\":\"object\"}")
                .effect(Effects.recordedRead())
                .synchronous((invocation, context) ->
                        ToolResult.success("found"))
                .build();
        DurableToolEffectBinding binding = new DurableToolEffectBinding(
                new ProcessEffectRef("agent.order.lookup", "1"),
                read,
                new EffectRetryDefinition(
                        3, 0, Duration.ofMinutes(2), Duration.ofSeconds(1)),
                (invocation, context) -> ToolResult.success("found"));
        Map<String, Object> input = DurableToolEffectBinding.input(
                new ToolCall(
                        ToolCallId.of("call-read"), "order.lookup", "{}"),
                RunId.of("run-1"),
                TurnId.of("turn-1"),
                RUN_DEADLINE,
                Map.of());

        ToolResult result = DurableToolEffectBinding.result(
                binding.execute(input, executionFor(binding, null)));

        assertThat(result).isEqualTo(ToolResult.success("found"));
        assertThat(binding.definition().kind())
                .isEqualTo(EffectExecutionKind.RECORDED);
        assertThat(binding.definition().attemptSemantics())
                .isEqualTo(EffectAttemptSemantics.AT_LEAST_ONCE);
        assertThat(binding.definition().idempotency())
                .isEqualTo(EffectIdempotencyMode.NONE);
        assertThat(binding.definition().unknownOutcome())
                .isEqualTo(UnknownOutcomeStrategy.REEXECUTE);
    }

    @Test
    void expiredRunBecomesAnAgentOutcomeBeforeToolDispatch()
            throws Exception {
        AtomicBoolean invoked = new AtomicBoolean();
        DurableToolEffectBinding binding = new DurableToolEffectBinding(
                new ProcessEffectRef("agent.order.expired", "1"),
                keyedTool(),
                EffectRetryDefinition.noRetry(Duration.ofSeconds(30)),
                (invocation, context) -> {
                    invoked.set(true);
                    return ToolResult.success("must not run");
                });
        Map<String, Object> expired = DurableToolEffectBinding.input(
                new ToolCall(
                        ToolCallId.of("call-expired"),
                        "order.create",
                        "{\"requestId\":\"expired\"}"),
                RunId.of("run-expired"),
                TurnId.of("turn-expired"),
                Instant.parse("2000-01-01T00:00:00Z"),
                Map.of());

        Map<String, Object> output = binding.execute(
                expired, executionFor(binding, "provider-key-expired"));

        assertThat(DurableAgentCodec.map(
                        output.get("agentFailure"), "agentFailure"))
                .containsEntry("termination", "BUDGET_EXHAUSTED")
                .containsEntry("reasonCode", "budget.duration");
        assertThat(invoked).isFalse();
    }

    @Test
    void clampsToolContextToTheGlobalRunDeadline() throws Exception {
        AtomicReference<Instant> observed = new AtomicReference<>();
        DurableToolEffectBinding binding = new DurableToolEffectBinding(
                new ProcessEffectRef("agent.order.clamped", "1"),
                keyedTool(),
                EffectRetryDefinition.noRetry(Duration.ofSeconds(30)),
                (invocation, context) -> {
                    observed.set(context.deadline());
                    return ToolResult.success("done");
                });
        Instant runDeadline = RUN_DEADLINE;
        Map<String, Object> input = DurableToolEffectBinding.input(
                new ToolCall(
                        ToolCallId.of("call-clamped"),
                        "order.create",
                        "{\"requestId\":\"clamped\"}"),
                RunId.of("run-clamped"),
                TurnId.of("turn-clamped"),
                runDeadline,
                Map.of());

        binding.execute(
                input,
                executionFor(
                        binding,
                        "provider-key-clamped",
                        runDeadline.plusSeconds(20)));

        assertThat(observed).hasValue(runDeadline);
    }

    private static Tool keyedTool() {
        return tool(Effects.idempotentWrite("requestId"));
    }

    private static Tool reconcilableTool() {
        return tool(Effects.reconcilableWrite("requestId", "order.lookup"));
    }

    private static Tool tool(
            com.alibaba.compileflow.agent.api.tool.EffectDescriptor effect) {
        return Tool.builder("order.create")
                .description("Creates one order using a provider idempotency key")
                .inputSchema(
                        "{\"type\":\"object\",\"required\":[\"requestId\"],"
                                + "\"properties\":{\"requestId\":{\"type\":\"string\"}}}")
                .outputSchema("{\"type\":\"object\"}")
                .effect(effect)
                .synchronous((invocation, context) -> ToolResult.success("local-only"))
                .build();
    }

    private static Map<String, Object> input() {
        return DurableToolEffectBinding.input(
                new ToolCall(
                        ToolCallId.of("call-1"),
                        "order.create",
                        "{\"requestId\":\"provider-key-7\"}"),
                RunId.of("run-1"),
                TurnId.of("turn-1"),
                RUN_DEADLINE,
                Map.of("tenant", "tenant-1"));
    }

    private static ProcessEffectContext execution(String version, String key) {
        return new ProcessEffectContext(
                new ProcessRunId("run-1"),
                "effect-1",
                new ProcessEffectRef("agent.order.create", version),
                1,
                1,
                key,
                Instant.parse("2026-08-02T12:00:00Z"),
                APPLICATION);
    }

    private static ProcessEffectContext executionFor(
            DurableToolEffectBinding binding, String key) {
        return executionFor(binding, key, RUN_DEADLINE);
    }

    private static ProcessEffectContext executionFor(
            DurableToolEffectBinding binding, String key, Instant deadline) {
        return new ProcessEffectContext(
                new ProcessRunId("run-1"),
                "effect-read",
                binding.definition().ref(),
                1,
                1,
                key,
                deadline,
                APPLICATION);
    }
    private static EffectRecoveryContext recovery(String version, String key) {
        return new EffectRecoveryContext(
                new ProcessRunId("run-1"),
                "effect-1",
                new ProcessEffectRef("agent.order.create", version),
                1,
                key,
                Instant.parse("2026-08-02T12:05:00Z"),
                APPLICATION);
    }

    private static final class OrderLedger {

        private final Map<String, ToolResult> orders = new LinkedHashMap<>();
        private int committedWrites;

        private synchronized ToolResult create(String key) {
            return orders.computeIfAbsent(key, ignored -> {
                committedWrites++;
                return ToolResult.successJson("{\"orderId\":\"order-7\"}");
            });
        }

        private synchronized ToolResult find(String key) {
            return orders.getOrDefault(
                    key,
                    ToolResult.unknown(
                            "ORDER_NOT_VISIBLE", "Provider evidence is inconclusive"));
        }

        private synchronized int committedWrites() {
            return committedWrites;
        }
    }
}
