package io.github.ohyusu.longo.core.diagnostics;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.core.causal.*;
import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.util.*;

/**
 * Explicit host-local diagnostic capability shared by independent borrowed Runners.
 * All attached Runners share this recorder's retention limits and Run identity namespace;
 * closing a Runner does not discard another Runner's records or close this capability.
 * This final bounded recorder performs no export I/O
 * or runtime-file measurement, including during Runner construction, and has no callbacks.
 * Its possession permits sensitive local export; a supplied runtime identity is a Host assertion,
 * not authentication, a Session READ credential, or an authorization decision.
 */
public final class AgentDiagnostics {
    /** Schema for the payload-free sharing projection. */
    public static final String SHARE_SCHEMA = "longo.diagnostic-bundle/v1";
    /** Schema for explicit sensitive provider-reduction material. */
    public static final String REPLAY_SCHEMA = "longo.provider-replay/v1";
    private static final int MAX_RUNTIME_IDENTITY_BYTES = 64 * 1024;
    private final Limits limits;
    private final Map<String, RunRecording> runs = new LinkedHashMap<>();
    private final Map<String, byte[]> blocks = new LinkedHashMap<>();
    private boolean bound;
    private final Map<String,Object> runtimeIdentity;
    private long retainedBytes;
    private long droppedRuns;

    /**
     * Retained encoded-byte and cardinality bounds, including the supplied runtime identity.
     * These bounds are not a JVM heap quota.
     *
     * @param maxRuns maximum retained Run recordings
     * @param maxObservationsPerRun maximum observations in one Run
     * @param maxBytes shared retained encoded-byte budget
     * @param maxBlockBytes maximum bytes in one payload block
     */
    public record Limits(int maxRuns, int maxObservationsPerRun, int maxBytes, int maxBlockBytes) {
        /**
         * Validates all recording bounds.
         * @param maxRuns maximum retained Run recordings
         * @param maxObservationsPerRun maximum observations in one Run
         * @param maxBytes shared retained encoded-byte budget
         * @param maxBlockBytes maximum bytes in one payload block
         */
        public Limits {
            if (maxRuns < 1 || maxRuns > 256 || maxObservationsPerRun < 1 || maxObservationsPerRun > 4096
                    || maxBytes < 1024 || maxBytes > 8 * 1024 * 1024 || maxBlockBytes < 256 || maxBlockBytes > maxBytes) {
                throw new IllegalArgumentException("Invalid diagnostic bounds");
            }
        }
        /**
         * Returns the bounded default configuration.
         * @return default recording limits
         */
        public static Limits defaults() { return new Limits(16, 128, 8 * 1024 * 1024, 2 * 1024 * 1024); }
    }
    private AgentDiagnostics(Limits limits, Map<String, ?> identity) {
        this.limits=Objects.requireNonNull(limits);
        if (identity == null) {
            runtimeIdentity=null;
        } else {
            byte[] bytes=InternalMaterialCodec.encode(identity,
                    Math.min(MAX_RUNTIME_IDENTITY_BYTES, limits.maxBytes())).bytes();
            runtimeIdentity=DiagnosticValues.read(bytes);
            retainedBytes=bytes.length;
        }
    }

    /**
     * Creates a recorder without a runtime identity. Sharing remains available, but sensitive
     * replay material is refused. This method performs no runtime measurement or file access.
     *
     * @param limits recording bounds
     * @return a new unbound recorder
     */
    public static AgentDiagnostics recording(Limits limits) { return new AgentDiagnostics(limits, null); }

