package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import java.util.Objects;

/** Reads the validated immutable capability declaration; concrete runtime qualification remains separate. @hidden */
public final class ManagedProfileCapabilities {
    private ManagedProfileCapabilities() {}

    public static boolean pause(EffectiveProfile profile) {
        return supports(profile, Capability.TURN_PAUSE);
    }

    public static boolean configuration(EffectiveProfile profile) {
        return supports(profile, Capability.SESSION_UPDATES);
    }

    public static boolean reviewedExecution(EffectiveProfile profile) {
        return supports(profile, Capability.REVIEWED_SKILLS);
    }

    public static boolean publication(EffectiveProfile profile) {
        return supports(profile, Capability.TURN_PUBLICATION);
    }

    public static boolean context(EffectiveProfile profile) {
        return supports(profile, Capability.CONTEXT);
    }

    public static boolean summaries(EffectiveProfile profile) {
        return context(profile) && profile.value().contextCapabilities().orElseThrow().policies().stream()
                .anyMatch(p -> p.kind() == ContextPreparationRequest.Kind.SUMMARY);
    }

    public static boolean memory(EffectiveProfile profile) {
        return supports(profile, Capability.MEMORY);
    }

    public static boolean child(EffectiveProfile profile) {
        return supports(profile, Capability.CHILD_SESSIONS);
    }

    /** A declaration does not qualify or admit the concrete Workspace bindings configured by the Host. */
    public static boolean workspaceOperations(EffectiveProfile profile) {
        return supports(profile, Capability.WORKSPACE_OPERATIONS);
    }

    /** Declared receipt semantics require a separately registered and qualified business adapter. */
    public static boolean businessOperations(EffectiveProfile profile) {
        return supports(profile, Capability.BUSINESS_OPERATIONS);
    }

    private static boolean supports(EffectiveProfile profile, Capability capability) {
        var value = Objects.requireNonNull(profile, "profile").value();
        return value.execution() instanceof EffectiveProfile.PgExecution && value.supports(capability);
    }
}
