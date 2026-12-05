package io.github.ohyusu.longo.durable.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.session.ReadCut;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Codec boundaries complement the real PostgreSQL restart/key/prefix consumer. */
class PostgresObservationTokensTest {
    private static final byte[] KEY = new byte[32];
    private static final TrustedOwner OWNER = new TrustedOwner(
            new CommandIntentInput.IntentActor("issuer", "subject", CommandIntentInput.ActorKind.HUMAN),
            "sha256:" + "1".repeat(64), action -> true);
    private static final TurnRef TURN = TurnRef.of(SessionRef.of("scope-one", "session-one"), "turn-one");
    private static final ReadCut CUT = new ReadCut("scope-one", 12, "view_" + "2".repeat(64),
            Instant.parse("2026-10-26T00:00:00.123456Z"));

    @Test
    void originalCollectionAndPageIdentityFitOpaqueBoundAndSurviveNewCodecInstance() {
        var writer = codec(TURN, "OUTPUTS");
        var state = state();
        String first = writer.encode(state, 0), next = writer.encode(state, 1);
        assertThat(first).startsWith("tc2_");
        assertThat(first.length()).isLessThanOrEqualTo(256);
        assertThat(next.length()).isLessThanOrEqualTo(256);
        assertThat(next).isNotEqualTo(first);
        var restored = codec(TURN, "OUTPUTS").decode(next, CUT, CUT.observedAt().plusSeconds(1));
        assertThat(restored.cut()).isEqualTo(CUT);
        assertThat(restored.run()).isEqualTo(state.run());
        assertThat(restored.projectedSequence()).isEqualTo(7);
        assertThat(restored.offset()).isEqualTo(1);
        assertThat(restored.expiresAt()).isEqualTo(state.expiresAt());
        assertThat(writer.encode(restored, 0)).isEqualTo(first);
    }

    @Test
    void authenticatedExpiryRemainsDistinctFromWrongSessionTurnFamilyOwnerAndTampering() {
        String token = codec(TURN, "OUTPUTS").encode(state(), 0);
        Instant expired = state().expiresAt();
        failure(() -> codec(TURN, "OUTPUTS").decode(token, CUT, expired), Reason.CURSOR_EXPIRED);
        failure(() -> codec(TURN, "EFFECTS").decode(token, CUT, expired), Reason.INVALID_CURSOR);
        failure(() -> codec(TurnRef.of(TURN.sessionRef(), "turn-two"), "OUTPUTS").decode(token, CUT, expired), Reason.INVALID_CURSOR);
        failure(() -> codec(TurnRef.of(SessionRef.of("scope-two", "session-two"), TURN.turnId()), "OUTPUTS")
                .decode(token, CUT, expired), Reason.INVALID_CURSOR);
        var otherOwner = new TrustedOwner(OWNER.actor(), "sha256:" + "3".repeat(64), action -> true);
        failure(() -> new PostgresObservationTokens(KEY, "domain", otherOwner, TURN, "OUTPUTS")
                .decode(token, CUT, expired), Reason.INVALID_CURSOR);
        String changed = token.substring(0, token.length() - 2)
                + (token.charAt(token.length() - 2) == 'A' ? "B" : "A") + token.substring(token.length() - 1);
        failure(() -> codec(TURN, "OUTPUTS").decode(changed, CUT, expired), Reason.INVALID_CURSOR);
        failure(() -> codec(TURN, "OUTPUTS").decode(token + ".1", CUT, expired), Reason.INVALID_CURSOR);
    }

    @Test
    void permissionViewChangesDoNotReinterpretTheOldCollectionAsCurrentOrEmpty() {
        String token = codec(TURN, "EFFECTS").encode(state(), 0);
        ReadCut changed = new ReadCut(CUT.scope(), CUT.revision() + 10, "view_" + "4".repeat(64), CUT.observedAt().plusSeconds(1));
        failure(() -> codec(TURN, "EFFECTS").decode(token, changed, changed.observedAt()), Reason.VIEW_CHANGED);
        ReadCut later = new ReadCut(CUT.scope(), CUT.revision() + 10, CUT.viewRef(), CUT.observedAt().plusSeconds(1));
        assertThat(codec(TURN, "EFFECTS").decode(token, later, later.observedAt()).cut()).isEqualTo(CUT);
    }

    @Test
    void unknownPrefixesAndNonCanonicalEncodingRejectAsInvalidCursors() {
        String current = codec(TURN, "EFFECTS").encode(state(), 0);
        for (String prefix : java.util.List.of("tc1_", "tc3_", "vendor_")) {
            String invalid = prefix + current.substring(4);
            failure(() -> codec(TURN, "EFFECTS").decode(invalid, CUT, CUT.observedAt()), Reason.INVALID_CURSOR);
        }
        failure(() -> codec(TURN, "EFFECTS").decode(current + "=", CUT, CUT.observedAt()), Reason.INVALID_CURSOR);
    }

    private static PostgresObservationTokens codec(TurnRef turn, String kind) {
        return new PostgresObservationTokens(KEY, "domain", OWNER, turn, kind);
    }
    private static PostgresObservationTokens.State state() {
        return new PostgresObservationTokens.State(CUT, UUID.fromString("d3879ada-8959-4b50-b5f5-45b392e3c3e9"),
                7, CUT.observedAt().plusSeconds(300), 3, new byte[32], 0);
    }
    private static void failure(Runnable read, Reason reason) {
        assertThatThrownBy(read::run).isInstanceOfSatisfying(SessionAuthorityException.class,
                failure -> assertThat(failure.reason()).isEqualTo(reason));
    }
}