    /**
     * Creates a recorder with explicit Host-supplied runtime facts. The primitive identity tree
     * is deeply copied, limited to 64 KiB, and charged to the shared retained-byte budget.
     * This assertion does not authenticate the Host, the original execution, or its authority.
     *
     * @param limits recording bounds
     * @param runtimeIdentity original Host assertion containing only text, booleans, lists and maps
     * @return a new unbound recorder retaining an immutable identity snapshot
     * @throws IllegalArgumentException if the identity violates the structural or byte bounds
     */
    public static AgentDiagnostics recording(Limits limits, Map<String, ?> runtimeIdentity) {
        return new AgentDiagnostics(limits, Objects.requireNonNull(runtimeIdentity));
    }

    /**
     * Fixed Runner construction seam; called before workers or business execution.
     * The Host owns the recorder. Multiple independent Runners may borrow it without
     * retaining those Runners or acquiring any authority over their execution.
     *
     * @param runner borrowing Runner, checked but never retained
     */
    public synchronized void bindToRunner(Object runner) {
        Objects.requireNonNull(runner);
        bound=true;
    }

    /**
     * Fixed execution seam. Capacity refusal affects recording only.
     *
     * @param runId original execution identity selected by the Runner
     * @return recording handle that marks refusal as a gap without altering execution
     * @hidden
     */
    public synchronized RunRecording beginRun(RunId runId) {
        Objects.requireNonNull(runId);
        RunRecording previous=runs.get(runId.value());
        if (previous != null) {
            previous.gaps.add(Gap.AMBIGUOUS_RUN); droppedRuns++;
            return new RunRecording(runId, Gap.AMBIGUOUS_RUN);
        }
        if (!bound || runs.size() >= limits.maxRuns() || retainedBytes + 512 > limits.maxBytes()) {
            droppedRuns++;
            return new RunRecording(runId, !bound ? Gap.UNBOUND : Gap.CAPACITY);
        }
        retainedBytes+=512;
        RunRecording result=new RunRecording(runId,null); result.metadataBytes=512;
        if (runtimeIdentity==null) result.gaps.add(Gap.REPLAY_IDENTITY_UNAVAILABLE);
        runs.put(runId.value(),result);return result;
    }

    /**
     * Returns a fixed-text, payload-free projection that does not authenticate historical provenance.
     * @param runId original recorded Run
     * @return canonical sharing bytes
     */
    public synchronized byte[] share(RunId runId) {
        RunRecording run=require(runId);
        List<Map<String,Object>> observations=new ArrayList<>();
        for (Map<String,Object> item : run.observations) {
            Map<String,Object> summary=new LinkedHashMap<>();
            summary.put("ordinal",item.get("ordinal"));summary.put("providerObservation","RECORDED");
            summary.put("preparedRequest","RECORDED");
            if (item.containsKey("decisionRef")) {
                Map<String,Object> decision=blockValue((String)item.get("decisionRef"),"DECISION");
                summary.put("reduction",decision.get("kind"));
                if ("REJECTED".equals(decision.get("kind"))) {
                    summary.put("failureLayer","PROVIDER_REDUCTION");
                    summary.put("reason",safeReason((String)decision.get("reasonCode")));
                    summary.put("resultAdmission","REJECTED_BY_REDUCER");
                    summary.put("successorDispatchFromThisCandidate","NOT_AUTHORIZED_BY_REDUCER");
                }
            } else summary.put("reduction","NOT_RECORDED");
            observations.add(Map.copyOf(summary));
        }
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("schema",SHARE_SCHEMA);result.put("sensitivity","SHARE_METADATA");
        result.put("scope","PROVIDER_REDUCTION_SEGMENTS");
        result.put("observations",observations); result.put("terminalObserved",run.terminal!=null);
        if (run.terminal!=null) {
            result.put("termination",run.terminal.get("termination"));
            result.put("terminalReason",safeReason((String)run.terminal.get("reasonCode")));
        }
        result.put("gaps",run.gaps.stream().map(Enum::name).sorted().toList());
        result.put("coverage",run.gaps.isEmpty() && run.terminal!=null ? "RECORDED_SEGMENTS_COMPLETE" : "PARTIAL");
        result.put("unobservedBoundaries",List.of("TRANSPORT_FAILURE_DETAILS","TOOL_DISPATCH_DECISIONS","CONTROL_SETTLEMENT","CURRENT_AUTHORIZATION","TARGET_BUSINESS_OUTCOME","FULL_RUN_REPLAY"));
        result.put("droppedRunRecordings",Long.toString(droppedRuns));
        return DiagnosticValues.encode(result);
    }

