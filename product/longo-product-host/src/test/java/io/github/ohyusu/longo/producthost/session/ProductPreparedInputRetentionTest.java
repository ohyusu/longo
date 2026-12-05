package io.github.ohyusu.longo.producthost.session;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputPrompt;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Original retained prompt survives a real inbox mutation between Product preparation and Core offer. */
class ProductPreparedInputRetentionTest {
    private static final SessionId SESSION = SessionId.of("prepared-input-session");
    private static final RunId RUN = RunId.of("prepared-input-run");
    @TempDir Path temporary;

    @ParameterizedTest
    @ValueSource(strings = {"CLAIM_EMPTY", "CONSUME_PREVIOUS", "NO_INTERLEAVE"})
    void originalPreparedPromptSurvivesRunThreadBeforeOffer(String scenario) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = temporary.resolve("state");
        var inbox = new ProductSessionInputInbox(state, workspace, Clock.systemUTC());
        var previous = AgentMessage.user(MessageId.of("previous-input"), "previous");
        if (scenario.equals("CONSUME_PREVIOUS")) {
            inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, previous);
            assertEquals(List.of(previous), inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING));
        }
        var id = MessageId.of("prepared-input");
        var prompt = prompt("Review ", "OrderService.java");
        inbox.preparePrompt(SESSION, id, prompt);
        assertTrue(inbox.prompt(SESSION, id).isEmpty(), "preparation alone does not admit an input");
        var runThread = Executors.newSingleThreadExecutor();
        try {
            runThread.submit(() -> {
                if (scenario.equals("CLAIM_EMPTY")) {
                    assertTrue(inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING).isEmpty());
                } else if (scenario.equals("CONSUME_PREVIOUS")) {
                    inbox.markConsumed(SESSION, RUN, List.of(previous));
                }
            }).get(5, TimeUnit.SECONDS);
        } finally {
            runThread.shutdownNow();
            assertTrue(runThread.awaitTermination(5, TimeUnit.SECONDS));
        }
        var restarted = new ProductSessionInputInbox(state, workspace, Clock.systemUTC());
        assertTrue(restarted.prompt(SESSION, id).isEmpty());
        restarted.offer(SESSION, RUN, SessionInputPlacement.STEERING,
                AgentMessage.user(id, "Review @file:src/OrderService.java"));
        assertEquals(new CodeSessionInputPrompt(prompt, true), restarted.prompt(SESSION, id).orElseThrow());
        assertEquals(1, restarted.snapshot(SESSION).stream().filter(item -> item.message().id().equals(id)).count());
    }

    @Test
    void explicitAbandonmentReleasesOnlyTheUnacceptedPrompt() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        var inbox = new ProductSessionInputInbox(temporary.resolve("state"), workspace, Clock.systemUTC());
        var id = MessageId.of("abandoned-input");
        inbox.preparePrompt(SESSION, id, prompt("Review ", "Old.java"));
        inbox.abandonPreparedPrompt(SESSION, id);
        var replacement = prompt("Fix ", "New.java");
        inbox.preparePrompt(SESSION, id, replacement);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, AgentMessage.user(id, "Fix @file:src/New.java"));
        inbox.abandonPreparedPrompt(SESSION, id);
        assertEquals(new CodeSessionInputPrompt(replacement, true), inbox.prompt(SESSION, id).orElseThrow());
    }

    @Test
    void terminalHistoryCompactionStillRemovesItsOldPromptMaterial() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = temporary.resolve("state");
        var inbox = new ProductSessionInputInbox(state, workspace, Clock.systemUTC());
        for (int index = 0; index < 257; index++) {
            var id = MessageId.of("history-" + index);
            if (index == 0) inbox.preparePrompt(SESSION, id, prompt("Review ", "Old.java"));
            var message = AgentMessage.user(id, "history " + index);
            inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, message);
            assertEquals(List.of(message), inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING));
            inbox.markConsumed(SESSION, RUN, List.of(message));
        }
        var pendingId = MessageId.of("current-input");
        var pending = prompt("Fix ", "Current.java");
        inbox.preparePrompt(SESSION, pendingId, pending);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP,
                AgentMessage.user(pendingId, "Fix @file:src/Current.java"));
        var restarted = new ProductSessionInputInbox(state, workspace, Clock.systemUTC());
        assertEquals(new CodeSessionInputPrompt(pending, true), restarted.prompt(SESSION, pendingId).orElseThrow());
        assertFalse(restarted.snapshot(SESSION).stream().anyMatch(item -> item.message().id().value().equals("history-0")));
        List<Path> retained;
        try (var files = Files.walk(state)) {
            retained = files.filter(path -> path.getFileName().toString().endsWith(".json")).toList();
        }
        assertEquals(1, retained.size());
        var json = io.github.ohyusu.longo.producthost.statefile.RetainedStateJson.mapper()
                .readTree(Files.readAllBytes(retained.get(0)));
        assertEquals(1, json.get("prompts").size(), "bounded terminal compaction must also release its prompt material");
        assertEquals(pendingId.value(), json.get("prompts").get(0).get("messageId").stringValue());
    }

    private static AppProtocol.ProductPromptSubmission prompt(String text, String label) {
        return new AppProtocol.ProductPromptSubmission(1, List.of(
                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT,
                        text, "", "", "", Map.of()),
                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE,
                        "", "file", "workspace-ref:" + "a".repeat(64), label, Map.of("path", "src/" + label))),
                List.of(), Map.of());
    }
}
