package io.github.ohyusu.longo.producthost.state;

import java.util.stream.IntStream;
import org.assertj.core.api.Assertions;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class ProductTaskBriefStoreTest {
    @TempDir
    Path temporary;

    @Test
    void createsOncePersistsStructuredContractAndRejectsStaleRevision() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/code/ui.json");
        Clock clock = Clock.fixed(Instant.parse("2026-08-22T10:00:00Z"), ZoneOffset.UTC);
        ProductTaskBriefStore store = new ProductTaskBriefStore(stateFile, workspace, clock);

        AppProtocol.TaskBriefReadResult initial = store.read("session-a");
        assertThat(initial.revision()).isZero();

        AppProtocol.TaskBriefReadResult created = store.ensure("session-a", "Fix retry semantics");
        assertThat(created.revision()).isEqualTo(1);
        assertThat(store.ensure("session-a", "must not overwrite").objective()).isEqualTo("Fix retry semantics");

        AppProtocol.TaskBriefUpdateResult updated = store.update(
                new AppProtocol.TaskBriefUpdateParams("session-a", 1, "Preserve retry context",
                        List.of(
                                new AppProtocol.TaskBriefItem("criterion:context", "Context survives every retry",
                                        AppProtocol.TaskCriterionEvidenceBinding.CURRENT_VERIFICATION)),
                        List.of(new AppProtocol.TaskBriefItem("constraint:api", "Keep the public API stable"))));
        assertThat(updated.applied()).isTrue();
        assertThat(updated.brief().revision()).isEqualTo(2);

        ProductTaskBriefStore restarted = new ProductTaskBriefStore(stateFile, workspace, clock);
        assertThat(restarted.read("session-a")).isEqualTo(updated.brief());
        assertThat(restarted.read("session-a").successCriteria().get(0).evidenceBinding())
            .isEqualTo(AppProtocol.TaskCriterionEvidenceBinding.CURRENT_VERIFICATION);
        AppProtocol.TaskBriefUpdateResult conflict =
                restarted.update(new AppProtocol.TaskBriefUpdateParams("session-a", 1, "stale", List.of(), List.of()));
        assertThat(conflict.applied()).isFalse();
        assertThat(conflict.brief()).isEqualTo(updated.brief());

        String persisted = Files.readString(stateFile.getParent().resolve("task-briefs-v1.json"));
        assertThat(persisted).doesNotContain("session-a", workspace.toString());
    }

    @Test
    void acceptedBriefUpdatesRemainReadableAndCapacityRejectionPreservesTheLastSnapshot() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("bounded-workspace"));
        Path stateFile = temporary.resolve("bounded-state/code/ui.json");
        Path persisted = stateFile.getParent().resolve("task-briefs-v1.json");
        ProductTaskBriefStore store = new ProductTaskBriefStore(stateFile, workspace);
        AppProtocol.TaskBriefReadResult baseline = store.ensure("baseline", "Retain the admitted task contract");
        List<AppProtocol.TaskBriefItem> items = IntStream.range(0, 32)
            .mapToObj(index -> new AppProtocol.TaskBriefItem("item:" + index, "Bounded item"))
            .toList();

        for (int index = 0; index < 512; index++) {
            String session = "session-" + index;
            AppProtocol.TaskBriefUpdateParams update =
                    new AppProtocol.TaskBriefUpdateParams(session, 0, "Objective " + index, items, items);
            byte[] before = Files.readAllBytes(persisted);
            assertThat(store.read("baseline")).isEqualTo(baseline);
            AppProtocol.TaskBriefUpdateResult accepted;
            try {
                accepted = store.update(update);
            } catch (RuntimeException capacityFailure) {
                assertThat(index).isGreaterThan(0);
                assertThat(Files.readAllBytes(persisted)).isEqualTo(before);
                ProductTaskBriefStore reopened = new ProductTaskBriefStore(stateFile, workspace);
                assertThat(reopened.read("baseline")).isEqualTo(baseline);
                assertThat(reopened.read(session).revision()).isZero();
                assertThat(reopened.read("session-" + (index - 1)).revision()).isEqualTo(1);
                return;
            }
            assertThat(accepted.applied()).isTrue();
            ProductTaskBriefStore reopened = new ProductTaskBriefStore(stateFile, workspace);
            Assertions.assertThatCode(() -> {
                assertThat(reopened.read(session)).isEqualTo(accepted.brief());
                assertThat(reopened.read("baseline")).isEqualTo(baseline);
            }).doesNotThrowAnyException();
        }
        throw new AssertionError("Expected the bounded store to reject before publishing an unreadable snapshot");
    }

    @Test
    void recoveryBranchInheritsTheOriginalContractWithoutReplacingEitherSide() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("recovery-workspace"));
        Path stateFile = temporary.resolve("recovery-state/code/ui.json");
        Clock clock = Clock.fixed(Instant.parse("2026-08-29T10:00:00Z"), ZoneOffset.UTC);
        ProductTaskBriefStore store = new ProductTaskBriefStore(stateFile, workspace, clock);
        store.ensure("source-session", "Explain the confirmed workspace state without changing files.");

        AppProtocol.TaskBriefReadResult inherited = store.inherit("recovery-session", "source-session");

        assertThat(inherited.objective()).isEqualTo("Explain the confirmed workspace state without changing files.");
        assertThat(store.ensure("recovery-session", "Continue only from confirmed local evidence").objective())
            .isEqualTo(inherited.objective());
        assertThat(store.read("source-session").objective()).isEqualTo(inherited.objective());
        assertThat(store.read("source-session").revision()).isEqualTo(inherited.revision());
    }
}
