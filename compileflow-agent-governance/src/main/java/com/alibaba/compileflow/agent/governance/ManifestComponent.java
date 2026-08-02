package com.alibaba.compileflow.agent.governance;

import com.alibaba.compileflow.agent.api.extension.ExtensionTrust;
import com.alibaba.compileflow.agent.api.extension.RuntimeExtension;
import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Provenance and immutable artifact identity of one admitted component. */
public record ManifestComponent(
        String id,
        String version,
        ManifestComponentKind kind,
        String artifactDigest,
        Optional<String> origin,
        Optional<String> publisher,
        ExtensionTrust trust,
        boolean controlAffecting,
        String contractDigest) {

    public ManifestComponent {
        id = AgentApiValues.requireText(id, "id", 256);
        version = AgentApiValues.requireText(version, "version", 128);
        kind = Objects.requireNonNull(kind, "kind");
        CanonicalDigests.requireSha256(artifactDigest, "artifactDigest");
        origin = normalize(origin, "origin", 2_048);
        publisher = normalize(publisher, "publisher", 256);
        trust = Objects.requireNonNull(trust, "trust");
        CanonicalDigests.requireSha256(contractDigest, "contractDigest");
        String expected = computeDigest(
                id,
                version,
                kind,
                artifactDigest,
                origin,
                publisher,
                trust,
                controlAffecting);
        if (!expected.equals(contractDigest)) {
            throw new IllegalArgumentException(
                    "contractDigest does not match ManifestComponent content");
        }
    }

    public static ManifestComponent from(
            RuntimeExtension extension, ManifestComponentKind kind) {
        Objects.requireNonNull(extension, "extension");
        String artifactDigest = extension.artifactDigest().orElseThrow(() ->
                new IllegalArgumentException(
                        "Governed extension requires artifactDigest: "
                                + extension.id()));
        return create(
                extension.id(),
                extension.version(),
                kind,
                artifactDigest,
                extension.origin(),
                extension.publisher(),
                extension.trust(),
                extension.controlAffecting());
    }

    public static ManifestComponent create(
            String id,
            String version,
            ManifestComponentKind kind,
            String artifactDigest,
            Optional<String> origin,
            Optional<String> publisher,
            ExtensionTrust trust,
            boolean controlAffecting) {
        return new ManifestComponent(
                id,
                version,
                kind,
                artifactDigest,
                origin,
                publisher,
                trust,
                controlAffecting,
                computeDigest(
                        id,
                        version,
                        kind,
                        artifactDigest,
                        origin,
                        publisher,
                        trust,
                        controlAffecting));
    }

    String canonical() {
        return CanonicalDigests.encode(Map.of(
                "id", id,
                "version", version,
                "kind", kind.name(),
                "artifactDigest", artifactDigest,
                "origin", origin.orElse(""),
                "publisher", publisher.orElse(""),
                "trust", trust.name(),
                "controlAffecting", controlAffecting));
    }

    private static String computeDigest(
            String id,
            String version,
            ManifestComponentKind kind,
            String artifactDigest,
            Optional<String> origin,
            Optional<String> publisher,
            ExtensionTrust trust,
            boolean controlAffecting) {
        return CanonicalDigests.fields(Map.of(
                "id", id,
                "version", version,
                "kind", kind.name(),
                "artifactDigest", artifactDigest,
                "origin", origin.orElse(""),
                "publisher", publisher.orElse(""),
                "trust", trust.name(),
                "controlAffecting", controlAffecting));
    }

    private static Optional<String> normalize(
            Optional<String> value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        return value.map(text ->
                AgentApiValues.requireText(text, name, maxLength));
    }
}
