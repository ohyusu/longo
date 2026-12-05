package io.github.ohyusu.longo.service.application;

import static io.github.ohyusu.longo.service.application.ApplicationConfiguration.*;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CreateSessionRequest;
import io.github.ohyusu.longo.api.session.UpdateSessionRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.postgres.PostgresChildTargetRegistration;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.service.ManagedChildTargetState;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Deployment declarations only; original authority and current grants decide actual work. */
final class ApplicationChildTargets {
    record Target(String id, String releaseRef, IntentActor actor, RunLimits limits) {}

    private final long maxSessions;
    private final long maxGoals;
    private final Path statePath;
    private final ManagedChildTargetState.Mode stateMode;
    private final List<Target> targets;

    private ApplicationChildTargets(long maxSessions, long maxGoals, Path statePath,
            ManagedChildTargetState.Mode stateMode, List<Target> targets) {
        this.maxSessions = maxSessions;
        this.maxGoals = maxGoals;
        this.statePath = statePath;
        this.stateMode = stateMode;
        this.targets = List.copyOf(targets);
    }

    static ApplicationChildTargets read(ApplicationConfiguration config) {
        var fields = object(config.fields.get("children"),
                Set.of("maxChildSessions", "maxChildGoals", "state", "targets"), Set.of());
        long sessions = unsigned(fields, "maxChildSessions", 1, 64);
        long goals = unsigned(fields, "maxChildGoals", 1, 1024);
        var state = object(fields.get("state"), Set.of("path", "mode"), Set.of());
        var mode = ManagedChildTargetState.Mode.valueOf(text(state, "mode"));
        var targets = new ArrayList<Target>();
        var ids = new HashSet<String>();
        for (RawJsonValue item : array(fields.get("targets"), 1, 64)) {
            var target = object(item, Set.of("targetId", "releaseRef", "actor", "runLimits"), Set.of());
            String id = opaque(target, "targetId");
            if (!ids.add(id)) throw invalid();
            String release = WireScalars.digest(text(target, "releaseRef"), "releaseRef");
            var limits = object(target.get("runLimits"), Set.of("maxProviderTurns", "maxToolCalls",
                    "maxOutputCharacters", "maxInputMessages"), Set.of());
            var update = new UpdateSessionRequest(0,
                    OptionalLong.of(unsigned(limits, "maxProviderTurns", 1, 4096)),
                    OptionalLong.of(unsigned(limits, "maxToolCalls", 0, 65536)),
                    OptionalLong.of(unsigned(limits, "maxOutputCharacters", 1, 67108864)),
                    OptionalLong.of(unsigned(limits, "maxInputMessages", 1, 65536)), Set.of());
            targets.add(new Target(id, release, actor(target.get("actor")),
                    update.apply(RunLimits.defaults(), RunLimits.defaults())));
        }
        return new ApplicationChildTargets(sessions, goals, config.path(text(state, "path")), mode, targets);
    }

    ManagedChildTargetState openState() throws IOException {
        return ManagedChildTargetState.open(statePath, stateMode, targets.stream().map(Target::id).toList());
    }

    EffectiveProfile targetProfile(String execution) throws Exception {
        // Each new link configures its target once in the original CREATE/UPDATE/SUBMIT transaction.
        // Follow-up goals retain that exact configuration; they never consume another update.
        var configured = EffectiveProfile.withSessionUpdates(ApplicationPreviewProfile.create(execution), 1);
        return EffectiveProfile.withTurnPublication(configured);
    }

    EffectiveProfile parentProfile(EffectiveProfile parentBase) {
        return EffectiveProfile.withManagedChildSessions(parentBase, maxSessions, maxGoals);
    }

    List<PostgresChildTargetRegistration> registrations(EffectiveProfile profile, ApplicationAuth auth,
            ManagedChildTargetState state) {
        return targets.stream().map(target -> new PostgresChildTargetRegistration(target.id(), profile,
                auth.childOwner(target.actor()), state.parentScope(target.id()),
                CreateSessionRequest.of(Optional.of(target.releaseRef()), Optional.empty(), Optional.empty()),
                target.limits())).toList();
    }

    void requireConfigured(Set<String> releases, String defaultRelease) {
        if (!releases.contains(defaultRelease) || targets.stream().anyMatch(target ->
                target.releaseRef().equals(defaultRelease) || !releases.contains(target.releaseRef()))) throw invalid();
    }

    void requireRelease(PreparedRelease release, String defaultRelease) {
        var manifest = release.manifest();
        if (manifest.digest().equals(defaultRelease)) {
            if (!ApplicationPublication.CHILD_DEFINITION.equals(manifest.definition().schemaId())
                    || !manifest.runtimeContract().processDefinition().content().digest().equals(
                            "sha256:" + DurableAgentService.bundledManagedProcessDefinitionDigest())) throw invalid();
        }
        if (targets.stream().anyMatch(target -> target.releaseRef().equals(manifest.digest()))) {
            if (!ApplicationPublication.DEFINITION.equals(manifest.definition().schemaId())
                    || !manifest.runtimeContract().processDefinition().content().digest().equals(
                            "sha256:" + DurableAgentService.bundledProcessDefinitionDigest())) throw invalid();
        }
    }

    private static long unsigned(Map<String, RawJsonValue> fields, String field, long minimum, long maximum) {
        String value = text(fields, field);
        if (!value.matches("0|[1-9][0-9]{0,8}")) throw invalid();
        long parsed = Long.parseLong(value);
        if (parsed < minimum || parsed > maximum) throw invalid();
        return parsed;
    }
}
