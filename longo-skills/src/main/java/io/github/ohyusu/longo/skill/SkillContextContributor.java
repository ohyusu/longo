package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Harness context contributor implementing metadata-first Skill activation.
 */
public final class SkillContextContributor implements ContextContributor {
    private final SkillCatalog catalog;
    private final List<AgentSkill> active;
    private final String digest;

    SkillContextContributor(SkillCatalog catalog, Set<String> names) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(names, "names");
        this.active = names
            .stream()
            .sorted()
            .map(name -> catalog
                .find(name)
                .orElseThrow(() -> new IllegalArgumentException("Unknown activated skill: " + name)))
            .toList();
        List<String> digestValues = new ArrayList<>();
        digestValues.add(catalog.digest());
        active.forEach(skill -> {
            digestValues.add(skill.name());
            digestValues.add(skill.packageDigest());
        });
        this.digest = SkillDigests.strings(digestValues);
    }

    @Override
    public ContributionIdentity identity() {
        return new ContributionIdentity("agent-skills", "3-" + digest.substring(0, 16), Optional.of(digest));
    }

    @Override
    public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
        Objects.requireNonNull(context, "context");
        List<ContextItem> items = new ArrayList<>();
        StringBuilder metadata = new StringBuilder("Available Agent Skills (metadata only):\n");
        for (AgentSkill skill : catalog.skills()) {
            metadata.append("- ").append(skill.name()).append(": ").append(skill.description()).append('\n');
        }
        if (!catalog.skills().isEmpty()) {
            items.add(ContextItem
                .builder("skills-catalog", metadata.toString(), Instant.EPOCH)
                .metadata(Map.of("skill.catalog.digest", catalog.digest(), "skill.catalog.count",
                        Integer.toString(catalog.skills().size())))
                .build());
        }
        for (AgentSkill skill : active) {
            Map<String, String> itemMetadata = new LinkedHashMap<>();
            itemMetadata.put("skill.name", skill.name());
            itemMetadata.put("skill.version", skill.version());
            itemMetadata.put("skill.package.digest", skill.packageDigest());
            items.add(ContextItem
                .builder("skill-" + skill.name(), skill.instructions(), Instant.EPOCH)
                .metadata(itemMetadata)
                .build());
        }
        return CompletableFuture.completedFuture(List.copyOf(items));
    }
}
