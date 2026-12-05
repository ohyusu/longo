package io.github.ohyusu.longo.durable.postgres;

import java.time.Instant;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.material.ActorRef;
import io.github.ohyusu.longo.durable.material.MaterialJoins;
import io.github.ohyusu.longo.durable.material.RuntimeCompatibility;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Consumes an existing trusted atomic registry snapshot and immutable original content; never issues approval.
 * Registry writers, authority pins and file ownership are deployment TCB. In-process revision checks do not
 * constitute cross-restart rollback protection or an OS isolation mechanism.
 * @hidden
 */
public final class FileRuntimeQualificationReader implements RuntimeQualificationReader {
    public static final String SCHEMA = "cfa.runtime-qualification-registry/1";
    /**
     * Selects which qualification scopes the trusted registry may supply.
     */
    public enum Use {
        /**
         * Accepts only active records qualified for live execution.
         */
        PRODUCTION,
        /**
         * Also accepts active records explicitly restricted to integration tests.
         */
        INTEGRATION_TEST
    }
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final Path registry;
    private final RetainedContent content;
    private final Set<ActorRef> authorities;
    private final Use use;
    private long lastRevision;
    private String lastSnapshot;
    private FileRuntimeQualificationReader(Path registry, RetainedContent content, Set<ActorRef> authorities, Use use) {
        this.registry = Objects.requireNonNull(registry).toAbsolutePath().normalize();
        this.content = Objects.requireNonNull(content); this.authorities = Set.copyOf(authorities);
        this.use = Objects.requireNonNull(use);
        if (this.authorities.isEmpty() || this.authorities.size() > 64) throw invalid();
    }
    /**
     * Opens a reader over a deployment-owned registry and pinned qualification authorities.
     * The registry is checked again when qualification is requested.
     * @param registry trusted atomic registry snapshot file
     * @param content owner of the immutable compatibility and supporting evidence bytes
     * @param pinnedAuthorities nonempty set of accepted qualification-authority identities
     * @param use whether test-only qualification records may be accepted
     * @return a reader whose revision tracking is local to this instance
     */
    public static FileRuntimeQualificationReader open(Path registry, RetainedContent content,
            Set<ActorRef> pinnedAuthorities, Use use) {
        return new FileRuntimeQualificationReader(registry, content, pinnedAuthorities, use);
    }
    @Override public synchronized QualifiedRuntime requireActive(String releaseRef, String actualDescriptorRef,
            String compatibilityRef) {
        WireScalars.digest(releaseRef, "releaseRef"); WireScalars.digest(actualDescriptorRef, "runtimeDescriptorRef");
        WireScalars.digest(compatibilityRef, "compatibilityRef");
        try {
            byte[] snapshot = FileContentSupport.read(registry, 1048576);
            StrictJsonReader.read(snapshot, 1048576);
            JsonNode root = JSON.readTree(snapshot);
            fields(root, Set.of("schema", "revision", "records"));
            if (!text(root, "schema").equals(SCHEMA)) throw invalid();
            long revision = WireScalars.parseWideUInt(text(root, "revision"), "registryRevision");
            String hash = FileContentSupport.digest(snapshot);
            if (revision < 1 || revision < lastRevision || (revision == lastRevision && !hash.equals(lastSnapshot))) throw invalid();
            JsonNode records = root.get("records");
            if (!records.isArray() || records.size() > 1024) throw invalid();
            Set<String> seen = new HashSet<>(); JsonNode selected = null;
            for (JsonNode record : records) {
                fields(record, Set.of("compatibilityRef", "status", "scope"));
                String ref = WireScalars.digest(text(record, "compatibilityRef"), "compatibilityRef");
                if (!seen.add(ref) || !Set.of("ACTIVE", "REVOKED").contains(text(record, "status"))
                        || !Set.of("LIVE", "INTEGRATION_TEST_ONLY").contains(text(record, "scope"))) throw invalid();
                if (ref.equals(compatibilityRef)) selected = record;
            }
            // Remember valid observed revocations too: an older snapshot must not silently reactivate them.
            lastRevision = revision; lastSnapshot = hash;
            if (selected == null || !text(selected, "status").equals("ACTIVE")
                    || (use == Use.PRODUCTION && !text(selected, "scope").equals("LIVE"))) throw invalid();
            RuntimeCompatibility approved = RuntimeCompatibility.read(content.content(compatibilityRef, RuntimeCompatibility.SCHEMA), compatibilityRef);
            if (!approved.releaseRef().equals(releaseRef) || !approved.runtimeDescriptorRef().equals(actualDescriptorRef)
                    || !authorities.contains(approved.qualificationAuthority())
                    || approved.verifiedAt().isAfter(Instant.now())) throw invalid();
            Map<String, byte[]> evidence = new LinkedHashMap<>(); long total = 0;
            for (var blob : approved.evidence()) {
                byte[] bytes = content.content(blob.digest(), "opaque-bytes/v1");
                MaterialJoins.verifyBlob(blob, bytes);
                total = Math.addExact(total, bytes.length);
                if (total > 64L * 1024 * 1024) throw invalid();
                evidence.put(blob.digest(), bytes);
            }
            return new QualifiedRuntime(approved, evidence, revision);
        } catch (IOException failure) { throw invalid(); }
    }
    private static void fields(JsonNode node, Set<String> expected) {
        if (!node.isObject() || !node.properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet()).equals(expected)) throw invalid();
    }
    private static String text(JsonNode node, String name) {
        JsonNode field = node.get(name);
        if (field == null || !field.isString()) throw invalid();
        return field.asString();
    }
    private static IllegalStateException invalid() { return new IllegalStateException("Runtime qualification is unavailable or not active"); }
    @Override public String toString() { return "FileRuntimeQualificationReader[redacted]"; }
}
