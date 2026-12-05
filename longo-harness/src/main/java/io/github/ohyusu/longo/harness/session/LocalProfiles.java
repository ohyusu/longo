package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;

final class LocalProfiles {
    private LocalProfiles() {}
    static EffectiveProfile create(String incarnation,int turns,int queued,long inputBytes,int updates,int pauses,int children,int goals,boolean memory,ContextOptions context){var base=create(incarnation,turns,queued,inputBytes,updates,pauses,children,goals,memory);return context==null?base:EffectiveProfile.withContextOperations(base,context.limits());}
    static EffectiveProfile create(String incarnation,int turns,int queued,long inputBytes,int updates,int pauses,int children,int goals,boolean memory){var base=create(incarnation,turns,queued,inputBytes,updates,pauses,children,goals);return memory?EffectiveProfile.withMemory(base):base;}

    static EffectiveProfile create(String incarnation, int turns, int queued, long inputBytes, int updates, int pauses,
            int childSessions, int childGoals) {
        EffectiveProfile original = create(incarnation, turns, queued, inputBytes, updates, pauses);
        return childSessions == 0 && childGoals == 0 ? original
                : EffectiveProfile.withChildSessions(original, childSessions, childGoals);
    }
    static EffectiveProfile create(String incarnation, int turns, int queued, long inputBytes, int updates, int pauses) {
        EffectiveProfile original = create(incarnation, turns, queued, inputBytes, updates);
        return pauses == 0 ? original : EffectiveProfile.withTurnPauseControls(original, pauses);
    }
    static EffectiveProfile create(String incarnation, int turns, int queued, long inputBytes, int updates) {
        EffectiveProfile original = create(incarnation, turns, queued, inputBytes);
        return updates == 0 ? original : EffectiveProfile.withSessionUpdates(original, updates);
    }
    static EffectiveProfile create(String incarnation, int turns, int queued, long inputBytes) {
        var limits = EffectiveProfile.Limits.of(
            EffectiveProfile.SessionLimits.of(turns, queued, 1, inputBytes, 16_777_216, 3L * turns + 2, turns, 0),
            EffectiveProfile.ObservationLimits.of(100, 4_194_304, 300, 300, 32),
            EffectiveProfile.MaterialLimits.of(16_777_216));
        return EffectiveProfile.local(incarnation, limits);
    }
}
