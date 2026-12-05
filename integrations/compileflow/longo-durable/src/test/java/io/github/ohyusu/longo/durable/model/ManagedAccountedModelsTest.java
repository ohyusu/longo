package io.github.ohyusu.longo.durable.model;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class ManagedAccountedModelsTest {
    private static final ModelAttemptPolicy POLICY = new ModelAttemptPolicy("original", ModelAttemptPolicy.CostMode.STRICT,
            true, Duration.ofSeconds(5), 2, Set.of("retryable"));
    private static final ContributionIdentity PROVENANCE = ContributionIdentity.of("provider", "1");
    private static final EffectRecoveryPlan PLAN = EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(10), Duration.ofSeconds(20));
    private static DataSource source() { return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class},
            (p,m,a) -> { throw new AssertionError("Binding must not open database or call provider"); }); }
    private static final AgentModel RAW = new AgentModel() {
        public String id() { return "model"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c, Consumer<ModelStreamEvent> s) { throw new AssertionError("Provider entry"); }
    };
    private static DurableModelBinding bind(PostgresModelAttemptStore store) {
        return ManagedAccountedModels.bind(RAW, PROVENANCE, "a".repeat(64), POLICY,
                r -> new ModelAttemptCost(BigDecimal.ONE,true), store, Clock.systemUTC(), PLAN);
    }
    @Test void factoryOwnsOneExactModelReaderExecutorAndStoreWithoutIo() {
        var source=source();var store=PostgresModelAttemptStore.managed(source,"tenant",5);var binding=bind(store);
        ManagedAccountedModels.requireBinding(binding,store); store.requireSource(source);
        assertSame(binding.model().model(),binding.model().attemptEvidence().orElseThrow());
        assertEquals(POLICY,binding.model().attemptPolicy().orElseThrow());
        assertSame(RAW.getClass(),ManagedAccountedModels.providerImplementation(binding));
        assertTrue(ManagedAccountedModels.bindingContract(binding).orElseThrow().contains("logical-result=cfa.model-logical-result/1"));
    }
    @Test void transientProgressPreservesTheOriginalTrustedExecutionAndEvidenceClosure() {
        var store = PostgresModelAttemptStore.managed(source(), "tenant", 5);
        var original = bind(store);
        try (var delivery = new io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery(batch -> {})) {
            var observed = original.withProgress(delivery).withResponseWindow(Duration.ofSeconds(2));
            ManagedAccountedModels.requireBinding(observed, store);
            assertSame(original.executor(), observed.executor());
            assertSame(original.reconciler().orElseThrow(), observed.reconciler().orElseThrow());
            assertSame(original.model(), observed.model());
            assertEquals(ManagedAccountedModels.bindingContract(original), ManagedAccountedModels.bindingContract(observed));
        }
    }
    @Test void legacyBindingKeepsNoNewIdentityDescriptor() {
        assertEquals(Optional.empty(),ManagedAccountedModels.bindingContract(DurableModelBinding.manual(new ResolvedModel(PROVENANCE,RAW),"a".repeat(64))));
    }
    @Test void arbitraryExecutorCannotBorrowTrustedEvidence() {
        var store=PostgresModelAttemptStore.managed(source(),"tenant",5);var b=bind(store);
        var substituted=new DurableModelBinding(b.model(),b.implementationDigest(),b.recoveryPlan(),(r,c,e)->RAW.generate(r,c,x->{}),b.reconciler());
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.requireBinding(substituted,store));
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.bindingContract(substituted));
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.providerImplementation(substituted));
    }
    @Test void separateReaderCannotBorrowTrustedExecutor() {
        var store=PostgresModelAttemptStore.managed(source(),"tenant",5);var b=bind(store);
        ModelAttemptEvidence detached=new ModelAttemptEvidence() {
            public String modelId(){return "model";} public ModelAttemptPolicy policy(){return POLICY;}
            public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest r,ModelCallContext c){return Optional.empty();}
        };
        var substituted=new DurableModelBinding(new ResolvedModel(PROVENANCE,b.model().model(),Optional.of(detached)),b.implementationDigest(),b.recoveryPlan(),b.executor(),b.reconciler());
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.requireBinding(substituted,store));
    }
    @Test void differentFinalModelExecutorAndReconcilerAreNotInterchangeable() {
        var store=PostgresModelAttemptStore.managed(source(),"tenant",5);var a=bind(store);var b=bind(store);
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.requireBinding(new DurableModelBinding(a.model(),a.implementationDigest(),a.recoveryPlan(),b.executor(),a.reconciler()),store));
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.requireBinding(new DurableModelBinding(a.model(),a.implementationDigest(),a.recoveryPlan(),a.executor(),b.reconciler()),store));
    }
    @Test void differentStoreAndDifferentDatabaseDomainFailBeforeIo() {
        var source=source();var store=PostgresModelAttemptStore.managed(source,"tenant",5);var b=bind(store);
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.requireBinding(b,PostgresModelAttemptStore.managed(source,"tenant",5)));
        assertThrows(IllegalArgumentException.class,()->store.requireSource(source()));
    }
    @Test void legacyStoreCannotSilentlyEnterStrictFactory() {
        assertThrows(IllegalArgumentException.class,()->bind(new PostgresModelAttemptStore(source(),"tenant",5)));
    }
    @Test void nativeRedispatchAndNestedAccountedProviderAreRejected() {
        var store=PostgresModelAttemptStore.managed(source(),"tenant",5);
        for(var plan:List.of(EffectRecoveryPlan.manual(),EffectRecoveryPlan.retry(2,Duration.ofMillis(10),Duration.ofSeconds(20)),
                EffectRecoveryPlan.reconcile(2,3,Duration.ofMillis(10),Duration.ofSeconds(20)))) {
            assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.bind(RAW,PROVENANCE,"a".repeat(64),POLICY,r->new ModelAttemptCost(BigDecimal.ONE,true),store,Clock.systemUTC(),plan));
        }
        assertThrows(IllegalArgumentException.class,()->ManagedAccountedModels.bind(bind(store).model().model(),PROVENANCE,"a".repeat(64),POLICY,r->new ModelAttemptCost(BigDecimal.ONE,true),store,Clock.systemUTC(),PLAN));
    }
}
