package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.IntentFingerprint;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.session.TurnView.Publication;
import io.github.ohyusu.longo.api.session.SnapshotPage;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class ManagedTurnPublicationProjectionTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final Instant AT = Instant.parse("2026-10-28T01:02:03.123456Z");
    static final TurnRef TURN = TurnRef.of(SessionRef.of("scope", "session"), "turn");
    static final ReadCut CUT = new ReadCut("scope", 9, "view", AT);
    private static final String PROOF = "sha256:" + "7".repeat(64);

    @ParameterizedTest
    @EnumSource(value = TurnView.State.class, names = {"RUNNING", "WAITING", "TERMINAL"})
    void sealedForegroundPreservesNativeProgressAndUnknownEffects(TurnView.State state) throws Exception {
        var view = fixture(state, Optional.of(sealed()));
        var read = ObservationReader.turn(response(view));
        assertEquals(state.name(), read.turn().progress().state().name());
        assertEquals(view.publication(), read.turn().publication());
        assertEquals(1, read.turn().effects().unknown());
        assertEquals("run", read.turn().binding().executionRef().orElseThrow().id());
        assertEquals("outputs", read.turn().outputs().collectionRef());
        assertEquals(2, read.turn().outputs().count());
        var published = (Publication.Sealed) read.turn().publication().orElseThrow();
        assertEquals(Publication.Reason.COMPLETED, published.foregroundResult().reason());
        if (state == TurnView.State.TERMINAL) {
            assertEquals("CANCELLED", read.turn().progress().termination().orElseThrow().reason().name());
        }
        if (state == TurnView.State.WAITING) {
            assertEquals(view.waitingInteractions(), read.turn().progress().interactionRefs());
        }
        var actual = JSON.readTree(response(view)).get("turn").get("publication");
        var canonical = JSON.readTree(SessionObservationCodec.encode(read).bytes()).get("turn").get("publication");
        assertEquals(canonical, actual);
        assertEquals(7, actual.size());
        assertFalse(actual.has("runId"));
        assertFalse(actual.has("frame"));
    }

    @Test void nativeReviewIsBlockedWithoutInventingFailureOrChangingOriginalFacts() throws Exception {
        for (Optional<Publication> publication : List.<Optional<Publication>>of(Optional.empty(),
                Optional.of(Publication.open()), Optional.of(sealed()))) {
            var view = fixture(TurnView.State.BLOCKED_EFFECT_REVIEW, publication);
            var originalReceipt = io.github.ohyusu.longo.api.wire.CommandReceiptCodec.encode(view.submitReceipt()).bytes();
            var read = ObservationReader.turn(response(view));
            assertEquals(io.github.ohyusu.longo.api.session.TurnView.Progress.State.BLOCKED, read.turn().progress().state());
            assertEquals(Optional.of("EFFECT_REVIEW_REQUIRED"), read.turn().progress().reasonCode());
            assertTrue(read.turn().progress().termination().isEmpty());
            assertTrue(read.turn().progress().interactionRefs().isEmpty());
            assertEquals(view.submitReceipt().commandRef(), read.turn().submitCommandRef());
            assertEquals(view.effects().unknown(), read.turn().effects().unknown());
            assertEquals(view.publication(), read.turn().publication());
            assertArrayEquals(originalReceipt,
                    io.github.ohyusu.longo.api.wire.CommandReceiptCodec.encode(view.submitReceipt()).bytes());
        }
    }

    @Test void openIsExplicitAndDoesNotSealQueuedOrRunningWork() throws Exception {
        for (var state : List.of(TurnView.State.QUEUED, TurnView.State.RUNNING)) {
            var read = ObservationReader.turn(response(fixture(state, Optional.of(Publication.open()))));
            assertEquals(Publication.open(), read.turn().publication().orElseThrow());
            assertEquals(state.name(), read.turn().progress().state().name());
            assertEquals(2, JSON.readTree(response(fixture(state, Optional.of(Publication.open()))))
                    .get("turn").get("publication").size());
        }
    }

    @ParameterizedTest
    @EnumSource(TurnView.State.class)
    void absentPublicationRetainsNativeFactsInEveryCurrentState(TurnView.State state) throws Exception {
        var current = fixture(state, Optional.empty());
        var decoded = ObservationReader.turn(response(current));
        var turn = decoded.turn();
        assertTrue(turn.publication().isEmpty());
        assertFalse(JSON.readTree(response(current)).get("turn").has("publication"));
        assertEquals(TURN, turn.turnRef());
        assertEquals(current.submitReceipt().commandRef(), turn.submitCommandRef());
        assertEquals(current.revision(), turn.revision());
        assertEquals(current.acceptedAt(), turn.acceptedAt());
        assertEquals(2, turn.outputs().count());
        assertEquals("outputs", turn.outputs().collectionRef());
        assertEquals(1, turn.effects().unknown());
        assertEquals("effects", turn.effects().collectionRef());
        assertEquals(state == TurnView.State.QUEUED, turn.binding().executionRef().isEmpty());
        if (state == TurnView.State.BLOCKED_CHILD_WORK || state == TurnView.State.BLOCKED_EFFECT_REVIEW) {
            assertEquals("BLOCKED", turn.progress().state().name());
            assertEquals(Optional.of(state == TurnView.State.BLOCKED_CHILD_WORK
                    ? "CHILD_WORK_UNSETTLED" : "EFFECT_REVIEW_REQUIRED"), turn.progress().reasonCode());
        } else {
            assertEquals(state.name(), turn.progress().state().name());
        }
        assertEquals(current.waitingInteractions(), turn.progress().interactionRefs());
    }

    @Test void snapshotTurnsUseTheSamePublicationProjection() throws Exception {
        var views = List.of(fixture(TurnView.State.RUNNING, Optional.of(sealed())),
                fixture(TurnView.State.TERMINAL, Optional.of(sealed())),
                fixture(TurnView.State.WAITING, Optional.of(Publication.open())));
        for (var view : views) {
            var page = new LinkedHashMap<String, Object>();
            page.put("snapshotRef", "snapshot");
            page.put("collection", "turns");
            page.put("readCut", SessionViewCodec.cut(CUT));
            page.put("items", List.of(SessionViewCodec.turnValue(view)));
            var decoded = (SnapshotPage.Turns) ObservationReader.snapshotPage(SessionViewCodec.encode(page));
            assertEquals(ObservationReader.turn(response(view)).turn(), decoded.items().get(0));
        }
    }

    @Test void nativeWaitCannotCreateEmptyOrForeignPublicInteraction() throws Exception {
        var running = fixture(TurnView.State.RUNNING, Optional.of(sealed()));
        assertThrows(IllegalArgumentException.class, () -> replace(running, TurnView.State.WAITING,
                running.binding(), List.of()));
        var foreign = InteractionRef.of(TurnRef.of(TURN.sessionRef(), "other-turn"), "interaction");
        assertThrows(IllegalArgumentException.class, () -> replace(running, TurnView.State.WAITING,
                running.binding(), List.of(foreign)));
        var own = InteractionRef.of(TURN, "interaction");
        assertThrows(IllegalArgumentException.class, () -> replace(running, TurnView.State.WAITING,
                Optional.empty(), List.of(own)));
        assertThrows(IllegalArgumentException.class, () -> replace(running, TurnView.State.WAITING,
                running.binding(), List.of(own, own)));
        assertThrows(IllegalArgumentException.class, () -> replace(running, TurnView.State.RUNNING,
                running.binding(), List.of(own)));
    }

    @Test void publicProjectionRejectsInvalidPublicationBinding() throws Exception {
        var queued = fixture(TurnView.State.QUEUED, Optional.of(sealed()));
        assertThrows(IllegalArgumentException.class, () -> SessionViewCodec.turnValue(queued));
        var running = fixture(TurnView.State.RUNNING, Optional.of(sealed()));
        var ahead = replace(running, TurnView.State.RUNNING,
                Optional.of(new TurnView.Binding(AT, 6, "run")), List.of());
        assertThrows(IllegalArgumentException.class, () -> SessionViewCodec.turnValue(ahead));
        assertThrows(NullPointerException.class, () -> fixture(TurnView.State.RUNNING, null));
    }

    static Publication sealed() {
        return Publication.sealed(8, 5, AT, PROOF,
                new Publication.ForegroundResult(Publication.Reason.COMPLETED, Optional.of("ANSWER_READY")));
    }
    static TurnView fixture(TurnView.State state, Optional<Publication> publication) throws Exception {
        EffectiveProfile profile;
        try (var in = ManagedTurnPublicationProjectionTest.class.getResourceAsStream(
                "/profile-contract/effective-pg-session.json")) {
            assertNotNull(in);
            profile = ProfileReaderV1.readEffective(in.readAllBytes(), 65536);
        }
        var receipt = CommandReceipt.of(CommandRef.of("scope", "submit"), CommandReceipt.Kind.SUBMIT,
                IntentFingerprint.of("cfa.command-intent/1", PROOF), 2, AT, profile,
                CommandReceipt.TurnAccepted.of(TURN));
        return new TurnView(TURN, receipt, 4, state,
                state == TurnView.State.TERMINAL ? Optional.of(TurnView.TerminationReason.CANCELLED) : Optional.empty(),
                Optional.empty(), AT,
                state == TurnView.State.QUEUED ? Optional.empty() : Optional.of(new TurnView.Binding(AT, 3, "run")),
                state == TurnView.State.TERMINAL ? Optional.of(AT.plusSeconds(1)) : Optional.empty(), Optional.empty(),
                CUT, new OutputPage(CUT, "outputs", 2, List.of(), Optional.empty()),
                new EffectPage(CUT, "effects", "PARTIAL", 0, 0, 1, 0, List.of(), Optional.empty()),
                state == TurnView.State.WAITING ? List.of(InteractionRef.of(TURN, "interaction")) : List.of(), publication);
    }
    private static TurnView replace(TurnView v, TurnView.State state, Optional<TurnView.Binding> binding,
            List<InteractionRef> interactions) {
        return new TurnView(v.ref(), v.submitReceipt(), v.revision(), state, v.termination(), v.result(),
                v.acceptedAt(), binding, v.terminalAt(), v.sourceResult(), v.readCut(), v.outputs(), v.effects(),
                interactions, v.publication());
    }
    static byte[] response(TurnView view) {
        return SessionViewCodec.encode(Map.of("apiVersion", "1", "readCut", SessionViewCodec.cut(view.readCut()),
                "turn", SessionViewCodec.turnValue(view)));
    }
}
