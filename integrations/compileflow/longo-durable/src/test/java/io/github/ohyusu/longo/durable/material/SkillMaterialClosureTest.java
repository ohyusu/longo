package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Typed closure and material identity tests; descriptors alone do not qualify a runtime or validate review content. */
public class SkillMaterialClosureTest {
    @Test void currentSchemaEnumeratesEveryDeclaredReviewedMaterial() throws Exception {
        byte[] old = resource("release");
        ReleaseManifest v1 = ReleaseManifest.read(old);
        assertArrayEquals(old, v1.bytes());
        ReleaseManifest v2 = reviewed(v1);
        assertEquals(ReleaseManifest.SCHEMA, v2.schema());
        assertArrayEquals(v2.bytes(), ReleaseManifest.read(v2.bytes()).bytes());
        MaterialJoins.release(v2);
        var skills = v2.policies().skillMaterials().orElseThrow();
        assertTrue(MaterialClosure.blobs(v2).containsAll(skills.chunks()));
        assertTrue(MaterialClosure.blobs(v2).containsAll(skills.evidence()));
        assertTrue(MaterialClosure.contents(v2).contains(skills.review()));
        assertTrue(MaterialClosure.contents(v2).contains(skills.reviewPolicy()));
        assertTrue(SessionBindingResolver.Prepared.requiredBlobs(v2).containsAll(skills.chunks()));
        assertTrue(SessionBindingResolver.Prepared.requiredBlobs(v2).containsAll(skills.evidence()));
        var oldPolicies = v1.policies();
        var copied = new Policies(oldPolicies.step(), oldPolicies.context(), oldPolicies.approval(), oldPolicies.finalization(), oldPolicies.skills(), oldPolicies.memoryLoader());
        assertEquals(oldPolicies, copied);
    }

    @Test void oneCurrentSchemaRetainsBothClosuresAndRejectsAlternateTags() throws Exception {
        var base = ReleaseManifest.read(resource("release"));
        for (var release : List.of(base, reviewed(base))) {
            assertEquals(ReleaseManifest.SCHEMA, release.schema());
            assertEquals(release, ReleaseManifest.read(release.bytes(), release.digest()));
            for (String unsupported : List.of("compileflow-agent.release/v2", "compileflow-agent.release/v3",
                    "compileflow-agent.release/v999"))
                assertThrows(IllegalArgumentException.class, () -> ReleaseManifest.read(
                        replace(release.bytes(), ReleaseManifest.SCHEMA, unsupported)));
        }
    }

    @Test void exactReleaseReferencesUseCurrentSchemaAndRejectAnotherPublication() throws Exception {
        var v1 = ReleaseManifest.read(resource("release")); var v2 = reviewed(v1);
        var originalBinding = SessionBinding.read(resource("binding"));
        var binding = new SessionBinding(SessionRef.of("scope", "session"), v2.digest(), originalBinding.resourceBindings(), originalBinding.modelBindings(),
                ref("profile"), v2.policies().context().configuration(), Instant.parse("2026-10-27T00:00:00Z"));
        var references = MaterialClosure.directReferences(binding, v2);
        assertTrue(references.stream().anyMatch(r -> r.digest().equals(v2.digest()) && r.expectedSchema().orElse("").equals(ReleaseManifest.SCHEMA)));
        assertThrows(IllegalArgumentException.class, () -> MaterialClosure.directReferences(binding, v1));
    }

    @Test void typedBoundsRejectDuplicatesOversizeAndMissingSkillPolicy() throws Exception {
        var v2 = reviewed(ReleaseManifest.read(resource("release"))); var materials = v2.policies().skillMaterials().orElseThrow();
        var first = materials.chunks().get(0);
        assertThrows(IllegalArgumentException.class, () -> new SkillMaterials(List.of(first, first), materials.reviewPolicy(), materials.review(), materials.evidence()));
        assertThrows(IllegalArgumentException.class, () -> new SkillMaterials(List.of(new Blob(first.digest(),16L*1048576+1,first.mediaType())), materials.reviewPolicy(), materials.review(), materials.evidence()));
        assertThrows(IllegalArgumentException.class, () -> new SkillMaterials(materials.chunks(), new SchemaContent("wrong",1,"skill-policy",materials.reviewPolicy().content()),materials.review(),materials.evidence()));
        var p=v2.policies();
        assertThrows(IllegalArgumentException.class, () -> new Policies(p.step(),p.context(),p.approval(),p.finalization(),Optional.empty(),p.memoryLoader(),p.skillMaterials()));
    }

    public static ReleaseManifest reviewed(ReleaseManifest original) {
        var policy = content("skill-policy", SkillMaterials.REVIEW_POLICY_SCHEMA);
        var review = content("skill-review", SkillMaterials.REVIEW_SCHEMA);
        var snapshot = content("skill-snapshot", SkillMaterials.SNAPSHOT_SCHEMA);
        var materials = new SkillMaterials(List.of(new Blob(ref("chunk"),1,"application/octet-stream")), policy,review,List.of(new Blob(ref("evidence"),1,"text/plain")));
        var p=original.policies(); var bindings=new Policies(p.step(),p.context(),p.approval(),p.finalization(),
                Optional.of(new PolicyBinding(p.step().implementation(),snapshot)),p.memoryLoader(),Optional.of(materials));
        var codecs=new TreeMap<>(original.codecs()); var base=codecs.values().iterator().next();
        for(var content:List.of(policy,review,snapshot)) codecs.put(content.codecId(),new CodecDescriptor(content.schemaId(),1,base.encoding(),base.schemaContent(),base.reader(),base.writer(),base.dependencyArtifactIds()));
        return new ReleaseManifest(original.definition(),original.executionArtifacts(),original.modelBindings(),original.toolBindings(),bindings,codecs,original.runtimeContract(),original.resourceContracts(),original.credentialSlots());
    }
    static SchemaContent content(String id,String schema) {return new SchemaContent(schema,1,id,new Blob(ref(id),1,"application/json"));}
    static String ref(String input){return "sha256:"+EvidenceDigests.sha256(input.getBytes(StandardCharsets.UTF_8));}
    public static byte[] resource(String name)throws Exception {try(var in=SkillMaterialClosureTest.class.getResourceAsStream("/material-v2/"+name+".json")){return Objects.requireNonNull(in).readAllBytes();}}
    static byte[] replace(byte[] bytes,String from,String to){return new String(bytes,StandardCharsets.UTF_8).replace(from,to).getBytes(StandardCharsets.UTF_8);}
}
