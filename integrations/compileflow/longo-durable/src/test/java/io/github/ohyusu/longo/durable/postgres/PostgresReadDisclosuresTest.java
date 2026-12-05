package io.github.ohyusu.longo.durable.postgres;

import java.sql.Array;
import java.sql.Timestamp;
import java.util.stream.Collectors;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Association tests only; fixture declarations do not qualify a deployment or grant target access.
 */
class PostgresReadDisclosuresTest {
    private static final ContributionIdentity PROVIDER = ContributionIdentity.of("harness.agent:read-test", "1");
    private static final String RUN = "f1234567-1234-1234-1234-123456789abc";
    private static final Instant CREATED = Instant.parse("2026-10-25T00:00:00Z");

    @Test
    void encodesExactOwnerAndTargetDeclarationsWithoutCallingAnAuthority() throws Exception {
        Fixture f = new Fixture();
        for (ReadDisclosureBinding grant : List.of(f.owner(f.turn), f.target(f.session, f.resource, "O17"))) {
            byte[] bytes = PostgresReadDisclosures.encode(f.operation(), f.source(), grant);
            // Independently reconstructed canonical fixtures include the current Profile and derived SessionBinding refs.
            assertThat(digest(bytes)).isEqualTo(grant.kind() == ReadDisclosureBinding.Kind.SESSION_OWNER
                    ? "sha256:2ea966d2212fb2745e8191f1888dc56114efe96676f8347641045e1c18b1c6d5"
                    : "sha256:32c5da617bca72e4033e740a1c402786770e2f4aae11ccd91789bd6879a0e8fd");
            Map<String, Object> parsed = PostgresReadDisclosures.parse(bytes, digest(bytes));
            assertThat(parsed.get("schema")).isEqualTo("cfa.read-disclosure/1");
            assertThat(parsed.get("operationId")).isEqualTo(f.operation());
            assertThatCode(() -> PostgresReadDisclosures.verifySource(object(parsed.get("source")), f.operation(),
                    f.source()))
                .doesNotThrowAnyException();
        }
        assertThat(EffectDisclosure.DENY.bindRead(f.source())).isEmpty();
    }

    @Test
    void releaseBytesAndSourceDigestCannotBeSubstitutedWhileReusingVerifiedMetadata() throws Exception {
        Fixture f = new Fixture();
        byte[] original = f.release.bytes();
        Map<String, CodecDescriptor> changed = new LinkedHashMap<>(f.release.codecs());
        changed.put("other-codec", changed.values().iterator().next());
        ReleaseManifest other = new ReleaseManifest(f.release.definition(), f.release.executionArtifacts(),
                f.release.modelBindings(), f.release.toolBindings(), f.release.policies(), changed,
                f.release.runtimeContract(), f.release.resourceContracts(), f.release.credentialSlots());
        assertThatThrownBy(() -> ReleaseManifest.read(original, other.digest()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReleaseManifest.read(other.bytes(), f.release.digest()))
                .isInstanceOf(IllegalArgumentException.class);
        var grant = new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, f.turn, other, "lookup",
                "orders", f.contractRef(), "payment", Optional.empty(), Optional.empty(), Optional.empty());
        assertThatThrownBy(() -> PostgresReadDisclosures.encode(f.operation(), f.source(), grant))
                .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void changedSourceFieldsRemainInvalidEvenAfterAValidEnvelopeDigestIsRecomputed() throws Exception {
        Fixture f = new Fixture();
        for (String field :
                List.of("turnRef", "submitCommandRef", "sourceToolCallId", "toolName", "sourceCallDigest",
                        "sourceInputDigest", "sourceInputLength", "runId", "deploymentDigest", "originalFrameRef",
                        "materializationEffectId", "materializationObservationRef", "providerTurn", "stepDigest",
                        "releaseRef", "profileRef", "sessionCreatedAt", "acceptedAt", "boundAt",
                        "sourceVisibilityRevision", "committedHistoryHead")) {
            Map<String, Object> source = new TreeMap<>(PostgresReadDisclosures.sourceFields(f.source()));
            source.put(field, "changed-original-source");
            Map<String, Object> root = new TreeMap<>(PostgresReadDisclosures.parse(PostgresReadDisclosures.encode(f.operation(),
                            f.source(), f.owner(f.turn)),
                    digest(PostgresReadDisclosures.encode(f.operation(), f.source(), f.owner(f.turn)))));
            root.put("source", source);
            byte[] forged = PostgresSessionMaterials.canonical(root);
            Map<String, Object> parsed = PostgresReadDisclosures.parse(forged, digest(forged));
            assertThatThrownBy(() -> PostgresReadDisclosures.verifySource(object(parsed.get("source")), f.operation(),
                    f.source()))
                .as("source field %s", field)
                .isInstanceOf(SessionAuthorityException.class);
        }
    }

    @Test
    void operationIdentityCannotMoveAcrossRunStepProviderTurnOrSourceCall() throws Exception {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> PostgresReadDisclosures.encode("op_" + "e".repeat(64), f.source(), f.owner(f.turn)))
            .isInstanceOf(SessionAuthorityException.class);
        assertThat(PostgresReadDisclosures.readOperationId("different-run", f.step, f.call)).isNotEqualTo(f.operation());
        assertThat(PostgresReadDisclosures.readOperationId(RUN, step(f.actual, 2, "d".repeat(64)), f.call))
            .isNotEqualTo(f.operation());
        assertThat(PostgresReadDisclosures.readOperationId(RUN, step(f.actual, 1, "e".repeat(64)), f.call))
            .isNotEqualTo(f.operation());
        assertThat(PostgresReadDisclosures.readOperationId(RUN, f.step,
                new ToolCall(ToolCallId.of("other-call"), "lookup", "{\"orderId\":\"O17\"}")))
            .isNotEqualTo(f.operation());
    }

