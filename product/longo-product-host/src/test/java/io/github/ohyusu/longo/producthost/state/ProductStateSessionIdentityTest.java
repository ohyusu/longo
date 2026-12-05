package io.github.ohyusu.longo.producthost.state;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class ProductStateSessionIdentityTest {
    @TempDir
    Path temporary;

    @Test
    void draftsKeepDistinctAdmittedCodeUnitsAcrossReopenUpdateAndDelete() throws Exception {
        assertDraftIsolation(List.of("?", "\\ud800", "\\udc00"));
    }

    @Test
    void taskContractsKeepDistinctAdmittedCodeUnitsAcrossReopenUpdateAndDelete() throws Exception {
        assertBriefIsolation(List.of("?", "\\ud800", "\\udc00"));
    }

    @Test
    void draftsKeepOrdinaryAndSupplementaryUnicodeSessionsIndependent() throws Exception {
        assertDraftIsolation(List.of("?", "\\ud83d\\ude42", "\\u00e9"));
    }

    @Test
    void taskContractsKeepOrdinaryAndSupplementaryUnicodeSessionsIndependent() throws Exception {
        assertBriefIsolation(List.of("?", "\\ud83d\\ude42", "\\u00e9"));
    }

    private void assertDraftIsolation(List<String> encodedSuffixes) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        ProductUiStateStore store = new ProductUiStateStore(stateFile, workspace);
        var preferences = store.read("").preferences();
        List<String> sessions = new ArrayList<>();
        List<AppProtocol.ProductPromptDraft> drafts = new ArrayList<>();
        long revision = 0;
        for (int index = 0; index < encodedSuffixes.size(); index++) {
            String session = admittedSession(encodedSuffixes.get(index));
            sessions.add(session);
            assertThat(store.read(session).sessionId()).isEqualTo(session);
            assertThat(store.read(session).draft().parts()).as("new admitted Session has no draft").isEmpty();
            var draft = new AppProtocol.ProductPromptDraft(1,
                    List.of(new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT,
                            "Draft " + index, "", "", "", Map.of())), List.of(), Map.of());
            drafts.add(draft);
            var result = store.update(new AppProtocol.ProductStateUpdateParams(revision, session, preferences, draft));
            assertThat(result.applied()).isTrue();
            revision = result.state().revision();
        }
        ProductUiStateStore reopened = new ProductUiStateStore(stateFile, workspace);
        for (int index = 0; index < sessions.size(); index++) {
            assertThat(reopened.read(sessions.get(index)).draft()).isEqualTo(drafts.get(index));
        }
        var stale = reopened.update(new AppProtocol.ProductStateUpdateParams(0, sessions.get(1), preferences,
                drafts.get(0)));
        assertThat(stale.applied()).isFalse();
        assertThat(stale.state().draft()).isEqualTo(drafts.get(1));
        reopened.deleteDraft(sessions.get(1));
        assertThat(reopened.read(sessions.get(1)).draft().parts()).isEmpty();
        assertThat(reopened.read(sessions.get(0)).draft()).isEqualTo(drafts.get(0));
        assertThat(reopened.read(sessions.get(2)).draft()).isEqualTo(drafts.get(2));
    }

    private void assertBriefIsolation(List<String> encodedSuffixes) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        ProductTaskBriefStore store = new ProductTaskBriefStore(stateFile, workspace);
        List<String> sessions = new ArrayList<>();
        for (int index = 0; index < encodedSuffixes.size(); index++) {
            String session = admittedSession(encodedSuffixes.get(index));
            sessions.add(session);
            assertThat(store.read(session).sessionId()).isEqualTo(session);
            assertThat(store.read(session).revision()).as("new admitted Session has no task contract").isZero();
            assertThat(store.ensure(session, "Objective " + index).objective()).isEqualTo("Objective " + index);
        }
        ProductTaskBriefStore reopened = new ProductTaskBriefStore(stateFile, workspace);
        for (int index = 0; index < sessions.size(); index++) {
            assertThat(reopened.read(sessions.get(index)).objective()).isEqualTo("Objective " + index);
        }
        var update = reopened.update(new AppProtocol.TaskBriefUpdateParams(sessions.get(1), 1, "Updated objective",
                List.of(), List.of()));
        assertThat(update.applied()).isTrue();
        assertThat(reopened.read(sessions.get(0)).objective()).isEqualTo("Objective 0");
        assertThat(reopened.read(sessions.get(2)).objective()).isEqualTo("Objective 2");
        var stale = reopened.update(new AppProtocol.TaskBriefUpdateParams(sessions.get(1), 1, "Stale objective",
                List.of(), List.of()));
        assertThat(stale.applied()).isFalse();
        assertThat(stale.brief().objective()).isEqualTo("Updated objective");
        assertThat(reopened.inherit("recovery-session", sessions.get(2)).objective()).isEqualTo("Objective 2");
        reopened.delete(sessions.get(1));
        assertThat(reopened.read(sessions.get(1)).revision()).isZero();
        assertThat(reopened.read(sessions.get(0)).objective()).isEqualTo("Objective 0");
        assertThat(reopened.read(sessions.get(2)).objective()).isEqualTo("Objective 2");
        assertThat(reopened.read("recovery-session").objective()).isEqualTo("Objective 2");
    }

    private static String admittedSession(String encodedSuffix) {
        String frame = "{\"jsonrpc\":\"2.0\",\"id\":\"state-identity\",\"method\":\"product/state/read\","
                + "\"params\":{\"sessionId\":\"session-" + encodedSuffix + "\"}}";
        var request = ProtocolJson.request(frame.getBytes(StandardCharsets.UTF_8));
        String session = ProtocolJson.params(request, AppProtocol.ProductStateReadParams.class).sessionId();
        assertThat(ProtocolJson.params(request, AppProtocol.TaskBriefReadParams.class).sessionId()).isEqualTo(session);
        assertThat(new SessionId(session).value()).isEqualTo(session);
        return session;
    }
}
