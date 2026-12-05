package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.material.ReadResourceContract;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.session.ReadDisclosureSource;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Component policy cases with the actual V1 publication; no SQL execution or provenance qualification.
 */
class ManagedOwnerReadDisclosureTest {
    private static final Instant TIME = Instant.parse("2026-10-25T00:00:00Z");
    private static final String REF = "sha256:" + "a".repeat(64);
    private static ManagedV1Fixture fixture;
    private static ReleaseManifest release;
    private static EffectiveProfile profile;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void actualPublishedReadContract() throws Exception {
        DataSource unused = (DataSource) Proxy.newProxyInstance(ManagedOwnerReadDisclosureTest.class.getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                                                  proxy,
                                                                                                                                                                  method,
                                                                                                                                                                  arguments
                                                                                                                                                          ) -> {
            throw new AssertionError("Policy component must not access SQL");
        });
        fixture = new ManagedV1Fixture(unused);
        var published = new ManagedV1Publication().publish(fixture);
        release = ReleaseManifest.read(published.manifest(), published.releaseRef());
        Map<String, Object> value;
        try (var input =
                ManagedOwnerReadDisclosureTest.class.getResourceAsStream("/managed-v1/profile-template.value.json")) {
            value = JsonMapper.builder().build().readValue(Objects.requireNonNull(input).readAllBytes(), Map.class);
        }
        String digest = InternalMaterialCodec.encode(value, 1024 * 1024).digest();
        profile = ProfileReaderV1.readEffective(InternalMaterialCodec
                    .encode(Map.of("value", value, "digest", digest), 1024 * 1024)
                    .bytes(), 1024 * 1024);
    }

    @Test
    void noConfigurationDeclaresNoReadSourceOrReadPermission() {
        var source = source("lookup_first", release.digest());
        assertThat(EffectDisclosure.DENY.bindRead(source)).isEmpty();
        var accepted = policy("lookup_first").bindRead(source).orElseThrow();
        assertThat(EffectDisclosure.DENY.permitsRead(owner(new AtomicBoolean(true)), accepted)).isFalse();
    }

    @Test
    void explicitGrantUsesCurrentOwnerReadAndRetainedSourceCannotOutliveRevocation() {
        var policy = policy("lookup_first");
        var accepted = policy.bindRead(source("lookup_first", release.digest())).orElseThrow();
        var current = new AtomicBoolean(true);
        var viewer = owner(current);
        assertThat(policy.permitsRead(viewer, accepted)).isTrue();
        current.set(false);
        assertThat(policy.permitsRead(viewer, accepted)).isFalse();
        assertThatThrownBy(() -> policy.viewRef(viewer))
            .isInstanceOf(SessionAuthorityException.class);
    }

    @Test
    void grantCannotFollowAnotherOriginalReleaseOrAnotherActualTool() {
        var policy = policy("lookup_first");
        assertThat(policy.bindRead(source("lookup_first", "sha256:" + "b".repeat(64)))).isEmpty();
        assertThat(policy.bindRead(source("lookup_second", release.digest()))).isEmpty();
        var second = policy("lookup_second").bindRead(source("lookup_second", release.digest())).orElseThrow();
        assertThat(policy.permitsRead(owner(new AtomicBoolean(true)), second)).isFalse();
    }

    @Test
    void grantResourceAndCredentialMustMatchOriginalPublishedDeclaration() {
        var resource = (ReadResourceContract) release.resourceContracts().get("orders");
        assertThatThrownBy(() -> new EffectDisclosure.OwnerReadGrant(release, "lookup_first", "orders", REF,
                "database-fixture"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EffectDisclosure.OwnerReadGrant(release, "lookup_first", "orders",
                resource.contract().content().digest(), "model-fixture"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EffectDisclosure.OwnerReadGrant(release, "lookup_first", "other",
                resource.contract().content().digest(), "database-fixture"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void permissionViewBindsCompleteGrantSetAndHasDeterministicOrder() {
        var first = grant("lookup_first");
        var second = grant("lookup_second");
        var left = EffectDisclosure.ownerAuthorizedReads(new LinkedHashSet<>(List.of(first, second)));
        var right = EffectDisclosure.ownerAuthorizedReads(new LinkedHashSet<>(List.of(second, first)));
        var viewer = owner(new AtomicBoolean(true));
        assertThat(left.viewRef(viewer)).isEqualTo(right.viewRef(viewer));
        assertThat(left.viewRef(viewer)).isNotEqualTo(policy("lookup_first").viewRef(viewer));
    }

    private static EffectDisclosure.OwnerReadGrant grant(String tool) {
        var resource = (ReadResourceContract) release.resourceContracts().get("orders");
        return new EffectDisclosure.OwnerReadGrant(release, tool, "orders", resource.contract().content().digest(),
                "database-fixture");
    }

    private static EffectDisclosure policy(String tool) {
        return EffectDisclosure.ownerAuthorizedReads(Set.of(grant(tool)));
    }

    private static TrustedOwner owner(AtomicBoolean read) {
        return new TrustedOwner(new CommandIntentInput.IntentActor("test-issuer", "test-reader",
                CommandIntentInput.ActorKind.HUMAN), REF, action -> action == TrustedOwner.Action.READ && read.get());
    }

    private static ReadDisclosureSource source(String name, String originalReleaseRef) {
        var binding =
                fixture.deployment
            .tools()
            .stream()
            .filter(tool -> tool.toolName().equals(name))
            .findFirst()
            .orElseThrow();
        var visible = new DurableStepEvidence.VisibleTool(name, binding.tool().provider(),
                DurableBindingIdentities.toolContract(binding.tool().tool()), binding.implementationDigest(),
                DurableBindingIdentities.recoveryContract(binding.recoveryPlan()));
        var step = new DurableStepEvidence(1, 1, 1, "c".repeat(64), "d".repeat(64), binding.tool().provider(),
                "managed-v1-test-model", Map.of(), List.of(), List.of(visible), List.of(),
                io.github.ohyusu.longo.harness.step.StepSourceEvidence.NONE);
        return new ReadDisclosureSource(TurnRef.of(SessionRef.of("owner-scope", "session"), "turn"),
                CommandRef.of("owner-scope", "submit"), "run", fixture.bindingDigest, originalReleaseRef, profile, TIME,
                TIME, TIME, 0, 0, REF, "materialize", REF, step, binding,
                new ToolCall(ToolCallId.of("original-call"), name, "{}"));
    }
}
