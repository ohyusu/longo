package io.github.ohyusu.longo.durable.session;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ManagedMemoryCapabilitiesTest {
    @Test void memoryOnlyIsIndependentAndDefaultPermissionIsDenied()throws Exception{
        var base=read("profile-contract/effective-pg-session.json");var next=EffectiveProfile.withManagedMemory(base);
        assertTrue(ManagedProfileCapabilities.memory(next));assertFalse(ManagedProfileCapabilities.memory(base));
        assertFalse(ManagedProfileCapabilities.context(next));assertFalse(ManagedProfileCapabilities.publication(next));
        assertFalse(ManagedProfileCapabilities.summaries(next));assertFalse(ManagedProfileCapabilities.reviewedExecution(next));
        assertFalse(ManagedProfileCapabilities.pause(next));assertFalse(ManagedProfileCapabilities.configuration(next));
        assertFalse(MemoryAuthorization.DENY.permits(null,null,MemoryAuthorization.Access.READ));
        assertFalse(MemoryAuthorization.DENY.permits(null,null,MemoryAuthorization.Access.USE_MEMORY));
    }
    @Test void reviewedSummaryMemoryRetainsOnlyTheBaseActualDeclarations()throws Exception{
        var base=read("managed-summary-profile/pg-session-reviewed-v7.json");var next=EffectiveProfile.withManagedMemory(base);
        assertTrue(ManagedProfileCapabilities.memory(next));assertTrue(ManagedProfileCapabilities.context(next));
        assertTrue(ManagedProfileCapabilities.publication(next));assertTrue(ManagedProfileCapabilities.summaries(next));
        assertTrue(ManagedProfileCapabilities.reviewedExecution(next));assertTrue(ManagedProfileCapabilities.pause(next));
        assertTrue(ManagedProfileCapabilities.configuration(next));
        assertFalse(ManagedProfileCapabilities.memory(read("managed-retrieval-profile/local-v1-memory-context.json")));
    }
    static EffectiveProfile read(String path)throws Exception{try(var in=ManagedMemoryCapabilitiesTest.class.getResourceAsStream("/"+path)){assertNotNull(in);return ProfileReaderV1.readEffective(in.readAllBytes(),1048576);}}
}
