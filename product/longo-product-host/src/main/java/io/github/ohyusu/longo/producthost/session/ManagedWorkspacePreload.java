package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.IOException;
import java.nio.file.*;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/** Streams committed original resource packages before any service worker starts. No intents are promoted or retried. */
final class ManagedWorkspacePreload {
    private ManagedWorkspacePreload() {}

    static void restore(ProductResourceStore store, Runnable currentRegistration,
            Function<SessionRef, CompletionStage<Void>> preload) throws IOException {
        Objects.requireNonNull(store); Objects.requireNonNull(currentRegistration); Objects.requireNonNull(preload);
        currentRegistration.run();
        Path packages = store.resourceDataDirectory().resolve("catalog-v10/sessions");
        if (!packages.equals(packages.toRealPath()) || !Files.isDirectory(packages, LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("Original committed resource directory differs");
        try (var entries = Files.newDirectoryStream(packages)) {
            for (Path path : entries) {
                currentRegistration.run();
                if (!path.equals(path.toRealPath()) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    throw new IllegalStateException("Original committed resource package differs");
                Path planFile = path.resolve("resource-plan.json");
                if (!Files.exists(planFile, LinkOption.NOFOLLOW_LINKS)) {
                    if (Files.exists(path.resolve("resource-binding.json"), LinkOption.NOFOLLOW_LINKS))
                        throw new IllegalStateException("Committed resource binding has no original plan");
                    continue;
                }
                var plan = WorkspaceResourceDocuments.readPlan(ProductStoreLifecycle.read(planFile, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
                plan.requireLayout(store.resourceDataDirectory());
                if (!path.getFileName().toString().equals(SessionStorageKey.of(plan.ownerSessionId()))
                        || !plan.storeId().equals(store.storeId()))
                    throw new IllegalStateException("Original committed resource owner differs");
                // The store verifies ACTIVE publication, metadata, binding and original owner under its existing locks.
                var retained = store.readResourceCreation(plan.ownerSessionId());
                if (!ProductSessionIdentity.alias(retained.session()).equals(plan.ownerSessionId()))
                    throw new IllegalStateException("Original committed Session identity differs");
                // The Host re-observes the original creation through the borrowed source before authenticating the plan.
                Objects.requireNonNull(preload.apply(retained.session())).toCompletableFuture().join();
            }
        }
        currentRegistration.run();
    }
}
