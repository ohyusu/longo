package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionMemory.refused;

/** Bounded projection replayed only from original Session receipts and exact retained source evidence. */
final class PostgresMemoryState {
    record Claim(MemoryClaim value, long memoryRevision, CommandReceipt receipt) {}
    record Source(MemorySourceBinding original, long revision, long memoryRevision,
            CommandRef revocation, PostgresMemorySource evidence) {}
    final MemoryScopeRef scope;
    final Map<MemoryClaimVersion, Claim> claims = new LinkedHashMap<>();
    final Map<MemoryClaimRef, MemoryClaimVersion> latest = new LinkedHashMap<>();
    final Map<MemorySourceRef, Source> sources = new LinkedHashMap<>();
    long revision, contributions, revocations, textBytes;

    PostgresMemoryState(MemoryScopeRef scope) { this.scope = Objects.requireNonNull(scope); }
    PostgresMemoryState copy() {
        var copy = new PostgresMemoryState(scope); copy.claims.putAll(claims); copy.latest.putAll(latest); copy.sources.putAll(sources);
        copy.revision = revision; copy.contributions = contributions; copy.revocations = revocations; copy.textBytes = textBytes; return copy;
    }
    void replay(CommandReceipt receipt, List<PostgresMemorySource> resolved) {
        Objects.requireNonNull(receipt); resolved = List.copyOf(resolved);
        if (receipt.result() instanceof CommandReceipt.MemoryClaimCommitted committed) {
            MemoryClaim claim = committed.claim(); MemoryClaimVersion version = claim.version();
            if (receipt.kind() != CommandReceipt.Kind.CONTRIBUTE_MEMORY || committed.memoryRevision() != revision + 1
                    || !version.claim().scope().equals(scope) || !claim.contribution().equals(receipt.commandRef())
                    || !claim.recordedAt().equals(receipt.acceptedAt()) || resolved.size() != claim.sources().size()
                    || claims.containsKey(version)) throw unavailable();
            var previous = latest.get(version.claim());
            if (previous == null ? version.revision() != 1 : version.revision() != previous.revision() + 1) throw unavailable();
            var added = new LinkedHashMap<MemorySourceRef, Source>();
            for (int i = 0; i < resolved.size(); i++) {
                var evidence = resolved.get(i); var binding = claim.sources().get(i); var old = sources.get(binding.source());
                if (!evidence.binding(old == null ? 1 : old.revision()).equals(binding)
                        || old != null && (old.revocation() != null || !old.original().equals(binding) || !old.evidence().equals(evidence))
                        || binding.inheritedClaims().stream().anyMatch(v -> v.claim().equals(version.claim()))) throw unavailable();
                requireCurrent(binding.inheritedClaims(), receipt.acceptedAt());
                if (old == null && added.putIfAbsent(binding.source(), new Source(binding, 1, revision + 1, null, evidence)) != null) throw unavailable();
            }
            claims.put(version, new Claim(claim, revision + 1, receipt)); latest.put(version.claim(), version); sources.putAll(added);
            contributions++; textBytes = Math.addExact(textBytes, claim.text().getBytes(StandardCharsets.UTF_8).length);
        } else if (receipt.result() instanceof CommandReceipt.MemorySourceRevoked revoked) {
            if (receipt.kind() != CommandReceipt.Kind.REVOKE_MEMORY_SOURCE || revoked.memoryRevision() != revision + 1
                    || !revoked.memoryScope().equals(scope) || resolved.size() != 1) throw unavailable();
            var evidence = resolved.get(0); var old = sources.get(revoked.source());
            if (!evidence.source().equals(revoked.source()) || !evidence.materialRef().equals(revoked.sourceMaterial())
                    || old != null && (old.revocation() != null || !old.evidence().equals(evidence))
                    || revoked.sourceRevision() != (old == null ? 1 : old.revision() + 1)) throw unavailable();
            var binding = old == null ? evidence.binding(1) : old.original();
            sources.put(revoked.source(), new Source(binding, revoked.sourceRevision(), revision + 1, receipt.commandRef(), evidence)); revocations++;
        } else throw unavailable();
        revision++;
        if (claims.size() > 128 || latest.size() > 64 || sources.size() > 256 || contributions > 128
                || revocations > 256 || textBytes > 524288 || revision != contributions + revocations
                || claims.values().stream().flatMap(v -> v.value().sources().stream()).mapToLong(v -> v.inheritedClaims().size()).sum() > 8192) throw refused("memory.capacity-exceeded");
    }
    List<PostgresMemorySource> inspect(Collection<MemoryClaimVersion> selected) {
        var result = new LinkedHashMap<MemorySourceRef, PostgresMemorySource>();
        collect(selected, new HashSet<>(), new HashSet<>(), result);
        return List.copyOf(result.values());
    }
    private void collect(Collection<MemoryClaimVersion> selected, Set<MemoryClaimVersion> path,
            Set<MemoryClaimVersion> seen, Map<MemorySourceRef, PostgresMemorySource> result) {
        for (var version : selected) {
            if (!version.claim().scope().equals(scope)) throw unavailable();
            if (seen.contains(version)) continue;
            var claim = claims.get(version); if (claim == null || !path.add(version)) throw unavailable();
            for (var binding : claim.value().sources()) {
                var source = sources.get(binding.source()); if (source == null || !source.original().equals(binding)) throw unavailable();
                var old = result.putIfAbsent(binding.source(), source.evidence()); if (old != null && !old.equals(source.evidence())) throw unavailable();
                if (result.size() > 256) throw refused("memory.source-closure-capacity");
                collect(binding.inheritedClaims(), path, seen, result);
            }
            path.remove(version); seen.add(version);
        }
    }
    void requireCurrent(Collection<MemoryClaimVersion> selected, Instant at) {
        var verified = new HashSet<MemoryClaimVersion>();
        for (var version : selected) current(version, at, new HashSet<>(), verified);
    }
    private void current(MemoryClaimVersion version, Instant at, Set<MemoryClaimVersion> path, Set<MemoryClaimVersion> verified) {
        if (!version.claim().scope().equals(scope) || !version.equals(latest.get(version.claim()))) throw refused("memory.source-invalidated");
        if (verified.contains(version)) return;
        var entry = claims.get(version); if (entry == null || !path.add(version)) throw unavailable();
        var claim = entry.value();
        if (claim.validFrom().filter(at::isBefore).isPresent() || claim.validUntil().filter(v -> !at.isBefore(v)).isPresent()) throw refused("memory.source-invalidated");
        for (var binding : claim.sources()) {
            var source = sources.get(binding.source());
            if (source == null || source.revocation() != null || source.revision() != binding.revision() || !source.original().equals(binding)) throw refused("memory.source-invalidated");
            for (var inherited : binding.inheritedClaims()) current(inherited, at, path, verified);
        }
        path.remove(version); verified.add(version);
    }
    List<MemorySourceBinding> bindings(Collection<MemoryClaimVersion> versions, Instant at) {
        requireCurrent(versions, at); return inspect(versions).stream().map(s -> sources.get(s.source()).original()).toList();
    }
    MemoryScopeResponse response(SessionRef session, Instant at, Map<MemorySourceRef, String> externalFailures) {
        var values = new ArrayList<MemoryScopeResponse.ClaimState>();
        for (var entry : claims.values()) {
            var version = entry.value().version(); String reason = null;
            try {
                requireCurrent(List.of(version), at);
                for (var source : inspect(List.of(version))) { var failure = externalFailures.get(source.source()); if (failure != null) throw refused(failure); }
            } catch (PostgresSessionMemory.Refused unavailable) { reason = unavailable.code(); }
            values.add(new MemoryScopeResponse.ClaimState(entry.value(), entry.memoryRevision(), version.equals(latest.get(version.claim())), reason == null, Optional.ofNullable(reason)));
        }
        var sourceViews = sources.values().stream().map(s -> new MemoryScopeResponse.SourceState(s.original().source(), s.original().materialRef(), s.revision(), s.memoryRevision(), s.revocation() != null, Optional.ofNullable(s.revocation()))).toList();
        var result = new MemoryScopeResponse(session, scope, ReadCut.of(scope.value(), revision, "memory-view", at), values, sourceViews, false);
        if (MemoryCodec.encode(result).byteLength() > 3145728) throw refused("memory.capacity-exceeded");
        return result;
    }
    private static PostgresSessionMemory.Refused unavailable() { return refused("memory.provenance-unavailable"); }
}
