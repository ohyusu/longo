package com.alibaba.compileflow.agent.skills;

import com.alibaba.compileflow.agent.api.context.ContextItem;
import com.alibaba.compileflow.agent.api.context.ContextPersistence;
import com.alibaba.compileflow.agent.api.context.ContextSensitivity;
import com.alibaba.compileflow.agent.api.context.ContextSource;
import com.alibaba.compileflow.agent.api.context.ContextSourceContext;
import com.alibaba.compileflow.agent.api.context.ContextTrust;
import com.alibaba.compileflow.agent.api.extension.ExtensionTrust;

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

/** Context adapter implementing metadata-first, body-on-activation loading. */
public final class SkillContextSource implements ContextSource {

    private final SkillCatalog catalog;
    private final List<AgentSkill> active;
    private final ContextTrust contentTrust;
    private final String digest;

    SkillContextSource(
            SkillCatalog catalog,
            Set<String> names,
            ContextTrust contentTrust) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        Objects.requireNonNull(names, "names");
        this.contentTrust = Objects.requireNonNull(
                contentTrust, "contentTrust");
        this.active = names.stream()
                .sorted()
                .map(name -> catalog.find(name).orElseThrow(() ->
                        new IllegalArgumentException(
                                "Unknown activated skill: " + name)))
                .toList();
        List<String> digestValues = new ArrayList<>();
        digestValues.add(catalog.digest());
        digestValues.add(contentTrust.name());
        active.forEach(skill -> {
            digestValues.add(skill.name());
            digestValues.add(skill.packageDigest());
        });
        this.digest = SkillDigests.strings(digestValues);
    }

    @Override
    public String id() {
        return "agent-skills";
    }

    @Override
    public String version() {
        return "1-" + digest.substring(0, 16);
    }

    @Override
    public Optional<String> artifactDigest() {
        return Optional.of(digest);
    }

    @Override
    public ExtensionTrust trust() {
        return ExtensionTrust.DECLARATIVE_CONTENT;
    }

    @Override
    public CompletionStage<List<ContextItem>> load(
            ContextSourceContext context) {
        List<ContextItem> items = new ArrayList<>();
        StringBuilder metadata = new StringBuilder(
                "Available Agent Skills (metadata only):\n");
        for (AgentSkill skill : catalog.skills()) {
            metadata.append("- ")
                    .append(skill.name())
                    .append(": ")
                    .append(skill.description())
                    .append('\n');
        }
        if (!catalog.skills().isEmpty()) {
            items.add(new ContextItem(
                    "skill-catalog",
                    metadata.toString(),
                    ContextTrust.UNTRUSTED,
                    ContextSensitivity.INTERNAL,
                    ContextPersistence.ALLOWED,
                    Instant.EPOCH,
                    Optional.empty(),
                    Map.of(
                            "skill.catalog.digest", catalog.digest(),
                            "skill.catalog.count", Integer.toString(
                                    catalog.skills().size()))));
        }
        for (AgentSkill skill : active) {
            Map<String, String> itemMetadata = new LinkedHashMap<>();
            itemMetadata.put("skill.name", skill.name());
            itemMetadata.put("skill.version", skill.version());
            itemMetadata.put("skill.package.digest", skill.packageDigest());
            itemMetadata.put(
                    "skill.allowed-tools.advisory",
                    String.join(" ", skill.allowedTools()));
            items.add(new ContextItem(
                    "skill-" + skill.name(),
                    skill.instructions(),
                    contentTrust,
                    ContextSensitivity.INTERNAL,
                    ContextPersistence.ALLOWED,
                    Instant.EPOCH,
                    Optional.empty(),
                    itemMetadata));
        }
        return CompletableFuture.completedFuture(List.copyOf(items));
    }
}
