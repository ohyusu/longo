package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.MemoryClaimVersion;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.harness.step.ContextOperationEvidence;
import io.github.ohyusu.longo.harness.step.MessageSourceLineage;
import io.github.ohyusu.longo.harness.step.OmittedSourceMessage;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import io.github.ohyusu.longo.protocol.decode.MemoryReader;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Verifies original retained provenance only; it neither grants permission nor checks current sources. */
final class LocalContextLineage {
    private static final int MAX_NODES = 65_536;
    private static final int MAX_EDGES = 262_144;
    private static final int MAX_BYTES = 4_194_304;
    private LocalContextLineage() {}

    /** Operations are dependency representatives, not a replacement for retained adoption history. */
    record Closure(List<MemoryClaimVersion> claims, List<ContextOperationEvidence> operations,
            List<String> rootMaterialRefs) {
        Closure {
            claims = List.copyOf(claims);
            operations = List.copyOf(operations);
            rootMaterialRefs = List.copyOf(rootMaterialRefs);
        }
    }

    static Closure freeze(AgentSession session, List<AgentMessage> messages,
            List<MemoryClaimVersion> additionalClaims) {
        Objects.requireNonNull(session);
        synchronized (session.lock) {
            return guarded(() -> {
                Walker walk = new Walker(session);
                walk.addClaims(List.copyOf(additionalClaims));
                if (messages.size() > MAX_NODES) throw unavailable();
                Set<MessageId> seen = new HashSet<>();
                for (AgentMessage message : List.copyOf(messages)) {
                    if (!seen.add(message.id())) throw unavailable();
                    if (message.role() == MessageRole.SYSTEM) continue;
                    SessionEntry entry = walk.entries.get(message.id());
                    if (entry == null || !entry.message().equals(message)) throw unavailable();
                    var lineage = walk.owned(entry);
                    walk.roots.add(lineage.value().materialRef());
                    walk.visit(lineage.value().materialRef(), true);
                }
                return walk.result();
            });
        }
    }

    /** Exact retained proof closure for a fork; unrelated later materials never enter its prefix. */
    static Map<String, byte[]> retainedMaterials(AgentSession session, List<AgentMessage> messages) {
        synchronized (session.lock) {
            return guarded(() -> {
                Walker walk = new Walker(session);
                for (var message : List.copyOf(messages)) {
                    if (message.role() == MessageRole.SYSTEM) continue;
                    var entry = walk.entries.get(message.id());
                    if (entry == null || !entry.message().equals(message)) throw unavailable();
                    walk.visit(walk.owned(entry).value().materialRef(), true);
                }
                var refs = new LinkedHashSet<>(walk.states.keySet());
                for (var operation : walk.operations.values()) {
                    refs.add(operation.candidateMaterialRef()); refs.add(operation.sourceManifestRef());
                }
                var result = new LinkedHashMap<String, byte[]>();
                for (var ref : refs) result.put(ref, walk.bytes(ref).clone());
                return Map.copyOf(result);
            });
        }
    }

    /**
     * Accepts current owner-minted typed evidence, which need not be retained yet. The caller must
     * retain its exact bytes before publishing a manifest containing the returned root reference.
     */
    static Closure fromEvidence(AgentSession session, StepSourceEvidence evidence) {
        Objects.requireNonNull(session);
        synchronized (session.lock) {
            return guarded(() -> {
                Walker walk = new Walker(session);
                var material = InternalMaterialCodec.encode(Objects.requireNonNull(evidence).fields(), MAX_BYTES);
                byte[] prior = session.privateEvidence.get(material.digest());
                if (prior != null && !Arrays.equals(prior, material.bytes())) throw unavailable();
                walk.inline.put(material.digest(), material.bytes());
                walk.roots.add(material.digest());
                walk.visit(material.digest(), false);
                return walk.result();
            });
        }
    }

    private static <T> T guarded(Supplier<T> action) {
        try { return action.get(); }
        catch (SessionAppendRejectedException classified) { throw classified; }
        catch (RuntimeException malformed) { throw unavailable(); }
    }

