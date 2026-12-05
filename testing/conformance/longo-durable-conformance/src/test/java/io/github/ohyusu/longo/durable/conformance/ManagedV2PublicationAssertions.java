package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.MaterialJoins;
import io.github.ohyusu.longo.service.PublishedRelease;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Assertions;
import tools.jackson.databind.json.JsonMapper;

/**
 * Mutates retained publication bytes independently of the live executable deployment.
 */
final class ManagedV2PublicationAssertions {
    private ManagedV2PublicationAssertions() {
    }

    @SuppressWarnings("unchecked")
    static void missingFirstPartyDependencyIsRejected(ManagedV2Publication publication, ManagedV2Fixture fixture)
            throws Exception {
        Map<String, Object> declaration =
                JsonMapper.builder().build().readValue(publication.manifest().bytes(), Map.class);
        Map<String, Object> tool =
                (Map<String, Object>) ((Map<String, Object>) declaration.get("toolBindings")).get("refund");
        String artifactId = (String) ((Map<String, Object>) tool.get("implementation")).get("artifactId");
        List<Map<String, Object>> artifacts =
                (List<Map<String, Object>>) ((Map<String, Object>) declaration.get("executionArtifacts"))
            .get("classpath");
        Map<String, Object> original =
                artifacts
            .stream()
            .filter(value -> artifactId.equals(value.get("artifactId")))
            .findFirst()
            .orElseThrow();
        Map<String, Object> blob = (Map<String, Object>) original.get("content");
        String originalRef = (String) blob.get("digest");
        String removedEntry = MaterialJoins.class.getName().replace('.', '/') + ".class";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int removed = 0;
        try (var input = new ZipInputStream(new ByteArrayInputStream(publication.content(originalRef)));
                var zip = new ZipOutputStream(output)) {
            for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
                if (entry.getName().equals(removedEntry)) {
                    removed++;
                    continue;
                }
                ZipEntry retained = new ZipEntry(entry.getName());
                retained.setTime(315532800000L);
                zip.putNextEntry(retained);
                input.transferTo(zip);
                zip.closeEntry();
            }
        }
        Assertions.assertEquals(1, removed, "Counterexample must remove the actual unnamed first-party dependency");
        byte[] incomplete = output.toByteArray();
        String incompleteRef =
                "sha256:" + EvidenceDigests.sha256(incomplete);
        replaceBlob(declaration, originalRef, incompleteRef, incomplete.length);
        Map<String, byte[]> closure = new LinkedHashMap<>();
        collectBlobs(declaration, closure, publication, incompleteRef, incomplete);
        byte[] exactModifiedManifest = ManagedV2Publication.canonical(declaration);
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> PublishedRelease.of(exactModifiedManifest, closure, fixture.deployment),
                "Loaded original classes cannot validate an incomplete retained artifact");
    }

    @SuppressWarnings("unchecked")
    static void fixedRefundSchemasAreRequired(ManagedV2Publication publication, ManagedV2Fixture fixture)
            throws Exception {
        for (String field : List.of("inputSchema", "outputSchema")) {
            Map<String, Object> declaration =
                    JsonMapper.builder().build().readValue(publication.manifest().bytes(), Map.class);
            Map<String, Object> tool =
                    (Map<String, Object>) ((Map<String, Object>) declaration.get("toolBindings")).get("refund");
            Map<String, Object> schema = (Map<String, Object>) tool.get(field);
            Map<String, Object> blob = (Map<String, Object>) schema.get("content");
            byte[] wrong = ManagedV2Publication.canonical(Map.of("type", "string"));
            String ref = "sha256:" + EvidenceDigests.sha256(wrong);
            blob.put("digest", ref);
            blob.put("byteLength", Integer.toString(wrong.length));
            Map<String, byte[]> closure = new LinkedHashMap<>();
            collectBlobs(declaration, closure, publication, ref, wrong);
            Assertions.assertThrows(IllegalArgumentException.class,
                    () -> PublishedRelease.of(ManagedV2Publication.canonical(declaration), closure, fixture.deployment),
                    "A rehashed but false " + field + " cannot describe the fixed refund implementation");
        }
    }

    @SuppressWarnings("unchecked")
    private static void replaceBlob(Object value, String before, String after, long length) {
        if (value instanceof Map<?, ?> raw) {
            Map<String, Object> map = (Map<String, Object>) raw;
            if (before.equals(map.get("digest")) && map.containsKey("byteLength") && map.containsKey("mediaType")) {
                map.put("digest", after);
                map.put("byteLength", Long.toString(length));
            }
            new ArrayList<>(map.values()).forEach(item -> replaceBlob(item, before, after, length));
        } else if (value instanceof List<?> list) {
            list.forEach(item -> replaceBlob(item, before, after, length));
        }
    }

    private static void collectBlobs(Object value, Map<String, byte[]> closure, ManagedV2Publication publication,
            String changedRef, byte[] changedBytes) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("digest") && map.containsKey("byteLength") && map.containsKey("mediaType")) {
                String digest = (String) map.get("digest");
                closure.putIfAbsent(digest,
                        digest.equals(changedRef) ? changedBytes.clone() : publication.content(digest));
            }
            map
                .values()
                .forEach(item -> collectBlobs(item, closure, publication, changedRef, changedBytes));
        } else if (value instanceof List<?> list) {
            list.forEach(item -> collectBlobs(item, closure, publication, changedRef, changedBytes));
        }
    }
}
