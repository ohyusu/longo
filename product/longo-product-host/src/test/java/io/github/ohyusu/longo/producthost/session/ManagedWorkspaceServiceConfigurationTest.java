package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.durable.material.CredentialRef;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.ReadDisclosureBinding;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Deployment authority and credential boundaries without a DB, listener, provider call or qualification issuance. */
class ManagedWorkspaceServiceConfigurationTest {
    @TempDir Path temporary;
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    private static final CredentialRef MODEL = new CredentialRef("model-authority", "model-key");

    @Test void businessManagementAndModelCredentialsRotateAtTheirOriginalPaths() throws Exception {
        var f=fixture(); var c=new ManagedWorkspaceServiceConfiguration(f.file);
        assertTrue(c.profile.value().limits().forks().isEmpty());
        assertTrue(c.profile.value().limits().memory().isEmpty());
        assertTrue(c.profile.value().limits().context().isEmpty());
        assertFalse(c.profile.value().execution().actions().contains(EffectiveProfile.Action.FORK_SESSION));
        var business=c.business();var management=c.management().orElseThrow();var owner=c.originalOwner();
        assertEquals(c.product.actor(),business.authenticate("first-token").orElseThrow().actor());
        assertTrue(business.authenticate("manager-token").isEmpty());
        assertTrue(management.authenticate("first-token").isEmpty());
        assertEquals(Set.of(ManagementPrincipal.Permission.READ_OPERATIONS),management.authenticate("manager-token").orElseThrow().permissions());
        assertTrue(owner.currentAuthority().test(TrustedOwner.Action.READ));
        assertFalse(owner.currentAuthority().test(TrustedOwner.Action.SUBMIT));
        assertFalse(c.permits(owner.actor(),"sha256:"+"b".repeat(64),TrustedOwner.Action.READ));
        assertEquals("model-secret",c.modelSecret(MODEL));
        Files.writeString(f.product.token(),"rotated-business");Files.writeString(f.manager,"rotated-manager");Files.writeString(f.model,"rotated-model");
        assertTrue(business.authenticate("first-token").isEmpty());assertTrue(management.authenticate("manager-token").isEmpty());
        assertTrue(business.authenticate("rotated-business").isPresent());assertTrue(management.authenticate("rotated-manager").isPresent());
        assertEquals("rotated-model",c.modelSecret(MODEL));
        assertThrows(IllegalArgumentException.class,()->c.modelSecret(new CredentialRef("other-authority","model-key")));
        assertEquals("ManagedWorkspaceServiceConfiguration[redacted]",c.toString());
    }

    @Test void changedRegistrationRevokesAlreadyObtainedAuthorityCallbacks() throws Exception {
        var f=fixture();var c=new ManagedWorkspaceServiceConfiguration(f.file);
        var business=c.business();var management=c.management().orElseThrow();var owner=c.originalOwner();
        Files.writeString(f.file,"\n",StandardOpenOption.APPEND);
        assertThrows(IllegalArgumentException.class,()->business.authenticate("first-token"));
        assertThrows(IllegalArgumentException.class,()->management.authenticate("manager-token"));
        assertThrows(IllegalArgumentException.class,()->owner.currentAuthority().test(TrustedOwner.Action.READ));
        assertThrows(IllegalArgumentException.class,()->c.modelSecret(MODEL));
    }

