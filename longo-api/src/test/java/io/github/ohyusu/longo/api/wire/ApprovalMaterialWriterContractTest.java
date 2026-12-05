package io.github.ohyusu.longo.api.wire;

import java.io.IOException;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.session.ArtifactDescriptor;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedCallView;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.io.InputStream;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ApprovalMaterialWriterContractTest {
    private static final String D = "sha256:" + "1".repeat(64);
    private static final Instant CALL = Instant.parse("2026-10-23T12:00:00.000000Z");
    private static final Instant APPROVAL = Instant.parse("2026-10-23T11:00:00.000000Z");
    private static final Properties GOLDEN = golden();

    @Test
    void artifactWriterMatchesIndependentExactBytesAndKeepsArtifactIdentitySeparate() {
        ArtifactDescriptor descriptor = artifact(1200, Optional.empty(), Optional.empty());
        check("artifact-descriptor-exact-byte-identity", PublicContentCodec.artifactDescriptor(descriptor));
        check("artifact-zero", PublicContentCodec.artifactDescriptor(artifact(0, Optional.empty(), Optional.empty())));
        check("artifact-max-full",
                PublicContentCodec.artifactDescriptor(
                        artifact(Long.MAX_VALUE, Optional.of(" exact report "),
                                Optional.of(Instant.parse("9999-12-31T23:59:59.999999Z")))));
        assertEquals("report-1", descriptor.artifactId());
        assertEquals("application/pdf", descriptor.mediaType());
        assertEquals(1200, descriptor.byteLength());
        assertEquals(D, descriptor.contentDigest());
        assertEquals("https://example.test/resources/report-1", descriptor.locator().uri().toString());
        CanonicalMaterial material = PublicContentCodec.artifactDescriptor(descriptor);
        assertNotEquals(descriptor.byteLength(), material.byteLength());
        assertNotEquals(descriptor.contentDigest(), material.digest());
    }

    @Test
    void preparedWriterMatchesCompleteIndependentShapeIncludingDifferentNamespaces() {
        PreparedCallView view = prepared(1, 1000, 2, CALL, APPROVAL, "example.RefundTool");
        check("prepared-view-final-public-parameters", PublicContentCodec.preparedCallView(view));
        assertEquals(interaction(), view.interactionRef());
        assertEquals(1, view.interactionRevision());
        assertEquals(D, view.preparedCallRef());
        assertEquals(D, view.implementation().releaseRef());
        assertEquals("refund", view.implementation().toolBindingId());
        assertEquals(D, view.implementation().implementationArtifactRef());
        assertEquals("example.RefundTool", view.implementation().implementationEntrypoint());
        assertEquals("refund-v1", view.implementation().implementationAbi());
        assertEquals(D, view.implementation().sqlTemplateRef());
        assertEquals("target", view.resource().targetAuthorityId());
        assertEquals("tenant", view.resource().tenantId());
        assertEquals("app", view.resource().applicationId());
        assertEquals("merchant", view.resource().accountId());
        assertEquals("orders", view.resource().namespace());
        assertEquals("order-1", view.resource().resourceId());
        assertEquals("order-1", view.finalParameters().orderId());
        assertEquals(1000, view.finalParameters().amountMinor());
        assertEquals(2, view.finalParameters().expectedOrderVersion());
        assertEquals("refund", view.operation().identity().namespace());
        assertEquals("refund-1", view.operation().identity().businessKey());
        assertEquals(D, view.operation().intentRef());
        assertEquals(CALL, view.callExpiresAt());
        assertEquals(APPROVAL, view.approvalDeadline());
    }

    @Test
    void differentPreparedReleaseImplementationSqlAndIntentDigestsCannotBeInterchanged() {
        var implementation = PreparedCallView.Implementation.of("sha256:" + "2".repeat(64), "refund",
                "sha256:" + "3".repeat(64), "example.RefundTool", "refund-v1", "sha256:" + "4".repeat(64));
        var operation = PreparedCallView.Operation.of(operation().identity(), "sha256:" + "5".repeat(64));
        var view = view(1, implementation, target("target", "tenant", "app", "order-1"),
                PreparedCallView.RefundParameters.of("order-1", 1000, 2), operation, CALL, APPROVAL);
        check("prepared-distinct-bindings", PublicContentCodec.preparedCallView(view));
        assertEquals("sha256:" + "1".repeat(64), view.preparedCallRef());
        assertEquals("sha256:" + "2".repeat(64), view.implementation().releaseRef());
        assertEquals("sha256:" + "3".repeat(64), view.implementation().implementationArtifactRef());
        assertEquals("sha256:" + "4".repeat(64), view.implementation().sqlTemplateRef());
        assertEquals("sha256:" + "5".repeat(64), view.operation().intentRef());
    }

    @Test
    void countsTimesAndEntrypointScalarEdgesUseTheFrozenGoldenBytes() {
        check("prepared-max",
                PublicContentCodec.preparedCallView(
                        prepared(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE, CALL, APPROVAL, "example.RefundTool")));
        Instant minimum = Instant.parse("0001-01-01T00:00:00.000000Z");
        check("prepared-min-equal-deadline",
                PublicContentCodec.preparedCallView(prepared(1, 1, 0, minimum, minimum, "example.RefundTool")));
        Instant maximum = Instant.parse("9999-12-31T23:59:59.999999Z");
        check("prepared-max-year",
                PublicContentCodec.preparedCallView(prepared(1, 1000, 2, maximum, maximum, "example.RefundTool")));
        check("prepared-entrypoint-512-scalars",
                PublicContentCodec.preparedCallView(
                        prepared(1, 1000, 2, CALL, APPROVAL, Character.toString(0x1F600).repeat(512))));
        check("prepared-entrypoint-space",
                PublicContentCodec.preparedCallView(prepared(1, 1000, 2, CALL, APPROVAL, " ")));
    }

    @Test
    void typedCountChecksRejectNegativeAndNonPositiveWithoutNarrowingValidLongRange() {
        assertThrows(IllegalArgumentException.class, () -> artifact(-1, Optional.empty(), Optional.empty()));
        for (long bad : List.of(0L, -1L, Long.MIN_VALUE)) {
            assertThrows(IllegalArgumentException.class, () -> prepared(bad, 1, 0, CALL, APPROVAL, "entry"));
            assertThrows(IllegalArgumentException.class, () -> PreparedCallView.RefundParameters.of("order-1", bad, 0));
        }
        assertThrows(IllegalArgumentException.class, () -> PreparedCallView.RefundParameters.of("order-1", 1, -1));
    }

    @Test
    void targetBusinessIdentityJoinsAreExactButNamespacesMayDiffer() {
        var parameters = PreparedCallView.RefundParameters.of("order-1", 1, 0);
        var target = target("target", "tenant", "app", "order-1");
        for (PreparedCallView.BusinessKey identity :
                List.of(PreparedCallView.BusinessKey.of("other", "tenant", "app", "refund", "refund-1"),
                        PreparedCallView.BusinessKey.of("target", "other", "app", "refund", "refund-1"),
                        PreparedCallView.BusinessKey.of("target", "tenant", "other", "refund", "refund-1"))) {
            assertThrows(IllegalArgumentException.class, () -> view(1, implementation("entry"), target, parameters,
                    PreparedCallView.Operation.of(identity, D), CALL, APPROVAL));
        }
        assertThrows(IllegalArgumentException.class, () -> view(1, implementation("entry"), target,
                PreparedCallView.RefundParameters.of("other-order", 1, 0), operation(), CALL, APPROVAL));
        assertDoesNotThrow(() -> view(1, implementation("entry"), target, parameters, operation(), CALL, APPROVAL));
    }

    @Test
    void microsecondYearsAndDeadlineOrderingAreValidatedBeforeEncoding() {
        for (Instant bad :
                List.of(Instant.parse("0000-01-01T00:00:00Z"), Instant.parse("+10000-01-01T00:00:00Z"),
                        CALL.plusNanos(1))) {
            assertThrows(IllegalArgumentException.class, () -> prepared(1, 1, 0, bad, APPROVAL, "entry"));
            assertThrows(IllegalArgumentException.class, () -> prepared(1, 1, 0, CALL, bad, "entry"));
            assertThrows(IllegalArgumentException.class, () -> artifact(1, Optional.empty(), Optional.of(bad)));
        }
        assertThrows(IllegalArgumentException.class, () -> prepared(1, 1, 0, CALL, CALL.plusNanos(1000), "entry"));
    }

    @Test
    void typedScalarAndArtifactMediaChecksDoNotTrimOrInventIdentity() {
        for (String bad : List.of("", " x ", "x/y", "x".repeat(257))) {
            assertThrows(IllegalArgumentException.class, () -> ArtifactDescriptor.of(bad, "application/pdf", 1, D,
                    locator(Optional.empty(), Optional.empty())));
        }
        assertThrows(IllegalArgumentException.class, () -> ArtifactDescriptor.of("report-1", "text/plain", 1, D,
                locator(Optional.empty(), Optional.empty())));
        assertThrows(IllegalArgumentException.class, () -> ArtifactDescriptor.of("report-1", "application/pdf", 1,
                "sha256:" + "A".repeat(64), locator(Optional.empty(), Optional.empty())));
        for (String bad : List.of("", Character.toString(0x1F600).repeat(513), Character.toString(0xD800))) {
            assertThrows(IllegalArgumentException.class, () -> implementation(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> PreparedCallView.Implementation.of("bad", "refund", D,
                "entry", "abi", D));
        assertThrows(IllegalArgumentException.class, () -> PreparedCallView.Operation.of(operation().identity(), "bad"));
    }

    @Test
    void defaultRenderingNeverDisclosesCallerControlledApprovalOrLocatorData() {
        var view = prepared(1, 1000, 2, CALL, APPROVAL, "secret-entrypoint");
        var descriptor = artifact(1200, Optional.of("secret-file-name"), Optional.empty());
        for (Object value :
                List.of(view, view.implementation(), view.resource(), view.finalParameters(), view.operation(),
                        view.operation().identity(), descriptor)) {
            String display = value.toString();
            for (String secret :
                    List.of("secret-entrypoint", "secret-file-name", "report-1", "order-1", "refund-1", "merchant",
                            "tenant", "example.test", D)) {
                assertFalse(display.contains(secret), value.getClass().getSimpleName() + " discloses " + secret);
            }
        }
    }

    private static PreparedCallView prepared(long revision, long amount, long orderVersion, Instant call,
            Instant deadline, String entrypoint) {
        return view(revision, implementation(entrypoint), target("target", "tenant", "app", "order-1"),
                PreparedCallView.RefundParameters.of("order-1", amount, orderVersion), operation(), call, deadline);
    }

    private static PreparedCallView view(long revision, PreparedCallView.Implementation implementation,
            PreparedCallView.TargetResource target, PreparedCallView.RefundParameters parameters,
            PreparedCallView.Operation operation, Instant call, Instant deadline) {
        return PreparedCallView.pgRefundExact(interaction(), revision, D, implementation, target, parameters, operation,
                call, deadline);
    }

    private static InteractionRef interaction() {
        return InteractionRef.of(TurnRef.of(SessionRef.of("session-scope", "session-1"), "turn-1"), "approval-1");
    }

    private static PreparedCallView.Implementation implementation(String entrypoint) {
        return PreparedCallView.Implementation.of(D, "refund", D, entrypoint, "refund-v1", D);
    }

    private static PreparedCallView.TargetResource target(String authority, String tenant, String application,
            String order) {
        return PreparedCallView.TargetResource.of(authority, tenant, application, "merchant", "orders", order);
    }

    private static PreparedCallView.Operation operation() {
        return PreparedCallView.Operation.of(PreparedCallView.BusinessKey.of("target", "tenant", "app", "refund",
                        "refund-1"), D);
    }

    private static ArtifactDescriptor artifact(long length, Optional<String> name, Optional<Instant> expiry) {
        return ArtifactDescriptor.of("report-1", "application/pdf", length, D, locator(name, expiry));
    }

    private static ResourceDescriptor.Reference locator(Optional<String> name, Optional<Instant> expiry) {
        return new ResourceDescriptor.Reference(URI.create("https://example.test/resources/report-1"), "application/pdf",
                expiry, name);
    }

    private static void check(String id, CanonicalMaterial actual) {
        try (InputStream input =
                ApprovalMaterialWriterContractTest.class.getResourceAsStream("/approval-material/" + id + ".json")) {
            assertNotNull(input, id);
            assertArrayEquals(input.readAllBytes(), actual.bytes(), id);
            assertEquals(GOLDEN.getProperty(id + ".digest"), actual.digest(), id);
            assertEquals(Integer.parseInt(GOLDEN.getProperty(id + ".length")), actual.byteLength(), id);
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Properties golden() {
        try (InputStream input =
                ApprovalMaterialWriterContractTest.class.getResourceAsStream("/approval-material/golden.properties")) {
            assertNotNull(input);
            Properties values = new Properties();
            values.load(input);
            return values;
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }
}
