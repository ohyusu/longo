package com.alibaba.compileflow.agent.skills;

import com.alibaba.compileflow.agent.api.context.ContextItem;
import com.alibaba.compileflow.agent.api.context.ContextSourceContext;
import com.alibaba.compileflow.agent.api.context.ContextTrust;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Collections;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SkillLoaderTest {

    @TempDir
    Path temporaryDirectory;

    @Test
    void loadsOpenSkillFormatAndTreatsAllowedToolsAsMetadataOnly()
            throws IOException {
        Path root = createSkill(
                "order-review",
                """
                        ---
                        name: order-review
                        description: Review suspicious orders when fraud signals appear.
                        license: Apache-2.0
                        compatibility: Requires an order lookup capability.
                        metadata:
                          author: compileflow
                          version: "1.0.0"
                        allowed-tools: lookupOrder cancelOrder
                        ---
                        # Order review

                        Inspect evidence before proposing an action.
                        """);

        AgentSkill skill = new SkillLoader().load(root);

        assertThat(skill.name()).isEqualTo("order-review");
        assertThat(skill.version()).isEqualTo("1.0.0");
        assertThat(skill.allowedTools())
                .containsExactly("lookupOrder", "cancelOrder");
        assertThat(skill.packageDigest()).matches("[0-9a-f]{64}");
        assertThat(skill.artifactDigest()).contains(skill.packageDigest());

        assertThatThrownBy(() -> new AgentSkill(
                skill.name(),
                skill.description(),
                skill.version(),
                skill.license(),
                skill.compatibility(),
                skill.metadata(),
                Collections.nCopies(257, "lookupOrder"),
                skill.instructions(),
                skill.root(),
                skill.packageDigest()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowedTools");
    }

    @Test
    void loaderConfigurationRetainsAConservativeHardCeiling() {
        assertThatThrownBy(() -> new SkillLoaderOptions(
                1_024, 10_001, 64L * 1_048_576))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxPackageFiles");
        assertThatThrownBy(() -> new SkillLoaderOptions(
                1_024, 512, 256L * 1_048_576 + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256 MiB");
    }

    @Test
    void packageDigestCoversProgressivelyLoadedReferenceFiles()
            throws IOException {
        Path root = createSkill(
                "document-check",
                """
                        ---
                        name: document-check
                        description: Check documents using a bundled reference.
                        ---
                        Read references/RULES.md when details are required.
                        """);
        Path references = Files.createDirectories(root.resolve("references"));
        Path rules = references.resolve("RULES.md");
        Files.writeString(rules, "rule one");
        String before = new SkillLoader().load(root).packageDigest();

        Files.writeString(rules, "rule two");
        String after = new SkillLoader().load(root).packageDigest();

        assertThat(after).isNotEqualTo(before);
    }

    @Test
    void exposesCatalogMetadataBeforeOnlyActivatedBodies()
            throws IOException {
        AgentSkill first = new SkillLoader().load(createSkill(
                "first-skill",
                """
                        ---
                        name: first-skill
                        description: First skill description.
                        ---
                        FIRST SECRET INSTRUCTIONS
                        """));
        AgentSkill second = new SkillLoader().load(createSkill(
                "second-skill",
                """
                        ---
                        name: second-skill
                        description: Second skill description.
                        ---
                        SECOND SECRET INSTRUCTIONS
                        """));
        SkillContextSource source = new SkillCatalog(List.of(first, second))
                .activate(Set.of("second-skill"));

        List<ContextItem> items = source.load(context())
                .toCompletableFuture().join();

        assertThat(items).extracting(ContextItem::id)
                .containsExactly("skill-catalog", "skill-second-skill");
        assertThat(items.get(0).content())
                .contains("First skill description")
                .doesNotContain("FIRST SECRET INSTRUCTIONS")
                .doesNotContain("SECOND SECRET INSTRUCTIONS");
        assertThat(items.get(1).content())
                .contains("SECOND SECRET INSTRUCTIONS");
        assertThat(items.get(1).trust()).isEqualTo(ContextTrust.UNTRUSTED);
        assertThat(items.get(1).metadata())
                .containsKey("skill.allowed-tools.advisory");
    }

    @Test
    void rejectsNameDirectoryMismatchAndDuplicateYamlKeys()
            throws IOException {
        Path mismatch = createSkill(
                "actual-directory",
                """
                        ---
                        name: different-name
                        description: Invalid package.
                        ---
                        instructions
                        """);
        Path duplicate = createSkill(
                "duplicate-fields",
                """
                        ---
                        name: duplicate-fields
                        name: duplicate-fields
                        description: Invalid package.
                        ---
                        instructions
                        """);

        assertThatThrownBy(() -> new SkillLoader().load(mismatch))
                .isInstanceOf(SkillLoadException.class)
                .satisfies(failure -> assertThat(
                        ((SkillLoadException) failure).code())
                        .isEqualTo("skill.name-directory-mismatch"));
        assertThatThrownBy(() -> new SkillLoader().load(duplicate))
                .isInstanceOf(SkillLoadException.class)
                .satisfies(failure -> assertThat(
                        ((SkillLoadException) failure).code())
                        .isEqualTo("skill.frontmatter-invalid"));
    }

    private Path createSkill(String name, String content) throws IOException {
        Path root = Files.createDirectories(temporaryDirectory.resolve(name));
        Files.writeString(root.resolve("SKILL.md"), content);
        return root;
    }

    private static ContextSourceContext context() {
        return new ContextSourceContext(
                RunId.of("run_1"),
                TurnId.of("turn_1"),
                List.of(),
                Map.of(),
                Instant.parse("2026-08-01T00:01:00Z"),
                () -> false);
    }
}
