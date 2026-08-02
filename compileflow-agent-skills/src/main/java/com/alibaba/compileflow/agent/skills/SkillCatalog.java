package com.alibaba.compileflow.agent.skills;

import com.alibaba.compileflow.agent.api.context.ContextTrust;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Immutable skill catalog supporting explicit progressive activation. */
public final class SkillCatalog {

    private static final int MAX_SKILLS = 256;

    private final List<AgentSkill> skills;
    private final String digest;

    public SkillCatalog(Collection<AgentSkill> skills) {
        Objects.requireNonNull(skills, "skills");
        if (skills.size() > MAX_SKILLS) {
            throw new IllegalArgumentException(
                    "A catalog must not contain more than 256 skills");
        }
        this.skills = skills.stream()
                .sorted(Comparator.comparing(AgentSkill::name))
                .toList();
        Set<String> names = new HashSet<>();
        for (AgentSkill skill : this.skills) {
            if (!names.add(skill.name())) {
                throw new IllegalArgumentException(
                        "Duplicate skill name: " + skill.name());
            }
        }
        List<String> values = new ArrayList<>();
        for (AgentSkill skill : this.skills) {
            values.add(skill.name());
            values.add(skill.description());
            values.add(skill.version());
            values.add(skill.packageDigest());
        }
        this.digest = SkillDigests.strings(values);
    }

    public static SkillCatalog load(
            Collection<java.nio.file.Path> roots) {
        SkillLoader loader = new SkillLoader();
        return new SkillCatalog(roots.stream().map(loader::load).toList());
    }

    public List<AgentSkill> skills() {
        return skills;
    }

    public Optional<AgentSkill> find(String name) {
        return skills.stream()
                .filter(skill -> skill.name().equals(name))
                .findFirst();
    }

    public String digest() {
        return digest;
    }

    /** Activated Skill content is untrusted guidance unless explicitly opted in. */
    public SkillContextSource activate(Set<String> names) {
        return activate(names, ContextTrust.UNTRUSTED);
    }

    public SkillContextSource activate(
            Set<String> names, ContextTrust contentTrust) {
        if (Objects.requireNonNull(names, "names").size() > MAX_SKILLS) {
            throw new IllegalArgumentException(
                    "At most 256 skills may be activated");
        }
        return new SkillContextSource(this, names, contentTrust);
    }
}
