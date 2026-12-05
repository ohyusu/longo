package example.fileconsumer;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

/** External consumer: one direct Maven dependency, no internal codec or key access. */
public final class FileConsumer {
    private static final SessionId SESSION = SessionId.of("file-consumer");
    private static final SessionId SHADOW = SessionId.of("consumer/?");
    private static final SessionId MALFORMED = SessionId.of("consumer/\uD800");
    private static final Instant TIME = Instant.parse("2026-10-24T00:00:00Z");
    private static final SessionEntry FIRST = entry(1, "message-a", "consumer text: 中\nsecond line");
    private static final SessionEntry SECOND = entry(2, "message-\uD800", "exact retained text: \uD801");
    private static final SessionEntry QUESTION_ENTRY = entry(1, "same-id", "well-formed question identity");
    private static final SessionEntry MALFORMED_ENTRY = entry(1, "same-id", "distinct malformed identity");

    private FileConsumer() {}

    public static void main(String[] arguments) {
        if (arguments.length != 2 || !(arguments[0].equals("write") || arguments[0].equals("verify"))) {
            throw new IllegalArgumentException("Usage: FileConsumer write|verify JOURNAL_DIRECTORY");
        }
        Path directory = Path.of(arguments[1]);
        if (arguments[0].equals("write")) {
            write(directory);
            System.out.println("FILE_CONSUMER_WRITE_OK version=2");
        } else {
            verify(directory);
            System.out.println("FILE_CONSUMER_VERIFY_OK version=2");
        }
    }

    private static void write(Path directory) {
        SessionStore store = new FileSessionStore(directory);
        require(store.head(SESSION).toCompletableFuture().join().equals(SessionHead.empty(SESSION)), "initial primary head");
        require(store.head(SHADOW).toCompletableFuture().join().equals(SessionHead.empty(SHADOW)), "initial shadow head");
        require(store.head(MALFORMED).toCompletableFuture().join().equals(SessionHead.empty(MALFORMED)), "initial malformed head");
        checkCommit(store.append(SESSION, 0, List.of(FIRST, SECOND)).toCompletableFuture().join(), SESSION, 0, 2);
        checkCommit(store.append(SHADOW, 0, List.of(QUESTION_ENTRY)).toCompletableFuture().join(), SHADOW, 0, 1);
        checkCommit(store.append(MALFORMED, 0, List.of(MALFORMED_ENTRY)).toCompletableFuture().join(), MALFORMED, 0, 1);
        // FileSessionStore has no close() lifecycle. Each operation scopes its resources;
        // this write process then exits before the independently launched verify process.
    }

    private static void verify(Path directory) {
        SessionStore reopened = new FileSessionStore(directory);
        require(reopened.head(SESSION).toCompletableFuture().join().equals(new SessionHead(SESSION, 2)), "fresh head");
        SessionPage first = reopened.page(SessionCursor.start(SESSION), 1).toCompletableFuture().join();
        require(first.head().equals(new SessionHead(SESSION, 2)), "page snapshot head");
        require(first.cursor().equals(new SessionCursor(SESSION, 2, 1)), "page one bound cursor");
        require(first.entries().equals(List.of(FIRST)), "first entry exact values");
        require(!first.complete(), "page one incomplete");
        SessionCursor continuation = first.nextCursor().orElseThrow();
        require(continuation.equals(new SessionCursor(SESSION, 2, 2)), "continuation exact cursor");
        SessionPage second = new FileSessionStore(directory).page(continuation, 1).toCompletableFuture().join();
        require(second.head().equals(first.head()), "same snapshot after another reopen");
        require(second.entries().equals(List.of(SECOND)), "second entry exact text, message id, sequence and provenance");
        require(second.complete() && second.nextCursor().isEmpty(), "final page complete");
        checkIsolated(reopened, SHADOW, QUESTION_ENTRY);
        checkIsolated(reopened, MALFORMED, MALFORMED_ENTRY);

        SessionEntry forbidden = entry(3, "must-not-commit", "stale writer");
        boolean conflicted = false;
        try {
            reopened.append(SESSION, 1, List.of(forbidden)).toCompletableFuture().join();
        } catch (CompletionException failure) {
            if (!(failure.getCause() instanceof SessionConflictException)) throw failure;
            conflicted = true;
        }
        require(conflicted, "stale expected version must conflict");
        checkCommit(reopened.append(SESSION, 2, List.of()).toCompletableFuture().join(), SESSION, 2, 0);
        SessionStore finalReopen = new FileSessionStore(directory);
        require(finalReopen.head(SESSION).toCompletableFuture().join().equals(new SessionHead(SESSION, 2)), "no write after conflict or empty append");
        require(finalReopen.page(SessionCursor.start(SESSION), 2).toCompletableFuture().join().entries()
                .equals(List.of(FIRST, SECOND)), "final journal exact facts");
    }

    private static void checkIsolated(SessionStore store, SessionId id, SessionEntry expected) {
        SessionPage page = store.page(SessionCursor.start(id), 1).toCompletableFuture().join();
        require(page.head().equals(new SessionHead(id, 1)), "isolated identity head");
        require(page.entries().equals(List.of(expected)) && page.complete(), "isolated identity facts");
    }

    private static void checkCommit(SessionCommit commit, SessionId id, long previous, int count) {
        require(commit.equals(new SessionCommit(new SessionHead(id, previous + count), previous, count)), "exact commit receipt");
    }

    private static SessionEntry entry(long sequence, String messageId, String text) {
        return new SessionEntry(sequence, RunId.of("consumer-run"), AgentMessage.user(MessageId.of(messageId), text),
                TIME, Map.of("origin", "external-file-consumer"));
    }

    private static void require(boolean condition, String fact) {
        if (!condition) throw new IllegalStateException("File consumer assertion failed: " + fact);
    }
}
