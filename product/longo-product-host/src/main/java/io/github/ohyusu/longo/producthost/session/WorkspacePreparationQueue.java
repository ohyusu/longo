package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Durable waiting hints, never a worker attempt or a substitute for original creation and resource authorization. */
final class WorkspacePreparationQueue {
    static final class Full extends IllegalStateException {
        Full() { super("session.resource-capacity-exhausted"); }
    }

    /** One pending check per host. The timer never executes preparation or opens a workspace. */
    static final class Wakeup {
        private final ProductResourceStore store;
        private final Executor timer;
        private final Executor worker;
        private final BooleanSupplier closed;
        private final Runnable resume;
        private final AtomicBoolean scheduled = new AtomicBoolean();

        Wakeup(ProductResourceStore store, Executor timer, Executor worker, BooleanSupplier closed, Runnable resume) {
            this.store = store;
            this.timer = timer;
            this.worker = worker;
            this.closed = closed;
            this.resume = resume;
        }

        void request() {
            if (closed.getAsBoolean() || !scheduled.compareAndSet(false, true)) return;
            timer.execute(() -> {
                if (closed.getAsBoolean()) return;
                try { worker.execute(this::check); }
                catch (RejectedExecutionException busy) {
                    scheduled.set(false);
                    request();
                }
            });
        }

        private void check() {
            scheduled.set(false);
            if (closed.getAsBoolean()) return;
            try {
                if (store.withProductControl(() -> store.hasPreparationSlot(null))) {
                    resume.run();
                    return;
                }
            } catch (RuntimeException unavailable) {
                System.err.println("longo-managed: retained Workspace queue unavailable");
            }
            request();
        }
    }

    private WorkspacePreparationQueue() {}

    private static Path marker(ProductResourceStore store, SessionRef ref) {
        return store.resourceDataDirectory().resolve("catalog-v10/resource-requests")
                .resolve(ProductSessionIdentity.storageKey(ref) + ".waiting.json");
    }

    static boolean hasMarker(ProductResourceStore store, SessionRef ref) {
        return Files.exists(marker(store, ref), LinkOption.NOFOLLOW_LINKS);
    }

    private static byte[] encode(ProductResourceStore store, SessionRef ref, String receipt) {
        return WorkspaceResourceDocuments.encode(Map.of("storeId", store.storeId().toString(),
                "sessionKey", ProductSessionIdentity.storageKey(ref), "creationReceiptDigest", receipt), 4096);
    }

    /** Called under product control. Successful package publication supersedes this immutable waiting hint. */
    static void record(ProductResourceStore store, SessionRef ref, String receipt) throws IOException {
        Path path = marker(store, ref);
        OwnerPrivateStateFiles.privateDirectory(path.getParent(), "Managed resource preparation queue");
        WorkspaceResourcePreparation.writeExact(path, encode(store, ref, receipt));
    }

    static boolean waiting(ProductResourceStore store, SessionRef ref, String receipt) {
        return store.withProductControl(() -> {
            Path published = store.resourceDataDirectory().resolve("catalog-v10/sessions")
                    .resolve(ProductSessionIdentity.storageKey(ref)).resolve("metadata.json");
            if (Files.exists(published, LinkOption.NOFOLLOW_LINKS)) return false;
            Path path = marker(store, ref);
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return false;
            if (!Arrays.equals(ProductStoreLifecycle.read(path, 4096), encode(store, ref, receipt)))
                throw new IllegalStateException("session.resource-queue-identity-mismatch");
            return true;
        });
    }
}
