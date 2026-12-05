package io.github.ohyusu.longo.producthost.state;

import tools.jackson.core.JacksonException;
import java.util.Collections;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ProductUiStateStoreTest {
    @TempDir
    Path temporary;

    @Test
    void everyAcceptedDraftStateCanBeReadAndOversizedStructurePreservesOldRevision() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("structured-workspace"));
        ProductUiStateStore store = new ProductUiStateStore(temporary.resolve("drafts/ui.json"), workspace);
        var preferences = store.read("").preferences();
        var part = new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "x", "", "", "", Map.of());
        var draft = new AppProtocol.ProductPromptDraft(1, Collections.nCopies(256, part), List.of(), Map.of());
        long revision = 0;
        boolean rejected = false;
        for (int index = 0; index < 64; index++) {
            String session = "structured-draft-" + index;
            try {
                var result =
                        store.update(new AppProtocol.ProductStateUpdateParams(revision, session, preferences, draft));
                assertThat(result.applied()).isTrue();
                revision++;
                assertThat(store.read(session).draft()).isEqualTo(draft);
            } catch (JacksonException oversized) {
                rejected = true;
                assertThat(store.read(session).revision()).isEqualTo(revision);
                assertThat(store.read(session).draft().parts()).isEmpty();
                break;
            }
        }
        assertThat(rejected).isTrue();
        store.deleteDraft("structured-draft-0");
        assertThat(store.read("structured-draft-0").draft().parts()).isEmpty();
    }

    @Test
    void persistsStructuredDraftWithoutEditorStateAndRejectsStaleRevision() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/code/ui.json");
        ProductUiStateStore store = new ProductUiStateStore(stateFile, workspace);

        AppProtocol.ProductStateReadResult initial = store.read("");
        assertThat(initial.revision()).isZero();
        assertThat(initial.preferences().theme()).isEqualTo(AppProtocol.ProductTheme.SYSTEM);
        assertThat(initial.preferences().sessionWidth()).isEqualTo(304);
        assertThat(initial.draft().parts()).isEmpty();

        AppProtocol.ProductPromptDraft draft = new AppProtocol.ProductPromptDraft(1,
                List.of(new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "修复 ", "", "", "",
                                Map.of()),
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "", "file",
                                "ref-1", "OrderService.java", Map.of("path", "src/OrderService.java"))), List.of(),
                Map.of("source", "composer"));
        AppProtocol.ProductUiPreferences preferences = new AppProtocol.ProductUiPreferences(AppProtocol.ProductTheme.DARK,
                "zh-CN", true, 260, 460, AppProtocol.ProductDetailTab.DIFF,
                AppProtocol.ProductTranscriptMode.DIAGNOSTICS);

        AppProtocol.ProductStateUpdateResult written =
                store.update(new AppProtocol.ProductStateUpdateParams(0, "session-a", preferences, draft));
        assertThat(written.applied()).isTrue();
        assertThat(written.state().revision()).isEqualTo(1);

        ProductUiStateStore restarted = new ProductUiStateStore(stateFile, workspace);
        AppProtocol.ProductStateReadResult restored = restarted.read("session-a");
        assertThat(restored.preferences()).isEqualTo(preferences);
        assertThat(restored.draft()).isEqualTo(draft);
        assertThat(Files.readString(stateFile)).doesNotContain("lexical", "editorState", "root");

        AppProtocol.ProductStateUpdateResult conflict = restarted.update(
                new AppProtocol.ProductStateUpdateParams(0, "session-a", initial.preferences(), initial.draft()));
        assertThat(conflict.applied()).isFalse();
        assertThat(conflict.state().revision()).isEqualTo(1);
        assertThat(conflict.state().draft()).isEqualTo(draft);
    }

    @Test
    void keepsDraftsScopedByWorkspaceAndSessionDigest() throws Exception {
        Path firstWorkspace = Files.createDirectory(temporary.resolve("first"));
        Path secondWorkspace = Files.createDirectory(temporary.resolve("second"));
        Path stateFile = temporary.resolve("state/code/ui.json");
        ProductUiStateStore first = new ProductUiStateStore(stateFile, firstWorkspace);
        ProductUiStateStore second = new ProductUiStateStore(stateFile, secondWorkspace);
        AppProtocol.ProductPromptDraft draft = new AppProtocol.ProductPromptDraft(1,
                List.of(
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "private draft", "",
                                "", "", Map.of())), List.of(), Map.of());

        assertThat(first
            .update(new AppProtocol.ProductStateUpdateParams(0, "same-session", first.read("").preferences(), draft))
            .applied())
            .isTrue();
        assertThat(second.read("same-session").draft().parts()).isEmpty();
        assertThat(Files.readString(stateFile))
            .doesNotContain("same-session", firstWorkspace.toString(), secondWorkspace.toString());
    }
}
