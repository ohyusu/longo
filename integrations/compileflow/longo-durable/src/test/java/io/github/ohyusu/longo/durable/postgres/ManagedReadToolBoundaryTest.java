package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.runtime.DurableAgentManagedRuntime;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.durable.evidence.TestEvidenceStore;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * READ ProcessActions and approval-necessity seam, plus pre-assembly WRITE shape checks.
 * Exact Release routes are tested by ExecutionRegistration and the registered PG consumers. No native authority is fabricated.
 */
class ManagedReadToolBoundaryTest {
    private static final Instant NOW = Instant.parse("2026-10-25T00:00:00Z");
    private static final String IMPLEMENTATION = "b".repeat(64);
    private static final ContributionIdentity PROVIDER = ContributionIdentity.of("harness.agent:read-write", "1");
    private static final EffectRecoveryPlan WRITE_RECOVERY =
            EffectRecoveryPlan.reconcile(1, 2, Duration.ofMillis(10), Duration.ofSeconds(20));

    @Test
    void strongDeploymentAcceptsIndependentReadAdapterAlongsideTheExactRefundRuntime() {
        Fixture f = new Fixture();
        assertThatCode(() -> PostgresDurableAgentApplication.validateManagedTools(f.deployment, f.runtime))
            .doesNotThrowAnyException();
        assertThat(f.runtime.requiresApproval(f.read)).isFalse();
        assertThat(f.runtime.requiresApproval(f.write)).isTrue();
        assertThat(f.hostTools.get(0).refundTarget()).isEmpty();
        assertThat(f.hostTools.get(1).refundTarget()).isPresent();
    }

    @Test
    void realReadConsumptionRetainsItsOriginalObservationWithoutGrantingWriteBypass() {
        Fixture f = new Fixture();
        var actions = new DurableAgentProcessActions(ref -> Optional.of(f.deployment), new TestEvidenceStore(),
                Clock.fixed(NOW, ZoneOffset.UTC),
                new DurableAgentManagedRuntime() {
                    @Override
                    public boolean requiresApproval(DurableToolBinding binding) {
                        return f.runtime.requiresApproval(binding);
                    }
                });
        var initial = actions.initial(DurableAgentProcess.initialFrame(f.deployment,
                AgentRequest.text("Look up then refund"), RunId.of(UUID.randomUUID().toString()), NOW));
        var firstAdmission = actions.provider(actions.materialize(initial, "step-1"), "provider-1");
        var readReady = actions.admission(firstAdmission, "admit-read");
        assertThat(readReady.route()).isEqualTo("TOOL");
        var afterRead = actions.tool(readReady, "read-effect");
        assertThat(actions.tool(readReady, "read-effect")).isEqualTo(afterRead);
        assertThat(f.readExecutions).hasValue(1);
        assertThat(actions.frame(afterRead).interactionCreatedCount()).isZero();
        assertThat(actions.frame(afterRead).preparedCall("lookup-call")).isEmpty();
        var secondAdmission = actions.provider(actions.materialize(afterRead, "step-2"), "provider-2");
        var rejected = actions.admission(secondAdmission, "admit-write");
        assertThat(rejected.done()).isTrue();
        assertThat(actions.frame(rejected).outcome().reasonCode()).isEqualTo("tool-admission.approval-required");
        // The target DataSource below fails on any access; this path never fabricates preparation or executes SQL.
        assertThat(f.readExecutions).hasValue(1);
    }

    @Test
    void writeStructureCanBeValidatedBeforeTheExactReleaseHasBeenRegistered() {
        Fixture f = new Fixture();
        var changed = Tool
            .builder("lookup")
            .description("Changed effect")
            .effect(EffectKind.WRITE)
            .synchronous((call, context) -> ToolResult.success("unused"))
            .build();
        var forged = DurableToolBinding.reconcile(new ResolvedTool(PROVIDER, changed), IMPLEMENTATION, WRITE_RECOVERY,
                f.runtime, f.runtime);
        assertThat(f.runtime.requiresApproval(forged)).isTrue();
        // Shape validation intentionally cannot select a Release by tool name. The later X/deployment
        // join owns the READ/WRITE route check once the exact original Release is known.
        assertThatCode(() -> f.runtime.validateBinding(forged)).doesNotThrowAnyException();
        assertThat(f.mappingReads).hasValue(0);
    }

    @Test
    void anUnboundRuntimeCannotExecuteAnApparentlyValidWrite() {
        Fixture f = new Fixture();
        assertThatCode(() -> f.runtime.validateBinding(f.write)).doesNotThrowAnyException();
        assertThatThrownBy(() -> f.runtime.execute(null, null))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("bound before workers start");
        assertThat(f.mappingReads).hasValue(0);
    }

