package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnapshotCommandPageTest {
    private static final Instant ACCEPTED = Instant.parse("2026-10-26T00:00:00Z");
    private static final SessionRef SESSION = SessionRef.of("scope", "session");
    private static final EffectiveProfile PROFILE = profile();

    @Test
    void includesOriginalUpdateReceiptsAlongsideOtherCommands() {
        CommandView update = update(SESSION, "update", 2);
        CommandReceipt submit = CommandReceipt.of(CommandRef.of("scope", "submit"), CommandReceipt.Kind.SUBMIT,
                fingerprint(), 3, ACCEPTED, PROFILE,
                CommandReceipt.TurnAccepted.of(TurnRef.of(SESSION, "turn")));
        CommandView submitted = CommandView.of(submit, Optional.empty());

        SnapshotPage.Commands page = SnapshotPage.Commands.of("snapshot", cut(3),
                List.of(update, submitted), Optional.empty());

        assertThat(page.items()).containsExactly(update, submitted);
        assertThat(page.items().get(0).receipt()).isSameAs(update.receipt());
        assertThat(page.readCut()).isEqualTo(cut(3));
    }

    @Test
    void rejectsUpdatedConfigurationsFromDifferentSessionsInTheSameScope() {
        CommandView first = update(SESSION, "update-one", 2);
        CommandView other = update(SessionRef.of("scope", "other-session"), "update-two", 3);

        assertThatThrownBy(() -> SnapshotPage.Commands.of("snapshot", cut(3),
                List.of(first, other), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Inconsistent observation declaration");
    }

    @Test
    void rejectsAnUpdateAdmittedAfterTheSnapshotCut() {
        CommandView future = update(SESSION, "future", 4);

        assertThatThrownBy(() -> SnapshotPage.Commands.of("snapshot", cut(3),
                List.of(future), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Inconsistent observation declaration");
    }

    private static CommandView update(SessionRef session, String commandId, long admittedRevision) {
        CommandRef command = CommandRef.of(session.scope(), commandId);
        SessionConfiguration configuration = SessionConfiguration.initial(session, RunLimits.defaults())
                .updated(new UpdateSessionRequest(0, OptionalLong.of(1), OptionalLong.empty(),
                        OptionalLong.empty(), OptionalLong.empty(), Set.of()), command, admittedRevision);
        CommandReceipt receipt = CommandReceipt.of(command, CommandReceipt.Kind.UPDATE_SESSION, fingerprint(),
                admittedRevision, ACCEPTED, PROFILE, CommandReceipt.SessionUpdated.of(configuration));
        return CommandView.of(receipt, Optional.empty());
    }

    private static ReadCut cut(long revision) {
        return ReadCut.of("scope", revision, "view", ACCEPTED);
    }

    private static IntentFingerprint fingerprint() {
        return IntentFingerprint.of("cfa.command-intent/1", "sha256:" + "a".repeat(64));
    }

    private static EffectiveProfile profile() {
        Properties definitions = new Properties();
        try (var input = SnapshotCommandPageTest.class.getResourceAsStream("/profile-contract/definitions.properties")) {
            if (input == null) throw new AssertionError("Missing profile fixture");
            definitions.load(input);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
        List<EffectiveProfile.Action> actions = Arrays.stream(definitions.getProperty("local-owner-session.actions").split(","))
                .map(EffectiveProfile.Action::valueOf).toList();
        List<GuaranteeRef> guarantees = Arrays.stream(definitions.getProperty("local-owner-session.guarantees").split(","))
                .map(value -> { String[] fields = value.split(":"); return GuaranteeRef.of(fields[0], Long.parseLong(fields[1])); })
                .toList();
        List<String> formats = List.of(definitions.getProperty("local-owner-session.formats").split(","));
        var value = EffectiveProfile.Value.of("local-owner-session", List.of(),
                EffectiveProfile.LocalExecution.of("snapshot-test", actions), guarantees,
                EffectiveProfile.Limits.of(EffectiveProfile.SessionLimits.of(8, 8, 1, 262144, 16777216, 26, 8, 0),
                        EffectiveProfile.ObservationLimits.of(100, 4194304, 300, 300, 32),
                        EffectiveProfile.MaterialLimits.of(16777216)),
                EffectiveProfile.LocalRetention.of(), EffectiveProfile.LocalControlRecovery.of(),
                EffectiveProfile.Formats.of("1", List.of("1"), "cfa.command-intent/1", List.of("cfa.command-intent/1"),
                        "cfa.effective-profile/1", List.of("cfa.effective-profile/1"), formats, formats));
        return EffectiveProfile.withSessionUpdates(EffectiveProfile.of(value, ProfileCodec.encode(value).digest()), 8);
    }
}
