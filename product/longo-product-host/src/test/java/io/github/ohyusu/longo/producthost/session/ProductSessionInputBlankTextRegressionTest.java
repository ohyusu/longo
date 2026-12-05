package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.input.SessionInputMutationOutcome;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import io.github.ohyusu.longo.harness.session.input.SessionInputStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.stream.Stream;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(10)
class ProductSessionInputBlankTextRegressionTest {
    private static final SessionId SESSION = SessionId.of("blank-input-session");
    private static final RunId RUN = RunId.of("blank-input-run");
    private static final MessageId INPUT = MessageId.of("blank-input-message");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-28T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path temporary;

    @ParameterizedTest(name = "offer: {0}")
    @MethodSource("textCases")
    void offeredTextRoundTripsThroughAReopenedInbox(String label, String text) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        ProductSessionInputInbox inbox = open(workspace);
        AgentMessage message = AgentMessage.user(INPUT, text);

        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, message);

        ProductSessionInputInbox reopened = open(workspace);
        assertThat(reopened.snapshot(SESSION)).singleElement().satisfies(item -> {
            assertThat(item.message()).isEqualTo(message);
            assertThat(item.message().requireTextOnly()).isEqualTo(text);
            assertThat(item.status()).isEqualTo(SessionInputStatus.PENDING);
        });
        assertThat(reopened.claim(SESSION, RUN, SessionInputPlacement.STEERING)).containsExactly(message);
        assertThat(open(workspace).snapshot(SESSION)).singleElement().satisfies(item -> {
            assertThat(item.message()).isEqualTo(message);
            assertThat(item.status()).isEqualTo(SessionInputStatus.CLAIMED);
        });
    }

    @ParameterizedTest(name = "replace: {0}")
    @MethodSource("textCases")
    void replacementTextRoundTripsThroughAReopenedInbox(String label, String text) throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        ProductSessionInputInbox inbox = open(workspace);
        AgentMessage original = AgentMessage.user(INPUT, "original accepted input");
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, original);
        long revision = inbox.snapshot(SESSION).get(0).revision();
        AgentMessage replacement = AgentMessage.user(INPUT, text);

        assertThat(inbox.replace(SESSION, INPUT, revision, replacement).outcome())
                .isEqualTo(SessionInputMutationOutcome.APPLIED);

        ProductSessionInputInbox reopened = open(workspace);
        assertThat(reopened.snapshot(SESSION)).singleElement().satisfies(item -> {
            assertThat(item.message()).isEqualTo(replacement);
            assertThat(item.message().requireTextOnly()).isEqualTo(text);
            assertThat(item.revision()).isEqualTo(revision + 1);
            assertThat(item.placement()).isEqualTo(SessionInputPlacement.FOLLOW_UP);
        });
        assertThat(reopened.replace(SESSION, INPUT, revision + 1,
                AgentMessage.user(MessageId.of("foreign-input-message"), "foreign")).outcome())
                .isEqualTo(SessionInputMutationOutcome.INVALID_TRANSITION);
        assertThat(open(workspace).snapshot(SESSION)).singleElement()
                .satisfies(item -> assertThat(item.message()).isEqualTo(replacement));
    }

    private ProductSessionInputInbox open(Path workspace) {
        return new ProductSessionInputInbox(temporary.resolve("state"), workspace, CLOCK);
    }

    private static Stream<Arguments> textCases() {
        return Stream.of(
                Arguments.of("empty", ""),
                Arguments.of("whitespace-only", "\t \n\u2003\r"),
                Arguments.of("visible-whitespace", " \tkeep exact\r\n "));
    }
}