    /**
     * Returns explicit sensitive material. Missing original evidence or runtime identity refuses,
     * with no current-source fallback. Host identity facts do not authorize this export.
     * @param runId original recorded Run
     * @return canonical unredacted provider-reduction material
     * @throws IllegalStateException if the original material is incomplete
     */
    public synchronized byte[] sensitiveReplay(RunId runId) {
        RunRecording run=require(runId);
        if (!run.gaps.isEmpty() || run.terminal==null || run.observations.isEmpty()) throw new IllegalStateException("REPLAY_MATERIAL_UNAVAILABLE");
        for (Map<String,Object> item : run.observations) if (!item.containsKey("decisionRef")) throw new IllegalStateException("REPLAY_MATERIAL_UNAVAILABLE");
        Map<String,Object> retained=new TreeMap<>();
        for (String ref : run.used) retained.put(ref,DiagnosticValues.read(blocks.get(ref)));
        return DiagnosticValues.encode(Map.of("schema",REPLAY_SCHEMA,"sensitivity","LOCAL_SENSITIVE", "runId",run.runId.value(),
                "runtimeIdentity",runtimeIdentity,"observations",List.copyOf(run.observations),"terminal",run.terminal,"blocks",retained));
    }

    /**
     * Releases a completed recording; never alters or cancels its original Run.
     * @param runId original recorded Run
     * @throws IllegalStateException if the recording is not sealed
     */
    public synchronized void discard(RunId runId) {
        // Ambiguity forbids export, not reclamation of the sealed record.
        RunRecording run = runs.get(Objects.requireNonNull(runId).value());
        if (run == null) throw new IllegalArgumentException("DIAGNOSTIC_NOT_RECORDED");
        if (run.terminal==null) throw new IllegalStateException("Recording is not sealed");
        runs.remove(runId.value());retainedBytes-=run.metadataBytes;
        Set<String> stillUsed=new HashSet<>();runs.values().forEach(r->stillUsed.addAll(r.used));
        var it=blocks.entrySet().iterator();
        while(it.hasNext()) {var e=it.next();if(!stillUsed.contains(e.getKey())) {retainedBytes-=e.getValue().length;it.remove();}}
    }
    private RunRecording require(RunId id) {
        RunRecording run=runs.get(Objects.requireNonNull(id).value());
        if(run==null)throw new IllegalArgumentException("DIAGNOSTIC_NOT_RECORDED");
        if(run.gaps.contains(Gap.AMBIGUOUS_RUN))throw new IllegalArgumentException("AMBIGUOUS_RUN");return run;
    }
    private Map<String,Object> blockValue(String ref,String kind) {
        Map<String,Object> value=DiagnosticValues.exact(DiagnosticValues.read(blocks.get(ref)),"kind","value");
        if(!kind.equals(value.get("kind")))throw DiagnosticValues.invalid();return DiagnosticValues.map(value.get("value"));
    }
    private static String safeReason(String reason) {
        // Only fixed Core-owned reason vocabulary may leave the sensitive capability.
        return switch(reason) {
            case "model.structured-output-invalid", "model.final-output-non-text", "model.response-truncated",
                 "model.response-rejected", "model.response-status-unknown", "run.completed" -> reason;
            default -> "OTHER_OR_UNRECORDED_REASON";
        };
    }
    private enum Gap { CAPACITY, INVALID_CAPTURE, UNBOUND, AMBIGUOUS_RUN, REPLAY_IDENTITY_UNAVAILABLE, MISSING_STATE, NO_PROVIDER_OBSERVATION, MISSING_REDUCTION }

