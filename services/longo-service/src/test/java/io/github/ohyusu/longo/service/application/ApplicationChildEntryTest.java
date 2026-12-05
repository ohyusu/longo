package io.github.ohyusu.longo.service.application;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** Entry/closure checks only: no source connection, provider invocation or execution qualification. */
class ApplicationChildEntryTest {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final String DOMAIN="child-entry-domain",PARENT="sha256:"+"a".repeat(64),TARGET="sha256:"+"b".repeat(64),OWNER="sha256:"+"c".repeat(64);
    private static final IntentActor ACTOR=new IntentActor("issuer","alice",ActorKind.SERVICE);
    @TempDir Path directory;

    @Test void retrievingOneMaterialKeepsTheValidatedReleaseBytesPrivate() throws Exception {
        var original = prepared(ApplicationPublication.DEFINITION, false);
        var source = original.closure();
        var release = PreparedRelease.of(original.manifest(), source);
        String digest = release.manifest().runtimeContract().processDefinition().content().digest();
        byte[] expected = original.contentBytes(digest);
        source.get(digest)[0] ^= 1;
        release.contentBytes(digest)[0] ^= 1;
        release.closure().get(digest)[0] ^= 1;
        assertArrayEquals(expected, release.contentBytes(digest));
        assertThrows(IllegalArgumentException.class, () -> release.contentBytes("sha256:" + "0".repeat(64)));
    }

    @Test void currentSchemaEnablesOnlyDeclaredControlsAndChildren() throws Exception {
        var original = ApplicationPreviewProfile.create(DOMAIN);
        var base = write(withoutChildren(false));
        assertEquals(original, ManagedApplications.sessionProfile(base, DOMAIN, false));
        var controls = write(withoutChildren(true));
        var configured = controls.sessionControls().orElseThrow().apply(original);
        assertEquals(configured, ManagedApplications.sessionProfile(controls, DOMAIN, false));
        assertEquals(List.of(), original.value().capabilities());
        assertEquals(List.of(SESSION_UPDATES, TURN_PAUSE), configured.value().capabilities());
        assertTrue(write(fields()).fields.containsKey("children"));
        var extra = fields(); extra.put("childAuthority", Map.of());
        assertThrows(IllegalArgumentException.class, () -> write(extra));
    }

    @Test void childParentRetainsItsOwnControlsAndTheOriginalQualification() throws Exception {
        var config = write(fields()); var children = ApplicationChildTargets.read(config);
        var parentBase = ManagedApplications.sessionProfile(config, DOMAIN, false);
        var target = children.targetProfile(DOMAIN); var parent = children.parentProfile(parentBase);
        assertEquals(List.of(SESSION_UPDATES, TURN_PUBLICATION), target.value().capabilities());
        assertEquals(List.of(CHILD_SESSIONS, SESSION_UPDATES, TURN_PAUSE), parent.value().capabilities());
        assertTrue(ManagedProfileCapabilities.publication(target));
        assertFalse(ManagedProfileCapabilities.publication(parent));
        assertFalse(ManagedProfileCapabilities.child(target)); assertTrue(ManagedProfileCapabilities.child(parent));
        var added = new HashSet<>(parent.value().execution().actions());
        added.removeAll(parentBase.value().execution().actions());
        assertEquals(Set.of(EffectiveProfile.Action.SUBMIT_CHILD, EffectiveProfile.Action.SETTLE_CHILD_WORK), added);
        assertEquals(parentBase.value().controlRecovery(), parent.value().controlRecovery());
        assertEquals(parentBase.value().retention(), parent.value().retention());
        assertEquals(((EffectiveProfile.PgExecution) target.value().execution()).qualificationRef(),
                ((EffectiveProfile.PgExecution) parent.value().execution()).qualificationRef());
        assertEquals(((EffectiveProfile.PgExecution) target.value().execution()).transactionDomainRef(),
                ((EffectiveProfile.PgExecution) parent.value().execution()).transactionDomainRef());
        assertEquals(4, parent.value().limits().session().maxSessionUpdates());
        assertEquals(2, parent.value().limits().session().maxSessionPauseCauses());
        assertEquals(1, target.value().limits().session().maxSessionUpdates());
        assertEquals(0, target.value().limits().session().maxSessionPauseCauses());
        assertEquals(parentBase.value().limits().session().maxAcceptedCommands() + 8,
                parent.value().limits().session().maxAcceptedCommands());
        assertTrue(parent.value().limits().memory().isEmpty()); assertTrue(parent.value().contextCapabilities().isEmpty());
        assertFalse(parent.value().execution().actions().contains(EffectiveProfile.Action.PREPARE_CONTEXT));
        var independent = fields(); child(independent).put("maxChildSessions", "64"); child(independent).put("maxChildGoals", "1");
        var explicit = write(independent);
        var limits = ApplicationChildTargets.read(explicit)
                .parentProfile(ManagedApplications.sessionProfile(explicit, DOMAIN, false)).value().limits().session();
        assertEquals(64, limits.maxChildSessions()); assertEquals(1, limits.maxChildGoals());
    }

