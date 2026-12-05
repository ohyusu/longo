package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.ForkSessionRequest;
import io.github.ohyusu.longo.api.session.ForkSource;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import io.github.ohyusu.longo.core.interpreter.CausalCommitException;
import io.github.ohyusu.longo.harness.step.ContextOperationEvidence;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable source attachment to the original Local journal, never another execution owner. */
final class LocalSessionForks {
    static final EffectiveProfile.ForkLimits LOCAL_LIMITS =
            new EffectiveProfile.ForkLimits(16, 16_384, 16_384, 8_388_608);
    final ForkSource source;
    final int depth;
    final List<SessionEntry> entries;
    final Map<Long, Instant> observed;
    final Map<MessageId, SessionRef> origins;
    final Map<MessageId, LocalMemorySources.OwnedLineage> lineage;
    final Map<String, byte[]> evidence;
    final Map<CommandRef, CommandReceipt> contextCommands;
    final Map<CommandRef, ContextDependency> contextDependencies;
    final Map<String, AgentSession.ToolProvenance> tools;
    final List<Runnable> currentChecks;
    final Set<Long> completeHeads;
    final CanonicalMaterial manifest;

    record ContextDependency(ContextOperationEvidence operation, LocalMemorySourceFence fence, java.time.Clock clock)
            implements LocalContextOperations.Dependency {
        @Override public void requireCurrent(Set<LocalContextOperations.Work> visited) {
            checkAt(clock.instant());
        }
        @Override public void checkAt(Instant at) { fence.requireCurrent(at); }
    }

    private LocalSessionForks(ForkSource source, int depth, List<SessionEntry> entries,
            Map<Long, Instant> observed, Map<MessageId, SessionRef> origins,
            Map<MessageId, LocalMemorySources.OwnedLineage> lineage, Map<String, byte[]> evidence,
            Map<CommandRef, CommandReceipt> commands, Map<CommandRef, ContextDependency> dependencies,
            Map<String, AgentSession.ToolProvenance> tools, List<Runnable> checks, Set<Long> completeHeads,
            CanonicalMaterial manifest) {
        this.source = source; this.depth = depth; this.entries = List.copyOf(entries);
        this.observed = Map.copyOf(observed); this.origins = Map.copyOf(origins);
        this.lineage = Map.copyOf(lineage); this.evidence = Map.copyOf(evidence);
        this.contextCommands = Map.copyOf(commands); this.contextDependencies = Map.copyOf(dependencies);
        this.tools = Map.copyOf(tools); this.currentChecks = List.copyOf(checks);
        this.completeHeads = Set.copyOf(completeHeads); this.manifest = manifest;
    }

