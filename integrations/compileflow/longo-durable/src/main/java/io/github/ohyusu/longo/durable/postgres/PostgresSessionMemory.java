package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/** Original-command participant. Caller owns the transaction, Session head and all prior Context locks. */
final class PostgresSessionMemory {
    @FunctionalInterface interface CurrentSources {
        /** Pure check of already locked authority; must not acquire another lock or perform external I/O. */
        void requireCurrent(Connection connection, PostgresMemorySource source, Instant at) throws SQLException;
    }
    @FunctionalInterface interface CommandCommit {
        void store(Connection connection, TrustedOwner owner, String key, CommandReceipt receipt,
                CanonicalMaterial intent, SessionRef session) throws SQLException;
    }
    record Inspection(long scopeRevision, List<MemoryClaimVersion> exactVersions, List<PostgresMemorySource> originalSources) {
        Inspection { exactVersions = List.copyOf(exactVersions); originalSources = List.copyOf(originalSources); }
    }
    record Locked(MemoryScopeRef scope, PostgresMemoryState state) {}
    record Selection(long scopeRevision, List<MemoryClaim> claims, List<MemorySourceBinding> sources,
            List<PostgresMemorySource> originalSources) {
        Selection { claims = List.copyOf(claims); sources = List.copyOf(sources); originalSources = List.copyOf(originalSources); }
    }
    static final class Refused extends RuntimeException {
        private final String code;
        Refused(String code) { super(code); this.code = code; }
        String code() { return code; }
    }
    static Refused refused(String code) { return new Refused(code); }
    private final String domain;
    private final SessionContractSettings settings;
    PostgresSessionMemory(String executionScope, SessionContractSettings settings) {
        domain = WireScalars.opaqueRef(executionScope, "executionScope"); this.settings = Objects.requireNonNull(settings);
    }

