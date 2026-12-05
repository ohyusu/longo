package io.github.ohyusu.longo.protocol.decode;

import static org.assertj.core.api.Assertions.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

class ObservationReaderContractTest {
    static Stream<Arguments> cases() throws IOException {
        String inventory = new String(fixture("cases.tsv"), StandardCharsets.UTF_8);
        return inventory
            .lines()
            .map(line -> line.split("\t"))
            .map(v -> Arguments.of(v[0], v[1], Boolean.parseBoolean(v[2])));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void interpretsRetainedContractAndExplicitCounterexamples(String name, String reader, boolean valid)
            throws IOException {
        byte[] bytes = fixture(name + ".json");
        if (valid) {
            Object value = read(reader, bytes);
            byte[] encoded = write(reader, value);
            assertThat(read(reader, encoded)).isNotNull();
            assertThat(StrictJsonReader.read(encoded, ObservationReader.MAX_BYTES).root())
                .usingRecursiveComparison()
                .isEqualTo(StrictJsonReader.read(bytes, ObservationReader.MAX_BYTES).root());
        } else {
            assertThatThrownBy(() -> read(reader, bytes)).isInstanceOf(ObservationReadException.class);
        }
    }

    @Test
    void unknownMeaningNeverBecomesAnEmptySuccess() throws IOException {
        byte[] unknown = fixture("output-unknown-kind.json");
        assertThatThrownBy(() -> ObservationReader.outputs(unknown))
            .isInstanceOfSatisfying(ObservationReadException.class, e -> assertThat(e.reason())
                .isEqualTo(ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS));
        String current = new String(fixture("output-wide-count.json"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> ObservationReader.outputs(current
            .replace("\"apiVersion\":\"1\"", "\"apiVersion\":\"2\"")
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOfSatisfying(ObservationReadException.class, e -> assertThat(e.reason())
                .isEqualTo(ObservationReadException.Reason.UNSUPPORTED_API_VERSION));
        assertThatThrownBy(() -> ObservationReader.outputs(new byte[ObservationReader.MAX_BYTES + 1]))
            .isInstanceOfSatisfying(ObservationReadException.class, e -> assertThat(e.reason())
                .isEqualTo(ObservationReadException.Reason.BYTE_LIMIT));
    }

    @Test
    void preservedWideCountersAndDistinctCutTimeHaveExplicitMeaning() throws IOException {
        OutputPage page = ObservationReader.outputs(fixture("output-wide-count.json"));
        assertThat(page.items().get(0).byteLength()).isEqualTo(Long.MAX_VALUE);
        ReadCut first = page.readCut();
        ReadCut later = ReadCut.of(first.scope(), first.revision(), first.viewRef(), first.observedAt().plusSeconds(1));
        assertThat(first).isNotEqualTo(later);
        assertThat(first.samePrefix(later)).isTrue();
        assertThat(first.samePrefix(ReadCut.of(first.scope(), first.revision() + 1, first.viewRef(), first.observedAt())))
            .isFalse();
    }

    @Test
    void responseValuesDoNotLeakMutableListsOrSecretWireContent() {
        ReadCut cut = ReadCut.of("s", 1, "v", Instant.parse("2026-10-23T10:00:00.000001Z"));
        List<OutputRef> original = new ArrayList<>();
        original.add(OutputRef.of("private-id", OutputRef.Kind.MESSAGE, "sha256:" + "1".repeat(64), 1,
                "application/json"));
        OutputPage page = OutputPage.of("collection", cut, original, Optional.empty());
        original.clear();
        assertThat(page.items()).hasSize(1);
        assertThatThrownBy(() -> page.items().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThat(page.toString()).doesNotContain("private-id", "collection");
    }

    @ParameterizedTest
    @CsvSource({"interaction_adopted", "interaction_precluded"})
    void interactionEvidenceCannotEstablishTurnCancellation(String basis) throws IOException {
        String original = new String(fixture("control-basis-" + basis + ".json"), StandardCharsets.UTF_8);
        assertThat(ObservationReader.commandLookup(original.getBytes(StandardCharsets.UTF_8))).isNotNull();
        String interactionRef = "\"interactionRef\":{\"interactionId\":\"interaction-1\","
                + "\"turnRef\":{\"sessionRef\":{\"scope\":\"session-scope\",\"sessionId\":\"session-1\"},\"turnId\":\"turn-1\"}}";
        String turnRef = "\"turnRef\":{\"sessionRef\":{\"scope\":\"session-scope\","
                + "\"sessionId\":\"session-1\"},\"turnId\":\"turn-1\"}";
        String invalid = original
                .replace(interactionRef, turnRef)
                .replace("\"kind\":\"RESPOND\"", "\"kind\":\"CANCEL_TURN\"")
                .replace("\"type\":\"INTERACTION\"", "\"type\":\"TURN\"")
                .replace("\"type\":\"INTERACTION_TARGETED\"", "\"type\":\"TURN_TARGETED\"");
        assertThat(invalid).isNotEqualTo(original).doesNotContain("\"interactionRef\"");
        assertThatThrownBy(() -> ObservationReader.commandLookup(invalid.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOfSatisfying(ObservationReadException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(ObservationReadException.Reason.INVALID_OBSERVATION));
    }

    @ParameterizedTest
    @CsvSource({"another-scope, 9223372036854775807, true", "scope, 3, false"})
    void effectPageItemsRespectAuthorityRevisionDomains(String scope, long revision, boolean accepted) {
        String original = """
                {"apiVersion":"1","collectionRef":"effects",
                 "readCut":{"scope":"scope","revision":"2","viewRef":"view","observedAt":"2026-10-25T00:00:00.000000Z"},
                 "items":[{"operationRef":{"scope":"scope","operationId":"operation"},"revision":"1",
                 "effectKind":"WRITE","effectKnowledge":"UNKNOWN","dispatchKnowledge":"MAY_HAVE_DISPATCHED","evidenceRefs":[]}]}
                """;
        assertThat(ObservationReader.effects(original.getBytes(StandardCharsets.UTF_8)).items()).hasSize(1);
        String reply = original
                .replace("\"operationRef\":{\"scope\":\"scope\"", "\"operationRef\":{\"scope\":\"" + scope + "\"")
                .replace("\"revision\":\"1\"", "\"revision\":\"" + revision + "\"");
        assertThat(reply).isNotEqualTo(original);
        if (accepted) {
            var item = ObservationReader.effects(reply.getBytes(StandardCharsets.UTF_8)).items().get(0);
            assertThat(item.operationRef().scope()).isEqualTo(scope);
            assertThat(item.revision()).isEqualTo(revision);
        } else {
            assertThatThrownBy(() -> ObservationReader.effects(reply.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOfSatisfying(ObservationReadException.class,
                            failure -> assertThat(failure.reason()).isEqualTo(ObservationReadException.Reason.INVALID_OBSERVATION));
        }
    }

    private static byte[] write(String kind, Object value) {
        return switch (kind) {
            case "parentScope" -> SessionObservationCodec.encode((ParentScopeView) value).bytes();
            case "commandLookup" -> SessionObservationCodec.encode((CommandLookup) value).bytes();
            case "turn" -> SessionObservationCodec.encode((TurnResponse) value).bytes();
            case "interaction" -> SessionObservationCodec.encode((InteractionResponse) value).bytes();
            case "snapshot" -> SessionObservationCodec.encode((SessionSnapshot) value).bytes();
            case "snapshotPage" -> SessionObservationCodec.encode((SnapshotPage) value).bytes();
            case "outputs" -> SessionObservationCodec.encode((OutputPage) value).bytes();
            case "effects" -> SessionObservationCodec.encode((EffectPage) value).bytes();
            case "events" -> SessionObservationCodec.encode((EventPage) value).bytes();
            default -> throw new AssertionError("Unknown fixture writer");
        };
    }

    private static Object read(String kind, byte[] bytes) {
        return switch (kind) {
            case "parentScope" -> ObservationReader.parentScope(bytes);
            case "commandLookup" -> ObservationReader.commandLookup(bytes);
            case "turn" -> ObservationReader.turn(bytes);
            case "interaction" -> ObservationReader.interaction(bytes);
            case "snapshot" -> ObservationReader.snapshot(bytes);
            case "snapshotPage" -> ObservationReader.snapshotPage(bytes);
            case "outputs" -> ObservationReader.outputs(bytes);
            case "effects" -> ObservationReader.effects(bytes);
            case "events" -> ObservationReader.events(bytes);
            default -> throw new AssertionError("Unknown fixture reader");
        };
    }

    private static byte[] fixture(String name) throws IOException {
        try (var in = ObservationReaderContractTest.class.getResourceAsStream("/observation-contract/" + name)) {
            if (in == null) {
                throw new IOException("Missing observation fixture");
            }
            return in.readAllBytes();
        }
    }
}
