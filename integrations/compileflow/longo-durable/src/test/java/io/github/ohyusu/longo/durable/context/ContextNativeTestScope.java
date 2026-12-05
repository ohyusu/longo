package io.github.ohyusu.longo.durable.context;

import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.effect.EffectReadinessCode;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.runtime.action.DurableActionInvoker;
import com.alibaba.compileflow.durable.runtime.mapping.DurableValueMappings;
import com.alibaba.compileflow.durable.runtime.codec.DurableValueSerializer;
import com.alibaba.compileflow.durable.runtime.machine.DurableProcessCompiler;
import com.alibaba.compileflow.durable.runtime.process.DurableProcessIdentity;
import com.alibaba.compileflow.durable.runtime.process.DurableProcessRuntimeManager;
import com.alibaba.compileflow.durable.runtime.program.DurableJavaProgramCompiler;
import com.alibaba.compileflow.durable.runtime.process.DurableProcessRuntime;
import com.alibaba.compileflow.durable.runtime.process.InMemoryDurableProcessRuntimeCache;
import com.alibaba.compileflow.durable.runtime.worker.DurableEffectWorker;
import com.alibaba.compileflow.durable.runtime.worker.DurableEffectWorkerOptions;
import com.alibaba.compileflow.durable.runtime.worker.DurableLeaseRenewer;
import com.alibaba.compileflow.durable.spi.admission.DurableVersionDefinitionSource;
import com.alibaba.compileflow.durable.spi.store.DurableCatalogStore;
import com.alibaba.compileflow.durable.spi.store.DurableEffectStore;
import com.alibaba.compileflow.durable.spi.store.DurableLeaseStore;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.durable.spi.store.EffectFailureDiagnostic;
import com.alibaba.compileflow.engine.ProcessDefinitionDigest;
import com.alibaba.compileflow.engine.ProcessModelType;
import com.alibaba.compileflow.engine.ProcessRef;
import com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig;
import com.alibaba.compileflow.engine.config.ProcessDefinitionConfig;
import com.alibaba.compileflow.engine.core.runtime.script.ScriptExecutorRegistry;
import com.alibaba.compileflow.engine.core.source.FlowSource;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import com.alibaba.compileflow.engine.tbbpm.parser.TbbpmXmlParser;
import com.alibaba.compileflow.engine.tbbpm.semantic.TbbpmSemanticFrontend;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Test-only native dispatch through the public worker and its real invocation guard.
 * The controlled Store admits one claim; this fixture does not claim database durability.
 */
public final class ContextNativeTestScope {
    private static final String CODE = "context-native-test-scope";
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final DurableProcessRuntime RUNTIME = runtime();

    private ContextNativeTestScope() {}

    public static <T> T run(String run, String effect, Supplier<T> work) {
        return run(run, effect, true, work);
    }

    static <T> T run(String run, String effect, boolean admitted, Supplier<T> work) {
        DurableProcessRuntime runtime = RUNTIME;
        ScopeStore store = new ScopeStore(runtime, run, effect, admitted);
        Invocation action = new Invocation(work);
        ClassLoader loader = ContextNativeTestScope.class.getClassLoader();
        InMemoryDurableProcessRuntimeCache cache = new InMemoryDurableProcessRuntimeCache(1);
        cache.cacheExact(runtime);
        DurableProcessRuntimeManager processes = new DurableProcessRuntimeManager(store, cache,
                new DurableJavaProgramCompiler(), ProcessDefinitionConfig.defaults(), loader, 1,
                DurableVersionDefinitionSource.empty());
        ProcessComponentResolver resolver = new ProcessComponentResolver() {
            @Override
            public <V> V resolve(String name, Class<V> type) {
                if (!"scope".equals(name)) throw new AssertionError("Unexpected fixture component: " + name);
                return type.cast(action);
            }
        };
        DurableActionInvoker invoker = new DurableActionInvoker(resolver,
                ScriptExecutorRegistry.from(List.of()), loader);
        try (DurableLeaseRenewer leases = new DurableLeaseRenewer(store, LEASE)) {
            DurableEffectWorker worker = new DurableEffectWorker(store, processes, invoker,
                    new DurableEffectWorkerOptions("context-test", Duration.ofMillis(1)), leases);
            if (!worker.runOnce(DurableStore.EffectOperation.DISPATCH))
                throw new AssertionError("Fixture claim was not consumed");
        }
        if (store.problem != null) throw new AssertionError("Native fixture failed: " + store.problem);
        if (!action.called) throw new IllegalStateException("Native test invocation was not admitted");
        if (store.begins != 1) throw new AssertionError("Native invocation did not pass Store admission once");
        if (action.failure instanceof RuntimeException failure) throw failure;
        if (action.failure instanceof Error failure) throw failure;
        if (store.results != 1) throw new AssertionError("Native worker did not retain its result");
        @SuppressWarnings("unchecked")
        T result = (T) action.result;
        return result;
    }

    /** Public component method for the normal CF Action resolver; not a production API. */
    public static final class Invocation {
        private final Supplier<?> work;
        private Object result;
        private Throwable failure;
        private boolean called;

        Invocation(Supplier<?> work) { this.work = work; }

        public void invoke() {
            called = true;
            try {
                result = work.get();
            } catch (RuntimeException | Error error) {
                failure = error;
                throw error;
            }
        }
    }