    private record Edge(String ref, boolean lineage) {}
    private record Visit(String ref, boolean lineage, boolean exit) {}
    private record OperationKey(CommandRef command, String candidate, String manifest) {}

    private static final class Walker {
        final AgentSession session;
        final Map<MessageId, SessionEntry> entries = new LinkedHashMap<>();
        final Map<Long, SessionEntry> sequences = new HashMap<>();
        // Successful original proofs are reusable only within this locked traversal.
        final Map<MessageId, LocalMemorySources.OwnedLineage> verifiedLineages = new HashMap<>();
        final Map<String, byte[]> inline = new HashMap<>();
        final Map<String, Boolean> kinds = new HashMap<>();
        final Map<String, Integer> states = new HashMap<>();
        final Map<String, Long> historyHeads = new HashMap<>();
        final Set<MemoryClaimVersion> claims = new LinkedHashSet<>();
        final Map<OperationKey, ContextOperationEvidence> operations = new LinkedHashMap<>();
        final Map<CommandRef, OperationKey> operationIdentities = new HashMap<>();
        final Set<String> roots = new LinkedHashSet<>();
        int edges;

        Walker(AgentSession session) {
            this.session = session;
            for (SessionEntry entry : session.committed) {
                if (entries.putIfAbsent(entry.message().id(), entry) != null
                        || sequences.putIfAbsent(entry.sequence(), entry) != null) throw unavailable();
            }
        }

        Closure result() { return new Closure(List.copyOf(claims), List.copyOf(operations.values()), List.copyOf(roots)); }
        void addClaims(List<MemoryClaimVersion> values) {
            for (MemoryClaimVersion value : values) {
                claims.add(Objects.requireNonNull(value));
                if (claims.size() > 128) throw unavailable();
            }
        }

        LocalMemorySources.OwnedLineage owned(SessionEntry entry) {
            var messageId = entry.message().id();
            var verified = verifiedLineages.get(messageId);
            if (verified != null) return verified;
            var index = session.memoryLineage.get(messageId);
            if (index == null) throw unavailable();
            LocalMemorySources.verify(session, entry, index);
            verifiedLineages.put(messageId, index);
            return index;
        }

        String messageDigest(SessionEntry entry) {
            var verified = verifiedLineages.get(entry.message().id());
            return verified == null ? SourceMessageDigests.messageDigest(entry.message())
                    : verified.value().messageDigest();
        }

        byte[] bytes(String ref) {
            WireScalars.digest(ref, "sourceMaterialRef");
            byte[] value = inline.containsKey(ref) ? inline.get(ref) : session.privateEvidence.get(ref);
            if (value == null || value.length == 0 || value.length > MAX_BYTES
                    || !LocalMemorySources.bytesDigest(value).equals(ref)) throw unavailable();
            return value;
        }

        void visit(String first, boolean lineage) {
            var pending = new ArrayDeque<Visit>();
            pending.push(new Visit(first, lineage, false));
            while (!pending.isEmpty()) {
                Visit next = pending.pop();
                if (next.exit()) { states.put(next.ref(), 2); continue; }
                Boolean oldKind = kinds.putIfAbsent(next.ref(), next.lineage());
                if (oldKind != null && oldKind != next.lineage()) throw unavailable();
                int state = states.getOrDefault(next.ref(), 0);
                if (state == 1) throw unavailable();
                if (state == 2) continue;
                if (states.size() >= MAX_NODES) throw unavailable();
                states.put(next.ref(), 1);
                List<Edge> children = next.lineage() ? readLineage(next.ref()) : readEvidence(next.ref());
                edges = Math.addExact(edges, children.size());
                if (edges > MAX_EDGES) throw unavailable();
                pending.push(new Visit(next.ref(), next.lineage(), true));
                for (int i = children.size() - 1; i >= 0; i--) {
                    Edge child = children.get(i);
                    pending.push(new Visit(child.ref(), child.lineage(), false));
                }
            }
        }

