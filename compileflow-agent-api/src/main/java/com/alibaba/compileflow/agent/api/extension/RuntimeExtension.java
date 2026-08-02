package com.alibaba.compileflow.agent.api.extension;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.util.Optional;

/** Common provenance metadata for runtime extension points. */
public interface RuntimeExtension {

    /** @return stable identity unique within its extension kind */
    String id();

    /** @return application-controlled semantic version */
    String version();

    /** @return SHA-256 of the code or artifact, required in governed mode */
    default Optional<String> artifactDigest() {
        return Optional.empty();
    }

    /** @return optional installation or artifact origin */
    default Optional<String> origin() {
        return Optional.empty();
    }

    /** @return optional publisher identity */
    default Optional<String> publisher() {
        return Optional.empty();
    }

    /** @return trust classification used by governance */
    default ExtensionTrust trust() {
        return ExtensionTrust.TRUSTED_CODE;
    }

    /** @return whether this extension can change a request or outcome */
    default boolean controlAffecting() {
        return true;
    }

    /** Validate stable identity and optional provenance before a run starts. */
    default void validateIdentity() {
        AgentApiValues.requireText(id(), "extension.id", 256);
        AgentApiValues.requireText(version(), "extension.version", 128);
        artifactDigest().ifPresent(digest -> {
            if (!digest.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException(
                        "extension.artifactDigest must be lowercase SHA-256");
            }
        });
        origin().ifPresent(value -> AgentApiValues.requireText(
                value, "extension.origin", 2_048));
        publisher().ifPresent(value -> AgentApiValues.requireText(
                value, "extension.publisher", 256));
        if (trust() == null) {
            throw new NullPointerException("extension.trust");
        }
    }
}
