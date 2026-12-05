package io.github.ohyusu.longo.protocol.decode;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

class TurnPublicationContractTest {
    private static final Instant AT = Instant.parse("2026-10-28T00:00:00.123456Z");
    private static final String PROOF = "sha256:" + "a".repeat(64);
    private static final TurnRef TURN = TurnRef.of(SessionRef.of("scope", "session"), "turn");
    private static final ReadCut CUT = ReadCut.of("scope", 9, "view", AT);

    @Test void sealedPublicationDoesNotTerminateNativeExecutionOrInventKnownEffects() {
        for (var progress : List.of(TurnView.Progress.running(), TurnView.Progress.waiting(List.of(InteractionRef.of(TURN, "interaction"))),
                TurnView.Progress.terminal(TurnView.Termination.of(TurnView.Termination.Reason.CANCELLED,
                        AT, Optional.of("late-native-cancel"), Optional.empty())))) {
            var original = response(progress, Optional.of(seal(7, Long.MAX_VALUE)));
            var decoded = ObservationReader.turn(SessionObservationCodec.encode(original).bytes());
            assertEquals(original, decoded);
            assertEquals(progress, decoded.turn().progress());
            assertEquals(1, decoded.turn().effects().unknown());
            var publication = (TurnView.Publication.Sealed) decoded.turn().publication().orElseThrow();
            assertEquals(TurnView.Publication.Reason.COMPLETED, publication.foregroundResult().reason());
            assertEquals(Long.MAX_VALUE, publication.historyHead());
            assertEquals(original.turn().binding().executionRef(), decoded.turn().binding().executionRef());
        }
    }

    @Test void legacyConstructorAndWireNeverInferPublicationFromTerminalProgress() {
        var original = response(TurnView.Progress.terminal(TurnView.Termination.of(
                TurnView.Termination.Reason.COMPLETED, AT, Optional.empty(), Optional.empty())), Optional.empty());
        var t = original.turn();
        var legacy = TurnView.of(t.turnRef(), t.submitCommandRef(), t.revision(), t.acceptedAt(), t.binding(),
                t.progress(), t.outputs(), t.effects(), t.verification(), t.delivery());
        assertEquals(t, legacy);
        assertTrue(legacy.publication().isEmpty());
        byte[] wire = SessionObservationCodec.encode(TurnResponse.of(CUT, legacy)).bytes();
        assertFalse(text(wire).contains("publication"));
        assertTrue(ObservationReader.turn(wire).turn().publication().isEmpty());
        assertArrayEquals(wire, SessionObservationCodec.encode(original).bytes());
    }

    @Test void explicitOpenHasItsOwnExactShapeAndIsDifferentFromUnreported() {
        var open = response(TurnView.Progress.running(), Optional.of(TurnView.Publication.open()));
        var absent = response(TurnView.Progress.running(), Optional.empty());
        assertNotEquals(open, absent);
        String wire = text(SessionObservationCodec.encode(open).bytes());
        assertTrue(wire.contains("\"publication\":{\"schema\":\"cfa.turn-publication-view/1\",\"state\":\"OPEN\"}"));
        assertEquals(open, ObservationReader.turn(bytes(wire)));
        reject(wire, wire.replace("\"state\":\"OPEN\"", "\"state\":\"OPEN\",\"sealedSequence\":\"7\""),
                ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);
    }

    @Test void sealRequiresOriginalBindingAndCannotFreezeHistoryBeforeItsInput() {
        var original = response(TurnView.Progress.running(), Optional.empty()).turn();
        assertThrows(IllegalArgumentException.class, () -> replace(original, TurnView.Binding.unbound(),
                TurnView.Progress.queued(), Optional.of(seal(7, 3))));
        assertThrows(IllegalArgumentException.class, () -> replace(original, original.binding(), original.progress(),
                Optional.of(seal(7, 2))));
        assertThrows(IllegalArgumentException.class, () -> seal(-1, 3));
        assertThrows(IllegalArgumentException.class, () -> seal(0, -1));
        assertThrows(IllegalArgumentException.class, () -> TurnView.Publication.sealed(0, 3,
                AT.plusNanos(1), PROOF, result()));
        assertThrows(IllegalArgumentException.class, () -> TurnView.Publication.sealed(0, 3,
                AT, "opaque-not-content", result()));
        assertEquals(TurnView.Publication.State.SEALED, seal(0, 3).state());
    }