    @Test void childOnlyParentDoesNotInheritTheTargetsRequiredConfigurationOrPublication() throws Exception {
        var fields = fields(); fields.remove("sessionControls");
        var config = write(fields); var children = ApplicationChildTargets.read(config);
        var original = ManagedApplications.sessionProfile(config, DOMAIN, false);
        var parent = children.parentProfile(original); var target = children.targetProfile(DOMAIN);
        assertEquals(List.of(CHILD_SESSIONS), parent.value().capabilities());
        assertEquals(0, parent.value().limits().session().maxSessionUpdates());
        assertEquals(0, parent.value().limits().session().maxSessionPauseCauses());
        assertEquals(original.value().limits().session().maxAcceptedCommands() + 8,
                parent.value().limits().session().maxAcceptedCommands());
        assertFalse(parent.value().execution().actions().contains(EffectiveProfile.Action.UPDATE_SESSION));
        assertFalse(parent.value().execution().actions().contains(EffectiveProfile.Action.PAUSE_TURN));
        assertFalse(ManagedProfileCapabilities.publication(parent));
        assertEquals(List.of(SESSION_UPDATES, TURN_PUBLICATION), target.value().capabilities());
        assertEquals(1, target.value().limits().session().maxSessionUpdates());
        assertEquals(0, target.value().limits().session().maxSessionPauseCauses());
        assertEquals(2, parent.value().limits().session().maxChildSessions());
        assertEquals(4, parent.value().limits().session().maxChildGoals());
    }

    @Test void parentPauseAndUpdateBoundsNeverChangeTheTargetsOneOriginalUpdate() throws Exception {
        EffectiveProfile originalTarget = null;
        for (var bounds : List.of(new long[] {0, 2}, new long[] {4, 0}, new long[] {64, 8})) {
            var fields = fields();
            fields.put("sessionControls", Map.of("maxSessionUpdates", Long.toString(bounds[0]),
                    "maxSessionPauseCauses", Long.toString(bounds[1])));
            var config = write(fields); var children = ApplicationChildTargets.read(config);
            var parent = children.parentProfile(ManagedApplications.sessionProfile(config, DOMAIN, false));
            var target = children.targetProfile(DOMAIN);
            assertEquals(bounds[0], parent.value().limits().session().maxSessionUpdates());
            assertEquals(bounds[1], parent.value().limits().session().maxSessionPauseCauses());
            assertEquals(bounds[0] > 0, parent.value().supports(SESSION_UPDATES));
            assertEquals(bounds[1] > 0, parent.value().supports(TURN_PAUSE));
            assertTrue(parent.value().supports(CHILD_SESSIONS));
            assertFalse(parent.value().supports(TURN_PUBLICATION));
            assertEquals(List.of(SESSION_UPDATES, TURN_PUBLICATION), target.value().capabilities());
            assertEquals(1, target.value().limits().session().maxSessionUpdates());
            assertEquals(0, target.value().limits().session().maxSessionPauseCauses());
            if (originalTarget == null) originalTarget = target;
            else assertEquals(originalTarget, target);
        }
    }