    @Test void identicalReplacementAndPublicPermissionsCannotInheritRegistration() throws Exception {
        var f=fixture();var c=new ManagedWorkspaceServiceConfiguration(f.file);byte[] bytes=Files.readAllBytes(f.file);
        Files.move(f.file,f.file.resolveSibling("original-service.json"));Files.write(f.file,bytes);OwnerPrivateStateFiles.ownerOnlyFile(f.file);
        assertThrows(IllegalArgumentException.class,c::requireCurrent);
        if(Files.getFileStore(f.file).supportsFileAttributeView("posix")){
            Files.setPosixFilePermissions(f.file,java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            assertThrows(IllegalStateException.class,()->new ManagedWorkspaceServiceConfiguration(f.file));
        }
        Path link=f.file.resolveSibling("service-link.json");Files.createSymbolicLink(link,f.file);
        assertThrows(IllegalArgumentException.class,()->new ManagedWorkspaceServiceConfiguration(link));
    }

    @SuppressWarnings("unchecked")
    @Test void strictSchemaProfileDomainAndExplicitApprovalAreRequired() throws Exception {
        var f=fixture();var unknown=new LinkedHashMap<>(f.values);unknown.put("allowAll",true);write(f.file,unknown);
        assertThrows(IllegalArgumentException.class,()->new ManagedWorkspaceServiceConfiguration(f.file));
        var duplicateCommands=new LinkedHashMap<>(f.values);duplicateCommands.put("commands",Map.of("backend","DISABLED"));write(f.file,duplicateCommands);
        assertThrows(IllegalArgumentException.class,()->new ManagedWorkspaceServiceConfiguration(f.file));
        var wrongDomain=new LinkedHashMap<>(f.values);wrongDomain.put("executionScope","foreign-domain");write(f.file,wrongDomain);
        assertThrows(IllegalArgumentException.class,()->new ManagedWorkspaceServiceConfiguration(f.file));
        var auth=new LinkedHashMap<>((Map<String,Object>)f.values.get("auth"));auth.put("approve",true);
        var wrongApproval=new LinkedHashMap<>(f.values);wrongApproval.put("auth",auth);write(f.file,wrongApproval);
        assertThrows(IllegalArgumentException.class,()->new ManagedWorkspaceServiceConfiguration(f.file));
        var duplicate=new LinkedHashMap<>(f.values);duplicate.put("credentials",List.of(
                Map.of("authorityId",MODEL.authorityId(),"logicalId",MODEL.logicalId(),"secretFile",f.model.toString()),
                Map.of("authorityId",MODEL.authorityId(),"logicalId",MODEL.logicalId(),"secretFile",f.manager.toString())));
        write(f.file,duplicate);assertThrows(IllegalArgumentException.class,()->new ManagedWorkspaceServiceConfiguration(f.file));
    }

    @Test void keysAndCredentialFilesAreExactAndDatabaseConstructionDoesNotConnect() throws Exception {
        var f=fixture();var c=new ManagedWorkspaceServiceConfiguration(f.file);
        assertEquals(32,c.inboxKey().length);assertEquals(c.source,c.protection().identity().scopeContext());
        try(var db=c.database()){assertNull(db.getHikariPoolMXBean());assertEquals(0,db.getMinimumIdle());}
        Files.writeString(f.key,Base64.getEncoder().encodeToString(new byte[16]));
        assertThrows(IllegalArgumentException.class,c::inboxKey);
        Files.delete(f.model);Files.createSymbolicLink(f.model,f.manager);
        assertThrows(IllegalArgumentException.class,()->c.modelSecret(MODEL));
    }

    @Test void readDisclosureRequiresExactPublicationAndActualCurrentViewer() throws Exception {
        var f=fixture();var c=new ManagedWorkspaceServiceConfiguration(f.file);
        ReleaseManifest base;
        try(var input=getClass().getResourceAsStream("/material-v2/release.json")){base=ReleaseManifest.read(Objects.requireNonNull(input).readAllBytes());}
        var write=(PgWriteToolBinding)base.toolBindings().get("refund");
        var read=new ReadToolBinding(write.contract(),write.implementation(),write.prepareImplementation(),write.inputSchema(),write.outputSchema(),
                "workspace-read","workspace-read-access",write.businessSemantics(),new ReadRecovery(1));
        var resource=new ReadResourceContract(write.implementation(),write.businessSemantics(),"workspace-read-access");
        var credential=new CredentialSlot(write.businessSemantics(),"original-workspace",List.of(CredentialSlot.RequiredActions.READ_RESOURCE));
        var release=new ReleaseManifest(base.definition(),base.executionArtifacts(),base.modelBindings(),Map.of("read_file",read),base.policies(),base.codecs(),
                base.runtimeContract(),Map.of("workspace-read",resource),Map.of("workspace-read-access",credential));
        var turn=TurnRef.of(SessionRef.of("test-scope","original-session"),"original-turn");
        var binding=new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER,turn,release,"read_file","workspace-read",
                resource.contract().content().digest(),"workspace-read-access",Optional.empty(),Optional.empty(),Optional.empty());
        var live=new AtomicBoolean(true);var viewer=new TrustedOwner(c.product.actor(),c.ownerBinding,action->action==TrustedOwner.Action.READ&&live.get());
        var policy=c.disclosure(List.of(release));assertTrue(policy.permitsRead(viewer,binding));
        assertFalse(c.disclosure().permitsRead(viewer,binding));assertNotEquals(c.disclosure().viewRef(viewer),policy.viewRef(viewer));
        live.set(false);assertFalse(policy.permitsRead(viewer,binding));live.set(true);
        assertFalse(policy.permitsRead(new TrustedOwner(viewer.actor(),"sha256:"+"b".repeat(64),action->true),binding));
        var otherRelease=new ReleaseManifest(base.definition(),base.executionArtifacts(),base.modelBindings(),Map.of("read_files",read),base.policies(),base.codecs(),
                base.runtimeContract(),Map.of("workspace-read",resource),Map.of("workspace-read-access",credential));
        var other=new ReadDisclosureBinding(ReadDisclosureBinding.Kind.SESSION_OWNER,turn,otherRelease,"read_files","workspace-read",
                resource.contract().content().digest(),"workspace-read-access",Optional.empty(),Optional.empty(),Optional.empty());
        assertFalse(policy.permitsRead(viewer,other));
        Files.writeString(f.file,"\n",StandardOpenOption.APPEND);assertThrows(IllegalArgumentException.class,()->policy.permitsRead(viewer,binding));
    }

