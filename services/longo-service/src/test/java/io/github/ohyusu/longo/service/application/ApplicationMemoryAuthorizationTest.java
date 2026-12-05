package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.session.MemoryAuthorization;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ApplicationMemoryAuthorizationTest {
    @TempDir Path directory;
    static final String OWNER="sha256:"+"b".repeat(64);
    static final IntentActor ALICE=new IntentActor("issuer","alice",ActorKind.HUMAN);
    @Test void currentReadAndUseAreIndependentAndMatchWholeIdentity()throws Exception{
        var read=auth(List.of("READ"),"token-one").memory();
        assertTrue(read.permits(ALICE,OWNER,MemoryAuthorization.Access.READ));assertFalse(read.permits(ALICE,OWNER,MemoryAuthorization.Access.USE_MEMORY));
        assertFalse(read.permits(ALICE,"other",MemoryAuthorization.Access.READ));
        assertFalse(read.permits(new IntentActor("other","alice",ActorKind.HUMAN),OWNER,MemoryAuthorization.Access.READ));
        assertFalse(read.permits(new IntentActor("issuer","bob",ActorKind.HUMAN),OWNER,MemoryAuthorization.Access.READ));
        var use=auth(List.of("USE_MEMORY"),"token-two").memory();
        assertTrue(use.permits(ALICE,OWNER,MemoryAuthorization.Access.USE_MEMORY));assertFalse(use.permits(ALICE,OWNER,MemoryAuthorization.Access.READ));
    }
    @Test void rotationKeepsStableAuthorityAndRebuiltConfigurationCanRevoke()throws Exception{
        var old=auth(List.of("READ","USE_MEMORY"),"old-token");var rotated=auth(List.of("READ","USE_MEMORY"),"new-token");
        assertTrue(old.memory().permits(ALICE,OWNER,MemoryAuthorization.Access.USE_MEMORY));
        assertTrue(rotated.memory().permits(ALICE,OWNER,MemoryAuthorization.Access.USE_MEMORY));
        assertTrue(rotated.business().authenticate("old-token").isEmpty());
        assertTrue(rotated.business().authenticate("new-token").isPresent());
        var revoked=auth(List.of("READ"),"newest-token");assertFalse(revoked.memory().permits(ALICE,OWNER,MemoryAuthorization.Access.USE_MEMORY));
        assertTrue(revoked.memory().permits(ALICE,OWNER,MemoryAuthorization.Access.READ));
    }
    private ApplicationAuth auth(List<String> permissions,String token)throws Exception{
        Path secret=Files.createTempFile(directory,"credential-",".txt");Files.writeString(secret,token);Files.setPosixFilePermissions(secret,PosixFilePermissions.fromString("rw-------"));
        Map<String,Object> config=new LinkedHashMap<>();config.put("schema","cfa.managed-read-host/v1");config.put("mode","PREVIEW");
        config.put("scope",Map.of("authorityId","authority","tenantId","tenant","applicationId","app"));config.put("executionScope","memory-domain");config.put("defaultReleaseRef","sha256:"+"a".repeat(64));
        for(String key:List.of("source","inboxKey","material","listen"))config.put(key,Map.of());config.put("releases",List.of());
        config.put("auth",Map.of("business",List.of(Map.of("actor",Map.of("issuer","issuer","subject","alice","kind","HUMAN"),"ownerBindingRef",OWNER,"permissions",permissions,"tokens",List.of(Map.of("file",secret.getFileName().toString())))),"management",List.of(),"approvers",List.of()));
        Path path=Files.createTempFile(directory,"host-",".json");Files.write(path,InternalMaterialCodec.encode(config,65536).bytes());return new ApplicationAuth(new ApplicationConfiguration(path));
    }
}