    @Test void unknownSchemasStatesAndFieldsNeverBecomeAnAbsentOrSuccessfulPublication() {
        String good = text(SessionObservationCodec.encode(response(TurnView.Progress.running(),
                Optional.of(seal(7, 5)))).bytes());
        for (String bad : List.of(
                good.replace("cfa.turn-publication-view/1", "cfa.turn-publication-view/2"),
                good.replace("cfa.turn-publication-view/1", "cfa.turn-publication/1"),
                good.replace("\"state\":\"SEALED\"", "\"state\":\"DRAINED\""),
                good.replace("\"reason\":\"COMPLETED\"", "\"reason\":\"SETTLED\""),
                good.replace("\"schema\":\"cfa.turn-publication-view/1\"", "\"schema\":\"cfa.turn-publication-view/1\",\"sourceFrame\":\"private\""))) {
            reject(good, bad, ObservationReadException.Reason.UNSUPPORTED_REQUIRED_SEMANTICS);
        }
    }

    @Test void malformedOrIncompleteSealsAreRejectedWithoutDefaulting() {
        String good = text(SessionObservationCodec.encode(response(TurnView.Progress.running(),
                Optional.of(seal(7, 5)))).bytes());
        for (String bad : List.of(
                good.replace("\"evidenceRef\":\"" + PROOF + "\",", ""),
                good.replace("\"sealedSequence\":\"7\"", "\"sealedSequence\":7"),
                good.replace("\"sealedSequence\":\"7\"", "\"sealedSequence\":\"07\""),
                good.replace("\"sealedSequence\":\"7\"", "\"sealedSequence\":\"-1\""),
                good.replace("\"sealedSequence\":\"7\"", "\"sealedSequence\":\"9223372036854775808\""),
                good.replace("\"historyHead\":\"5\"", "\"historyHead\":\"2\""),
                good.replace(PROOF, "opaque-not-content"),
                good.replace("\"publishedAt\":\"2026-10-28T00:00:00.123456Z\"", "\"publishedAt\":\"2026-10-28T00:00:00.123456001Z\""))) {
            reject(good, bad, ObservationReadException.Reason.INVALID_OBSERVATION);
        }
    }

    @Test void snapshotTurnPagesKeepExactlyTheSamePublicationAxis() {
        var turn = response(TurnView.Progress.running(), Optional.of(seal(7, 5))).turn();
        var page = SnapshotPage.Turns.of("snapshot", CUT, List.of(turn), Optional.empty());
        var decoded = ObservationReader.snapshotPage(SessionObservationCodec.encode(page).bytes());
        assertEquals(page, decoded);
        assertEquals(turn.publication(), ((SnapshotPage.Turns) decoded).items().get(0).publication());
    }