    Fixture fixture() throws Exception {
        var helper=new ManagedProductConfigurationTest();helper.temporary=temporary;var product=helper.fixture();
        Path root=temporary.toRealPath();Path manager=secret(root,"manager-token","manager-token"),model=secret(root,"model-secret","model-secret");
        Path key=secret(root,"envelope-key",Base64.getEncoder().encodeToString(new byte[32]));
        EffectiveProfile base;
        try(var input=getClass().getResourceAsStream("/profile-contract/effective-pg-session.json")){
            base=ProfileReaderV1.readEffective(Objects.requireNonNull(input).readAllBytes(),1_048_576);
        }
        var profile=EffectiveProfile.withWorkspaceOperations(base,8);
        var encoded=ProfileCodec.encode(profile.value());
        Path profileFile=root.resolve("workspace-profile.json");
        Files.writeString(profileFile,"{\"digest\":\""+encoded.digest()+"\",\"value\":"+new String(encoded.bytes(),StandardCharsets.UTF_8)+"}");
        OwnerPrivateStateFiles.ownerOnlyFile(profileFile);
        String scope=((EffectiveProfile.PgExecution)profile.value().execution()).transactionDomainRef();
        var values=new LinkedHashMap<String,Object>();
        values.put("schema","cfa.workspace-service-configuration/1");values.put("productConfiguration",product.file().toString());
        values.put("source",Map.of("authorityId","source","tenantId","tenant","applicationId","coding"));values.put("executionScope",scope);
        values.put("database",Map.of("url","jdbc:postgresql://127.0.0.1:1/unused","user","test","passwordFile",manager.toString()));
        values.put("inboxKeyFile",key.toString());values.put("material",Map.of("namespace","workspace-test","keyAuthorityId","keys","writeKeyId","key-1",
                "keys",List.of(Map.of("keyId","key-1","keyFile",key.toString()))));values.put("profileFile",profileFile.toString());
        values.put("security",Map.of("authorityId","security","realmId","realm"));
        values.put("executor",Map.of("issuerId","host","subjectId","executor","kind","SERVICE"));
        values.put("auth",Map.of("ownerBindingRef",DIGEST,"businessPermissions",List.of("READ"),"workspaceActions",List.of("READ"),"approve",false,
                "management",List.of(Map.of("actor",Map.of("issuerId","manager","subjectId","operator","kind","HUMAN"),
                        "credentialFile",manager.toString(),"permissions",List.of("READ_OPERATIONS")))));
        values.put("retention",Map.of("contentDirectory",root.toString(),"pinsDirectory",root.toString(),"qualificationRegistry",profileFile.toString(),
                "qualificationAuthorities",List.of(Map.of("issuerId","qualifier","subjectId","operator","kind","HUMAN")),"journalRetentionMillis","86400000"));
        values.put("releases",List.of(Map.of("bundle",root.toString(),"compatibilityRef",DIGEST)));
        values.put("credentials",List.of(Map.of("authorityId",MODEL.authorityId(),"logicalId",MODEL.logicalId(),"secretFile",model.toString())));
        Path file=root.resolve("service.json");write(file,values);OwnerPrivateStateFiles.ownerOnlyFile(file);
        return new Fixture(file,manager,model,key,values,product);
    }
    private static Path secret(Path root,String name,String value)throws Exception{Path path=Files.writeString(root.resolve(name),value);OwnerPrivateStateFiles.ownerOnlyFile(path);return path;}
    private static void write(Path file,Map<String,Object> values)throws Exception{Files.write(file,WorkspaceResourceDocuments.encode(values,262_144));}
    record Fixture(Path file,Path manager,Path model,Path key,Map<String,Object> values,ManagedProductConfigurationTest.Fixture product){}
}