        List<Edge> readLineage(String ref) {
            byte[] retained = bytes(ref);
            var object = StrictJsonReader.read(retained, MAX_BYTES).root();
            exact(object, "schema", "sessionRef", "sequence", "runId", "messageDigest", "sourceEvidenceRef");
            if (!text(object, "schema").equals("cfa.owned-message-source/1")) throw unavailable();
            var target = object(object, "sessionRef");
            exact(target, "scope", "sessionId");
            SessionEntry entry = sequences.get(WireScalars.parsePositiveCount(text(object, "sequence"), "sequence"));
            var origin = entry == null || session.forkOrigin == null ? session.publicRef
                    : session.forkOrigin.origins.getOrDefault(entry.message().id(), session.publicRef);
            if (!text(target, "scope").equals(origin.scope())
                    || !text(target, "sessionId").equals(origin.sessionId())) throw unavailable();
            if (entry == null || !entry.runId().value().equals(text(object, "runId"))
                    || !messageDigest(entry).equals(text(object, "messageDigest"))) throw unavailable();
            var index = owned(entry);
            String source = text(object, "sourceEvidenceRef");
            if (!index.value().materialRef().equals(ref) || !index.sourceEvidenceRef().equals(source)
                    || !Arrays.equals(retained, LocalMemorySources.lineageMaterial(session, entry, source).bytes())) throw unavailable();
            addClaims(index.value().claims());
            long ancestorHead = historyHeads.computeIfAbsent(source, key -> {
                var sourceObject = StrictJsonReader.read(bytes(key), MAX_BYTES).root();
                long head = 0;
                for (var raw : array(sourceObject, "history")) {
                    var history = object(raw);
                    SessionEntry ancestor = entries.get(MessageId.of(text(history, "messageId")));
                    if (ancestor == null) throw unavailable();
                    head = Math.max(head, ancestor.sequence());
                }
                return head;
            });
            if (ancestorHead >= entry.sequence()) throw unavailable();
            return List.of(new Edge(source, false));
        }

        List<Edge> readEvidence(String ref) {
            byte[] retained = bytes(ref);
            var object = StrictJsonReader.read(retained, MAX_BYTES).root();
            if (!text(object, "format").equals("cfa.step-source/1")) throw unavailable();
            exact(object, "format", "claims", "sources", "history", "omitted", "operations");
            var directClaims = array(object, "claims").stream().map(v -> MemoryReader.version(object(v))).toList();
            var sources = array(object, "sources").stream().map(v -> MemoryReader.binding(object(v))).toList();
            var history = new ArrayList<MessageSourceLineage>();
            var omitted = new ArrayList<OmittedSourceMessage>();
            var operationFacts = new ArrayList<ContextOperationEvidence>();
            var children = new ArrayList<Edge>();
            for (var value : array(object, "history")) {
                var h = object(value);
                exact(h, "messageId", "messageDigest", "materialRef", "claims");
                var fact = new MessageSourceLineage(MessageId.of(text(h, "messageId")), text(h, "messageDigest"),
                        text(h, "materialRef"), array(h, "claims").stream().map(v -> MemoryReader.version(object(v))).toList(), true, false);
                verifyHistory(fact);
                history.add(fact);
                children.add(new Edge(fact.materialRef(), true));
            }
            for (var value : array(object, "omitted")) {
                var h = object(value);
                exact(h, "messageId", "messageDigest", "materialRef", "reasonCode");
                var fact = new OmittedSourceMessage(MessageId.of(text(h, "messageId")), text(h, "messageDigest"),
                        text(h, "materialRef"), text(h, "reasonCode"));
                // Omitted history proves deletion, not dependency. Verify its original root without
                // inheriting invalidated claims or operations into the retained projection.
                SessionEntry entry = entries.get(fact.messageId());
                if (entry == null || !messageDigest(entry).equals(fact.messageDigest())
                        || !owned(entry).value().materialRef().equals(fact.materialRef())) throw unavailable();
                omitted.add(fact);
            }
            for (var value : array(object, "operations")) operationFacts.add(operation(object(value)));
            var reconstructed = new StepSourceEvidence(directClaims, sources, history, omitted, operationFacts);
            if (!Arrays.equals(retained, InternalMaterialCodec.encode(reconstructed.fields(), MAX_BYTES).bytes())) throw unavailable();
            addClaims(directClaims);
            for (var source : sources) addClaims(source.inheritedClaims());
            for (var operation : operationFacts) addOperation(operation);
            return children;
        }

