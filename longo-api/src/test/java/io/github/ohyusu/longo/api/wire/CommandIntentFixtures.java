package io.github.ohyusu.longo.api.wire;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Approve;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CancelTurn;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CloseNewWork;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateSession;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ExactCommittedHead;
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
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UserInput;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Independent corpus inputs translated against the admitted signatures; no expected bytes here.
 */
final class CommandIntentFixtures {
    private CommandIntentFixtures() {
    }

    static Map<String, CommandIntentInput> all() {
        Map<String, CommandIntentInput> cases = new LinkedHashMap<>();
        cases.put("create-minimal",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty()));
        cases.put("create-guarantees-empty",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.empty(), Optional.of(List.of()), Optional.empty()), Optional.empty()));
        cases.put("create-limits-empty",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.empty(), Optional.empty(),
                                Optional.of(
                                        new RequestedLimits(OptionalLong.empty(), OptionalLong.empty(),
                                                OptionalLong.empty()))), Optional.empty()));
        cases.put("create-release-explicit",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.of(
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"),
                                Optional.empty(), Optional.empty()), Optional.empty()));
        cases.put("create-all-reversed",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.of(
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"),
                                Optional.of(List.of(new RequiredGuarantee("z.future-guarantee", 9223372036854775807L),
                                        new RequiredGuarantee("a.guarantee", 1L))),
                                Optional.of(
                                        new RequestedLimits(OptionalLong.of(9223372036854775807L), OptionalLong.of(1L),
                                                OptionalLong.of(262144L)))), Optional.empty()));
        cases.put("create-all-sorted",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.of(
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"),
                                Optional.of(List.of(new RequiredGuarantee("a.guarantee", 1L),
                                        new RequiredGuarantee("z.future-guarantee", 9223372036854775807L))),
                                Optional.of(
                                        new RequestedLimits(OptionalLong.of(9223372036854775807L), OptionalLong.of(1L),
                                                OptionalLong.of(262144L)))), Optional.empty()));
        cases.put("create-guarantee-version",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.of(
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"),
                                Optional.of(List.of(new RequiredGuarantee("z.future-guarantee", 1L),
                                        new RequiredGuarantee("a.guarantee", 1L))),
                                Optional.of(
                                        new RequestedLimits(OptionalLong.of(9223372036854775807L), OptionalLong.of(1L),
                                                OptionalLong.of(262144L)))), Optional.empty()));
        cases.put("create-limit-changed",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.of(
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"),
                                Optional.of(List.of(new RequiredGuarantee("z.future-guarantee", 9223372036854775807L),
                                        new RequiredGuarantee("a.guarantee", 1L))),
                                Optional.of(
                                        new RequestedLimits(OptionalLong.of(1L), OptionalLong.of(1L),
                                                OptionalLong.of(262144L)))), Optional.empty()));
        cases.put("create-release-changed",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.of(
                                        "sha256:1111111111111111111111111111111111111111111111111111111111111111"),
                                Optional.of(List.of(new RequiredGuarantee("z.future-guarantee", 9223372036854775807L),
                                        new RequiredGuarantee("a.guarantee", 1L))),
                                Optional.of(
                                        new RequestedLimits(OptionalLong.of(9223372036854775807L), OptionalLong.of(1L),
                                                OptionalLong.of(262144L)))), Optional.empty()));
        cases.put("create-sixty-four-guarantees",
                new CreateSession("scope-A", new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new CreateRequest(Optional.empty(),
                                Optional.of(List.of(new RequiredGuarantee("g.63", 64L),
                                        new RequiredGuarantee("g.62", 63L), new RequiredGuarantee("g.61", 62L),
                                        new RequiredGuarantee("g.60", 61L), new RequiredGuarantee("g.59", 60L),
                                        new RequiredGuarantee("g.58", 59L), new RequiredGuarantee("g.57", 58L),
                                        new RequiredGuarantee("g.56", 57L), new RequiredGuarantee("g.55", 56L),
                                        new RequiredGuarantee("g.54", 55L), new RequiredGuarantee("g.53", 54L),
                                        new RequiredGuarantee("g.52", 53L), new RequiredGuarantee("g.51", 52L),
                                        new RequiredGuarantee("g.50", 51L), new RequiredGuarantee("g.49", 50L),
                                        new RequiredGuarantee("g.48", 49L), new RequiredGuarantee("g.47", 48L),
                                        new RequiredGuarantee("g.46", 47L), new RequiredGuarantee("g.45", 46L),
                                        new RequiredGuarantee("g.44", 45L), new RequiredGuarantee("g.43", 44L),
                                        new RequiredGuarantee("g.42", 43L), new RequiredGuarantee("g.41", 42L),
                                        new RequiredGuarantee("g.40", 41L), new RequiredGuarantee("g.39", 40L),
                                        new RequiredGuarantee("g.38", 39L), new RequiredGuarantee("g.37", 38L),
                                        new RequiredGuarantee("g.36", 37L), new RequiredGuarantee("g.35", 36L),
                                        new RequiredGuarantee("g.34", 35L), new RequiredGuarantee("g.33", 34L),
                                        new RequiredGuarantee("g.32", 33L), new RequiredGuarantee("g.31", 32L),
                                        new RequiredGuarantee("g.30", 31L), new RequiredGuarantee("g.29", 30L),
                                        new RequiredGuarantee("g.28", 29L), new RequiredGuarantee("g.27", 28L),
                                        new RequiredGuarantee("g.26", 27L), new RequiredGuarantee("g.25", 26L),
                                        new RequiredGuarantee("g.24", 25L), new RequiredGuarantee("g.23", 24L),
                                        new RequiredGuarantee("g.22", 23L), new RequiredGuarantee("g.21", 22L),
                                        new RequiredGuarantee("g.20", 21L), new RequiredGuarantee("g.19", 20L),
                                        new RequiredGuarantee("g.18", 19L), new RequiredGuarantee("g.17", 18L),
                                        new RequiredGuarantee("g.16", 17L), new RequiredGuarantee("g.15", 16L),
                                        new RequiredGuarantee("g.14", 15L), new RequiredGuarantee("g.13", 14L),
                                        new RequiredGuarantee("g.12", 13L), new RequiredGuarantee("g.11", 12L),
                                        new RequiredGuarantee("g.10", 11L), new RequiredGuarantee("g.09", 10L),
                                        new RequiredGuarantee("g.08", 9L), new RequiredGuarantee("g.07", 8L),
                                        new RequiredGuarantee("g.06", 7L), new RequiredGuarantee("g.05", 6L),
                                        new RequiredGuarantee("g.04", 5L), new RequiredGuarantee("g.03", 4L),
                                        new RequiredGuarantee("g.02", 3L), new RequiredGuarantee("g.01", 2L),
                                        new RequiredGuarantee("g.00", 1L))), Optional.empty()), Optional.empty()));
        cases.put("submit-minimal",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-metadata-empty",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.of(metadata())),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-history-explicit-serial",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.of(new SerialCommittedAtStart()), OptionalLong.empty(), Optional.empty()),
                        Optional.empty()));
        cases.put("submit-history-head-zero",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.of(new ExactCommittedHead(0L)), OptionalLong.empty(), Optional.empty()),
                        Optional.empty()));
        cases.put("submit-history-head-max",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.of(new ExactCommittedHead(9223372036854775807L)), OptionalLong.empty(),
                                Optional.empty()), Optional.empty()));
        cases.put("submit-config-zero",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.of(0L), Optional.empty()), Optional.empty()));
        cases.put("submit-config-max",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.of(9223372036854775807L), Optional.empty()),
                        Optional.empty()));
        cases.put("submit-deadline-past",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(),
                                Optional.of(Instant.parse("2000-02-29T12:34:56.000001Z"))), Optional.empty()));
        cases.put("submit-deadline-min-year",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(),
                                Optional.of(Instant.parse("0001-01-01T00:00:00.000000Z"))), Optional.empty()));
        cases.put("submit-deadline-max-year",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(),
                                Optional.of(Instant.parse("9999-12-31T23:59:59.999999Z"))), Optional.empty()));
        cases.put("submit-deadline-next-micro",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(),
                                Optional.of(Instant.parse("2000-02-29T12:34:56.000002Z"))), Optional.empty()));
        cases.put("submit-empty-text",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-escaped-unicode",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text(
                                                utf8("AAgJCgwNHyJcL+KAqOKAqfCfmIA="))), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-nfc",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("é")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-nfd",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("é")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-split-text",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("he"), MessageContent.text("llo")),
                                        Optional.empty()), Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.empty()));
        cases.put("submit-reversed-text",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("llo"), MessageContent.text("he")),
                                        Optional.empty()), Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.empty()));
        cases.put("submit-metadata-exact",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")),
                                        Optional.of(
                                                metadata("", "private", "😀", "supplementary", " a ", " exact ",
                                                        utf8("AA=="), utf8("CQo="), "é", "NFC", "é", "NFD", "empty", "",
                                                        "scope", "pretend-scope", "actor", "pretend-subject", "deadline",
                                                        "ordinary business text", "expiresAt", "not a date",
                                                        "dataBase64", "not base64", "request_id",
                                                        "unchanged business identity"))), Optional.empty(),
                                OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-metadata-reordered",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")),
                                        Optional.of(
                                                metadata("request_id", "unchanged business identity", "dataBase64",
                                                        "not base64", "expiresAt", "not a date", "deadline",
                                                        "ordinary business text", "actor", "pretend-subject", "scope",
                                                        "pretend-scope", "empty", "", "é", "NFD", "é", "NFC",
                                                        utf8("AA=="), utf8("CQo="), " a ", " exact ", "😀",
                                                        "supplementary", "", "private"))), Optional.empty(),
                                OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-metadata-key-spaced",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")),
                                        Optional.of(metadata(" a", "x"))), Optional.empty(), OptionalLong.empty(),
                                Optional.empty()), Optional.empty()));
        cases.put("submit-metadata-key-trimmed",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")),
                                        Optional.of(metadata("a", "x"))), Optional.empty(), OptionalLong.empty(),
                                Optional.empty()), Optional.empty()));
        cases.put("submit-metadata-sixty-four",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")),
                                        Optional.of(
                                                metadata("key.00", "", "key.01", "", "key.02", "", "key.03", "",
                                                        "key.04", "", "key.05", "", "key.06", "", "key.07", "", "key.08",
                                                        "", "key.09", "", "key.10", "", "key.11", "", "key.12", "",
                                                        "key.13", "", "key.14", "", "key.15", "", "key.16", "", "key.17",
                                                        "", "key.18", "", "key.19", "", "key.20", "", "key.21", "",
                                                        "key.22", "", "key.23", "", "key.24", "", "key.25", "", "key.26",
                                                        "", "key.27", "", "key.28", "", "key.29", "", "key.30", "",
                                                        "key.31", "", "key.32", "", "key.33", "", "key.34", "", "key.35",
                                                        "", "key.36", "", "key.37", "", "key.38", "", "key.39", "",
                                                        "key.40", "", "key.41", "", "key.42", "", "key.43", "", "key.44",
                                                        "", "key.45", "", "key.46", "", "key.47", "", "key.48", "",
                                                        "key.49", "", "key.50", "", "key.51", "", "key.52", "", "key.53",
                                                        "", "key.54", "", "key.55", "", "key.56", "", "key.57", "",
                                                        "key.58", "", "key.59", "", "key.60", "", "key.61", "", "key.62",
                                                        "", "key.63", ""))), Optional.empty(), OptionalLong.empty(),
                                Optional.empty()), Optional.empty()));
        cases.put("submit-metadata-scalar-edges",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")),
                                        Optional.of(metadata("😀".repeat(64), "😀".repeat(4096)))), Optional.empty(),
                                OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-mixed-resources",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello"),
                                                MessageContent.resource(ResourceDescriptor.embedded("application/octe"
                                                        + "t-stream", Base64.getDecoder().decode("AAH+/w=="),
                                                        Optional.of(" bytes "))),
                                                MessageContent.resource(
                                                        new ResourceDescriptor.Reference(URI.create(
                                                                        "HTTPS://EXAMPLE.com/%7eA"), "text/plain",
                                                                Optional.of(Instant.parse("2030-01-02T03:04:05.123456Z")),
                                                                Optional.of(" uri "))),
                                                MessageContent.resource(
                                                        new ResourceDescriptor.ProviderOwned(" provider ", " resource ",
                                                                "application/pdf", Optional.empty()))), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-mixed-reversed",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.resource(
                                                        new ResourceDescriptor.ProviderOwned(" provider ", " resource ",
                                                                "application/pdf", Optional.empty())),
                                                MessageContent.resource(
                                                        new ResourceDescriptor.Reference(URI.create(
                                                                        "HTTPS://EXAMPLE.com/%7eA"), "text/plain",
                                                                Optional.of(Instant.parse("2030-01-02T03:04:05.123456Z")),
                                                                Optional.of(" uri "))),
                                                MessageContent.resource(ResourceDescriptor.embedded("application/octe"
                                                        + "t-stream", Base64.getDecoder().decode("AAH+/w=="),
                                                        Optional.of(" bytes "))), MessageContent.text("hello")),
                                        Optional.empty()), Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.empty()));
        cases.put("submit-reference-lexical",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello"),
                                                MessageContent.resource(ResourceDescriptor.embedded("application/octe"
                                                        + "t-stream", Base64.getDecoder().decode("AAH+/w=="),
                                                        Optional.of(" bytes "))),
                                                MessageContent.resource(
                                                        new ResourceDescriptor.Reference(URI.create(
                                                                        "https://example.com/%7EA"), "text/plain",
                                                                Optional.of(Instant.parse("2030-01-02T03:04:05.123456Z")),
                                                                Optional.of(" uri "))),
                                                MessageContent.resource(
                                                        new ResourceDescriptor.ProviderOwned(" provider ", " resource ",
                                                                "application/pdf", Optional.empty()))), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-empty-embedded",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.resource(ResourceDescriptor.embedded("a"
                                                + "pplication/octet-stream", Base64.getDecoder().decode(""),
                                                Optional.empty()))), Optional.empty()), Optional.empty(),
                                OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-whitespace-provider-id",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.resource(
                                                new ResourceDescriptor.ProviderOwned(" ", utf8("CQ=="),
                                                        "application/pdf", Optional.empty()))), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-all-optionals",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello"),
                                                MessageContent.resource(ResourceDescriptor.embedded("application/octe"
                                                        + "t-stream", Base64.getDecoder().decode("AAH+/w=="),
                                                        Optional.of(" bytes "))),
                                                MessageContent.resource(
                                                        new ResourceDescriptor.Reference(URI.create(
                                                                        "HTTPS://EXAMPLE.com/%7eA"), "text/plain",
                                                                Optional.of(Instant.parse("2030-01-02T03:04:05.123456Z")),
                                                                Optional.of(" uri "))),
                                                MessageContent.resource(
                                                        new ResourceDescriptor.ProviderOwned(" provider ", " resource ",
                                                                "application/pdf", Optional.empty()))),
                                        Optional.of(
                                                metadata("", "private", "😀", "supplementary", " a ", " exact ",
                                                        utf8("AA=="), utf8("CQo="), "é", "NFC", "é", "NFD", "empty", "",
                                                        "scope", "pretend-scope", "actor", "pretend-subject", "deadline",
                                                        "ordinary business text", "expiresAt", "not a date",
                                                        "dataBase64", "not base64", "request_id",
                                                        "unchanged business identity"))),
                                Optional.of(new ExactCommittedHead(9223372036854775807L)),
                                OptionalLong.of(9223372036854775807L),
                                Optional.of(Instant.parse("2030-01-02T03:04:05.123456Z"))), Optional.empty()));
        cases.put("submit-actor-issuerId",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-B", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-actor-subjectId",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-B", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-actor-kind",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.SERVICE),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-delegated",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.of(
                                new IntentDelegation("grant-issuer", "grant-A", 0L,
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"))));
        cases.put("submit-delegation-issuerId",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.of(
                                new IntentDelegation("other-issuer", "grant-A", 0L,
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"))));
        cases.put("submit-delegation-grantId",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.of(
                                new IntentDelegation("grant-issuer", "grant-B", 0L,
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"))));
        cases.put("submit-delegation-grantRevision",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.of(
                                new IntentDelegation("grant-issuer", "grant-A", 9223372036854775807L,
                                        "sha256:0000000000000000000000000000000000000000000000000000000000000000"))));
        cases.put("submit-delegation-grantMaterialRef",
                new Submit(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()),
                        Optional.of(
                                new IntentDelegation("grant-issuer", "grant-A", 0L,
                                        "sha256:1111111111111111111111111111111111111111111111111111111111111111"))));
        cases.put("submit-other-scope",
                new Submit(SessionRef.of("scope-B", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("submit-other-session",
                new Submit(SessionRef.of("scope-A", "session-B"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new SubmitRequest(new UserInput(List.of(MessageContent.text("hello")), Optional.empty()),
                                Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty()));
        cases.put("cancel-minimal",
                new CancelTurn(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN), Optional.empty()));
        cases.put("cancel-other-sessionId",
                new CancelTurn(TurnRef.of(SessionRef.of("scope-A", "session-B"), "turn-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN), Optional.empty()));
        cases.put("cancel-other-turnId",
                new CancelTurn(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-B"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN), Optional.empty()));
        cases.put("cancel-other-scope",
                new CancelTurn(TurnRef.of(SessionRef.of("scope-B", "session-A"), "turn-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN), Optional.empty()));
        cases.put("respond-approve",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-A"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L,
                                new Approve("sha256:0000000000000000000000000000000000000000000000000000000000000000")),
                        Optional.empty()));
        cases.put("respond-reject",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-A"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L, new Reject("USER_DECLINED")), Optional.empty()));
        cases.put("respond-reason-changed",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-A"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L, new Reject("POLICY_DECLINED")), Optional.empty()));
        cases.put("respond-revision-max",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-A"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(9223372036854775807L,
                                new Approve("sha256:0000000000000000000000000000000000000000000000000000000000000000")),
                        Optional.empty()));
        cases.put("respond-prepared-call-changed",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-A"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L,
                                new Approve("sha256:1111111111111111111111111111111111111111111111111111111111111111")),
                        Optional.empty()));
        cases.put("respond-other-sessionId",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-B"), "turn-A"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L,
                                new Approve("sha256:0000000000000000000000000000000000000000000000000000000000000000")),
                        Optional.empty()));
        cases.put("respond-other-turnId",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-B"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L,
                                new Approve("sha256:0000000000000000000000000000000000000000000000000000000000000000")),
                        Optional.empty()));
        cases.put("respond-other-interactionId",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-A", "session-A"), "turn-A"),
                                "interaction-B"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L,
                                new Approve("sha256:0000000000000000000000000000000000000000000000000000000000000000")),
                        Optional.empty()));
        cases.put("respond-other-scope",
                new Respond(InteractionRef.of(TurnRef.of(SessionRef.of("scope-B", "session-A"), "turn-A"),
                                "interaction-A"), new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN),
                        new RespondRequest(1L,
                                new Approve("sha256:0000000000000000000000000000000000000000000000000000000000000000")),
                        Optional.empty()));
        cases.put("close-minimal",
                new CloseNewWork(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN), Optional.empty()));
        cases.put("seal-minimal",
                new SealCommands(SessionRef.of("scope-A", "session-A"),
                        new IntentActor("issuer-A", "subject-A", ActorKind.HUMAN), Optional.empty()));
        return Collections.unmodifiableMap(cases);
    }

    private static Map<String, String> metadata(String... alternatingKeysAndValues) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < alternatingKeysAndValues.length; i += 2) {
            result.put(alternatingKeysAndValues[i], alternatingKeysAndValues[i + 1]);
        }
        return result;
    }

    private static String utf8(String encoded) {
        return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
    }
}
