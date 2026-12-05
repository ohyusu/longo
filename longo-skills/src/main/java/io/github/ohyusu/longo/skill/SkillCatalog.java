package io.github.ohyusu.longo.skill;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable skill catalog supporting explicit progressive activation.
 */
public final class SkillCatalog {
    private static final int MAX_SKILLS = 256;
    private final List<AgentSkill> skills;
    private final String digest;

    /**
     * Creates a name-sorted catalog with unique skill identities.
     *
     * @param skills validated skill packages
     */
    public SkillCatalog(Collection<AgentSkill> skills) {
        Objects.requireNonNull(skills, "skills");
        if (skills.size() > MAX_SKILLS) {
            throw new IllegalArgumentException("A catalog must not contain more than 256 skills");
        }
        this.skills = skills.stream().sorted(Comparator.comparing(AgentSkill::name)).toList();
        Set<String> names = new HashSet<>();
        for (AgentSkill skill : this.skills) {
            if (!names.add(skill.name())) {
                throw new IllegalArgumentException("Duplicate skill name: " + skill.name());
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

    /**
     * Loads every package with conservative defaults.
     *
     * @param roots skill package directories
     * @return immutable catalog sorted by skill name
     */
    public static SkillCatalog load(Collection<Path> roots) {
        Objects.requireNonNull(roots, "roots");
        if (roots.size() > MAX_SKILLS) {
            throw new IllegalArgumentException("A catalog must not contain more than 256 skills");
        }
        SkillLoader loader = new SkillLoader();
        return new SkillCatalog(roots.stream().map(loader::load).toList());
    }

    /**
     * @return immutable skills sorted by name
     */
    public List<AgentSkill> skills() {
        return skills;
    }

    /**
     * @param name exact skill identity
     * @return the matching skill, if present
     */
    public Optional<AgentSkill> find(String name) {
        return skills
            .stream()
            .filter(skill -> skill.name().equals(name))
            .findFirst();
    }

    /**
     * @return deterministic digest of catalog-visible skill identities
     */
    public String digest() {
        return digest;
    }

    /**
     * Activates selected Skill content as untrusted guidance.
     *
     * @param names exact skill identities to activate
     * @return a Harness context contributor bound to this catalog snapshot
     */
    public SkillContextContributor activate(Set<String> names) {
        if (Objects.requireNonNull(names, "names").size() > MAX_SKILLS) {
            throw new IllegalArgumentException("At most 256 skills may be activated");
        }
        return new SkillContextContributor(this, names);
    }
}