    @Test
    void readsCannotUseTheWriteAdapterAndWritesCannotSubstituteAnIndependentExecutor() {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> f.runtime.validateBinding(f.read)).hasMessageContaining("only executes WRITE");
        DurableToolExecutor different = (call, context) -> ToolResult.success("bypass");
        var forged = DurableToolBinding.reconcile(f.write.tool(), IMPLEMENTATION, WRITE_RECOVERY, different, f.runtime);
        assertThatThrownBy(() -> f.runtime.validateBinding(forged)).hasMessageContaining("same runtime");
    }

    @Test
    void sourceOnlyRuntimeDoesNotAcquireRefundAuthorityOrAdmitWriteBindings() {
        Fixture fixture = new Fixture();
        AtomicInteger hostCalls = new AtomicInteger();
        ManagedExecutionHost host = (ManagedExecutionHost) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ManagedExecutionHost.class}, (
                                                                                                                                                                    proxy,
                                                                                                                                                                    method,
                                                                                                                                                                    arguments
                                                                                                                                                            ) -> {
            hostCalls.incrementAndGet();
            throw new AssertionError("Shape validation must not invent publication or target evidence");
        });
        PostgresManagedRuntime sourceOnly = new PostgresManagedRuntime(host);
        assertThat(sourceOnly.requiresApproval(fixture.read)).isFalse();
        assertThatThrownBy(() -> sourceOnly.requiresApproval(fixture.write))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("cannot admit a WRITE");
        assertThatThrownBy(() -> PostgresDurableAgentApplication.validateManagedTools(fixture.deployment, sourceOnly))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("READ_ONLY");
        assertThatCode(() -> PostgresDurableAgentApplication.validateManagedTools(fixture.deployment, fixture.runtime))
            .doesNotThrowAnyException();
        assertThat(hostCalls).hasValue(0);
        assertThat(fixture.mappingReads).hasValue(0);
    }

    private static final class Fixture {
        final AtomicInteger readExecutions = new AtomicInteger();
        final AtomicInteger mappingReads = new AtomicInteger();
        final List<ManagedRefundHost.ToolLink> hostTools = List.of(new ManagedRefundHost.ToolLink("lookup", PROVIDER,
                        IMPLEMENTATION, "lookup"),
                new ManagedRefundHost.ToolLink("refund", PROVIDER, IMPLEMENTATION, "refund", "orders", "refund"));
        final PostgresManagedRefundRuntime runtime;
        final DurableToolBinding read, write;
        final DurableAgentDeployment deployment;

        Fixture() {
            ScopeContext source = new ScopeContext("source", "tenant", "app"), target =
                    new ScopeContext("target", "tenant", "app");
            ManagedRefundHost host = (ManagedRefundHost) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {ManagedRefundHost.class}, (
                                                                                                                                                               proxy,
                                                                                                                                                               method,
                                                                                                                                                               args
                                                                                                                                                       ) -> switch (method.getName()) {
                case "sourceScope" -> source;
                case "securityAuthority" -> new SecurityAuthority("iam", "realm");
                case "executor" -> new ActorRef("iam", "executor", ActorRef.Kind.SERVICE);
                case "tools" -> {
                    mappingReads.incrementAndGet();
                    yield hostTools;
                }
                case "models" -> {
                    mappingReads.incrementAndGet();
                    yield List.of(new ManagedRefundHost.ModelLink(PROVIDER, "model", IMPLEMENTATION, "model"));
                }
                default -> throw new AssertionError(
                        "This component check must not invent Host evidence: " + method.getName());
            });
            DataSource database = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                              proxy,
                                                                                                                                              method,
                                                                                                                                              args
                                                                                                                                      ) -> {
                throw new AssertionError("No target I/O is authorized by this component check");
            });
            var key = new MaterialEnvelope.KeyMaterial("keys", "v1", new SecretKeySpec(new byte[32], "AES"));
            var protection = new MaterialProtection(new MaterialEnvelope.StorageIdentity("target-materials", target),
                    key, MaterialEnvelope.KeyRing.of(key));
            runtime = new PostgresManagedRefundRuntime(host,
                    new PostgresRefundAuthority(database, target, "account", source.authorityId(),
                            new PostgresRefundAuthority.TargetAccess("orders", "credential", "vault", "logical",
                                    "audience"), protection, 1));
            Tool lookup = Tool
                .builder("lookup")
                .description("Read exact input")
                .effect(EffectKind.READ_ONLY)
                .synchronous((call, context) -> ToolResult.success("unused"))
                .build();
            Tool refund = Tool
                .builder("refund")
                .description("Exact refund")
                .effect(EffectKind.WRITE)
                .synchronous((call, context) -> ToolResult.success("unused"))
                .build();
            var model = new ScriptedModel("model")
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("read-proposal"), "",
                        List.of(new ToolCall(ToolCallId.of("lookup-call"), "lookup", "{}")))))
                .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("write-proposal"), "",
                        List.of(new ToolCall(ToolCallId.of("refund-call"), "refund", "{}")))));
            Agent agent = Agent
                .builder()
                .id("read-write")
                .version("1")
                .instructions("Read and then request an exact refund")
                .model(model)
                .tool(lookup)
                .tool(refund)
                .build();
            read = DurableToolBinding.retry(new ResolvedTool(PROVIDER, lookup), IMPLEMENTATION, EffectRecoveryPlan.retry(2,
                    Duration.ofMillis(10), Duration.ofSeconds(20)), (call, context) -> {
                readExecutions.incrementAndGet();
                return ToolResult.success("original read observation");
            });
            write = DurableToolBinding.reconcile(new ResolvedTool(PROVIDER, refund), IMPLEMENTATION, WRITE_RECOVERY,
                    runtime, runtime);
            deployment = new DurableAgentDeployment(agent,
                    AgentHarness.builder().clock(Clock.fixed(NOW, ZoneOffset.UTC)).build(), "a".repeat(64),
                    List.of(DurableModelBinding.agentDefault(agent, IMPLEMENTATION)), List.of(read, write),
                    new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(DurableToolAdmissionDecision.accept())),
                            Optional.empty(), "c".repeat(64)));
        }
    }
}