    @Test void limitsAreCanonicalCompleteAndStayWithinTheOriginalUpdateCeiling()throws Exception {
        for(Object invalid:List.of("01","+1"," 1","1.0","-1",1,"4097","17")) {
            var config=fields();limits(config).put("maxProviderTurns",invalid);
            assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(config)),String.valueOf(invalid));
        }
        for(String field:List.of("maxProviderTurns","maxToolCalls","maxOutputCharacters","maxInputMessages")) {
            var missing=fields();limits(missing).remove(field);assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(missing)),field);
        }
        var additional=fields();limits(additional).put("maxCost","100");assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(additional)));
        var zero=fields();limits(zero).put("maxToolCalls","0");var config=write(zero);var children=ApplicationChildTargets.read(config);
        try(var state=children.openState()) {
            var target=children.registrations(children.targetProfile(DOMAIN),auth(config,List.of("READ")),state).get(0);
            assertEquals(0,target.limits().maxToolCalls());assertEquals(RunLimits.defaults().maxDuration(),target.limits().maxDuration());assertEquals(RunLimits.defaults().maxCost(),target.limits().maxCost());
        }
    }

    @Test void duplicateTargetsUnknownDeclarationsAndWireActorNamesAreRejected() {
        var duplicated=fields();var target=target(duplicated);child(duplicated).put("targets",List.of(target,target));
        assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(duplicated)));
        var extra=fields();target(extra).put("ownerBindingRef",OWNER);assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(extra)));
        var actor=fields();target(actor).put("actor",Map.of("issuerId","issuer","subjectId","alice","kind","SERVICE"));assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(actor)));
        var mode=fields();state(mode).put("mode","AUTO");assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(mode)));
        var partial=fields();state(partial).remove("path");assertThrows(IllegalArgumentException.class,()->ApplicationChildTargets.read(write(partial)));
        var bytes=InternalMaterialCodec.encode(fields(),65536).bytes();String duplicate=new String(bytes,StandardCharsets.UTF_8).replaceFirst("\\{","{\"schema\":\"duplicate\",");
        assertThrows(RuntimeException.class,()->writeBytes(duplicate.getBytes(StandardCharsets.UTF_8)));
    }

    @Test void targetDeclarationsCannotCreateAnActorOrAddCurrentPermissions()throws Exception {
        var config=write(fields());var children=ApplicationChildTargets.read(config);var profile=children.targetProfile(DOMAIN);var read=auth(config,List.of("READ"));
        assertThrows(IllegalArgumentException.class,()->read.childOwner(new IntentActor("issuer","unknown",ActorKind.SERVICE)));
        try(var state=children.openState()) {
            var registration=children.registrations(profile,read,state).get(0);assertEquals(ACTOR,registration.owner().actor());assertEquals(OWNER,registration.owner().ownerBindingRef());registration.owner().require(TrustedOwner.Action.READ);
            for(var denied:List.of(TrustedOwner.Action.CREATE_SESSION,TrustedOwner.Action.UPDATE_SESSION,TrustedOwner.Action.SUBMIT,TrustedOwner.Action.CANCEL_TURN,TrustedOwner.Action.SUBMIT_CHILD)) {
                var error=assertThrows(SessionAuthorityException.class,()->registration.owner().require(denied));assertEquals(SessionAuthorityException.Reason.UNAUTHORIZED,error.reason());
                assertFalse(read.children().permits(ACTOR,OWNER,denied));
            }
        }
        var changed=fields();target(changed).put("actor",Map.of("issuer","issuer","subject","unknown","kind","SERVICE"));var foreign=write(changed);var foreignTargets=ApplicationChildTargets.read(foreign);
        try(var state=foreignTargets.openState()){assertThrows(IllegalArgumentException.class,()->foreignTargets.registrations(profile,read,state));}
        var allowed=auth(config,List.of("READ","CREATE_SESSION","UPDATE_SESSION","SUBMIT"));
        assertDoesNotThrow(()->allowed.childOwner(ACTOR).require(TrustedOwner.Action.SUBMIT));assertFalse(allowed.children().permits(ACTOR,"sha256:"+"d".repeat(64),TrustedOwner.Action.SUBMIT));
        assertFalse(allowed.children().permits(new IntentActor("other","alice",ActorKind.SERVICE),OWNER,TrustedOwner.Action.READ));
    }

    @Test void invalidParentControlsAndWrongEntryRejectBeforeOpeningFactoryOrTargetState()throws Exception {
        var described=new AtomicInteger();var opened=new AtomicInteger();var factory=new ManagedApplicationFactory() {
            public String definitionSchema(){return "test.child-entry/1";}
            public Description describe(byte[] original){described.incrementAndGet();throw new AssertionError("Wrong entry must not describe applications");}
            public Instance open(byte[] original,Credentials credentials){opened.incrementAndGet();throw new AssertionError("Wrong entry must not open applications");}
        };
        var child = write(fields()); Path file = path(child);
        assertThrows(IllegalArgumentException.class, () -> ManagedApplications.serve(factory, file));
        assertThrows(IllegalArgumentException.class, () -> ManagedApplications.serveMemory(factory, file));
        for (boolean controls : List.of(false, true)) {
            var ordinary = write(withoutChildren(controls));
            assertThrows(IllegalArgumentException.class, () -> ManagedApplications.serveChildren(factory, path(ordinary)));
        }
        var emptyControls = fields();
        emptyControls.put("sessionControls", Map.of("maxSessionUpdates", "0", "maxSessionPauseCauses", "0"));
        var malformedControls = fields();
        malformedControls.put("sessionControls", Map.of("maxSessionUpdates", "01", "maxSessionPauseCauses", "2"));
        for (var invalidFields : List.of(emptyControls, malformedControls)) {
            Path invalid = Files.createTempFile(directory, "invalid-child-controls-", ".json");
            Files.write(invalid, InternalMaterialCodec.encode(invalidFields, 65536).bytes());
            assertThrows(IllegalArgumentException.class, () -> new ApplicationConfiguration(invalid));
            assertThrows(IllegalArgumentException.class, () -> ManagedApplications.serveChildren(factory, invalid));
        }
        assertFalse(Files.exists(directory.resolve("targets.json")));
        assertEquals(0, described.get()); assertEquals(0, opened.get());
    }

    @Test void configuredTargetCannotBeMissingOrBecomeItsOwnDefaultParent()throws Exception {
        var children=ApplicationChildTargets.read(write(fields()));
        assertDoesNotThrow(()->children.requireConfigured(Set.of(PARENT,TARGET),PARENT));
        assertThrows(IllegalArgumentException.class,()->children.requireConfigured(Set.of(PARENT),PARENT));
        assertThrows(IllegalArgumentException.class,()->children.requireConfigured(Set.of(TARGET),PARENT));
        assertThrows(IllegalArgumentException.class,()->children.requireConfigured(Set.of(PARENT,TARGET),TARGET));
    }

    @Test void declarationGateRequiresChildParentAndOrdinaryTargetWithTheirExactBundledGraphs()throws Exception {
        var parent=prepared(ApplicationPublication.CHILD_DEFINITION,true);var target=prepared(ApplicationPublication.DEFINITION,false);
        var fields=fields();fields.put("defaultReleaseRef",parent.manifest().digest());target(fields).put("releaseRef",target.manifest().digest());var children=ApplicationChildTargets.read(write(fields));
        assertDoesNotThrow(()->children.requireRelease(parent,parent.manifest().digest()));assertDoesNotThrow(()->children.requireRelease(target,parent.manifest().digest()));
        for(var wrong:List.of(prepared(ApplicationPublication.DEFINITION,true),prepared(ApplicationPublication.CHILD_DEFINITION,false))) {
            var values=fields();values.put("defaultReleaseRef",wrong.manifest().digest());target(values).put("releaseRef",target.manifest().digest());var candidate=ApplicationChildTargets.read(write(values));
            assertThrows(IllegalArgumentException.class,()->candidate.requireRelease(wrong,wrong.manifest().digest()));
        }
        for(var wrong:List.of(prepared(ApplicationPublication.CHILD_DEFINITION,true),prepared(ApplicationPublication.DEFINITION,true))) {
            var values=fields();values.put("defaultReleaseRef",parent.manifest().digest());target(values).put("releaseRef",wrong.manifest().digest());var candidate=ApplicationChildTargets.read(write(values));
            assertThrows(IllegalArgumentException.class,()->candidate.requireRelease(wrong,parent.manifest().digest()));
        }
    }

    private final Map<ApplicationConfiguration,Path> paths=new IdentityHashMap<>();
    private ApplicationConfiguration write(Map<String,Object> fields)throws Exception{return writeBytes(InternalMaterialCodec.encode(fields,65536).bytes());}
    private ApplicationConfiguration writeBytes(byte[] bytes)throws Exception{Path file=Files.createTempFile(directory,"entry-",".json");Files.write(file,bytes);var config=new ApplicationConfiguration(file);paths.put(config,file);return config;}
    private Path path(ApplicationConfiguration config){return Objects.requireNonNull(paths.get(config));}
    private static Map<String,Object> withoutChildren(boolean controls){var value=fields();value.remove("children");if(!controls)value.remove("sessionControls");return value;}
    private static Map<String,Object> fields(){var value=new LinkedHashMap<String,Object>();value.put("schema","cfa.managed-read-host/v1");value.put("mode","PREVIEW");value.put("scope",Map.of("authorityId","authority","tenantId","tenant","applicationId","app"));value.put("executionScope",DOMAIN);value.put("defaultReleaseRef",PARENT);for(String key:List.of("source","inboxKey","material","auth","listen"))value.put(key,Map.of());value.put("releases",List.of());value.put("sessionControls",Map.of("maxSessionUpdates","4","maxSessionPauseCauses","2"));value.put("children",children());return value;}
    private static Map<String,Object> children(){return new LinkedHashMap<>(Map.of("maxChildSessions","2","maxChildGoals","4","state",new LinkedHashMap<>(Map.of("path","targets.json","mode","INITIALIZE")),"targets",List.of(new LinkedHashMap<>(Map.of("targetId","child","releaseRef",TARGET,"actor",Map.of("issuer","issuer","subject","alice","kind","SERVICE"),"runLimits",new LinkedHashMap<>(Map.of("maxProviderTurns","16","maxToolCalls","64","maxOutputCharacters","4194304","maxInputMessages","4096")))))));}
    @SuppressWarnings("unchecked") private static Map<String,Object> child(Map<String,Object> v){return (Map<String,Object>)v.get("children");}
    @SuppressWarnings("unchecked") private static Map<String,Object> target(Map<String,Object> v){return ((List<Map<String,Object>>)child(v).get("targets")).get(0);}
    @SuppressWarnings("unchecked") private static Map<String,Object> limits(Map<String,Object> v){return (Map<String,Object>)target(v).get("runLimits");}
    @SuppressWarnings("unchecked") private static Map<String,Object> state(Map<String,Object> v){return (Map<String,Object>)child(v).get("state");}
    private ApplicationAuth auth(ApplicationConfiguration unused,List<String> permissions)throws Exception {
        Path secret=Files.createTempFile(directory,"token-",".txt");Files.writeString(secret,"unit-entry-token");Files.setPosixFilePermissions(secret,PosixFilePermissions.fromString("rw-------"));
        var config=fields();config.put("auth",Map.of("business",List.of(Map.of("actor",Map.of("issuer","issuer","subject","alice","kind","SERVICE"),"ownerBindingRef",OWNER,"permissions",permissions,"tokens",List.of(Map.of("file",secret.getFileName().toString())))),"management",List.of(),"approvers",List.of()));return new ApplicationAuth(write(config));
    }
    /** Complete structural fixture closure; actual JAR/factory qualification is separately enforced by open(). */
    @SuppressWarnings("unchecked") private static PreparedRelease prepared(String definition,boolean managed)throws Exception {
        byte[] placeholder="{\"fixture\":true}".getBytes(StandardCharsets.UTF_8);String ref="sha256:"+EvidenceDigests.sha256(placeholder);
        Map<String,Object> root;try(var input=ApplicationChildEntryTest.class.getResourceAsStream("/child-entry/release-template.json")){root=(Map<String,Object>)blobs(JSON.readValue(Objects.requireNonNull(input),Map.class),ref,placeholder.length);}
        Map<String,Object> codecs=(Map<String,Object>)root.get("codecs");var base=(Map<String,Object>)codecs.get("fixture-codec");var defCodec=new LinkedHashMap<>(base);defCodec.put("schemaId",definition);codecs.put("entry-definition",defCodec);
        var originalDefinition=(Map<String,Object>)root.get("definition");originalDefinition.put("schemaId",definition);originalDefinition.put("codecId","entry-definition");
        String resource="META-INF/longo/processes/"+(managed?"durable-agent-managed-v1.tbbpm.xml":"durable-agent.tbbpm.xml");byte[] graph;
        try(var input=ApplicationChildEntryTest.class.getClassLoader().getResourceAsStream(resource)){graph=Objects.requireNonNull(input,resource).readAllBytes();}
        String graphRef="sha256:"+EvidenceDigests.sha256(graph);var runtime=(Map<String,Object>)root.get("runtimeContract");var process=(Map<String,Object>)runtime.get("processDefinition");
        process.put("content",Map.of("digest",graphRef,"byteLength",Integer.toString(graph.length),"mediaType","application/xml"));
        var manifest=ReleaseManifest.read(InternalMaterialCodec.encode(root,65536).bytes());return PreparedRelease.of(manifest,Map.of(ref,placeholder,graphRef,graph));
    }
    private static Object blobs(Object value,String digest,int length) {
        if(value instanceof Map<?,?> map){if(map.keySet().equals(Set.of("digest","byteLength","mediaType")))return new LinkedHashMap<>(Map.of("digest",digest,"byteLength",Integer.toString(length),"mediaType",map.get("mediaType")));
            var changed=new LinkedHashMap<String,Object>();map.forEach((key,item)->changed.put((String)key,blobs(item,digest,length)));return changed;}
        if(value instanceof List<?> list)return list.stream().map(item->blobs(item,digest,length)).toList();return value;
    }
}
