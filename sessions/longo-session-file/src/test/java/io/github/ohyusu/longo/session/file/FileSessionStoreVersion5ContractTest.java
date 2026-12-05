package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.harness.session.SessionEntry;
import java.nio.file.StandardOpenOption;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static io.github.ohyusu.longo.session.file.FileSessionFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class FileSessionStoreVersion5ContractTest {
    @TempDir
    Path directory;

    @Test
    void publicWriterMatchesIndependentlyAuthoredRecordAndFreshReopen() throws Exception {
        var expected = entry(1, "m", "hello");
        var commit = new FileSessionStore(directory).append(SESSION_ID, 0, List.of(expected)).toCompletableFuture().join();
        assertThat(commit.previousVersion()).isZero();
        assertThat(commit.appendedEntryCount()).isEqualTo(1);
        assertThat(commit.head().version()).isEqualTo(1);
        assertThat(Files.readString(data(directory, SESSION_ID))).isEqualTo(version5Record(SESSION_ID, 1, "m", "hello") + "\n");
        assertThat(new FileSessionStore(directory)
            .page(SessionCursor.start(SESSION_ID), 1)
            .toCompletableFuture()
            .join()
            .entries())
            .containsExactly(expected);
    }

    @Test
    void schemaMayBeLastButDecodedDuplicateSchemaCannotDispatch() throws Exception {
        String first = version5Record(SESSION_ID, 1, "m", "hello");
        String discriminator = "\"schema\":\"compileflow-agent-session-entry/5\"";
        String reordered = first.replace(discriminator + ",", "");
        reordered = reordered.substring(0, reordered.length() - 1) + "," + discriminator + "}";
        write(directory, SESSION_ID, reordered + "\n");
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        String duplicate = first.replace("{\"schema\":",
                String.join("", "{\"sch\\u0065ma\":\"compilef", "low-agent-session-entry/", "5\",\"schema\":"));
        write(directory, SESSION_ID, duplicate + "\n");
        fileFailure(() -> new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join());
    }

    @Test
    void nestedDuplicateAndTrailingValueRemainOwnerFailures() throws Exception {
        String source = version5Record(SESSION_ID, 1, "m", "hello");
        int index = 0;
        for (String bad :
                List.of(source.replace("\"role\":\"USER\"",
                                String.join("", "\"role\":\"USER\",\"r\\u006fle", "\":\"USER\"")), source + " {}",
                        source.replace("\"sequence\":1", "\"sequence\":1.0"),
                        source.replace("\"sequence\":1", "\"sequence\":1e0"))) {
            Path root = directory.resolve("bad-" + index++);
            write(root, SESSION_ID, bad + "\n");
            fileFailure(() -> new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join());
        }
    }

    @Test
    void unsupportedSchemaFailsWithoutFallbackOrSensitiveSchemaInTheMessage() throws Exception {
        write(directory, SESSION_ID,
                version5Record(SESSION_ID, 1, "m", "hello").replace("compileflow-agent-session-entry/5", "private-schema-secret") + "\n");
        Throwable failure = failure(() -> new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join());
        assertThat(failure).isInstanceOf(FileSessionStoreException.class);
        assertThat(((FileSessionStoreException) failure).code()).isEqualTo("session.unsupported-schema");
        assertThat(failure.getMessage()).doesNotContain("private-schema-secret");
    }

    @Test
    void unsupportedVersionsFailAloneAndInEitherMixedOrderWithoutChangingBytes() throws Exception {
        String unsupported = version5Record(SESSION_ID, 1, "m", "hello")
                .replace("compileflow-agent-session-entry/5", "compileflow-agent-session-entry/4");
        String current = version5Record(SESSION_ID, 2, "m2", "second");
        for (String source : List.of(unsupported + "\n", unsupported + "\n" + current + "\n",
                version5Record(SESSION_ID, 1, "m", "hello") + "\n" + unsupported + "\n")) {
            write(directory, SESSION_ID, source);
            byte[] before = Files.readAllBytes(data(directory, SESSION_ID));
            var store = new FileSessionStore(directory);
            fileCode("session.unsupported-schema", () -> store.head(SESSION_ID).toCompletableFuture().join());
            fileCode("session.unsupported-schema",
                    () -> store.page(SessionCursor.start(SESSION_ID), 1).toCompletableFuture().join());
            fileCode("session.unsupported-schema",
                    () -> store.append(SESSION_ID, 0, List.of(entry(1, "next", "next"))).toCompletableFuture().join());
            assertThat(Files.readAllBytes(data(directory, SESSION_ID))).isEqualTo(before);
        }
    }

    @Test
    void version5RequiresLfAndForbidsAnyRawCrButEscapedCrIsData() throws Exception {
        String source = version5Record(SESSION_ID, 1, "m", "hello");
        int index = 0;
        for (String bad :
                List.of(source, source + "\r", source + "\r\n", "\r" + source + "\n",
                        source.replace("\"sequence\":1", "\"sequence\":\r1") + "\n")) {
            Path root = directory.resolve("framing-" + index++);
            write(root, SESSION_ID, bad);
            fileFailure(() -> new FileSessionStore(root).head(SESSION_ID).toCompletableFuture().join());
        }
        write(directory, SESSION_ID, version5Record(SESSION_ID, 1, "m", "a\rb\nc") + "\n");
        assertThat(new FileSessionStore(directory)
            .page(SessionCursor.start(SESSION_ID), 1)
            .toCompletableFuture()
            .join()
            .entries())
            .containsExactly(entry(1, "m", "a\rb\nc"));
    }

    @Test
    void malformedUtf8AndBomNeverBecomeReplacementTextOrAlternateEncoding() throws Exception {
        byte[] valid = (version5Record(SESSION_ID, 1, "m", "hello") + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] bom = new byte[valid.length + 3];
        bom[0] = (byte) 0xef;
        bom[1] = (byte) 0xbb;
        bom[2] = (byte) 0xbf;
        System.arraycopy(valid, 0, bom, 3, valid.length);
        Files.write(data(directory, SESSION_ID), bom);
        fileFailure(() -> new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join());
        byte[] invalid = valid.clone();
        int at = new String(valid, StandardCharsets.UTF_8).indexOf("hello");
        invalid[at] = (byte) 0xc3;
        invalid[at + 1] = (byte) 0x28;
        Files.write(data(directory, SESSION_ID), invalid);
        fileFailure(() -> new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join());
    }

    @Test
    void physicalTrailingSpacesCountAgainstReadBudget() throws Exception {
        String source = version5Record(SESSION_ID, 1, "m", "hello");
        String exact = source + " ".repeat(1023 - source.getBytes(StandardCharsets.UTF_8).length) + "\n";
        write(directory, SESSION_ID, exact);
        var store = new FileSessionStore(directory, 1024);
        assertThat(store.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
        write(directory, SESSION_ID, exact.substring(0, exact.length() - 1) + " \n");
        fileFailure(() -> store.head(SESSION_ID).toCompletableFuture().join());
    }

    @Test
    void encodedBytesPlusOneLfAreTheExactAppendBudget() throws Exception {
        String text = "x".repeat(2048 - version5Record(SESSION_ID, 1, "m", "").getBytes(StandardCharsets.UTF_8).length - 1);
        Path allowed = directory.resolve("allowed");
        new FileSessionStore(allowed, 2048).append(SESSION_ID, 0, List.of(entry(1, "m", text))).toCompletableFuture().join();
        assertThat(Files.size(data(allowed, SESSION_ID))).isEqualTo(2048);
        Path denied = directory.resolve("denied");
        var store = new FileSessionStore(denied, 2047);
        Throwable failure = failure(() -> store
            .append(SESSION_ID, 0, List.of(entry(1, "m", text)))
            .toCompletableFuture()
            .join());
        assertThat(failure).isInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) failure).reasonCode()).isEqualTo("session.too-large");
        assertThat(store.head(SESSION_ID).toCompletableFuture().join().version()).isZero();
        assertThat(data(denied, SESSION_ID)).doesNotExist();
    }

    @Test
    void version5CountLimitAppliesToEntireJournalAndToAppend() throws Exception {
        try (var out = Files.newBufferedWriter(data(directory, SESSION_ID), StandardCharsets.UTF_8)) {
            for (int sequence = 1; sequence <= 100_000; sequence++) {
                out.write(version5Record(SESSION_ID, sequence, "m" + sequence, ""));
                out.write('\n');
            }
        }
        var store = new FileSessionStore(directory);
        assertThat(store.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(100_000);
        Throwable rejected = failure(() -> store
            .append(SESSION_ID, 100_000, List.of(entry(100_001, "overflow", "")))
            .toCompletableFuture()
            .join());
        assertThat(rejected).isInstanceOf(SessionAppendRejectedException.class);
        assertThat(((SessionAppendRejectedException) rejected).reasonCode()).isEqualTo("session.capacity-entries");
        Files.writeString(data(directory, SESSION_ID), version5Record(SESSION_ID, 100_001, "overflow", "") + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.APPEND);
        fileCode("session.capacity-entries", () -> store.head(SESSION_ID).toCompletableFuture().join());
        fileCode("session.capacity-entries", () -> store.page(SessionCursor.start(SESSION_ID), 1).toCompletableFuture().join());
    }

    @Test
    void duplicateIdsAndMisboundOrNoncontiguousTailCannotHideBehindPageOne() throws Exception {
        String first = version5Record(SESSION_ID, 1, "m", "hello") + "\n";
        int index = 0;
        for (String tail :
                List.of(version5Record(SESSION_ID, 2, "m", "second"), version5Record(SessionId.of("other"), 2, "m2", "second"), version5Record(SESSION_ID, 3, "m2", "second"))) {
            Path root = directory.resolve("tail-" + index++);
            write(root, SESSION_ID, first + tail + "\n");
            var store = new FileSessionStore(root);
            fileFailure(() -> store.head(SESSION_ID).toCompletableFuture().join());
            fileFailure(() -> store.page(SessionCursor.start(SESSION_ID), 1).toCompletableFuture().join());
        }
    }

    @Test
    void validVersion5CarrierGapRemainsExplicitAndDoesNotBecomeEmptyOrFallbackHistory() throws Exception {
        String source = version5Record(SESSION_ID, 1, "m", "hello")
                    .replace("{\"kind\":\"TEXT\",\"text\":\"hello\"}",
                            String.join("", "{\"kind\":\"RESOURCE\",\"reso", "urceKind\":\"EMBEDDED\",\"me",
                                    "diaType\":\"image/png\",\"na", "me\":\" \",\"data\":\"\"}")) + "\n";
        write(directory, SESSION_ID, source);
        byte[] before = Files.readAllBytes(data(directory, SESSION_ID));
        var store = new FileSessionStore(directory);
        fileCode("session.content-representation-unavailable", () -> store.head(SESSION_ID).toCompletableFuture().join());
        fileCode("session.content-representation-unavailable", () -> store
            .page(SessionCursor.start(SESSION_ID), 1)
            .toCompletableFuture()
            .join());
        fileCode("session.content-representation-unavailable", () -> store
            .append(SESSION_ID, 1, List.of(entry(2, "m2", "second")))
            .toCompletableFuture()
            .join());
        assertThat(Files.readAllBytes(data(directory, SESSION_ID))).isEqualTo(before);
    }

    @Test
    void validF5WrongOwnerIsClassifiedAsIdentityMismatch() throws Exception {
        write(directory, SESSION_ID, version5Record(SessionId.of("other"), 1, "m", "hello") + "\n");
        fileCode("session.identity-mismatch", () -> new FileSessionStore(directory)
            .head(SESSION_ID)
            .toCompletableFuture()
            .join());
    }

    @Test
    void duplicateRejectionLeavesBothJournalAndUnusedIdsAvailable() throws Exception {
        var store = new FileSessionStore(directory);
        store.append(SESSION_ID, 0, List.of(entry(1, "used", "first"))).toCompletableFuture().join();
        byte[] before = Files.readAllBytes(data(directory, SESSION_ID));
        for (List<SessionEntry> batch :
                List.of(List.of(entry(2, "fresh", "fresh"), entry(3, "used", "duplicate")),
                        List.of(entry(2, "fresh", "fresh"), entry(3, "fresh", "duplicate")))) {
            Throwable rejected = failure(() -> store.append(SESSION_ID, 1, batch).toCompletableFuture().join());
            assertThat(rejected).isInstanceOf(SessionAppendRejectedException.class);
            assertThat(((SessionAppendRejectedException) rejected).reasonCode()).isEqualTo(
                    "session.duplicate-message-id");
            assertThat(Files.readAllBytes(data(directory, SESSION_ID))).isEqualTo(before);
        }
        store.append(SESSION_ID, 1, List.of(entry(2, "fresh", "fresh"))).toCompletableFuture().join();
        assertThat(new FileSessionStore(directory).head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(2);
        var other = SessionId.of("other");
        store.append(other, 0, List.of(entry(1, "used", "same id in another session"))).toCompletableFuture().join();
        assertThat(store.head(other).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void emptyAppendChecksCasAndDoesNotCreateADataFile() throws Exception {
        var store = new FileSessionStore(directory);
        var commit = store.append(SESSION_ID, 0, List.of()).toCompletableFuture().join();
        assertThat(commit.head().version()).isZero();
        assertThat(data(directory, SESSION_ID)).doesNotExist();
        assertThat(failure(() -> store.append(SESSION_ID, 1, List.of()).toCompletableFuture().join()))
            .isInstanceOf(SessionConflictException.class);
    }

    @Test
    void veryLargeBoundCursorIsRejectedWithoutIntWraparound() throws Exception {
        write(directory, SESSION_ID, version5Record(SESSION_ID, 1, "m", "hello") + "\n");
        var store = new FileSessionStore(directory);
        assertThat(
                failure(() -> store
                    .page(new SessionCursor(SESSION_ID, Long.MAX_VALUE - 1, Long.MAX_VALUE - 1), 1)
                    .toCompletableFuture()
                    .join()))
            .isInstanceOf(RuntimeException.class);
        assertThat(store.head(SESSION_ID).toCompletableFuture().join().version()).isEqualTo(1);
    }
}