    @Test
    void originalRawInputAndProviderMetadataCannotBeNormalizedAway() throws Exception {
        Fixture f = new Fixture();
        Map<String, Object> retained = PostgresReadDisclosures.sourceFields(f.source());
        for (ToolCall altered :
                List.of(new ToolCall(f.call.id(), "lookup", "{ \"orderId\":\"O17\"}"),
                        new ToolCall(f.call.id(), "lookup", f.call.input().raw(), Map.of("provider", "changed")))) {
            ReadDisclosureSource replacement = f.source(f.turn, RUN, f.step, f.actual, altered);
            assertThatThrownBy(() -> PostgresReadDisclosures.verifySource(retained, f.operation(), replacement))
                .isInstanceOf(SessionAuthorityException.class);
        }
    }

    @Test
    void sourceRequiresTheExactVisibleToolAndReadEffect() throws Exception {
        Fixture f = new Fixture();
        DurableToolBinding write = binding(EffectKind.WRITE, "b".repeat(64));
        assertThatThrownBy(() -> f.source(f.turn, RUN, step(write, 1, "d".repeat(64)), write, f.call))
            .isInstanceOf(IllegalArgumentException.class);
        DurableToolBinding changed = binding(EffectKind.READ_ONLY, "e".repeat(64));
        assertThatThrownBy(() -> f.source(f.turn, RUN, f.step, changed, f.call)).isInstanceOf(
                IllegalArgumentException.class);
        assertThatThrownBy(() -> f.source(f.turn, RUN, f.step, f.actual, new ToolCall(f.call.id(), "other-tool", "{}")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ownerGrantCannotBeMovedToAnotherTurnOrScope() throws Exception {
        Fixture f = new Fixture();
        for (TurnRef other :
                List.of(TurnRef.of(f.turn.sessionRef(), "other-turn"),
                        TurnRef.of(SessionRef.of("other-scope", f.turn.sessionRef().sessionId()), f.turn.turnId()))) {
            assertThatThrownBy(() -> PostgresReadDisclosures.verify(f.source(), f.owner(other)))
                .isInstanceOf(SessionAuthorityException.class);
        }
        assertThatThrownBy(() -> f.source(TurnRef.of(SessionRef.of("other-scope", "s1"), "t1"), RUN, f.step, f.actual,
                f.call))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void targetGrantMustMatchTheOriginalResourceCredentialResolverAndAudience() throws Exception {
        Fixture f = new Fixture();
        ResourceBinding r = f.resource;
        for (ResourceBinding changed :
                List.of(new ResourceBinding(r.resourceSlot(), r.targetAuthorityId(), r.tenantId(), r.applicationId(),
                                "other-account", r.namespace(), r.credentialSlot(), r.credentialRef(),
                                r.resolverContractRef(), r.audience()),
                        new ResourceBinding(r.resourceSlot(), r.targetAuthorityId(), r.tenantId(), r.applicationId(),
                                r.accountId(), r.namespace(), r.credentialSlot(), r.credentialRef(),
                                "sha256:" + "e".repeat(64), r.audience()),
                        new ResourceBinding(r.resourceSlot(), r.targetAuthorityId(), r.tenantId(), r.applicationId(),
                                r.accountId(), r.namespace(), r.credentialSlot(), r.credentialRef(),
                                r.resolverContractRef(), "other-audience"))) {
            assertThatThrownBy(() -> f.target(f.session(changed), r, "O17")).isInstanceOf(
                    IllegalArgumentException.class);
        }
        SessionBinding crossScope = new SessionBinding(SessionRef.of("other-scope", "s1"), f.release.digest(),
                f.session.resourceBindings(), f.session.modelBindings(), f.profile.digest(),
                f.session.resolvedDefaults(), f.session.boundAt());
        assertThatThrownBy(() -> f.target(crossScope, r, "O17")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void targetResourceIdMustComeFromTheExactFixedSelector() throws Exception {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> PostgresReadDisclosures.verify(f.source(), f.target(f.session, f.resource, "O18")))
            .isInstanceOf(SessionAuthorityException.class);
        for (String input : List.of("{\"orderId\":\"O17\",\"accountId\":\"other\"}", "{\"orderId\":17}",
                "{\"other\":\"O17\"}")) {
            ReadDisclosureSource altered =
                    f.source(f.turn, RUN, f.step, f.actual, new ToolCall(f.call.id(), "lookup", input));
            assertThatThrownBy(() -> PostgresReadDisclosures.verify(altered, f.target(f.session, f.resource, "O17")))
                .isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    void onlineReadUsesItsOriginalFixedTargetForReportAndOrderKinds() throws Exception {
        for (String kind : List.of("REPORT", "ORDER")) {
            OnlineFixture f = new OnlineFixture(kind);
            // Query arguments do not identify or override this published fixed target.
            ReadDisclosureSource source = f.source("{\"period\":\"today\"}");
            assertThatCode(() -> PostgresReadDisclosures.verify(source, f.grant())).doesNotThrowAnyException();
            assertThatCode(() -> PostgresReadDisclosures.verifyOnlineTarget(f.grant(), f.contractBytes))
                    .doesNotThrowAnyException();
            byte[] retained = PostgresReadDisclosures.encode(
                    PostgresReadDisclosures.readOperationId(RUN, f.base.step, source.sourceCall()), source, f.grant());
            assertThat(PostgresReadDisclosures.parse(retained, digest(retained))).containsKey("source");
        }
    }

    @Test
    void onlineReadTargetCannotBeReplacedByModelResourceOrActorFields() throws Exception {
        OnlineFixture f = new OnlineFixture("REPORT");
        ReadDisclosureSource source = f.source("{\"period\":\"today\",\"resourceId\":\"other\",\"actor\":\"other\"}");
        assertThatCode(() -> PostgresReadDisclosures.verify(source, f.grant())).doesNotThrowAnyException();
        assertThatCode(() -> PostgresReadDisclosures.verifyOnlineTarget(f.grant(), f.contractBytes))
                .doesNotThrowAnyException();
        TargetResource exact = f.target;
        for (TargetResource changed : List.of(
                new TargetResource(exact.targetAuthorityId(), exact.tenantId(), exact.applicationId(),
                        exact.accountId(), exact.namespace(), exact.kind(), "other-resource"),
                new TargetResource(exact.targetAuthorityId(), exact.tenantId(), exact.applicationId(),
                        exact.accountId(), exact.namespace(), "OTHER_KIND", exact.resourceId()))) {
            ReadDisclosureBinding candidate = f.grant(f.resource, changed);
            assertThatThrownBy(() -> PostgresReadDisclosures.verifyOnlineTarget(candidate, f.contractBytes))
                    .isInstanceOf(SessionAuthorityException.class);
        }
    }

    @Test
    void onlineOriginalContractRejectsChangedAuthorityAccountNamespaceAndCredential() throws Exception {
        OnlineFixture f = new OnlineFixture("REPORT");
        ResourceBinding r = f.resource;
        for (String changed : List.of("authority", "account", "namespace", "credential")) {
            ResourceBinding candidate = new ResourceBinding(r.resourceSlot(),
                    changed.equals("authority") ? "other-authority" : r.targetAuthorityId(),
                    r.tenantId(), r.applicationId(), changed.equals("account") ? "other-account" : r.accountId(),
                    changed.equals("namespace") ? "other-namespace" : r.namespace(), r.credentialSlot(),
                    changed.equals("credential") ? new CredentialRef(r.credentialRef().authorityId(), "other-credential")
                            : r.credentialRef(), r.resolverContractRef(), r.audience());
            TargetResource target = new TargetResource(candidate.targetAuthorityId(), candidate.tenantId(),
                    candidate.applicationId(), candidate.accountId(), candidate.namespace(), "REPORT", f.target.resourceId());
            ReadDisclosureBinding binding = f.grant(candidate, target);
            assertThatThrownBy(() -> PostgresReadDisclosures.verifyOnlineTarget(binding, f.contractBytes))
                    .as("changed original %s", changed).isInstanceOf(SessionAuthorityException.class);
        }
    }

    @Test
    void onlineOriginalContractRejectsSubstitutedOrNonCanonicalBytes() throws Exception {
        OnlineFixture f = new OnlineFixture("REPORT");
        byte[] changed = f.contractBytes.clone();
        changed[changed.length - 2] ^= 1;
        assertThatThrownBy(() -> PostgresReadDisclosures.verifyOnlineTarget(f.grant(), changed))
                .isInstanceOf(SessionAuthorityException.class);
        assertThatThrownBy(() -> PostgresReadDisclosures.verifyOnlineTarget(f.grant(),
                (new String(f.contractBytes, StandardCharsets.UTF_8) + "\n").getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(SessionAuthorityException.class);
        Fixture order = f.base;
        assertThatThrownBy(() -> PostgresReadDisclosures.verify(
                order.source(order.turn, RUN, order.step, order.actual,
                        new ToolCall(order.call.id(), "lookup", "{\"period\":\"today\"}")),
                order.target(order.session, order.resource, "O17")))
                .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void releaseGrantCannotInventAToolResourceContractOrCredential() throws Exception {
        Fixture f = new Fixture();
        assertThatThrownBy(() -> new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, f.turn, f.release,
                "invented-tool", "orders", f.contractRef(), "payment", Optional.empty(), Optional.empty(),
                Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, f.turn, f.release,
                "lookup", "orders", "sha256:" + "e".repeat(64), "payment", Optional.empty(), Optional.empty(),
                Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, f.turn, f.release,
                "lookup", "orders", f.contractRef(), "model", Optional.empty(), Optional.empty(), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReadDisclosureBinding(ReadDisclosureBinding.Kind.TARGET_RESOURCE, f.turn, f.release,
                "lookup", "orders", f.contractRef(), "payment", Optional.empty(), Optional.empty(), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void materialReaderRejectsWrongDigestNonCanonicalBytesAndUnknownFields() throws Exception {
        Fixture f = new Fixture();
        byte[] bytes = PostgresReadDisclosures.encode(f.operation(), f.source(), f.owner(f.turn));
        assertThatThrownBy(() -> PostgresReadDisclosures.parse(bytes, "sha256:" + "e".repeat(64)))
            .isInstanceOf(SessionAuthorityException.class);
        byte[] whitespace = (new String(bytes, StandardCharsets.UTF_8) + "\n").getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> PostgresReadDisclosures.parse(whitespace, digest(whitespace)))
            .isInstanceOf(SessionAuthorityException.class);
        Map<String, Object> extra = new TreeMap<>(PostgresReadDisclosures.parse(bytes, digest(bytes)));
        extra.put("currentHostGrant", true);
        byte[] forged = PostgresSessionMaterials.canonical(extra);
        assertThatThrownBy(() -> PostgresReadDisclosures.parse(forged, digest(forged)))
            .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void oldObservationsWithoutAReadSourceRemainUnboundAndMultipleSourcesAreRejected() throws Exception {
        Fixture f = new Fixture();
        EffectiveProfile readonly = ProfileReaderV1.readEffective(bytes("readonly-profile"), 1_048_576);
        SessionContractSettings settings = new SessionContractSettings(readonly, f.release.digest(), "read-test", 1, 1, 1, ref -> Optional.empty(), (
                                                                                                                                                            actor,
                                                                                                                                                            owner,
                                                                                                                                                            action
                                                                                                                                                    ) -> false);
        var helper = new PostgresReadDisclosures("domain", settings, binding -> Optional.empty());
        List<String> bareDigests = List.of("a".repeat(64), "b".repeat(64));
        List<String> sourceRefs = bareDigests
            .stream()
            .map(value -> "sha256:" + value)
            .toList();
        assertThat(helper.read(roots(List.of(), "read-test", bareDigests), f.operation(), sourceRefs)).isEmpty();
        assertThat(helper.reference(roots(List.of("a".repeat(64)), "read-test", bareDigests), sourceRefs))
            .contains(sourceRefs.get(0));
        assertThatThrownBy(() -> helper.reference(roots(bareDigests, "read-test", bareDigests), sourceRefs))
            .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void sourceScanLoadsOneOriginalClosureAndTheNextScanLoadsAgain() throws Exception {
        Fixture f = new Fixture();
        var retained = retained(f);
        var head = originalHead(f);
        Connection connection = noSqlConnection();
        AtomicInteger reads = new AtomicInteger();
        PostgresReadDisclosures.OriginalSession loader = () -> { reads.incrementAndGet(); return retained; };
        var scan = new PostgresReadDisclosures.SourceSession(connection, f.turn, loader);
        assertThat(scan.retained(connection, f.turn, head)).isSameAs(retained);
        assertThat(scan.retained(connection, f.turn, new HashMap<>(head))).isSameAs(retained);
        assertThat(reads).hasValue(1);
        var next = new PostgresReadDisclosures.SourceSession(connection, f.turn, loader);
        assertThat(next.retained(connection, f.turn, head)).isSameAs(retained);
        assertThat(reads).hasValue(2);
    }

    @Test
    void sourceScanRejectsAnotherConnectionAndAnotherExactTurn() throws Exception {
        Fixture f = new Fixture();
        Connection connection = noSqlConnection();
        AtomicInteger reads = new AtomicInteger();
        var retained = retained(f);
        var scan = new PostgresReadDisclosures.SourceSession(connection, f.turn,
                () -> { reads.incrementAndGet(); return retained; });
        var head = originalHead(f);
        scan.retained(connection, f.turn, head);
        assertThatThrownBy(() -> scan.retained(noSqlConnection(), f.turn, head))
                .isInstanceOf(SessionAuthorityException.class);
        assertThatThrownBy(() -> scan.retained(connection, TurnRef.of(f.turn.sessionRef(), "another-turn"), head))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(reads).hasValue(1);
    }

    @Test
    void sourceScanRejectsEveryChangedOriginalHeadIdentityAndMissingFields() throws Exception {
        Fixture f = new Fixture();
        Connection connection = noSqlConnection();
        var retained = retained(f);
        AtomicInteger reads = new AtomicInteger();
        var scan = new PostgresReadDisclosures.SourceSession(connection, f.turn,
                () -> { reads.incrementAndGet(); return retained; });
        var head = originalHead(f);
        scan.retained(connection, f.turn, head);
        for (String field : PostgresReadDisclosures.SourceSession.IDENTITY_FIELDS) {
            var changed = new HashMap<>(head);
            changed.put(field, "changed-original-identity");
            assertThatThrownBy(() -> scan.retained(connection, f.turn, changed))
                    .as("changed original %s", field).isInstanceOf(SessionAuthorityException.class);
            var missing = new HashMap<>(head);
            missing.remove(field);
            assertThatThrownBy(() -> scan.retained(connection, f.turn, missing))
                    .as("missing original %s", field).isInstanceOf(SessionAuthorityException.class);
        }
        assertThat(reads).hasValue(1);
    }

    @Test
    void sourceScanCapturesImmutableTimeIdentityAndPreservesHistoricalNullPolicy() throws Exception {
        Fixture f = new Fixture();
        Connection connection = noSqlConnection();
        var retained = retained(f);
        var scan = new PostgresReadDisclosures.SourceSession(connection, f.turn, () -> retained);
        var head = originalHead(f);
        Timestamp timestamp = (Timestamp) head.get("created_at");
        scan.retained(connection, f.turn, head);
        assertThat(scan.retained(connection, f.turn, originalHead(f))).isSameAs(retained);
        timestamp.setTime(timestamp.getTime() + 1_000);
        assertThatThrownBy(() -> scan.retained(connection, f.turn, head))
                .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void failedOriginalClosureIsNeverInsertedAndTheNextReadCannotUseAnOldProof() throws Exception {
        Fixture f = new Fixture();
        Connection connection = noSqlConnection();
        AtomicInteger reads = new AtomicInteger();
        var failure = new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);
        var failed = new PostgresReadDisclosures.SourceSession(connection, f.turn,
                () -> { reads.incrementAndGet(); throw failure; });
        assertThatThrownBy(() -> failed.retained(connection, f.turn, originalHead(f))).isSameAs(failure);
        assertThatThrownBy(() -> failed.retained(connection, f.turn, originalHead(f))).isSameAs(failure);
        assertThat(reads).hasValue(2);
        var retained = retained(f);
        var successful = new PostgresReadDisclosures.SourceSession(connection, f.turn, () -> retained);
        successful.retained(connection, f.turn, originalHead(f));
        // A new original-material failure belongs to the next read, not the previous Scan's proof.
        var next = new PostgresReadDisclosures.SourceSession(connection, f.turn, () -> { throw failure; });
        assertThatThrownBy(() -> next.retained(connection, f.turn, originalHead(f))).isSameAs(failure);
    }

    @Test
    void sourceScanRejectsALoaderResultForAnotherSession() throws Exception {
        Fixture f = new Fixture();
        Connection connection = noSqlConnection();
        var retained = retained(f);
        TurnRef other = TurnRef.of(SessionRef.of(f.turn.sessionRef().scope(), "another-session"), f.turn.turnId());
        var scan = new PostgresReadDisclosures.SourceSession(connection, other, () -> retained);
        assertThatThrownBy(() -> scan.retained(connection, other, originalHead(f)))
                .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void oneAuthorizedReadSharesTheClosureAcrossExactTurnChildrenButNotTheNextApiRead() throws Exception {
        Fixture f = new Fixture();
        Connection connection = noSqlConnection();
        var retained = retained(f);
        AtomicInteger reads = new AtomicInteger();
        PostgresReadDisclosures.OriginalSession loader = () -> { reads.incrementAndGet(); return retained; };
        var read = new PostgresReadDisclosures.SessionClosure(connection, f.turn.sessionRef(), loader);
        var first = new PostgresReadDisclosures.SourceSession(connection, f.turn, read);
        TurnRef secondTurn = TurnRef.of(f.turn.sessionRef(), "second-turn");
        var second = new PostgresReadDisclosures.SourceSession(connection, secondTurn, read);
        assertThat(first.retained(connection, f.turn, originalHead(f))).isSameAs(retained);
        assertThat(second.retained(connection, secondTurn, originalHead(f))).isSameAs(retained);
        assertThat(reads).hasValue(1);
        assertThatThrownBy(() -> first.retained(connection, secondTurn, originalHead(f)))
                .isInstanceOf(SessionAuthorityException.class);
        var nextRead = new PostgresReadDisclosures.SessionClosure(connection, f.turn.sessionRef(), loader);
        new PostgresReadDisclosures.SourceSession(connection, secondTurn, nextRead)
                .retained(connection, secondTurn, originalHead(f));
        assertThat(reads).hasValue(2);
    }

    @Test
    void authorizedReadRejectsChildrenForAnotherConnectionSessionOrScope() throws Exception {
        Fixture f = new Fixture();
        Connection connection = noSqlConnection();
        AtomicInteger reads = new AtomicInteger();
        var retained = retained(f);
        var read = new PostgresReadDisclosures.SessionClosure(connection, f.turn.sessionRef(),
                () -> { reads.incrementAndGet(); return retained; });
        assertThatThrownBy(() -> new PostgresReadDisclosures.SourceSession(noSqlConnection(), f.turn, read))
                .isInstanceOf(SessionAuthorityException.class);
        assertThatThrownBy(() -> new PostgresReadDisclosures.SourceSession(connection,
                TurnRef.of(SessionRef.of(f.turn.sessionRef().scope(), "other-session"), f.turn.turnId()), read))
                .isInstanceOf(SessionAuthorityException.class);
        assertThatThrownBy(() -> new PostgresReadDisclosures.SourceSession(connection,
                TurnRef.of(SessionRef.of("other-scope", f.turn.sessionRef().sessionId()), f.turn.turnId()), read))
                .isInstanceOf(SessionAuthorityException.class);
        assertThat(reads).hasValue(0);
    }

    private static PostgresSessionBindings.Retained retained(Fixture f) {
        return new PostgresSessionBindings.Retained(f.session, f.registration, "a".repeat(64),
                new ExecutionRequirement(f.release.digest(), f.registration.digest(), "sha256:" + "a".repeat(64),
                        f.release.executionArtifacts().classpath().get(0).content().digest(),
                        f.release.runtimeContract().processDefinition().content().digest(), 4));
    }

    private static Map<String, Object> originalHead(Fixture f) {
        Map<String, Object> fields = new HashMap<>();
        for (String field : PostgresReadDisclosures.SourceSession.IDENTITY_FIELDS) fields.put(field, "original-" + field);
        fields.put("scope_id", "domain");
        fields.put("session_id", f.turn.sessionRef().sessionId());
        fields.put("command_scope_ref", f.turn.sessionRef().scope());
        fields.put("definition_digest", "a".repeat(64));
        fields.put("release_ref", f.release.digest().substring(7));
        fields.put("profile_ref", f.profile.digest().substring(7));
        fields.put("session_binding_ref", f.session.digest().substring(7));
        fields.put("execution_registration_ref", f.registration.digest().substring(7));
        fields.put("execution_requirement_ref", retained(f).requirement().digest().substring(7));
        fields.put("created_at", Timestamp.from(CREATED));
        fields.put("creation_policy_ref", null);
        return fields;
    }

    private static Connection noSqlConnection() {
        return proxy(Connection.class, (p, method, args) -> { throw new AssertionError("Unexpected SQL " + method); });
    }

    private static Connection roots(List<String> returnedDigests, String expectedNamespace,
            List<String> expectedDigests) {
        Map<Integer, Object> bound = new HashMap<>();
        List<Object[]> createdArrays = new ArrayList<>();
        Array digestArray = proxy(Array.class, (ignored, method, values) -> {
            throw new AssertionError("Unexpected SQL Array operation " + method);
        });
        AtomicInteger row = new AtomicInteger(-1);
        ResultSet results = proxy(ResultSet.class, (p, method, args) -> switch (method.getName()) {
            case "next" -> row.incrementAndGet() < returnedDigests.size();
            case "getString" -> returnedDigests.get(row.get());
            case "close" -> null;
            default -> throw new AssertionError("Unexpected ResultSet operation " + method);
        });
        PreparedStatement query = proxy(PreparedStatement.class, (p, method, args) -> switch (method.getName()) {
            case "executeQuery" -> {
                assertThat(bound.keySet()).containsExactlyInAnyOrder(1, 2, 3);
                assertThat(bound.get(1)).isEqualTo(expectedNamespace);
                assertThat(bound.get(2)).isEqualTo("cfa.read-disclosure/1");
                assertThat(bound.get(3)).isSameAs(digestArray);
                assertThat(createdArrays).hasSize(1);
                assertThat(createdArrays.get(0)).containsExactly(expectedDigests.toArray());
                yield results;
            }
            case "setObject" -> {
                assertThat(bound.containsKey((Integer) args[0])).isFalse();
                bound.put((Integer) args[0], args[1]);
                yield null;
            }
            case "close" -> null;
            default -> throw new AssertionError("Unexpected query operation " + method);
        });
        return proxy(Connection.class, (p, method, args) -> switch (method.getName()) {
            case "prepareStatement" -> {
                assertThat((String) args[0]).contains("cfa_durable_material_root", "schema_id", "tenant");
                yield query;
            }
            case "createArrayOf" -> {
                assertThat(args[0]).isEqualTo("text");
                createdArrays.add(((Object[]) args[1]).clone());
                yield digestArray;
            }
            default -> throw new AssertionError("Unexpected connection operation " + method);
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        return (Map<String, Object>) value;
    }

    private static String digest(byte[] bytes) {
        return "sha256:" + EvidenceDigests.sha256(bytes);
    }

    private static byte[] bytes(String name) throws IOException {
        try (var input = PostgresReadDisclosuresTest.class.getResourceAsStream("/material-v2/" + name + ".json")) {
            if (input == null) {
                throw new IOException("Missing component fixture " + name);
            }
            return input.readAllBytes();
        }
    }

    private static DurableToolBinding binding(EffectKind kind, String implementation) {
        Tool tool = Tool
            .builder("lookup")
            .description("Component read fixture")
            .effect(kind)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        return DurableToolBinding.manual(new ResolvedTool(PROVIDER, tool), implementation, (invocation, context) -> ToolResult.success(
                "unused"));
    }

    private static DurableStepEvidence step(DurableToolBinding actual, int providerTurn, String digest) {
        return new DurableStepEvidence(1, providerTurn, 1, "c".repeat(64), digest, PROVIDER, "model", Map.of(),
                List.of(),
                List.of(
                        new DurableStepEvidence.VisibleTool("lookup", PROVIDER,
                                DurableBindingIdentities.toolContract(actual.tool().tool()),
                                actual.implementationDigest(),
                                DurableBindingIdentities.recoveryContract(actual.recoveryPlan()))), List.of(),
                io.github.ohyusu.longo.harness.step.StepSourceEvidence.NONE);
    }

    /** Original-material fixture only; it grants no runtime qualification or current permission. */
    private static final class OnlineFixture {
        final Fixture base = new Fixture();
        final ResourceBinding resource = new ResourceBinding(base.resource.resourceSlot(), base.resource.audience(),
                base.resource.tenantId(), base.resource.applicationId(), base.resource.accountId(), base.resource.namespace(),
                base.resource.credentialSlot(), base.resource.credentialRef(), base.resource.resolverContractRef(), base.resource.audience());
        final TargetResource target;
        final byte[] contractBytes;
        final ReleaseManifest release;
        final SessionBinding session;
        final TurnRef turn;
        final ExecutionRegistration registration;

        OnlineFixture(String kind) throws IOException {
            target = new TargetResource(resource.targetAuthorityId(), resource.tenantId(), resource.applicationId(),
                    resource.accountId(), resource.namespace(), kind, "daily-sales");
            contractBytes = PostgresSessionMaterials.canonical(Map.of(
                    "kind", "CURRENT_BOUND_ONLINE_RESOURCE", "resourceId", "orders",
                    "description", "Controlled original fixed resource",
                    "disclosure", "CURRENT_EXACT_TARGET_RESOURCE", "adoption", "CURRENT_RESOURCE_ACCESS",
                    "target", Map.of("kind", kind, "authorityId", target.targetAuthorityId(),
                            "accountId", target.accountId(), "namespace", target.namespace(), "resourceId", target.resourceId(),
                            "credential", Map.of("authorityId", resource.credentialRef().authorityId(),
                                    "logicalId", resource.credentialRef().logicalId()))));
            SchemaContent contract = new SchemaContent(ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA, 1,
                    base.write.businessSemantics().codecId(), new Blob(digest(contractBytes), contractBytes.length, "application/json"));
            release = new ReleaseManifest(base.release.definition(), base.release.executionArtifacts(),
                    base.release.modelBindings(), base.release.toolBindings(), base.release.policies(), base.release.codecs(),
                    base.release.runtimeContract(), Map.of("orders", new ReadResourceContract(base.write.implementation(),
                            contract, "payment")), base.release.credentialSlots());
            session = session(resource);
            turn = TurnRef.of(session.sessionRef(), "turn-online-read");
            registration = new ExecutionRegistration(release.digest(), session.resourceBindings(), session.modelBindings(),
                    session.resolvedDefaults(), release.modelBindings().entrySet().stream().collect(Collectors.toUnmodifiableMap(
                            Map.Entry::getKey, entry -> new ExecutionRegistration.ModelRoute(PROVIDER,
                                    entry.getValue().modelId(), "sha256:" + "c".repeat(64)))),
                    Map.of("lookup", new ExecutionRegistration.ReadRoute("lookup", PROVIDER,
                            "sha256:" + base.actual.implementationDigest(), "orders")));
        }

        SessionBinding session(ResourceBinding resource) {
            return new SessionBinding(base.original.sessionRef(), release.digest(), Map.of("orders", resource),
                    base.original.modelBindings(), base.profile.digest(), base.original.resolvedDefaults(), CREATED);
        }

        ReadDisclosureBinding grant() { return grant(resource, target); }

        ReadDisclosureBinding grant(ResourceBinding resource, TargetResource target) {
            return new ReadDisclosureBinding(ReadDisclosureBinding.Kind.TARGET_RESOURCE, turn, release, "lookup", "orders",
                    digest(contractBytes), "payment", Optional.of(session(resource)), Optional.of("orders"), Optional.of(target));
        }

        ReadDisclosureSource source(String input) {
            return new ReadDisclosureSource(turn, CommandRef.of(session.sessionRef().scope(), "submit-online-read"),
                    RUN, "a".repeat(64), release.digest(), base.profile, CREATED, CREATED.plusSeconds(2),
                    CREATED.plusSeconds(3), 1, 0, "sha256:" + "f".repeat(64), "materialize-1",
                    "sha256:" + "e".repeat(64), base.step, base.actual,
                    new ToolCall(base.call.id(), "lookup", input), Optional.of(session), Optional.of(registration));
        }
    }

    private static final class Fixture {
        final EffectiveProfile profile = ProfileReaderV1.readEffective(bytes("profile"), 1_048_576);
        final ReleaseManifest base = ReleaseManifest.read(bytes("release"));
        final SessionBinding original = SessionBinding.read(bytes("binding"));
        final PgWriteToolBinding write = (PgWriteToolBinding) base.toolBindings().get("refund");
        final ReadToolBinding read = new ReadToolBinding(write.contract(), write.implementation(),
                write.prepareImplementation(), write.inputSchema(), write.outputSchema(), "orders", "payment",
                write.businessSemantics(), new ReadRecovery(1));
        final ReleaseManifest release = new ReleaseManifest(base.definition(), base.executionArtifacts(),
                base.modelBindings(), Map.of("lookup", read), base.policies(), base.codecs(), base.runtimeContract(),
                Map.of("orders", new ReadResourceContract(write.implementation(), write.businessSemantics(), "payment")),
                base.credentialSlots());
        final ResourceBinding oldResource = original.resourceBindings().get("orders");
        final ResourceBinding resource = new ResourceBinding("orders", oldResource.targetAuthorityId(),
                oldResource.tenantId(), oldResource.applicationId(), oldResource.accountId(), oldResource.namespace(),
                "payment", oldResource.credentialRef(),
                release.credentialSlots().get("payment").resolverContract().content().digest(),
                release.credentialSlots().get("payment").audience());
        final SessionBinding session = session(resource);
        final TurnRef turn = TurnRef.of(session.sessionRef(), "turn-read");
        final DurableToolBinding actual = binding(EffectKind.READ_ONLY, "b".repeat(64));
        final DurableStepEvidence step = step(actual, 1, "d".repeat(64));
        final ToolCall call = new ToolCall(ToolCallId.of("read-call"), "lookup", "{\"orderId\":\"O17\"}");
        // Structural source fixture only; no qualified Host or native execution is claimed here.
        final ExecutionRegistration registration = new ExecutionRegistration(release.digest(),
                session.resourceBindings(), session.modelBindings(), session.resolvedDefaults(),
                release
                    .modelBindings()
                    .entrySet()
                    .stream()
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> new ExecutionRegistration.ModelRoute(PROVIDER,
                            entry.getValue().modelId(), "sha256:" + "c".repeat(64)))),
                Map.of("lookup",
                        new ExecutionRegistration.ReadRoute("lookup", PROVIDER,
                                "sha256:" + actual.implementationDigest(), "orders")));

        Fixture() throws IOException {
        }

        SessionBinding session(ResourceBinding binding) {
            return new SessionBinding(original.sessionRef(), release.digest(), Map.of("orders", binding),
                    original.modelBindings(), profile.digest(), original.resolvedDefaults(), CREATED);
        }

        ReadDisclosureSource source() {
            return source(turn, RUN, step, actual, call);
        }

        ReadDisclosureSource source(TurnRef at, String run, DurableStepEvidence exactStep, DurableToolBinding exactTool,
                ToolCall exactCall) {
            return new ReadDisclosureSource(at, CommandRef.of(session.sessionRef().scope(), "submit-read"), run,
                    "a".repeat(64), release.digest(), profile, CREATED, CREATED.plusSeconds(2), CREATED.plusSeconds(3),
                    1, 0, "sha256:" + "f".repeat(64), "materialize-1", "sha256:" + "e".repeat(64), exactStep, exactTool,
                    exactCall, Optional.of(session), Optional.of(registration));
        }

        String operation() {
            return PostgresReadDisclosures.readOperationId(RUN, step, call);
        }

        String contractRef() {
            return write.businessSemantics().content().digest();
        }

        ReadDisclosureBinding owner(TurnRef at) {
            return new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER, at, release, "lookup", "orders",
                    contractRef(), "payment", Optional.empty(), Optional.empty(), Optional.empty());
        }

        ReadDisclosureBinding target(SessionBinding at, ResourceBinding resource, String order) {
            TargetResource target = TargetResource.order(resource.targetAuthorityId(), resource.tenantId(),
                    resource.applicationId(), resource.accountId(), resource.namespace(), order);
            return new ReadDisclosureBinding(ReadDisclosureBinding.Kind.TARGET_RESOURCE, turn, release, "lookup",
                    "orders", contractRef(), "payment", Optional.of(at), Optional.of("orders"), Optional.of(target));
        }
    }
}