    /**
     * Per-execution identity. Its fixed capture methods are first-party infrastructure, not an SPI.
     * @hidden
     */
    public final class RunRecording {
        private final RunId runId;
        private final Set<Gap> gaps=EnumSet.noneOf(Gap.class);
        private final Set<String> used=new LinkedHashSet<>();
        private final Map<AgentMessage,String> messageRefs=new IdentityHashMap<>();
        private final List<Map<String,Object>> observations=new ArrayList<>();
        private Map<String,Object> terminal;
        private long metadataBytes;
        private long messageCacheBytes;
        private RunRecording(RunId id,Gap gap) {runId=id;if(gap!=null)gaps.add(gap);}
        private boolean writable() {return terminal==null && (gaps.isEmpty() || gaps.equals(EnumSet.of(Gap.REPLAY_IDENTITY_UNAVAILABLE)));}
        private String retain(String kind,Map<String,Object> value) {
            byte[] bytes=DiagnosticValues.encode(Map.of("kind",kind,"value",value));
            if(bytes.length>limits.maxBlockBytes())throw new Capacity();
            String ref=DiagnosticValues.digest(bytes);
            if(!blocks.containsKey(ref)) {reserve(bytes.length);blocks.put(ref,bytes);}
            used.add(ref);return ref;
        }
        private String message(AgentMessage message) {
            String existing=messageRefs.get(message);if(existing!=null)return existing;
            String ref=retain("MESSAGE",AgentObservationCodec.encodeMessage(message));
            // CAS deduplicates bytes, but each identity cache entry retains its own original carrier.
            // Charge that additional retention before publishing the strong reference.
            long charge = Math.addExact(Math.multiplyExact((long) blocks.get(ref).length, 2L), 128L);
            reserve(charge);
            messageCacheBytes += charge;
            messageRefs.put(message,ref);return ref;
        }
        private void reserve(long bytes) {if(retainedBytes+bytes>limits.maxBytes())throw new Capacity();retainedBytes+=bytes;}
        private void metadata(long bytes) {reserve(bytes);metadataBytes+=bytes;}
        /**
         * Captures the original Provider response and its exact pre-reduction state.
         *
         * @param turnId identity of the observed Provider turn
         * @param ordinal one-based observation number matching the causal Provider-turn count
         * @param step original executable binding and prepared Provider request
         * @param before causal state at the Provider-pending boundary
         * @param response original observed Provider response
         * @param budget Run limits in force at that boundary
         * @return zero-based recording token, or {@code -1} when capture is incomplete
         * @hidden
         */
        public int providerObserved(TurnId turnId,int ordinal,RunStepBinding step,AgentLoopState before,ModelResponse response,RunLimits budget) {
            synchronized(AgentDiagnostics.this) {
                if(!writable())return -1;
                try {
                    if(ordinal!=observations.size()+1 || ordinal!=before.providerTurns()
                            || before.phase()!=AgentLoopState.Phase.PROVIDER_PENDING)throw DiagnosticValues.invalid();
                    if(observations.size()>=limits.maxObservationsPerRun())throw new Capacity();
                    Map<String,Object> prepared=new LinkedHashMap<>();prepared.put("snapshotIdentity",step.snapshotIdentity());
                    prepared.put("modelId",step.agent().modelId());prepared.put("agentId",step.agent().id().value());
                    prepared.put("request",DiagnosticValues.request(step.modelRequest(),this::message));
                    step.promptCacheScope().ifPresent(s->prepared.put("promptCacheScope",s));
                    Map<String,Object> observation=new LinkedHashMap<>();observation.put("ordinal",Integer.toString(ordinal));observation.put("runId",runId.value());
                    observation.put("turnId",turnId.value());observation.put("beforeRef",retain("STATE",DiagnosticValues.state(before,this::message)));
                    observation.put("responseRef",retain("RESPONSE",DiagnosticValues.response(response)));
                    observation.put("limitsRef",retain("LIMITS",DiagnosticValues.limits(budget)));
                    observation.put("preparedRef",retain("PREPARED_REQUEST",Map.copyOf(prepared)));
                    metadata(DiagnosticValues.encode(observation).length+128L);
                    observations.add(Map.copyOf(observation));return observations.size()-1;
                } catch(Capacity full) {gaps.add(Gap.CAPACITY);return -1;}
                catch(RuntimeException invalid) {gaps.add(Gap.INVALID_CAPTURE);return -1;}
            }
        }
        /**
         * Captures the original pure reducer transition before subsequent admission or control.
         *
         * @param token original observation token; a negative token is ignored
         * @param transition original reducer decision, without inferred later authorization
         * @hidden
         */
        public void providerReduced(int token,AgentCausalReducer.ProviderTransition transition) {
            synchronized(AgentDiagnostics.this) {
                if(token<0 || !writable())return;
                try {
                    if(token!=observations.size()-1 || observations.get(token).containsKey("decisionRef"))throw DiagnosticValues.invalid();
                    Map<String,Object> changed=new LinkedHashMap<>(observations.get(token));
                    changed.put("decisionRef",retain("DECISION",DiagnosticValues.decision(transition,this::message)));
                    observations.set(token,Map.copyOf(changed));
                } catch(Capacity full) {gaps.add(Gap.CAPACITY);} catch(RuntimeException invalid) {gaps.add(Gap.INVALID_CAPTURE);}
            }
        }
        /**
         * Seals the original terminal value without inferring an outcome from replay.
         *
         * @param finalState last available original causal state at Run completion, which need not be
         *        in {@code COMPLETED}; {@code null} marks an early-source gap
         * @param result original Run result, including any unknown-outcome classification
         * @hidden
         */
        public void completed(AgentLoopState finalState,AgentResult result) {
            synchronized(AgentDiagnostics.this) {
                if(terminal!=null || runs.get(runId.value())!=this)return;
                try {
                    if(!runId.equals(result.runId()))throw DiagnosticValues.invalid();
                    if(observations.isEmpty())gaps.add(Gap.NO_PROVIDER_OBSERVATION);
                    if(observations.stream().anyMatch(o->!o.containsKey("decisionRef")))gaps.add(Gap.MISSING_REDUCTION);
                    Map<String,Object> v=new LinkedHashMap<>();v.put("termination",result.termination().name());v.put("runId",runId.value());
                    v.put("reasonCode",result.terminalFailure().map(f->f.reasonCode()).orElse("run.completed"));
                    v.put("commitOutcomeUnknown",result.terminalFailure().map(f->f.commitOutcomeUnknown()).orElse(false));
                    v.put("usage",DiagnosticValues.usage(result.usage()));
                    if(finalState==null)gaps.add(Gap.MISSING_STATE);
                    else if(writable())v.put("stateRef",retain("STATE",DiagnosticValues.state(finalState,this::message)));
                    v.put("startedAt",result.startedAt().toString());v.put("finishedAt",result.finishedAt().toString());
                    metadata(DiagnosticValues.encode(v).length);terminal=Map.copyOf(v);
                } catch(Capacity full) {gaps.add(Gap.CAPACITY);terminal=Map.of("termination","UNRECORDED","reasonCode","OTHER_OR_UNRECORDED_REASON");}
                catch(RuntimeException invalid) {gaps.add(Gap.INVALID_CAPTURE);terminal=Map.of("termination","UNRECORDED","reasonCode","OTHER_OR_UNRECORDED_REASON");}
                finally {
                    messageRefs.clear();
                    retainedBytes -= messageCacheBytes;
                    messageCacheBytes = 0;
                }
            }
        }
    }
    private static final class Capacity extends RuntimeException {}
}