    private static DurableProcessRuntime runtime() {
        String xml = """
                <bpm code="context-native-test-scope" name="Native Context test scope">
                  <start id="start"><transition to="invoke"/></start>
                  <autoTask id="invoke">
                    <action type="bean" execution="effect" bean="scope"
                      class="io.github.ohyusu.longo.durable.context.ContextNativeTestScope$Invocation"
                      method="invoke">
                      <effectPolicy recovery="manual"/>
                    </action>
                    <transition to="end"/>
                  </autoTask>
                  <end id="end"/>
                </bpm>
                """;
        try {
            byte[] bytes = xml.getBytes(StandardCharsets.UTF_8);
            var model = TbbpmXmlParser.getInstance().parse(FlowSource.of(CODE, bytes));
            var machine = new DurableProcessCompiler().lower(new TbbpmSemanticFrontend().compile(model));
            ClassLoader loader = ContextNativeTestScope.class.getClassLoader();
            var diagnostics = JavaDiagnosticsConfig.defaults();
            String digest = ProcessDefinitionDigest.compute(ProcessModelType.TBBPM, CODE, bytes);
            return new DurableProcessRuntime(DurableProcessIdentity.fromDefinitionDigest(digest), CODE,
                    ProcessModelType.TBBPM, digest, machine,
                    new DurableJavaProgramCompiler(diagnostics).compile(machine, loader),
                    new DurableValueSerializer(machine), Map.of(),
                    DurableValueMappings.compile(machine, loader, diagnostics));
        } catch (Exception error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    private static final class ScopeStore implements DurableEffectStore, DurableLeaseStore, DurableCatalogStore {
        private final DurableStore.EffectClaim claim;
        private final boolean admitted;
        private boolean claimed;
        private int begins;
        private int results;
        private String problem;

        ScopeStore(DurableProcessRuntime runtime, String run, String effect, boolean admitted) {
            this.admitted = admitted;
            Instant now = Instant.now();
            ProcessRunId runId = new ProcessRunId(run);
            var lease = new DurableStore.EffectLease(runId, UUID.fromString(effect), UUID.randomUUID());
            var process = new DurableStore.RunProcess(runtime.processId(), ProcessRef.DEFAULT_NAMESPACE, CODE, null);
            claim = new DurableStore.EffectClaim(lease, runId, process, runtime.processId(), "context", "invoke",
                    DurableStore.EffectOperation.DISPATCH, 1, 0,
                    new DurableStore.Envelope(runtime.valueSerializer().encodeEffectInput("invoke", Map.of())),
                    EffectRecoveryPlan.manual(), now, null, now, now.plus(LEASE));
        }

        @Override
        public Optional<DurableStore.EffectClaim> claimEffect(DurableStore.EffectClaimRequest request) {
            if (claimed) return Optional.empty();
            claimed = true;
            return Optional.of(claim);
        }

        @Override
        public boolean beginEffectInvocation(DurableStore.EffectLease lease) {
            if (!claim.lease().equals(lease)) throw new AssertionError("Different native lease");
            begins++;
            return admitted;
        }

        @Override
        public DurableStore.EffectResultReceipt recordEffectResult(DurableStore.EffectClaim original,
                DurableStore.Envelope result) {
            if (!claim.equals(original)) throw new AssertionError("Different native claim");
            results++;
            return DurableStore.EffectResultReceipt.ACCEPTED;
        }

        @Override
        public Set<DurableStore.EffectLease> renewEffectLeases(Set<DurableStore.EffectLease> leases, Duration duration) {
            if (!Set.of(claim.lease()).containsAll(leases)) throw new AssertionError("Different native lease renewal");
            return Set.copyOf(leases);
        }

        @Override
        public Set<DurableStore.RunLease> renewRunLeases(Set<DurableStore.RunLease> leases, Duration duration) {
            return Set.of();
        }

        @Override
        public Set<DurableStore.OutboxLease> renewOutboxLeases(Set<DurableStore.OutboxLease> leases, Duration duration) {
            return Set.of();
        }

        @Override
        public boolean markEffectUnknown(DurableStore.EffectLease lease, Duration delay, String reason) {
            return true;
        }

        @Override
        public boolean markEffectUnknown(DurableStore.EffectLease lease, Duration delay, String reason,
                EffectFailureDiagnostic diagnostic) {
            return markEffectUnknown(lease, delay, reason);
        }

        @Override
        public boolean releaseEffectBeforeInvocation(DurableStore.EffectLease lease, Duration delay,
                EffectReadinessCode reason) {
            problem = reason.name();
            return true;
        }

        @Override
        public boolean requestEffectReview(DurableStore.EffectLease lease, String reason) {
            problem = reason;
            return true;
        }

        @Override
        public Optional<DurableStore.EffectResultEvidence> findEffectResultEvidence(DurableStore.EffectLease lease) {
            throw new AssertionError("Unexpected reconcile");
        }

        @Override
        public boolean scheduleEffectRedispatch(DurableStore.EffectLease lease, Duration delay) {
            throw new AssertionError("Unexpected redispatch");
        }

        @Override
        public boolean confirmEffectNotExecuted(DurableStore.EffectLease lease, Duration delay) {
            throw new AssertionError("Unexpected non-execution proof");
        }

        @Override
        public DurableStore.StoredProcess registerProcess(DurableStore.ProcessRegistration registration) {
            throw new AssertionError("Fixture runtime must already be registered in its local cache");
        }

        @Override
        public Optional<DurableStore.StoredProcess> findProcess(UUID processId) {
            throw new AssertionError("Fixture runtime must already be present in its local cache");
        }

        @Override
        public void checkAvailability() {}
    }
}