    /** Caller holds the original source lock. No new Session has been allocated. */
    static LocalSessionForks freeze(AgentSession original, ForkSessionRequest request,
            EffectiveProfile targetProfile, Runnable sourceRead) {
        sourceRead.run();
        if (!request.source().equals(original.publicRef)) throw rejected("NOT_FOUND");
        var bounds = targetProfile.value().limits().forks().orElseThrow(() -> rejected("REQUIRED_GUARANTEE_UNSUPPORTED"));
        var prior = original.forkOrigin;
        if (prior != null) { prior.verify(original); prior.requireCurrent(); }
        int depth = prior == null ? 1 : Math.addExact(prior.depth, 1);
        if (depth > bounds.maxDepth()) throw rejected("PRECONDITION_FAILED");
        var complete = new HashSet<Long>(); complete.add(0L);
        if (prior != null) complete.addAll(prior.completeHeads);
        for (var turn : original.turns.values()) {
            if (!turn.status.terminal() || turn.executionId == null) continue;
            original.committed.stream().filter(e -> e.runId().value().equals(turn.executionId))
                    .mapToLong(SessionEntry::sequence).max().ifPresent(complete::add);
        }
        long retained;
        if (request.selection() instanceof ForkSessionRequest.Prefix prefix) {
            retained = prefix.historyHead();
        } else {
            var replace = (ForkSessionRequest.ReplaceTurn) request.selection();
            if (replace.expectedSourceHistoryHead() != original.historyHead
                    || replace.expectedSourceRevision() != original.revision) throw rejected("PRECONDITION_FAILED");
            var all = new ArrayList<>(original.turns.values());
            var selected = original.turns.get(replace.turn().turnId());
            // The accepted Turn index includes queued B even before its first journal INPUT.
            if (selected == null || all.isEmpty() || all.get(all.size() - 1) != selected
                    || all.stream().anyMatch(t -> !t.status.terminal())
                    || (original.contextWork != null && original.contextWork.hasPending())
                    || (original.childWork != null && all.stream().anyMatch(original.childWork::unresolved)))
                throw rejected("PRECONDITION_FAILED");
            retained = selected.executionId == null ? original.historyHead : selected.historyHead;
            if (original.committed.stream().anyMatch(e -> e.sequence() > retained
                    && !e.runId().value().equals(selected.executionId))) throw rejected("PRECONDITION_FAILED");
        }
        if (retained > original.historyHead || !complete.contains(retained)
                || retained > bounds.maxSourceFacts() || retained > bounds.maxSourceMessages())
            throw rejected("PRECONDITION_FAILED");
        var entries = List.copyOf(original.committed.subList(0, Math.toIntExact(retained)));
        // Validate original Run provenance and every closed group; retain the entire journal,
        // independently of the unique-call suffix later selected for one Provider input.
        try { SessionCausalCommitter.causalSuffix(entries, entries.size(), true); }
        catch (CausalCommitException incomplete) { throw rejected("PRECONDITION_FAILED"); }
        // Preflight the exact existing journal accounting before allocation; it mutates only this private probe.
        try { new InMemorySessionStore(1, 16_384, bounds.maxSourceBytes()).append(
                SessionId.of("fork_capacity_probe"), 0, entries).toCompletableFuture().join(); }
        catch (RuntimeException capacity) { throw rejected("PRECONDITION_FAILED"); }
        var origins = new LinkedHashMap<MessageId, SessionRef>();
        var lineage = new LinkedHashMap<MessageId, LocalMemorySources.OwnedLineage>();
        var observed = new LinkedHashMap<Long, Instant>();
        var facts = new ArrayList<Map<String, Object>>();
        for (var entry : entries) {
            if (entry.sequence() != facts.size() + 1L || original.committedAt.get(entry.sequence()) == null)
                throw rejected("MATERIAL_UNAVAILABLE");
            var origin = prior == null ? original.publicRef : prior.origins.getOrDefault(entry.message().id(), original.publicRef);
            if (origins.putIfAbsent(entry.message().id(), origin) != null) throw rejected("MATERIAL_UNAVAILABLE");
            observed.put(entry.sequence(), original.committedAt.get(entry.sequence()));
            var owned = original.memoryLineage.get(entry.message().id());
            if (original.memory != null || original.contextWork != null) {
                if (owned == null) throw rejected("MATERIAL_UNAVAILABLE");
                LocalMemorySources.verify(original, entry, owned); lineage.put(entry.message().id(), owned);
            }
            facts.add(Map.of("source", MemoryCodec.session(origin), "sequence", Long.toString(entry.sequence()),
                    "runId", entry.runId().value(), "messageId", entry.message().id().value(),
                    "messageDigest", SourceMessageDigests.messageDigest(entry.message())));
        }
        var commands = new LinkedHashMap<CommandRef, CommandReceipt>();
        var dependencies = new LinkedHashMap<CommandRef, ContextDependency>();
        if (original.contextWork != null) {
            var closure = LocalContextLineage.freeze(original, entries.stream().map(SessionEntry::message).toList(), List.of());
            for (var operation : closure.operations()) {
                var receipt = contextCommand(original, operation.operation());
                if (receipt == null) throw rejected("MATERIAL_UNAVAILABLE");
                commands.put(operation.operation(), receipt);
                var single = new LocalContextLineage.Closure(closure.claims(), List.of(operation), closure.rootMaterialRefs());
                var fence = original.contextWork.memorySourceFence(single);
                fence.requireCurrent(original.now());
                dependencies.put(operation.operation(), new ContextDependency(operation, fence, original.clock));
            }
        }
        var tools = new LinkedHashMap<String, AgentSession.ToolProvenance>();
        if (prior != null) tools.putAll(prior.tools);
        original.turns.values().forEach(t -> tools.putAll(t.toolSources));
        var checks = new ArrayList<Runnable>();
        if (prior != null) checks.addAll(prior.currentChecks);
        checks.add(sourceRead);
        if (original.childWork != null) checks.addAll(original.childWork.forkChecks(entries));
        checks.forEach(Runnable::run);
        var publicSource = ForkSource.of(original.publicRef, request.selection(), original.historyHead, original.revision, retained);
        var history = InternalMaterialCodec.encode(Map.of("schema", "cfa.local-fork-source/1",
                "coordinates", "LOCAL_SESSION_MESSAGE_SEQUENCE", "depth", Integer.toString(depth), "facts", facts,
                "ancestor", prior == null ? List.of() : List.of(prior.manifest.digest()),
                "contextRoots", dependencies.values().stream().map(d -> d.operation().sourceManifestRef()).toList()), 8_388_608);
        var manifest = InternalMaterialCodec.encode(Map.of("schema", "cfa.fork-source/1",
                "storage", "LOCAL_SESSION_JOURNAL", "sourceViewRef", publicSource.viewRef(),
                "historyRef", history.digest()), 4096);
        var evidence = new LinkedHashMap<String, byte[]>();
        if (original.memory != null || original.contextWork != null)
            evidence.putAll(LocalContextLineage.retainedMaterials(original, entries.stream().map(SessionEntry::message).toList()));
        if (prior != null) {
            // Ancestor manifests are immutable source identities, not execution obligations.
            for (var ref : prior.manifestRefs()) {
                byte[] value = original.privateEvidence.get(ref);
                if (value == null || !LocalMemorySources.bytesDigest(value).equals(ref)) throw rejected("MATERIAL_UNAVAILABLE");
                evidence.put(ref, value.clone());
            }
        }
        evidence.put(history.digest(), history.bytes()); evidence.put(manifest.digest(), manifest.bytes());
        long materialBytes = evidence.values().stream().mapToLong(v -> v.length).sum();
        long messageBytes = InternalMaterialCodec.encode(Map.of("messages",
                AgentObservationCodec.encodeMessages(entries.stream().map(SessionEntry::message).toList())), 8_388_608).byteLength();
        if (Math.addExact(materialBytes, messageBytes) > bounds.maxSourceBytes()) throw rejected("PRECONDITION_FAILED");
        long initialReserve = 8192L + 4096L * targetProfile.value().limits().session().maxAcceptedTurns();
        if (materialBytes + initialReserve > 16_777_216) throw rejected("PRECONDITION_FAILED");
        complete.removeIf(head -> head > retained);
        return new LocalSessionForks(publicSource, depth, entries, observed, origins, lineage, evidence,
                commands, dependencies, tools, checks, complete, manifest);
    }

