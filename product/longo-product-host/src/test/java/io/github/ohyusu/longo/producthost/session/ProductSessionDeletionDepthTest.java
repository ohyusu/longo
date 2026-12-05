package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ProductSessionDeletionDepthTest {
    @TempDir Path root;

    @Test
    void traversesTheCatalogCapacityWithoutConsumingTheThreadStack() throws Exception {
        var candidateType = Class.forName(ProductSessionStore.class.getName() + "$Candidate");
        var constructor = candidateType.getDeclaredConstructor(
                ProductSessionCatalogMetadata.CatalogMetadata.class, Instant.class, long.class);
        constructor.setAccessible(true);
        var collect = ProductSessionStore.class.getDeclaredMethod("collectLogicalTaskForDeletion",
                candidateType, Map.class, java.util.Set.class, List.class);
        collect.setAccessible(true);
        Path workspace = root.toRealPath();
        var profile = ProductModelProfile.parse("deepseek", "fixture-model", "auto", 1024, "FIXED");
        var environment = io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment.local(workspace);
        List<Object> generations = new ArrayList<>();
        Map<String, List<Object>> children = new java.util.HashMap<>();
        for (int index = 0; index < 20_000; index++) {
            var metadata = new ProductSessionCatalogMetadata.CatalogMetadata(
                    ProductSessionCatalogMetadata.FORMAT_VERSION, "depth-" + index, workspace.toString(),
                    "2026-11-16T00:00:00Z", profile, profile, environment,
                    index == 0 ? ProductSessionCatalogMetadata.SessionPurpose.ROOT
                            : ProductSessionCatalogMetadata.SessionPurpose.RECOVERY,
                    index == 0 ? ProductSessionCatalogMetadata.ModelProfileOrigin.ROOT
                            : ProductSessionCatalogMetadata.ModelProfileOrigin.INHERIT,
                    index == 0 ? ProductSessionCatalogMetadata.VersionOrigin.ROOT
                            : ProductSessionCatalogMetadata.VersionOrigin.LATEST,
                    index == 0 ? "" : "depth-" + (index - 1), index == 0 ? 0L : 1L);
            Object candidate = constructor.newInstance(metadata, Instant.EPOCH, 0L);
            generations.add(candidate);
            if (index > 0) children.put("depth-" + (index - 1), List.of(candidate));
        }
        List<Object> deletionOrder = new ArrayList<>();
        collect.invoke(null, generations.get(0), children, new java.util.HashSet<String>(), deletionOrder);
        Collections.reverse(generations);
        assertThat(deletionOrder).containsExactlyElementsOf(generations);
    }

    @Test
    void deletesRecoveryPackagesAndRetainsEveryCleanupTombstoneAfterReopen() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace")).toRealPath();
        Path data = root.resolve("sessions");
        var profile = ProductModelProfile.parse("deepseek", "fixture-model", "auto", 1024, "FIXED");
        var catalog = new ProductSessionStore(data, workspace, profile);
        SessionId first = SessionId.of("depth-0");
        var original = new SessionEntry(1, RunId.of("original-run"),
                AgentMessage.user(MessageId.of("original-input"), "Retain the original recovery input"),
                Instant.parse("2026-11-16T00:00:00Z"), Map.of());
        catalog.prepare(first);
        catalog.append(first, 0, List.of(original)).toCompletableFuture().join();
        Path packages = data.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION + "/sessions");
        var metadata = ProductSessionCatalogMetadata.readMetadata(packages.resolve(SessionStorageKey.of(first)));
        List<SessionId> identities = new ArrayList<>();
        identities.add(first);
        // Construct valid retained generations through the production metadata codec
        // and FileSessionStore, without spending this regression on recovery dispatch.
        for (int index = 1; index < 32; index++) {
            SessionId current = SessionId.of("depth-" + index);
            Path path = OwnerPrivateStateFiles.privateDirectory(
                    packages.resolve(SessionStorageKey.of(current)), "Recovery fixture package");
            ProductSessionCatalogMetadata.writeMetadata(path, new ProductSessionCatalogMetadata.CatalogMetadata(
                    metadata.formatVersion(), current.value(), metadata.workspace(), metadata.createdAt(),
                    metadata.modelProfile(), metadata.creationModelProfile(), metadata.executionEnvironment(),
                    ProductSessionCatalogMetadata.SessionPurpose.RECOVERY,
                    ProductSessionCatalogMetadata.ModelProfileOrigin.INHERIT,
                    ProductSessionCatalogMetadata.VersionOrigin.LATEST, identities.get(index - 1).value(), 1));
            new FileSessionStore(path).append(current, 0, List.of(original)).toCompletableFuture().join();
            identities.add(current);
        }

        var deletion = catalog.deleteTask(first);

        List<SessionId> childBeforeParent = new ArrayList<>(identities);
        Collections.reverse(childBeforeParent);
        assertThat(deletion.sessionIds()).containsExactlyElementsOf(childBeforeParent);
        assertThat(deletion.releasedExecutionEnvironments()).isEmpty();
        try (var remaining = Files.list(packages)) {
            assertThat(remaining.toList()).isEmpty();
        }
        assertThat(new ProductSessionStore(data, workspace, profile).pendingTaskDeletions().sessionIds())
                .containsExactlyInAnyOrderElementsOf(identities);
    }
}
