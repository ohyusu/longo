package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalChildProfileTest {
    @Test void explicitChildFactoryRetainsUpdatePauseAndIndependentLifetimeBudgets() {
        var profile = LocalProfiles.create("owner", 10, 2, 1024, 3, 4, 2, 7);
        assertEquals(java.util.List.of(EffectiveProfile.Capability.CHILD_SESSIONS,
                EffectiveProfile.Capability.SESSION_UPDATES, EffectiveProfile.Capability.TURN_PAUSE),
                profile.value().capabilities());
        var limits = profile.value().limits().session();
        assertEquals(2, limits.maxChildSessions()); assertEquals(7, limits.maxChildGoals());
        assertEquals(3, limits.maxSessionUpdates()); assertEquals(4, limits.maxSessionPauseCauses());
        assertEquals(32 + 3 + 8 + 14, limits.maxAcceptedCommands());
        assertTrue(profile.value().execution().actions().contains(EffectiveProfile.Action.SETTLE_CHILD_WORK));
    }
    @Test void disabledChildFactoryPreservesTheOriginalDeclarationByteForByte() {
        for (int[] controls : new int[][] {{0, 0}, {3, 0}, {0, 4}, {3, 4}}) {
            var profile = LocalProfiles.create("owner", 10, 2, 1024, controls[0], controls[1]);
            var unchanged = LocalProfiles.create("owner", 10, 2, 1024, controls[0], controls[1], 0, 0);
            assertArrayEquals(ProfileCodec.encode(profile.value()).bytes(), ProfileCodec.encode(unchanged.value()).bytes());
            assertEquals(profile.digest(), unchanged.digest());
        }
    }
    @Test void partialChildLimitsCannotAdvertiseAnIncompleteCapability() {
        for (int[] limits : new int[][] {{0,1},{1,0},{-1,1},{65,1},{1,1025}})
            assertThrows(IllegalArgumentException.class, () -> LocalProfiles.create("owner",10,2,1024,3,4,limits[0],limits[1]));
    }
    @Test void childCapabilityRequiresOnlyItsOwnExplicitBounds() {
        var childOnly = LocalProfiles.create("owner",10,2,1024,0,0,1,1);
        assertEquals(java.util.List.of(EffectiveProfile.Capability.CHILD_SESSIONS),
                childOnly.value().capabilities());
        assertEquals(34, childOnly.value().limits().session().maxAcceptedCommands());
        assertEquals(0, childOnly.value().limits().session().maxSessionUpdates());
        assertEquals(0, childOnly.value().limits().session().maxSessionPauseCauses());
        var updatesAndChild = LocalProfiles.create("owner",10,2,1024,3,0,1,1);
        assertEquals(java.util.List.of(EffectiveProfile.Capability.CHILD_SESSIONS,
                EffectiveProfile.Capability.SESSION_UPDATES), updatesAndChild.value().capabilities());
        assertEquals(37, updatesAndChild.value().limits().session().maxAcceptedCommands());
    }
}