    static CommandReceipt contextCommand(AgentSession session, CommandRef ref) {
        if (session.publicRef.scope().equals(ref.scope())) return session.commands.values().stream()
                .map(c -> c.original).filter(c -> c.commandRef().equals(ref)).findFirst().orElse(null);
        return session.forkOrigin == null ? null : session.forkOrigin.contextCommands.get(ref);
    }

    void install(AgentSession target) {
        synchronized (target.lock) {
            if (!target.committed.isEmpty() || !target.commands.isEmpty() || target.forkOrigin != null)
                throw new IllegalStateException("Target Session has already been published");
            target.journal.append(target.id(), 0, entries).toCompletableFuture().join();
            for (var item : evidence.entrySet()) {
                var old = target.privateEvidence.putIfAbsent(item.getKey(), item.getValue().clone());
                if (old != null && !Arrays.equals(old, item.getValue())) throw new IllegalStateException("Source material conflict");
                if (old == null) target.reserveMemoryEvidence(item.getValue().length);
            }
            target.committed.addAll(entries); target.committedAt.putAll(observed);
            target.memoryLineage.putAll(lineage); target.historyHead = entries.size(); target.forkOrigin = this;
        }
    }

    private List<String> manifestRefs() {
        var refs = new ArrayList<String>();
        for (var item : evidence.entrySet()) {
            var value = io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(item.getValue(), 8_388_608).root().members().get("schema");
            if (value instanceof io.github.ohyusu.longo.protocol.json.RawJsonValue.StringValue schema
                    && (schema.value().equals("cfa.fork-source/1") || schema.value().equals("cfa.local-fork-source/1"))) refs.add(item.getKey());
        }
        return List.copyOf(refs);
    }
    void verify(AgentSession target) {
        for (var ref : manifestRefs()) {
            byte[] retained = target.privateEvidence.get(ref);
            if (retained == null || !LocalMemorySources.bytesDigest(retained).equals(ref)
                    || !Arrays.equals(retained, evidence.get(ref))) throw rejected("MATERIAL_UNAVAILABLE");
        }
        var stored = target.privateEvidence.get(manifest.digest());
        if (stored == null || !Arrays.equals(stored, manifest.bytes())
                || target.committed.size() < entries.size()
                || !target.committed.subList(0, entries.size()).equals(entries)) throw rejected("MATERIAL_UNAVAILABLE");
        var body = io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(stored,4096).root();
        if (!body.members().keySet().equals(Set.of("schema","storage","sourceViewRef","historyRef"))) throw rejected("MATERIAL_UNAVAILABLE");
        String historyRef = text(body, "historyRef");
        if (!text(body,"schema").equals("cfa.fork-source/1") || !text(body,"storage").equals("LOCAL_SESSION_JOURNAL")
                || !text(body,"sourceViewRef").equals(source.viewRef())) throw rejected("MATERIAL_UNAVAILABLE");
        byte[] history = target.privateEvidence.get(historyRef);
        if (history == null || !LocalMemorySources.bytesDigest(history).equals(historyRef)
                || !Arrays.equals(history,evidence.get(historyRef))) throw rejected("MATERIAL_UNAVAILABLE");
    }
    private static String text(io.github.ohyusu.longo.protocol.json.RawJsonValue.ObjectValue o,String key) {
        var value=o.members().get(key);
        if (value instanceof io.github.ohyusu.longo.protocol.json.RawJsonValue.StringValue s) return s.value();
        throw rejected("MATERIAL_UNAVAILABLE");
    }
    void requireCurrent() { currentChecks.forEach(Runnable::run); }
    private static SessionCommandRejectedException rejected(String code) { return new SessionCommandRejectedException(code); }
}