    MemoryScopeRef bind(Connection c, TrustedOwner owner, SessionRef target) throws SQLException {
        transaction(c); Row head = session(c, owner, target);
        if (head.number("max_memory_contributions") != 128 || head.number("max_memory_revocations") != 256) throw fail(Reason.UNSUPPORTED);
        Row originalDomain = one(c, "SELECT transaction_domain_ref,content_tenant,schema_contract FROM cfa_durable_application_domain WHERE scope_id=?", domain);
        if (!settings.storageNamespaceRef().equals(originalDomain.text("content_tenant"))) throw fail(Reason.INTEGRITY_FAILURE);
        var actor = InternalMaterialCodec.encode(Map.of("issuerId", owner.actor().issuerId(), "subjectId", owner.actor().subjectId(), "kind", owner.actor().kind().name()), 16384);
        var identity = InternalMaterialCodec.encode(Map.of("schema", "cfa.memory-scope-identity/1", "domain", domain,
                "transactionDomain", originalDomain.text("transaction_domain_ref"), "storageNamespace", originalDomain.text("content_tenant"),
                "protocol", originalDomain.text("schema_contract"), "ownerBindingRef", owner.ownerBindingRef(),
                "actor", Map.of("issuerId", owner.actor().issuerId(), "subjectId", owner.actor().subjectId(), "kind", owner.actor().kind().name())), 32768);
        String memory = "memory_" + identity.digest().substring(7); Instant at = now(c);
        update(c, "INSERT INTO cfa_durable_scope_identity(scope_ref,scope_kind,scope_id,registered_at) VALUES(?,'MEMORY',?,?) ON CONFLICT DO NOTHING", memory, domain, at);
        update(c, "INSERT INTO cfa_durable_memory_scope(memory_scope_ref,scope_id,owner_binding_ref,actor_ref,actor_bytes,created_at) VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING",
                memory, domain, raw(owner.ownerBindingRef()), raw(actor.digest()), actor.bytes(), at);
        Row actual = one(c, "SELECT * FROM cfa_durable_memory_scope WHERE scope_id=? AND owner_binding_ref=? AND actor_ref=?", domain, raw(owner.ownerBindingRef()), raw(actor.digest()));
        if (!memory.equals(actual.text("memory_scope_ref")) || !Arrays.equals(actor.bytes(), actual.bytes("actor_bytes"))) throw fail(Reason.INTEGRITY_FAILURE);
        Row registered = one(c, "SELECT * FROM cfa_durable_scope_identity WHERE scope_ref=?", memory);
        if (!domain.equals(registered.text("scope_id")) || !"MEMORY".equals(registered.text("scope_kind")) || registered.value("retired_at") != null) throw fail(Reason.INTEGRITY_FAILURE);
        if (!identity.digest().equals(PostgresSessionMaterials.retain(c, settings, memory, "MEMORY_SCOPE", memory, "cfa.memory-scope-identity/1", identity.bytes()))) throw fail(Reason.INTEGRITY_FAILURE);
        update(c, "INSERT INTO cfa_durable_memory_session(scope_id,session_id,memory_scope_ref) VALUES(?,?,?) ON CONFLICT DO NOTHING", domain, target.sessionId(), memory);
        return scope(c, owner, target);
    }
    MemoryScopeRef scope(Connection c, TrustedOwner owner, SessionRef target) throws SQLException {
        transaction(c); session(c, owner, target);
        Row row = one(c, "SELECT m.* FROM cfa_durable_memory_session s JOIN cfa_durable_memory_scope m ON m.memory_scope_ref=s.memory_scope_ref AND m.scope_id=s.scope_id WHERE s.scope_id=? AND s.session_id=?", domain, target.sessionId());
        var actor = InternalMaterialCodec.encode(Map.of("issuerId", owner.actor().issuerId(), "subjectId", owner.actor().subjectId(), "kind", owner.actor().kind().name()), 16384);
        if (!raw(owner.ownerBindingRef()).equals(row.text("owner_binding_ref")) || !raw(actor.digest()).equals(row.text("actor_ref")) || !Arrays.equals(actor.bytes(), row.bytes("actor_bytes"))) throw fail(Reason.NOT_FOUND);
        return new MemoryScopeRef(row.text("memory_scope_ref"));
    }
    Inspection inspect(Connection c, MemoryScopeRef memory, Collection<MemoryClaimVersion> exactVersions) throws SQLException {
        transaction(c); var state = replay(c, readScope(c, memory, false), false);
        var versions = List.copyOf(exactVersions); if (versions.size() > 128 || new HashSet<>(versions).size() != versions.size()) throw refused("memory.source-closure-capacity");
        return new Inspection(state.revision, versions, state.inspect(versions));
    }
    Inspection inspectAll(Connection c, MemoryScopeRef memory) throws SQLException {
        transaction(c); var state = replay(c, readScope(c, memory, false), false);
        return new Inspection(state.revision, List.copyOf(state.claims.keySet()), state.sources.values().stream().map(PostgresMemoryState.Source::evidence).toList());
    }
    Locked lock(Connection c, MemoryScopeRef memory) throws SQLException {
        transaction(c); return new Locked(memory, replay(c, readScope(c, memory, true), true));
    }
    Selection selection(Connection c, Locked locked, Collection<MemoryClaimVersion> exactVersions, Instant at, CurrentSources current) throws SQLException {
        transaction(c); var versions = List.copyOf(exactVersions); if (versions.size() > 128 || new HashSet<>(versions).size() != versions.size()) throw refused("memory.source-closure-capacity");
        var state = locked.state(); state.requireCurrent(versions, at); var original = state.inspect(versions);
        for (var source : original) current.requireCurrent(c, source, at);
        return new Selection(state.revision, versions.stream().map(v -> state.claims.get(v).value()).toList(), state.bindings(versions, at), original);
    }
    CommandReceipt contribute(Connection c, TrustedOwner owner, String key, ContributeMemory input,
            CanonicalMaterial intent, EffectiveProfile profile, Instant ignoredNow, List<PostgresMemorySource> resolved,
            CurrentSources current, CommandCommit commands) throws SQLException {
        transaction(c); Row head = session(c, owner, input.target()); requireIntent(owner, input, intent);
        limits(profile, head, EffectiveProfile.Action.CONTRIBUTE_MEMORY); requireOpen(head, false);
        MemoryScopeRef memory = scope(c, owner, input.target()); var request = input.request();
        if (!memory.equals(request.scope())) throw refused("memory.revision-conflict");
        Locked locked = lock(c, memory); var state = locked.state(); Instant at = now(c);
        if (resolved.size() != request.sources().size() || !resolved.stream().map(PostgresMemorySource::source).toList().equals(request.sources())) throw refused("memory.provenance-unavailable");
        CommandRef command = CommandRef.of(input.target().scope(), UUID.randomUUID().toString());
        MemoryClaimRef claimRef = request.expected().map(MemoryClaimVersion::claim).orElseGet(() -> new MemoryClaimRef(memory, command));
        long revision = 1;
        if (request.expected().isPresent()) {
            var old = request.expected().orElseThrow(); if (!old.equals(state.latest.get(claimRef)) || !state.claims.containsKey(old)) throw refused("memory.revision-conflict"); revision = old.revision() + 1;
        }
        var bindings = new ArrayList<MemorySourceBinding>();
        for (var source : resolved) {
            var old = state.sources.get(source.source());
            if (old != null && (old.revocation() != null || !old.evidence().equals(source))) throw refused("memory.source-invalidated");
            if (source.inheritedClaims().stream().anyMatch(v -> v.claim().equals(claimRef))) throw refused("memory.source-invalidated");
            state.requireCurrent(source.inheritedClaims(), at);
            for (var ancestor : state.inspect(source.inheritedClaims())) current.requireCurrent(c, ancestor, at);
            current.requireCurrent(c, source, at); bindings.add(source.binding(old == null ? 1 : old.revision()));
        }
        var material = MemoryCodec.claimMaterial(claimRef, revision, request.kind(), request.text(), request.validFrom(), request.validUntil(), at, command, bindings);
        var claim = new MemoryClaim(new MemoryClaimVersion(claimRef, revision, material.digest()), request.kind(), request.text(), request.validFrom(), request.validUntil(), at, command, bindings);
        var receipt = CommandReceipt.of(command, CommandReceipt.Kind.CONTRIBUTE_MEMORY, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.digest()), head.number("revision") + 1, at, profile,
                new CommandReceipt.MemoryClaimCommitted(input.target(), claim, state.revision + 1));
        var proposed = state.copy(); proposed.replay(receipt, resolved); proposed.response(input.target(), at, Map.of());
        commit(c, owner, key, input.target(), intent, receipt, resolved, locked, proposed, commands); return receipt;
    }
    CommandReceipt revoke(Connection c, TrustedOwner owner, String key, RevokeMemorySource input,
            CanonicalMaterial intent, EffectiveProfile profile, Instant ignoredNow, PostgresMemorySource resolved,
            CurrentSources current, CommandCommit commands) throws SQLException {
        transaction(c); Row head = session(c, owner, input.target()); requireIntent(owner, input, intent);
        limits(profile, head, EffectiveProfile.Action.REVOKE_MEMORY_SOURCE); requireOpen(head, true);
        MemoryScopeRef memory = scope(c, owner, input.target()); var request = input.request();
        if (!memory.equals(request.scope())) throw refused("memory.revision-conflict");
        Locked locked = lock(c, memory); var state = locked.state(); var old = state.sources.get(request.source());
        if ((old == null ? 0 : old.revision()) != request.expectedSourceRevision() || old != null && old.revocation() != null) throw refused("memory.revision-conflict");
        if (!request.source().equals(resolved.source()) || old != null && !old.evidence().equals(resolved)) throw refused("memory.provenance-unavailable");
        // Historical source proof is required, but a source already invalidated outside Memory may still be revoked.
        Instant at = now(c); var command = CommandRef.of(input.target().scope(), UUID.randomUUID().toString());
        var receipt = CommandReceipt.of(command, CommandReceipt.Kind.REVOKE_MEMORY_SOURCE, IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.digest()), head.number("revision") + 1, at, profile,
                new CommandReceipt.MemorySourceRevoked(input.target(), memory, resolved.source(), resolved.materialRef(), old == null ? 1 : old.revision() + 1, state.revision + 1));
        var proposed = state.copy(); proposed.replay(receipt, List.of(resolved)); proposed.response(input.target(), at, Map.of());
        commit(c, owner, key, input.target(), intent, receipt, List.of(resolved), locked, proposed, commands); return receipt;
    }
    MemoryScopeResponse observe(Connection c, TrustedOwner owner, SessionRef target, CurrentSources current) throws SQLException {
        owner.require(TrustedOwner.Action.READ); var memory = scope(c, owner, target); var state = lock(c, memory).state(); Instant at = now(c);
        var failures = new LinkedHashMap<MemorySourceRef, String>();
        for (var source : state.sources.values()) {
            try { current.requireCurrent(c, source.evidence(), at); }
            catch (Refused refused) { failures.put(source.original().source(), refused.code()); }
        }
        owner.require(TrustedOwner.Action.READ); return state.response(target, at, failures);
    }

    private void commit(Connection c, TrustedOwner owner, String key, SessionRef session, CanonicalMaterial intent,
            CommandReceipt receipt, List<PostgresMemorySource> resolved, Locked locked, PostgresMemoryState proposed,
            CommandCommit commands) throws SQLException {
        var memory = locked.scope().value(); var command = receipt.commandRef().commandId();
        var descriptors = new LinkedHashMap<String, PostgresMemorySource.Material>();
        for (var source : resolved) for (var descriptor : source.retainedMaterials()) {
            var old = descriptors.putIfAbsent(descriptor.ref(), descriptor); if (old != null && !old.equals(descriptor)) throw fail(Reason.INTEGRITY_FAILURE);
        }
        long bytes = 0;
        for (var descriptor : descriptors.values()) {
            byte[] original = PostgresSessionMaterials.read(c, settings, descriptor.ref(), descriptor.schema());
            bytes += retain(c, memory, command, descriptor.schema(), original, descriptor.ref());
        }
        var encoded = CommandReceiptCodec.encode(receipt); var roots = sourceEvidence(resolved);
        var evidence = roots.get(0);
        bytes += retain(c, memory, command, CommandIntentCodec.INTENT_VERSION, intent.bytes(), intent.digest());
        bytes += retain(c, memory, command, "cfa.command-receipt/1", encoded.bytes(), encoded.digest());
        for (var root : roots) {
            bytes += retain(c, memory, command, PostgresMemorySource.SCHEMA, root.bytes(), root.digest());
        }
        if (receipt.result() instanceof CommandReceipt.MemoryClaimCommitted result) {
            var claim = result.claim(); var material = MemoryCodec.claimMaterial(claim.version().claim(), claim.version().revision(), claim.kind(), claim.text(), claim.validFrom(), claim.validUntil(), claim.recordedAt(), claim.contribution(), claim.sources());
            bytes += retain(c, memory, command, "cfa.memory-claim/1", material.bytes(), material.digest());
        }
        Row member = one(c, "SELECT retained_bytes FROM cfa_durable_memory_session WHERE scope_id=? AND session_id=?", domain, session.sessionId());
        if (bytes > receipt.effectiveProfile().value().limits().memory().orElseThrow().maxRetainedEvidenceBytesPerSession() - member.number("retained_bytes")) throw refused("memory.capacity-exceeded");
        commands.store(c, owner, key, receipt, intent, session);
        update(c, "INSERT INTO cfa_durable_memory_event(memory_scope_ref,memory_revision,scope_id,session_id,command_scope_ref,command_id,source_evidence_ref) VALUES(?,?,?,?,?,?,?)",
                memory, proposed.revision, domain, session.sessionId(), session.scope(), command, raw(evidence.digest()));
        for (var dependency : dependencies(c, locked.state(), resolved)) {
            update(c, "INSERT INTO cfa_durable_memory_source_dependency(memory_scope_ref,memory_revision,scope_id,source_scope_ref,source_session_id,source_release_ref) VALUES(?,?,?,?,?,?)",
                    memory, proposed.revision, domain, dependency.session().scope(), dependency.session().sessionId(), dependency.releaseRef());
        }
        for (var source : resolved) {
            String sourceKey = raw(MemoryCodec.sourceIdentity(source.source())); var next = proposed.sources.get(source.source()); var previous = locked.state().sources.get(source.source());
            var one = PostgresMemorySource.encode(List.of(source));
            if (previous == null) update(c, "INSERT INTO cfa_durable_memory_source(memory_scope_ref,source_key,source_evidence_ref,source_revision,memory_revision,revocation_command_id) VALUES(?,?,?,?,?,?)", memory, sourceKey, raw(one.digest()), next.revision(), next.memoryRevision(), next.revocation() == null ? null : next.revocation().commandId());
            else if (next.revocation() != null && previous.revocation() == null) {
                if (update(c, "UPDATE cfa_durable_memory_source SET source_revision=?,memory_revision=?,revocation_command_id=? WHERE memory_scope_ref=? AND source_key=? AND source_revision=? AND revocation_command_id IS NULL", next.revision(), next.memoryRevision(), next.revocation().commandId(), memory, sourceKey, previous.revision()) != 1) throw refused("memory.revision-conflict");
            }
        }
        if (receipt.result() instanceof CommandReceipt.MemoryClaimCommitted result) {
            var version = result.claim().version(); String claimKey = claimKey(version.claim());
            update(c, "INSERT INTO cfa_durable_memory_claim(memory_scope_ref,claim_key,claim_revision,material_ref,memory_revision,command_id) VALUES(?,?,?,?,?,?)", memory, claimKey, version.revision(), raw(version.materialRef()), proposed.revision, command);
            if (version.revision() == 1) update(c, "INSERT INTO cfa_durable_memory_claim_head(memory_scope_ref,claim_key,claim_revision,material_ref) VALUES(?,?,?,?)", memory, claimKey, 1L, raw(version.materialRef()));
            else if (update(c, "UPDATE cfa_durable_memory_claim_head SET claim_revision=?,material_ref=? WHERE memory_scope_ref=? AND claim_key=? AND claim_revision=?", version.revision(), raw(version.materialRef()), memory, claimKey, version.revision() - 1) != 1) throw refused("memory.revision-conflict");
        }
        if (update(c, "UPDATE cfa_durable_memory_scope SET revision=?,contributions=?,revocations=?,retained_text_bytes=? WHERE memory_scope_ref=? AND revision=?", proposed.revision, proposed.contributions, proposed.revocations, proposed.textBytes, memory, locked.state().revision) != 1) throw refused("memory.revision-conflict");
        update(c, "UPDATE cfa_durable_memory_session SET retained_bytes=retained_bytes+? WHERE scope_id=? AND session_id=?", bytes, domain, session.sessionId());
        if (update(c, "UPDATE cfa_durable_session_head SET revision=?,accepted_command_count=accepted_command_count+1 WHERE scope_id=? AND session_id=? AND revision=?", receipt.admittedRevision(), domain, session.sessionId(), receipt.admittedRevision() - 1) != 1) throw fail(Reason.INTEGRITY_FAILURE);
        update(c, "INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_bytes,fact_digest) VALUES(?,?,?,?,?,?)", domain, session.sessionId(), receipt.admittedRevision(), receipt.kind().name(), encoded.bytes(), sha(encoded.bytes()));
    }
    private PostgresMemoryState replay(Connection c, Row row, boolean verifyMutable) throws SQLException {
        String memory = row.text("memory_scope_ref"); var state = new PostgresMemoryState(new MemoryScopeRef(memory));
        List<Row> events = rows(c, "SELECT e.*,d.receipt_bytes,d.receipt_digest,d.kind FROM cfa_durable_memory_event e JOIN cfa_durable_command d ON d.command_id=e.command_id AND d.scope_ref=e.command_scope_ref AND d.scope_id=e.scope_id AND d.owner_session_id=e.session_id WHERE e.memory_scope_ref=? AND e.memory_revision<=? ORDER BY e.memory_revision LIMIT 385", memory, row.number("revision"));
        if (events.size() != row.number("revision")) throw fail(Reason.INTEGRITY_FAILURE);
        for (var event : events) {
            byte[] bytes = event.bytes("receipt_bytes"); if (!sha(bytes).equals(event.text("receipt_digest"))) throw fail(Reason.INTEGRITY_FAILURE);
            CommandReceipt receipt;
            try { receipt = CommandReceiptReader.read(bytes); }
            catch (IllegalArgumentException malformed) { throw fail(Reason.INTEGRITY_FAILURE); }
            if (!receipt.commandRef().commandId().equals(event.text("command_id")) || !receipt.commandRef().scope().equals(event.text("command_scope_ref")) || !receipt.kind().name().equals(event.text("kind")) || event.number("memory_revision") != state.revision + 1) throw fail(Reason.INTEGRITY_FAILURE);
            requireRoot(c, memory, event.text("command_id"), "sha256:" + event.text("receipt_digest"), "cfa.command-receipt/1");
            requireRoot(c, memory, event.text("command_id"), "sha256:" + event.text("source_evidence_ref"), PostgresMemorySource.SCHEMA);
            List<PostgresMemorySource> original;
            byte[] originalBytes = PostgresSessionMaterials.read(c, settings, "sha256:" + event.text("source_evidence_ref"), PostgresMemorySource.SCHEMA);
            try { original = PostgresMemorySource.decode(originalBytes); }
            catch (IllegalArgumentException malformed) { throw fail(Reason.INTEGRITY_FAILURE); }
            for (var source : original) for (var descriptor : source.retainedMaterials()) requireRoot(c, memory, event.text("command_id"), descriptor.ref(), descriptor.schema());
            SessionRef sourceSession = receipt.result() instanceof CommandReceipt.MemoryClaimCommitted value ? value.sessionRef()
                    : ((CommandReceipt.MemorySourceRevoked) receipt.result()).sessionRef();
            if (!sourceSession.scope().equals(event.text("command_scope_ref")) || !sourceSession.sessionId().equals(event.text("session_id"))) throw fail(Reason.INTEGRITY_FAILURE);
            try {
                verifyDependencies(c, memory, event.number("memory_revision"), dependencies(c, state, original));
                state.replay(receipt, original);
            } catch (Refused | IllegalArgumentException inconsistent) { throw fail(Reason.INTEGRITY_FAILURE); }
        }
        if (state.revision != row.number("revision") || state.contributions != row.number("contributions") || state.revocations != row.number("revocations") || state.textBytes != row.number("retained_text_bytes")) throw fail(Reason.INTEGRITY_FAILURE);
        if (verifyMutable) verifyProjection(c, state);
        return state;
    }
    private void verifyProjection(Connection c, PostgresMemoryState state) throws SQLException {
        String memory = state.scope.value();
        var claims = rows(c, "SELECT * FROM cfa_durable_memory_claim WHERE memory_scope_ref=?", memory);
        var heads = rows(c, "SELECT * FROM cfa_durable_memory_claim_head WHERE memory_scope_ref=?", memory);
        var sources = rows(c, "SELECT * FROM cfa_durable_memory_source WHERE memory_scope_ref=?", memory);
        if (claims.size() != state.claims.size() || heads.size() != state.latest.size() || sources.size() != state.sources.size()) throw fail(Reason.INTEGRITY_FAILURE);
        for (var claim : state.claims.values()) {
            var version = claim.value().version();
            if (claims.stream().noneMatch(r -> r.text("claim_key").equals(claimKey(version.claim())) && r.number("claim_revision") == version.revision() && r.text("material_ref").equals(raw(version.materialRef())) && r.number("memory_revision") == claim.memoryRevision() && r.text("command_id").equals(claim.value().contribution().commandId()))) throw fail(Reason.INTEGRITY_FAILURE);
            requireRoot(c, memory, claim.value().contribution().commandId(), version.materialRef(), "cfa.memory-claim/1");
        }
        for (var version : state.latest.values()) if (heads.stream().noneMatch(r -> r.text("claim_key").equals(claimKey(version.claim())) && r.number("claim_revision") == version.revision() && r.text("material_ref").equals(raw(version.materialRef())))) throw fail(Reason.INTEGRITY_FAILURE);
        for (var source : state.sources.values()) {
            String key = raw(MemoryCodec.sourceIdentity(source.original().source())); String evidence = raw(PostgresMemorySource.encode(List.of(source.evidence())).digest());
            if (sources.stream().noneMatch(r -> r.text("source_key").equals(key) && r.text("source_evidence_ref").equals(evidence) && r.number("source_revision") == source.revision() && r.number("memory_revision") == source.memoryRevision() && Objects.equals(r.text("revocation_command_id"), source.revocation() == null ? null : source.revocation().commandId()))) throw fail(Reason.INTEGRITY_FAILURE);
        }
    }
    private record Dependency(SessionRef session, String releaseRef) {}
    /** Identity joins use original source references; no content-equality inference or source-head lock. */
    private List<Dependency> dependencies(Connection c, PostgresMemoryState state, List<PostgresMemorySource> original) throws SQLException {
        var sources = new LinkedHashMap<MemorySourceRef, PostgresMemorySource>();
        for (var source : original) {
            sources.put(source.source(), source);
            for (var inherited : state.inspect(source.inheritedClaims())) {
                var prior = sources.putIfAbsent(inherited.source(), inherited);
                if (prior != null && !prior.equals(inherited)) throw fail(Reason.INTEGRITY_FAILURE);
            }
        }
        var sessions = new TreeMap<String, SessionRef>();
        for (var source : sources.values()) {
            SessionRef session = sourceSession(source.source()); sessions.put(session.scope() + "\n" + session.sessionId(), session);
            for (var operation : source.contextOperations()) {
                Row command = one(c, "SELECT h.command_scope_ref,h.session_id FROM cfa_durable_command c JOIN cfa_durable_session_head h ON h.scope_id=c.scope_id AND h.session_id=c.owner_session_id WHERE c.scope_id=? AND c.scope_ref=? AND c.command_id=? AND c.kind='PREPARE_CONTEXT'",
                        domain, operation.operation().scope(), operation.operation().commandId());
                var dependency = SessionRef.of(command.text("command_scope_ref"), command.text("session_id"));
                sessions.put(dependency.scope() + "\n" + dependency.sessionId(), dependency);
            }
        }
        if (sessions.isEmpty() || sessions.size() > 8192) throw refused("memory.source-closure-capacity");
        var result = new ArrayList<Dependency>();
        for (var session : sessions.values()) {
            Row source = one(c, "SELECT release_ref,owner_binding_ref FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=?", domain, session.sessionId(), session.scope());
            Row owner = one(c, "SELECT owner_binding_ref FROM cfa_durable_memory_scope WHERE memory_scope_ref=? AND scope_id=?", state.scope.value(), domain);
            if (!source.text("owner_binding_ref").equals(owner.text("owner_binding_ref"))) throw fail(Reason.INTEGRITY_FAILURE);
            result.add(new Dependency(session, source.text("release_ref")));
        }
        return List.copyOf(result);
    }
    static SessionRef sourceSession(MemorySourceRef source) {
        return source instanceof MemorySourceRef.SubmissionSource submission ? submission.session()
                : ((MemorySourceRef.OutputSource) source).turn().sessionRef();
    }
    private void verifyDependencies(Connection c, String memory, long revision, List<Dependency> expected) throws SQLException {
        var actual = rows(c, "SELECT * FROM cfa_durable_memory_source_dependency WHERE memory_scope_ref=? AND memory_revision=? ORDER BY source_scope_ref,source_session_id", memory, revision);
        if (actual.size() != expected.size()) throw fail(Reason.INTEGRITY_FAILURE);
        for (var dependency : expected) if (actual.stream().noneMatch(row -> domain.equals(row.text("scope_id"))
                && dependency.session().scope().equals(row.text("source_scope_ref")) && dependency.session().sessionId().equals(row.text("source_session_id"))
                && dependency.releaseRef().equals(row.text("source_release_ref")))) throw fail(Reason.INTEGRITY_FAILURE);
    }
    private Row readScope(Connection c, MemoryScopeRef memory, boolean lock) throws SQLException {
        Row row = one(c, "SELECT m.*,i.retired_at FROM cfa_durable_memory_scope m JOIN cfa_durable_scope_identity i ON i.scope_ref=m.memory_scope_ref AND i.scope_kind='MEMORY' AND i.scope_id=m.scope_id WHERE m.memory_scope_ref=? AND m.scope_id=?" + (lock ? " FOR UPDATE OF m" : ""), memory.value(), domain);
        if (row.value("retired_at") != null) throw refused("memory.scope-closed"); return row;
    }
    private Row session(Connection c, TrustedOwner owner, SessionRef target) throws SQLException {
        Row row = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=?", domain, target.sessionId(), target.scope());
        if (!raw(owner.ownerBindingRef()).equals(row.text("owner_binding_ref"))) throw fail(Reason.NOT_FOUND); return row;
    }
    private void requireIntent(TrustedOwner owner, CommandIntentInput input, CanonicalMaterial intent) {
        if (!owner.actor().equals(input.actor()) || !Arrays.equals(CommandIntentCodec.encode(input).bytes(), intent.bytes())) throw fail(Reason.INTEGRITY_FAILURE);
    }
    private EffectiveProfile.MemoryLimits limits(EffectiveProfile profile, Row head, EffectiveProfile.Action action) {
        if (!raw(profile.digest()).equals(head.text("profile_ref"))) throw fail(Reason.INTEGRITY_FAILURE);
        if (!profile.value().execution().actions().contains(action) || profile.value().limits().memory().isEmpty() || head.number("max_memory_contributions") != 128 || head.number("max_memory_revocations") != 256) throw fail(Reason.UNSUPPORTED);
        if (head.number("accepted_command_count") >= head.number("max_logical_commands")) throw fail(Reason.CAPACITY_EXCEEDED);
        return profile.value().limits().memory().orElseThrow();
    }
    private static void requireOpen(Row head, boolean revoke) {
        if ("SEALED".equals(head.text("lifecycle"))) throw fail(Reason.COMMANDS_SEALED);
        if (!revoke && !"OPEN".equals(head.text("lifecycle"))) throw fail(Reason.NEW_WORK_CLOSED);
    }
    // The ordered list is the event root. A single-source list is also the source root.
    static List<CanonicalMaterial> sourceEvidence(List<PostgresMemorySource> sources) {
        var roots = new ArrayList<CanonicalMaterial>();
        roots.add(PostgresMemorySource.encode(sources));
        if (sources.size() > 1) {
            for (var source : sources) roots.add(PostgresMemorySource.encode(List.of(source)));
        }
        return List.copyOf(roots);
    }

    private long retain(Connection c, String scope, String command, String schema, byte[] bytes, String expected) throws SQLException {
        if (!PostgresSessionMaterials.retain(c, settings, scope, "MEMORY_COMMAND", command, schema, bytes).equals(expected)) throw fail(Reason.INTEGRITY_FAILURE); return bytes.length;
    }
    private void requireRoot(Connection c, String scope, String command, String ref, String schema) throws SQLException {
        if (count(c, "SELECT count(*) FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? AND owner_kind='MEMORY_COMMAND' AND owner_id=? AND digest=? AND schema_id=?", settings.storageNamespaceRef(), scope, command, raw(ref), schema) != 1) throw fail(Reason.INTEGRITY_FAILURE);
        PostgresSessionMaterials.read(c, settings, ref, schema);
    }
    private static String raw(String digest) { return WireScalars.digest(digest, "materialRef").substring(7); }
    static String claimKey(MemoryClaimRef claim) { return raw(InternalMaterialCodec.encode(MemoryCodec.claimRef(claim), 16384).digest()); }
    private static void transaction(Connection c) throws SQLException { if (c.getAutoCommit()) throw new IllegalArgumentException("Memory requires original caller transaction"); }
}
