package org.example;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.cli.AgentApplication;
import io.github.ohyusu.longo.client.ManagementClient;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.extension.HarnessExtensionAssembly;
import io.github.ohyusu.longo.governance.manifest.ApplicationManifest;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.http.SessionHttpServer;
import io.github.ohyusu.longo.opentelemetry.OpenTelemetryAgentObserver;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import io.github.ohyusu.longo.session.postgres.PostgresSessionStore;
import io.github.ohyusu.longo.skill.AgentSkill;
import io.github.ohyusu.longo.skill.SkillReview;
import io.github.ohyusu.longo.skill.SkillReviewCodec;
import io.github.ohyusu.longo.skill.SkillSnapshot;
import io.github.ohyusu.longo.skill.SkillSnapshotCodec;
import io.github.ohyusu.longo.springai.SpringAiModel;
import io.github.ohyusu.longo.testkit.ScriptedModel;

import java.net.URI;
import java.time.Duration;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class ReleaseConsumer {

    private static final Class<?>[] PUBLIC_ENTRY_POINTS = {
            Agent.class,
            AgentRunners.class,
            AgentHarness.class,
            SessionHttpServer.class,
            HarnessExtensionAssembly.class,
            ApplicationManifest.class,
            AgentSkill.class,
            SpringAiModel.class,
            FileSessionStore.class,
            PostgresSessionStore.class,
            OpenTelemetryAgentObserver.class,
            AgentApplication.class,
            ScriptedModel.class
    };

    private ReleaseConsumer() {
    }

    static int publicEntryPointCount() {
        return PUBLIC_ENTRY_POINTS.length;
    }

    // The all-modules lane compiles these contracts without invoking them.
    static ManagementClient managementClient(URI authority, Supplier<String> credentials) {
        IntentActor actor = new IntentActor("release-consumer", "operator", ActorKind.HUMAN);
        ManagementClient.Options options = new ManagementClient.Options(
                authority, credentials, "release-consumer-domain", actor, Duration.ofSeconds(10), 262_144);
        return ManagementClient.open(options);
    }

    static LocalSessionAccess localAccess(
            HarnessAgent agent, IntentActor actor, String ownerBindingRef,
            Predicate<LocalSessionAccess.Permission> currentAuthority) {
        return agent.sessionAccess(actor, ownerBindingRef, currentAuthority);
    }

    static IntentActor contextPolicyActor(
            SessionRef session, IntentActor actor, ContextPreparationRequest request) {
        ContextOptions.PolicyContext context = new ContextOptions.PolicyContext(session, actor, request);
        return context.actor();
    }

    static byte[] snapshotBytes(SkillSnapshot snapshot) {
        CanonicalMaterial manifest = snapshot.manifest();
        return manifest.bytes();
    }

    static CanonicalMaterial encodedSnapshot(SkillSnapshot snapshot) {
        return SkillSnapshotCodec.encode(snapshot);
    }

    static String reviewDigest(SkillReview review) {
        CanonicalMaterial material = SkillReviewCodec.review(review);
        return material.digest();
    }

    static CanonicalMaterial policyMaterial(SkillReview.Policy policy) {
        return SkillReviewCodec.policy(policy);
    }
}
