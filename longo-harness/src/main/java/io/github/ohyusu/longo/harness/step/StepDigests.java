package io.github.ohyusu.longo.harness.step;

import java.util.HexFormat;
import io.github.ohyusu.longo.harness.HarnessRuntimeIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.api.model.ModelRequest;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Canonical SHA-256 identity for a fully materialized Harness step.
 */
public final class StepDigests {
    private StepDigests() {
    }

    /**
     * Computes the identity from every provider-visible value and its provenance.
     *
     * @param runtime exact Harness runtime generation
     * @param model selected model binding
     * @param contextItems resolved contextual facts
     * @param tools resolved executable tools
     * @param providerRequest exact provider request
     * @param problems bounded optional-contribution diagnostics
     * @return lower-case SHA-256 digest
     */
    public static String digest(HarnessRuntimeIdentity runtime, ResolvedModel model,
            List<ResolvedContextItem> contextItems, List<ResolvedTool> tools, ModelRequest providerRequest,
            List<StepProblem> problems) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
        add(digest, model.executionScope().isPresent() ? "harness-step-v8" : "harness-step-v7");
        add(digest, Long.toString(runtime.generation()));
        add(digest, runtime.capabilityDigest());
        provider(digest, model.provider());
        add(digest, model.modelId());
        model.executionScope().ifPresent(scope -> add(digest, scope));
        flag(digest, model.capabilities().toolCalling());
        flag(digest, model.capabilities().structuredOutput());
        optional(digest, model.attemptPolicy().map(policy -> policy.identity()));
        number(digest, contextItems.size());
        for (ResolvedContextItem resolved : contextItems) {
            provider(digest, resolved.contributor());
            ContextItem item = resolved.item();
            add(digest, item.id());
            add(digest, item.content());
            add(digest, item.observedAt().toString());
            optional(digest, item.expiresAt().map(Object::toString));
            metadata(digest, item.metadata());
        }
        number(digest, tools.size());
        for (ResolvedTool resolved : tools) {
            provider(digest, resolved.provider());
            var spec = resolved.tool().spec();
            add(digest, spec.name());
            add(digest, resolved.tool().effectKind().name());
            add(digest, resolved.tool().timeout().toString());
            flag(digest, resolved.tool().completesRun());
        }
        CanonicalProviderRequestEvidence.update(digest, providerRequest);
        number(digest, problems.size());
        for (StepProblem problem : problems) {
            provider(digest, problem.provider());
            add(digest, problem.code());
            add(digest, problem.message());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void provider(MessageDigest digest, ContributionIdentity identity) {
        add(digest, identity.id());
        add(digest, identity.revision());
        optional(digest, identity.artifactDigest());
    }

    private static void metadata(MessageDigest digest, Map<String, String> metadata) {
        number(digest, metadata.size());
        metadata
            .entrySet()
            .stream()
            .sorted(Comparator.comparing(Map.Entry::getKey))
            .forEach(entry -> {
                add(digest, entry.getKey());
                add(digest, entry.getValue());
            });
    }

    private static void optional(MessageDigest digest, Optional<String> value) {
        flag(digest, value.isPresent());
        value.ifPresent(text -> add(digest, text));
    }

    private static void flag(MessageDigest digest, boolean value) {
        digest.update((byte) (value ? 1 : 0));
    }

    private static void number(MessageDigest digest, int value) {
        digest.update((byte) (value >>> 24));
        digest.update((byte) (value >>> 16));
        digest.update((byte) (value >>> 8));
        digest.update((byte) value);
    }

    private static void add(MessageDigest digest, String value) {
        // Exact Java text, including accepted unpaired UTF-16 units, with bounded scratch space.
        number(digest, value.length());
        byte[] buffer = new byte[Math.min(value.length(), 2048) * 2];
        int used = 0;
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            buffer[used++] = (byte) (unit >>> 8);
            buffer[used++] = (byte) unit;
            if (used == buffer.length) {
                digest.update(buffer, 0, used);
                used = 0;
            }
        }
        if (used != 0) {
            digest.update(buffer, 0, used);
        }
    }
}
