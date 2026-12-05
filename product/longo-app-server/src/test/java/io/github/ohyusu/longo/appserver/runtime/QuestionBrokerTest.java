package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QuestionBrokerTest {
    private static final Instant NOW = Instant.parse("2026-08-22T12:00:00Z");

    @Test
    void exactAnswerSettlesOnlyAfterItsWireRelease() {
        QuestionBroker broker = new QuestionBroker(true, Clock.fixed(NOW, ZoneOffset.UTC));
        List<QuestionBroker.Notice> notices = new ArrayList<>();
        broker.attach(notices::add);

        var pending = broker.ask(request("question-one", List.of("PostgreSQL", "SQLite"), false));

        assertThat(pending.toCompletableFuture()).isNotCompleted();
        assertThat(notices)
            .singleElement()
            .satisfies(notice -> assertThat(notice.request().interactionId()).isEqualTo("question-one"));
        QuestionBroker.Decision decision = broker.claim(new AppProtocol.QuestionAnswerParams("question-one", "SQLite"));
        assertThat(broker.isPending("question-one")).isFalse();
        assertThat(pending.toCompletableFuture()).isNotCompleted();

        decision.release().run();

        assertThat(pending.toCompletableFuture().join().value()).isEqualTo("SQLite");
        assertThat(pending.toCompletableFuture().join().answeredAt()).isEqualTo(NOW);
    }

    @Test
    void invalidOptionCannotClaimOrLoseThePendingQuestion() {
        QuestionBroker broker = new QuestionBroker(true, Clock.fixed(NOW, ZoneOffset.UTC));
        broker.attach(ignored -> {});
        var pending = broker.ask(request("question-options", List.of("A", "B"), false));

        assertThatThrownBy(() -> broker.claim(new AppProtocol.QuestionAnswerParams("question-options", "C")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("offered option");
        assertThat(broker.isPending("question-options")).isTrue();
        assertThat(pending.toCompletableFuture()).isNotCompleted();
    }

    @Test
    void disabledOrDisconnectedSurfaceFailsClosed() {
        QuestionBroker disabled = new QuestionBroker(false, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(disabled.available()).isFalse();
        assertThatThrownBy(() -> disabled.ask(request("disabled", List.of(), true)).toCompletableFuture().join())
            .hasRootCauseMessage("Client did not negotiate question requests");

        QuestionBroker enabled = new QuestionBroker(true, Clock.fixed(NOW, ZoneOffset.UTC));
        enabled.attach(ignored -> {});
        var pending = enabled.ask(request("disconnect", List.of(), true));
        enabled.close();
        assertThatThrownBy(() -> pending.toCompletableFuture().join())
            .hasRootCauseMessage("Question bridge closed before answer");
    }

    @Test
    void closedBrokerCannotReleaseClaimedAnswerWhileAnotherCompletionBlocks() throws Exception {
        QuestionBroker broker = new QuestionBroker(true, Clock.fixed(NOW, ZoneOffset.UTC));
        broker.attach(ignored -> {});
        var first = broker.ask(request("closing-first", List.of(), true)).toCompletableFuture();
        var pending = broker.ask(request("closing-claimed", List.of("A"), false)).toCompletableFuture();
        QuestionBroker.Decision decision = broker.claim(
                new AppProtocol.QuestionAnswerParams("closing-claimed", "A"));
        CountDownLatch closeCompletionEntered = new CountDownLatch(1);
        CountDownLatch releaseCloseCompletion = new CountDownLatch(1);
        var firstCompletion = first.handle((answer, failure) -> {
            closeCompletionEntered.countDown();
            try {
                if (!releaseCloseCompletion.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Test did not release the first close callback");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return null;
        });
        Thread closer = new Thread(broker::close, "question-broker-close-test");
        closer.setDaemon(true);
        closer.start();
        try {
            assertThat(closeCompletionEntered.await(3, TimeUnit.SECONDS)).isTrue();
            // close already owns both unresolved questions, but an earlier callback delays settlement.
            // A later wire callback must not take the claimed answer back from that close owner.
            decision.release().run();
            assertThat(pending).isNotCompleted();
        } finally {
            releaseCloseCompletion.countDown();
            closer.join(3_000);
            broker.close();
        }

        assertThat(closer.isAlive()).isFalse();
        firstCompletion.join();
        assertThatThrownBy(pending::join).hasRootCauseMessage("Question bridge closed before answer");
    }

    private static CodeQuestionProvider.Request request(String interactionId, List<String> options,
            boolean allowFreeText) {
        return new CodeQuestionProvider.Request(interactionId, new RunId("run-question"), new TurnId("turn-question"),
                new ToolCallId("call-question"), "Which safe implementation should the Agent use?", options,
                allowFreeText, NOW.plusSeconds(300));
    }
}
