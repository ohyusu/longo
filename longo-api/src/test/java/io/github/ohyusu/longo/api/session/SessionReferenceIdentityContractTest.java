package io.github.ohyusu.longo.api.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.identity.TurnId;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class SessionReferenceIdentityContractTest {
    @Test
    void completeAncestryDefinesValueIdentityAndAccessors() {
        SessionRef session = SessionRef.of("scope-A", "session-A");
        SessionRef same = SessionRef.of("scope-A", "session-A");
        assertThat(session).isEqualTo(same);
        assertThat(session.hashCode()).isEqualTo(same.hashCode());
        assertThat(session.scope()).isEqualTo("scope-A");
        assertThat(session.sessionId()).isEqualTo("session-A");
        assertThat(
                new HashSet<>(List.of(session, same, SessionRef.of("scope-B", "session-A"),
                        SessionRef.of("scope-A", "session-B"))))
            .hasSize(3);

        TurnRef turn = TurnRef.of(session, "turn-A");
        TurnRef sameTurn = TurnRef.of(same, "turn-A");
        assertThat(turn.sessionRef()).isEqualTo(session);
        assertThat(turn.turnId()).isEqualTo("turn-A");
        assertThat(turn).isEqualTo(sameTurn);
        assertThat(turn.hashCode()).isEqualTo(sameTurn.hashCode());
        assertThat(
                new HashSet<>(List.of(turn, sameTurn, TurnRef.of(SessionRef.of("scope-B", "session-A"), "turn-A"),
                        TurnRef.of(SessionRef.of("scope-A", "session-B"), "turn-A"), TurnRef.of(session, "turn-B"))))
            .hasSize(4);

        InteractionRef interaction = InteractionRef.of(turn, "interaction-A");
        InteractionRef sameInteraction = InteractionRef.of(sameTurn, "interaction-A");
        assertThat(interaction.turnRef()).isEqualTo(turn);
        assertThat(interaction.interactionId()).isEqualTo("interaction-A");
        assertThat(interaction).isEqualTo(sameInteraction);
        assertThat(interaction.hashCode()).isEqualTo(sameInteraction.hashCode());
        assertThat(
                new HashSet<>(List.of(interaction, sameInteraction,
                        InteractionRef.of(TurnRef.of(SessionRef.of("scope-B", "session-A"), "turn-A"), "interaction-A"),
                        InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-B"), "turn-A"), "interaction-A"),
                        InteractionRef.of(TurnRef.of(session, "turn-B"), "interaction-A"),
                        InteractionRef.of(turn, "interaction-B"))))
            .hasSize(5);
        assertThat(session).isNotEqualTo(turn).isNotEqualTo(null).isNotEqualTo("session-A");
        assertThat(turn).isNotEqualTo(interaction).isNotEqualTo(null);
        assertThat(interaction).isNotEqualTo(null);
    }

    @Test
    void opaqueIdentifiersAreExactAndDoNotClaimAuthority() {
        String longest = "A".repeat(256);
        SessionRef session = SessionRef.of(longest, "._~-");
        assertThat(session.scope()).isEqualTo(longest);
        assertThat(session.sessionId()).isEqualTo("._~-");
        assertThat(SessionRef.of("a", "s")).isNotEqualTo(SessionRef.of("A", "s"));
        assertThat(InteractionRef.of(TurnRef.of(session, longest), longest).interactionId()).isEqualTo(longest);
    }

    @ParameterizedTest
    @MethodSource("invalidOpaqueRefs")
    void everyIdentityLevelRejectsInvalidOpaqueSyntax(String invalid) {
        SessionRef parent = SessionRef.of("scope", "session");
        TurnRef turn = TurnRef.of(parent, "turn");
        assertThatThrownBy(() -> SessionRef.of(invalid, "session")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SessionRef.of("scope", invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TurnRef.of(parent, invalid)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> InteractionRef.of(turn, invalid)).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<String> invalidOpaqueRefs() {
        return Stream.of("", " a", "a ", "a/b", "a+b", "é", "a\n", "x".repeat(257), String.valueOf((char) 0xD800));
    }

    @Test
    void factoriesRejectNullParentsAndIdentifiers() {
        SessionRef session = SessionRef.of("scope", "session");
        TurnRef turn = TurnRef.of(session, "turn");
        assertThatThrownBy(() -> SessionRef.of(null, "session")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> SessionRef.of("scope", null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> TurnRef.of(null, "turn")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> TurnRef.of(session, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> InteractionRef.of(null, "interaction")).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> InteractionRef.of(turn, null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void publicConstructionRequiresParentsAndKeepsProviderTurnIdSeparate() throws Exception {
        assertThat(SessionRef.class.getMethod("of", String.class, String.class).getReturnType()).isEqualTo(
                SessionRef.class);
        assertThat(TurnRef.class.getMethod("of", SessionRef.class, String.class).getReturnType()).isEqualTo(
                TurnRef.class);
        assertThat(InteractionRef.class.getMethod("of", TurnRef.class, String.class).getReturnType())
            .isEqualTo(InteractionRef.class);
        assertThatThrownBy(() -> TurnRef.class.getMethod("of", TurnId.class)).isInstanceOf(NoSuchMethodException.class);
        assertThatThrownBy(() -> TurnRef.class.getMethod("of", String.class)).isInstanceOf(NoSuchMethodException.class);
        assertThatThrownBy(() -> InteractionRef.class.getMethod("of", String.class)).isInstanceOf(
                NoSuchMethodException.class);
        for (Class<?> type : List.of(SessionRef.class, TurnRef.class, InteractionRef.class)) {
            assertThat(Modifier.isFinal(type.getModifiers())).isTrue();
            assertThat(type.getConstructors()).isEmpty();
        }
    }

    @Test
    void diagnosticStringsDoNotPrintAncestry() {
        SessionRef session = SessionRef.of("SECRET_SCOPE", "SECRET_SESSION");
        TurnRef turn = TurnRef.of(session, "SECRET_TURN");
        InteractionRef interaction = InteractionRef.of(turn, "SECRET_INTERACTION");
        assertThat(session.toString()).isEqualTo("SessionRef[redacted]");
        assertThat(turn.toString()).isEqualTo("TurnRef[redacted]");
        assertThat(interaction.toString()).isEqualTo("InteractionRef[redacted]");
    }
}