    @Test void childDeliveryPreservesPublicationButStillRequiresSettledSource() throws Exception {
        var effects = List.of(EffectObservation.of(OperationRef.of("scope", "unknown-operation"), 4,
                EffectObservation.EffectKind.WRITE, EffectObservation.EffectKnowledge.UNKNOWN,
                EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED, List.of()));
        var active = response(TurnView.Progress.running(), Optional.of(seal(7, 5)));
        var activeMaterial = ChildWorkCodec.deliveryMaterial(active, List.of(), effects, "");
        assertThrows(IllegalArgumentException.class, () -> new ChildWorkResponse.Delivery(active,
                List.of(), effects, "", activeMaterial.digest()));
        var source = response(TurnView.Progress.terminal(TurnView.Termination.of(
                TurnView.Termination.Reason.COMPLETED, AT, Optional.empty(), Optional.empty())), Optional.of(seal(7, 5)));
        var material = ChildWorkCodec.deliveryMaterial(source, List.of(), effects, "");
        assertThrows(IllegalArgumentException.class, () -> new ChildWorkResponse.Delivery(source,
                List.of(), List.of(), "", material.digest()));
        var delivery = new ChildWorkResponse.Delivery(source, List.of(), effects, "", material.digest());
        var profile = originalProfile();
        var create = CommandReceipt.of(CommandRef.of("parent-scope", "create"), CommandReceipt.Kind.CREATE_SESSION,
                IntentFingerprint.of("cfa.command-intent/1", PROOF), 1, AT, profile,
                CommandReceipt.SessionCreated.of(TURN.sessionRef()));
        var submit = CommandReceipt.of(source.turn().submitCommandRef(), CommandReceipt.Kind.SUBMIT,
                IntentFingerprint.of("cfa.command-intent/1", PROOF), 2, AT, profile,
                CommandReceipt.TurnAccepted.of(TURN));
        var work = new ChildWorkResponse(ReadCut.of("parent-scope", 9, "parent-view", AT),
                TurnRef.of(SessionRef.of("parent-scope", "parent"), "parent-turn"),
                CommandRef.of("parent-scope", "work"), CommandRef.of("parent-scope", "work"), 1, 2,
                new ChildTargetRef("target", PROOF), AT.plusSeconds(60),
                CommandLookupRef.of("parent-scope", CommandKey.of("create-key")), Optional.of(create),
                Optional.of(CommandLookupRef.of("scope", CommandKey.of("submit-key"))), Optional.of(submit),
                Optional.empty(), Optional.of(delivery), Optional.empty(), Optional.empty(), Optional.empty(), true);
        assertEquals(work, ChildWorkReader.read(ChildWorkCodec.encode(work).bytes()));
    }

    private static TurnView.Publication seal(long sequence, long head) {
        return TurnView.Publication.sealed(sequence, head, AT, PROOF, result());
    }
    private static TurnView.Publication.ForegroundResult result() {
        return new TurnView.Publication.ForegroundResult(TurnView.Publication.Reason.COMPLETED, Optional.empty());
    }
    private static TurnResponse response(TurnView.Progress progress, Optional<TurnView.Publication> publication) {
        return TurnResponse.of(CUT, TurnView.of(TURN, CommandRef.of("scope", "submit"), 4, AT,
                TurnView.Binding.bound(AT, 3, TurnView.ExecutionRef.of(TurnView.ExecutionRef.Kind.CF_DURABLE, "run")),
                progress, TurnView.OutputCollection.of(0, "outputs"),
                TurnView.EffectCollection.of(TurnView.EffectCollection.Coverage.PARTIAL, 0, 0, 1, 0, "effects"),
                TurnView.Verification.notRequested(), TurnView.Delivery.notRequested(), publication));
    }
    private static TurnView replace(TurnView t, TurnView.Binding binding, TurnView.Progress progress,
            Optional<TurnView.Publication> publication) {
        return TurnView.of(t.turnRef(), t.submitCommandRef(), t.revision(), t.acceptedAt(), binding, progress,
                t.outputs(), t.effects(), t.verification(), t.delivery(), publication);
    }
    private static EffectiveProfile originalProfile() throws Exception {
        try (var in = TurnPublicationContractTest.class.getResourceAsStream("/profile-contract/effective-pg-session.json")) {
            assertNotNull(in); return ProfileReaderV1.readEffective(in.readAllBytes(), 1_048_576);
        }
    }
    private static void reject(String good, String bad, ObservationReadException.Reason reason) {
        assertNotEquals(good, bad);
        assertEquals(reason, assertThrows(ObservationReadException.class,
                () -> ObservationReader.turn(StrictJsonReader.read(bytes(bad), ObservationReader.MAX_BYTES))).reason());
    }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
}
