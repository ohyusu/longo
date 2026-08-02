package com.alibaba.compileflow.agent.api.context;

import com.alibaba.compileflow.agent.api.internal.AgentApiValues;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** A typed context fact whose security metadata is never embedded in text. */
public record ContextItem(
        String id,
        String content,
        ContextTrust trust,
        ContextSensitivity sensitivity,
        ContextPersistence persistence,
        Instant observedAt,
        Optional<Instant> expiresAt,
        Map<String, String> metadata) {

    public ContextItem {
        id = AgentApiValues.requireText(id, "id", 256);
        content = AgentApiValues.requireContent(
                content, "content", 4_194_304);
        if (content.isBlank()) {
            throw new IllegalArgumentException("content must not be blank");
        }
        trust = Objects.requireNonNull(trust, "trust");
        sensitivity = Objects.requireNonNull(sensitivity, "sensitivity");
        persistence = Objects.requireNonNull(persistence, "persistence");
        observedAt = Objects.requireNonNull(observedAt, "observedAt");
        expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
        if (expiresAt.isPresent()
                && !expiresAt.orElseThrow().isAfter(observedAt)) {
            throw new IllegalArgumentException(
                    "expiresAt must be after observedAt");
        }
        metadata = AgentApiValues.immutableStringMap(
                metadata, "metadata", 120, 240, 8_192, 60_000);
    }

    public static ContextItem untrusted(
            String id, String content, Instant observedAt) {
        return new ContextItem(
                id,
                content,
                ContextTrust.UNTRUSTED,
                ContextSensitivity.INTERNAL,
                ContextPersistence.EPHEMERAL,
                observedAt,
                Optional.empty(),
                Map.of());
    }
}