        void verifyHistory(MessageSourceLineage fact) {
            SessionEntry entry = entries.get(fact.messageId());
            if (entry == null || !messageDigest(entry).equals(fact.messageDigest())) throw unavailable();
            var actual = owned(entry).value();
            if (!actual.materialRef().equals(fact.materialRef()) || !actual.claims().equals(fact.claims())) throw unavailable();
        }

        void addOperation(ContextOperationEvidence operation) {
            var command = LocalSessionForks.contextCommand(session, operation.operation());
            if (command == null || command.kind() != CommandReceipt.Kind.PREPARE_CONTEXT
                    || !(command.result() instanceof CommandReceipt.ContextWorkAccepted accepted)
                    || !accepted.originTurn().sessionRef().scope().equals(operation.operation().scope())
                    || !accepted.kind().name().equals(operation.kind().name())) throw unavailable();
            var key = new OperationKey(operation.operation(), operation.candidateMaterialRef(), operation.sourceManifestRef());
            var prior = operationIdentities.putIfAbsent(operation.operation(), key);
            if (prior != null && !prior.equals(key)) throw unavailable();
            var previous = operations.putIfAbsent(key, operation);
            if (previous != null && (previous.kind() != operation.kind()
                    || !previous.sourceMessageDigests().equals(operation.sourceMessageDigests()))) throw unavailable();
            if (operations.size() > 64) throw unavailable();
        }
    }

    private static ContextOperationEvidence operation(RawJsonValue.ObjectValue value) {
        exact(value, "kind", "operation", "candidateMaterialRef", "sourceManifestRef", "contextRevision",
                "projectedMessageId", "projectedMessageDigest", "sourceMessageDigests");
        var command = object(value, "operation");
        exact(command, "scope", "commandId");
        return new ContextOperationEvidence(ContextOperationEvidence.Kind.valueOf(text(value, "kind")),
                CommandRef.of(text(command, "scope"), text(command, "commandId")), text(value, "candidateMaterialRef"),
                text(value, "sourceManifestRef"), WireScalars.parsePositiveCount(text(value, "contextRevision"), "contextRevision"),
                MessageId.of(text(value, "projectedMessageId")), text(value, "projectedMessageDigest"),
                array(value, "sourceMessageDigests").stream().map(LocalContextLineage::string).toList());
    }

    private static void exact(RawJsonValue.ObjectValue object, String... keys) {
        if (!object.members().keySet().equals(Set.of(keys))) throw unavailable();
    }
    private static RawJsonValue required(RawJsonValue.ObjectValue object, String key) {
        RawJsonValue value = object.members().get(key);
        if (value == null) throw unavailable();
        return value;
    }
    private static RawJsonValue.ObjectValue object(RawJsonValue value) {
        if (value instanceof RawJsonValue.ObjectValue object) return object;
        throw unavailable();
    }
    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue object, String key) { return object(required(object, key)); }
    private static String string(RawJsonValue value) {
        if (value instanceof RawJsonValue.StringValue text) return text.value();
        throw unavailable();
    }
    private static String text(RawJsonValue.ObjectValue object, String key) { return string(required(object, key)); }
    private static List<RawJsonValue> array(RawJsonValue.ObjectValue object, String key) {
        if (required(object, key) instanceof RawJsonValue.ArrayValue values) return values.elements();
        throw unavailable();
    }
    private static SessionAppendRejectedException unavailable() {
        return new SessionAppendRejectedException("context.provenance-unavailable", "Original Context lineage cannot be established");
    }
}
