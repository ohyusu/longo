package io.github.ohyusu.longo.api.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Approve;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CancelTurn;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CloseNewWork;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateSession;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Decision;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ExactCommittedHead;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.History;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentDelegation;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Reject;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequestedLimits;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequiredGuarantee;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Respond;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RespondRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SealCommands;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SerialCommittedAtStart;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Submit;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UpdateSession;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UserInput;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class CommandIntentInputContractTest {
    private static final String DIGEST = "sha256:" + "0".repeat(64);
    private static final IntentActor ACTOR = new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN);
    private static final SessionRef SESSION = SessionRef.of("scope-A", "session-A");
    private static final TurnRef TURN = TurnRef.of(SESSION, "turn-A");
    private static final InteractionRef INTERACTION = InteractionRef.of(TURN, "interaction-A");

    @ParameterizedTest
    @MethodSource("nullFields")
    void everyRequiredValueAndOptionalContainerRejectsNull(String field, Runnable operation) {
        assertThatThrownBy(operation::run).as(field).isInstanceOf(NullPointerException.class);
    }

    static Stream<Arguments> nullFields() {
        return Stream.of(invalid("actor issuer", () -> new IntentActor(null, "s", ActorKind.HUMAN)),
                invalid("actor subject", () -> new IntentActor("i", null, ActorKind.HUMAN)),
                invalid("actor kind", () -> new IntentActor("i", "s", null)),
                invalid("delegation issuer", () -> new IntentDelegation(null, "g", 0, DIGEST)),
                invalid("delegation grant", () -> new IntentDelegation("i", null, 0, DIGEST)),
                invalid("delegation material", () -> new IntentDelegation("i", "g", 0, null)),
                invalid("guarantee id", () -> new RequiredGuarantee(null, 1)),
                invalid("create release presence", () -> new CreateRequest(null, Optional.empty(), Optional.empty())),
                invalid("create guarantee presence", () -> new CreateRequest(Optional.empty(), null, Optional.empty())),
                invalid("create limit presence", () -> new CreateRequest(Optional.empty(), Optional.empty(), null)),
                invalid("accepted limit presence", () -> new RequestedLimits(null, OptionalLong.empty(),
                        OptionalLong.empty())),
                invalid("queued limit presence", () -> new RequestedLimits(OptionalLong.empty(), null,
                        OptionalLong.empty())),
                invalid("input limit presence", () -> new RequestedLimits(OptionalLong.empty(), OptionalLong.empty(),
                        null)), invalid("input content", () -> new UserInput(null, Optional.empty())),
                invalid("input metadata presence", () -> new UserInput(List.of(MessageContent.text("x")), null)),
                invalid("submit input", () -> new SubmitRequest(null, Optional.empty(), OptionalLong.empty(),
                        Optional.empty())),
                invalid("submit history presence", () -> new SubmitRequest(input(), null, OptionalLong.empty(),
                        Optional.empty())),
                invalid("submit revision presence", () -> new SubmitRequest(input(), Optional.empty(), null,
                        Optional.empty())),
                invalid("submit deadline presence", () -> new SubmitRequest(input(), Optional.empty(),
                        OptionalLong.empty(), null)), invalid("approve material", () -> new Approve(null)),
                invalid("reject reason", () -> new Reject(null)),
                invalid("respond decision", () -> new RespondRequest(1, null)),
                invalid("create scope", () -> new CreateSession(null, ACTOR, create(), Optional.empty())),
                invalid("create actor", () -> new CreateSession("scope", null, create(), Optional.empty())),
                invalid("create request", () -> new CreateSession("scope", ACTOR, null, Optional.empty())),
                invalid("create delegation presence", () -> new CreateSession("scope", ACTOR, create(), null)),
                invalid("submit target", () -> new Submit(null, ACTOR, submit(), Optional.empty())),
                invalid("submit actor", () -> new Submit(SESSION, null, submit(), Optional.empty())),
                invalid("submit request", () -> new Submit(SESSION, ACTOR, null, Optional.empty())),
                invalid("submit delegation presence", () -> new Submit(SESSION, ACTOR, submit(), null)),
                invalid("cancel target", () -> new CancelTurn(null, ACTOR, Optional.empty())),
                invalid("cancel actor", () -> new CancelTurn(TURN, null, Optional.empty())),
                invalid("cancel delegation presence", () -> new CancelTurn(TURN, ACTOR, null)),
                invalid("respond target", () -> new Respond(null, ACTOR, respond(), Optional.empty())),
                invalid("respond actor", () -> new Respond(INTERACTION, null, respond(), Optional.empty())),
                invalid("respond request", () -> new Respond(INTERACTION, ACTOR, null, Optional.empty())),
                invalid("respond delegation presence", () -> new Respond(INTERACTION, ACTOR, respond(), null)),
                invalid("close target", () -> new CloseNewWork(null, ACTOR, Optional.empty())),
                invalid("close actor", () -> new CloseNewWork(SESSION, null, Optional.empty())),
                invalid("close delegation presence", () -> new CloseNewWork(SESSION, ACTOR, null)),
                invalid("seal target", () -> new SealCommands(null, ACTOR, Optional.empty())),
                invalid("seal actor", () -> new SealCommands(SESSION, null, Optional.empty())),
                invalid("seal delegation presence", () -> new SealCommands(SESSION, ACTOR, null)));
    }

    @ParameterizedTest
    @MethodSource("invalidImmediateValues")
    void boundedChildValuesRejectInvalidDomainsAtConstruction(String field, Runnable operation) {
        assertThatThrownBy(operation::run).as(field).isInstanceOf(IllegalArgumentException.class);
    }

    static Stream<Arguments> invalidImmediateValues() {
        return Stream.of(invalid("actor issuer syntax", () -> new IntentActor(" i", "s", ActorKind.HUMAN)),
                invalid("actor subject syntax", () -> new IntentActor("i", "s/other", ActorKind.HUMAN)),
                invalid("create scope syntax", () -> new CreateSession("scope/other", ACTOR, create(), Optional.empty())),
                invalid("delegation issuer syntax", () -> new IntentDelegation(" i", "g", 0, DIGEST)),
                invalid("delegation grant syntax", () -> new IntentDelegation("i", "g/other", 0, DIGEST)),
                invalid("delegation revision", () -> new IntentDelegation("i", "g", -1, DIGEST)),
                invalid("delegation material", () -> new IntentDelegation("i", "g", 0, "0".repeat(64))),
                invalid("guarantee syntax", () -> new RequiredGuarantee("Upper", 1)),
                invalid("guarantee zero version", () -> new RequiredGuarantee("g", 0)),
                invalid("guarantee negative version", () -> new RequiredGuarantee("g", -1)),
                invalid("release digest", () -> new CreateRequest(Optional.of("not-a-digest"), Optional.empty(),
                        Optional.empty())),
                invalid("accepted zero limit", () -> new RequestedLimits(OptionalLong.of(0), OptionalLong.empty(),
                        OptionalLong.empty())),
                invalid("queued zero limit", () -> new RequestedLimits(OptionalLong.empty(), OptionalLong.of(0),
                        OptionalLong.empty())),
                invalid("input zero limit", () -> new RequestedLimits(OptionalLong.empty(), OptionalLong.empty(),
                        OptionalLong.of(0))),
                invalid("input negative limit", () -> new RequestedLimits(OptionalLong.empty(), OptionalLong.empty(),
                        OptionalLong.of(-1))), invalid("negative history head", () -> new ExactCommittedHead(-1)),
                invalid("negative config revision", () -> new SubmitRequest(input(), Optional.empty(),
                        OptionalLong.of(-1), Optional.empty())),
                invalid("zero interaction revision", () -> new RespondRequest(0, new Approve(DIGEST))),
                invalid("negative interaction revision", () -> new RespondRequest(-1, new Reject("DECLINED"))),
                invalid("approve digest", () -> new Approve("sha256:" + "A".repeat(64))),
                invalid("reject reason", () -> new Reject("has space")));
    }

    @Test
    void countFamiliesPreserveZeroAndMaximumWithoutAddingBusinessRelationships() {
        assertThat(new ExactCommittedHead(0).head()).isZero();
        assertThat(new ExactCommittedHead(Long.MAX_VALUE).head()).isEqualTo(Long.MAX_VALUE);
        assertThat(new IntentDelegation("i", "g", 0, DIGEST).grantRevision()).isZero();
        assertThat(new IntentDelegation("i", "g", Long.MAX_VALUE, DIGEST).grantRevision()).isEqualTo(Long.MAX_VALUE);
        assertThat(new SubmitRequest(input(), Optional.empty(), OptionalLong.of(0), Optional.empty())
            .expectedConfigRevision())
            .hasValue(0);
        assertThat(new RequiredGuarantee("unknown.future", Long.MAX_VALUE).version()).isEqualTo(Long.MAX_VALUE);
        assertThat(new RespondRequest(Long.MAX_VALUE, new Approve(DIGEST)).expectedRevision()).isEqualTo(Long.MAX_VALUE);
        RequestedLimits unconstrained =
                new RequestedLimits(OptionalLong.of(1), OptionalLong.of(Long.MAX_VALUE), OptionalLong.of(1));
        assertThat(unconstrained.maxQueuedTurns()).hasValue(Long.MAX_VALUE);
    }

    @Test
    void absentAndExplicitEmptyValuesRemainDistinctInTheTypedSnapshot() {
        CreateRequest absent = create();
        CreateRequest emptyGuarantees = new CreateRequest(Optional.empty(), Optional.of(List.of()), Optional.empty());
        RequestedLimits empty = new RequestedLimits(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty());
        CreateRequest emptyLimits = new CreateRequest(Optional.empty(), Optional.empty(), Optional.of(empty));
        assertThat(absent.requiredGuarantees()).isEmpty();
        assertThat(emptyGuarantees.requiredGuarantees()).isPresent();
        assertThat(emptyGuarantees.requiredGuarantees().orElseThrow()).isEmpty();
        assertThat(absent).isNotEqualTo(emptyGuarantees).isNotEqualTo(emptyLimits);
        assertThat(new UserInput(input().content(), Optional.empty()))
            .isNotEqualTo(new UserInput(input().content(), Optional.of(Map.of())));
        assertThat(submit())
            .isNotEqualTo(
                    new SubmitRequest(input(), Optional.of(new SerialCommittedAtStart()), OptionalLong.empty(),
                            Optional.empty()));
    }

    @Test
    void guaranteeIdentityRejectsDuplicateIdsAcrossVersions() {
        for (long secondVersion : new long[] {1, 2}) {
            List<RequiredGuarantee> duplicates =
                    List.of(new RequiredGuarantee("g", 1), new RequiredGuarantee("g", secondVersion));
            assertThatThrownBy(() -> new CreateRequest(Optional.empty(), Optional.of(duplicates), Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void callerCollectionsAreCopiedAndGuaranteeOrderIsNotRewrittenByEncoding() {
        List<RequiredGuarantee> guarantees =
                new ArrayList<>(List.of(new RequiredGuarantee("z", 2), new RequiredGuarantee("a", 1)));
        CreateRequest request = new CreateRequest(Optional.empty(), Optional.of(guarantees), Optional.empty());
        CommandIntentCodec.encode(new CreateSession("scope", ACTOR, request, Optional.empty()));
        assertThat(guarantees).extracting(RequiredGuarantee::id).containsExactly("z", "a");
        assertThat(request.requiredGuarantees().orElseThrow()).extracting(RequiredGuarantee::id).containsExactly("z",
                "a");
        guarantees.clear();
        assertThat(request.requiredGuarantees().orElseThrow()).hasSize(2);
        assertThatThrownBy(() -> request.requiredGuarantees().orElseThrow().clear())
            .isInstanceOf(UnsupportedOperationException.class);

        List<MessageContent> content = new ArrayList<>(List.of(MessageContent.text(" exact ")));
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put(" key ", " value ");
        UserInput user = new UserInput(content, Optional.of(metadata));
        content.clear();
        metadata.clear();
        assertThat(user.content()).containsExactly(MessageContent.text(" exact "));
        assertThat(user.metadata().orElseThrow()).containsExactlyEntriesOf(Map.of(" key ", " value "));
        assertThatThrownBy(() -> user.content().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> user.metadata().orElseThrow().clear()).isInstanceOf(
                UnsupportedOperationException.class);
    }

    @Test
    void advertisedOversizeIsRejectedBeforeCopyingOrReadingTheCaller() {
        assertThatThrownBy(() -> new UserInput(unreadableList(257), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CreateRequest(Optional.empty(), Optional.of(unreadableList(65)), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        Map<String, String> oversized = new AbstractMap<>() {
            @Override
            public int size() {
                return 65;
            }

            @Override
            public Set<Entry<String, String>> entrySet() {
                throw new AssertionError("must reject before map traversal");
            }
        };
        assertThatThrownBy(() -> new UserInput(input().content(), Optional.of(oversized)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void misleadingSmallListSizeCannotCauseAnUnboundedCopy() {
        AtomicInteger contentReads = new AtomicInteger();
        List<MessageContent> content = understatedList(256, contentReads, index -> MessageContent.text(""));
        assertThatThrownBy(() -> new UserInput(content, Optional.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThat(contentReads.get()).isBetween(1, 257);
        AtomicInteger guaranteeReads = new AtomicInteger();
        List<RequiredGuarantee> guarantees =
                understatedList(64, guaranteeReads, index -> new RequiredGuarantee("g" + index, 1));
        assertThatThrownBy(() -> new CreateRequest(Optional.empty(), Optional.of(guarantees), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(guaranteeReads.get()).isBetween(1, 65);
    }

    @Test
    void misleadingSmallMapSizeCannotCauseAnUnboundedCopy() {
        AtomicInteger reads = new AtomicInteger();
        Map<String, String> understated = new AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public Set<Entry<String, String>> entrySet() {
                return new AbstractSet<>() {
                    @Override
                    public int size() {
                        return 1;
                    }

                    @Override
                    public Iterator<Entry<String, String>> iterator() {
                        return new Iterator<>() {
                            @Override
                            public boolean hasNext() {
                                return true;
                            }

                            @Override
                            public Entry<String, String> next() {
                                int index = reads.incrementAndGet();
                                if (index > 65) {
                                    throw new AssertionError("map copy exceeded max+1 entries");
                                }
                                return Map.entry("key" + index, "value");
                            }
                        };
                    }
                };
            }
        };
        assertThatThrownBy(() -> new UserInput(input().content(), Optional.of(understated)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(reads.get()).isBetween(1, 65);
    }

    @Test
    void nullElementsAndMetadataEntriesAreRejectedDuringSnapshot() {
        assertThatThrownBy(() -> new UserInput(Collections.singletonList(null), Optional.empty()))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CreateRequest(Optional.empty(), Optional.of(Collections.singletonList(null)),
                Optional.empty()))
            .isInstanceOf(NullPointerException.class);
        Map<String, String> nullKey = new LinkedHashMap<>();
        nullKey.put(null, "value");
        Map<String, String> nullValue = new LinkedHashMap<>();
        nullValue.put("key", null);
        assertThatThrownBy(() -> new UserInput(input().content(), Optional.of(nullKey)))
            .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new UserInput(input().content(), Optional.of(nullValue)))
            .isInstanceOf(NullPointerException.class);
    }

    @Test
    void countEdgesAndConservativeInputBudgetAreCheckedWithoutTimingClaims() {
        assertThatThrownBy(() -> new UserInput(List.of(), Optional.empty())).isInstanceOf(
                IllegalArgumentException.class);
        UserInput maximum = new UserInput(Collections.nCopies(256, MessageContent.text("")), Optional.empty());
        assertThat(maximum.content()).hasSize(256);
        assertThat(CommandIntentCodec
            .encode(
                    new Submit(SESSION, ACTOR,
                            new SubmitRequest(maximum, Optional.empty(), OptionalLong.empty(), Optional.empty()),
                            Optional.empty()))
            .byteLength())
            .isPositive();
        MessageContent shared = MessageContent.text("x".repeat(4_194_304));
        assertThatThrownBy(() -> new UserInput(Collections.nCopies(256, shared), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        MessageContent almost = MessageContent.text("x".repeat(1_048_575));
        assertThatThrownBy(() -> new UserInput(List.of(almost), Optional.of(Map.of("key", "value"))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deadlineChecksPreservePastDatesAndRejectPrecisionLossAtConstruction() {
        Instant past = Instant.parse("0001-01-01T00:00:00.000000Z");
        assertThat(new SubmitRequest(input(), Optional.empty(), OptionalLong.empty(), Optional.of(past)).deadline())
            .contains(past);
        for (Instant invalid :
                List.of(Instant.EPOCH.plusNanos(1), Instant.EPOCH.minusNanos(1),
                        Instant.parse("0000-12-31T23:59:59.999999Z"), Instant.parse("+10000-01-01T00:00:00Z"))) {
            assertThatThrownBy(() -> new SubmitRequest(input(), Optional.empty(), OptionalLong.empty(),
                    Optional.of(invalid)))
                .isInstanceOfAny(IllegalArgumentException.class, DateTimeException.class);
        }
    }

    @Test
    void typedBranchesExcludeInapplicableKindsAndIndependentScopeOverrides() {
        assertThat(CommandIntentInput.class.isSealed()).isTrue();
        assertThat(CommandIntentInput.class.getPermittedSubclasses())
            .containsExactlyInAnyOrder(CreateSession.class, Submit.class, CancelTurn.class, Respond.class,
                    CloseNewWork.class, SealCommands.class, UpdateSession.class,
                    CommandIntentInput.PauseTurn.class, CommandIntentInput.ResumeTurn.class, CommandIntentInput.ForkSession.class,
                    CommandIntentInput.SubmitChild.class, CommandIntentInput.SettleChildWork.class,CommandIntentInput.ContributeMemory.class,CommandIntentInput.RevokeMemorySource.class,CommandIntentInput.PrepareContext.class,CommandIntentInput.CancelContextWork.class);
        assertThat(History.class.getPermittedSubclasses())
            .containsExactlyInAnyOrder(SerialCommittedAtStart.class, ExactCommittedHead.class);
        assertThat(Decision.class.getPermittedSubclasses()).containsExactlyInAnyOrder(Approve.class, Reject.class);
        assertThat(Submit.class.getRecordComponents())
            .extracting(component -> component.getName())
            .containsExactly("target", "actor", "request", "delegation");
        assertThat(UpdateSession.class.getRecordComponents())
            .extracting(component -> component.getName())
            .containsExactly("target", "actor", "request", "delegation");
        assertThat(CommandIntentInput.PauseTurn.class.getRecordComponents())
            .extracting(component -> component.getName())
            .containsExactly("target", "actor", "request", "delegation");
        assertThat(CommandIntentInput.ResumeTurn.class.getRecordComponents())
            .extracting(component -> component.getName())
            .containsExactly("target", "actor", "request", "delegation");
    }

    @Test
    void everyInternalRecordHasAnExplicitRedactedDiagnosticString() {
        UserInput sensitive =
                new UserInput(List.of(MessageContent.text("SECRET_BODY")),
                        Optional.of(Map.of("secret", "SECRET_METADATA")));
        SubmitRequest request = new SubmitRequest(sensitive, Optional.empty(), OptionalLong.empty(), Optional.empty());
        List<Object> values = new ArrayList<>(List.of(ACTOR,
                new IntentDelegation("SECRET_ISSUER", "SECRET_GRANT", 0, DIGEST), create(),
                new RequiredGuarantee("future.secret", 1),
                new RequestedLimits(OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty()), sensitive,
                request, new SerialCommittedAtStart(), new ExactCommittedHead(0), respond(), new Approve(DIGEST),
                new Reject("SECRET_REASON")));
        values.addAll(CommandIntentFixtures.all().values());
        values.add(new Submit(SESSION, ACTOR, request, Optional.empty()));
        for (Object value : values) {
            assertThat(value.toString()).isEqualTo(value.getClass().getSimpleName() + "[redacted]");
        }
    }

    private static UserInput input() {
        return new UserInput(List.of(MessageContent.text("hello")), Optional.empty());
    }

    private static CreateRequest create() {
        return new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty());
    }

    private static SubmitRequest submit() {
        return new SubmitRequest(input(), Optional.empty(), OptionalLong.empty(), Optional.empty());
    }

    private static RespondRequest respond() {
        return new RespondRequest(1, new Approve(DIGEST));
    }

    private static Arguments invalid(String field, Runnable action) {
        return Arguments.of(field, action);
    }

    private static <T> List<T> unreadableList(int size) {
        return new AbstractList<>() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public T get(int index) {
                throw new AssertionError("must reject before element access");
            }

            @Override
            public Object[] toArray() {
                throw new AssertionError("must reject before array allocation");
            }

            @Override
            public <A> A[] toArray(A[] target) {
                throw new AssertionError("must reject before array copy");
            }
        };
    }

    private static <T> List<T> understatedList(int maximum, AtomicInteger reads, IntFunction<T> value) {
        return new AbstractList<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public T get(int index) {
                throw new AssertionError("actual iterator cardinality must be bounded");
            }

            @Override
            public Object[] toArray() {
                throw new AssertionError("caller array copy is not bounded");
            }

            @Override
            public <A> A[] toArray(A[] target) {
                throw new AssertionError("caller array copy is not bounded");
            }

            @Override
            public Iterator<T> iterator() {
                return new Iterator<>() {
                    @Override
                    public boolean hasNext() {
                        return true;
                    }

                    @Override
                    public T next() {
                        int index = reads.incrementAndGet();
                        if (index > maximum + 1) {
                            throw new AssertionError("copy exceeded max+1 elements");
                        }
                        return value.apply(index);
                    }
                };
            }
        };
    }
}
