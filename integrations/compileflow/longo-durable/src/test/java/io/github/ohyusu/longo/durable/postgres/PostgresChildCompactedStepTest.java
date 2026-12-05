package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import java.io.InputStream;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Captured run05 scenario with Step envelopes normalized to the current contract. */
final class PostgresChildCompactedStepTest {
    private static final String BINDING="a".repeat(64);
    private static Map<String,Object> vector()throws Exception {
        try(InputStream input=PostgresChildCompactedStepTest.class.getResourceAsStream("/child/run05-compacted-steps.json")) {
            return JsonMapper.builder().build().readValue(Objects.requireNonNull(input),Map.class);
        }
    }
    private static List<DurableStepEvidence> steps(Map<String,Object> vector,String operation) {
        List<Map<String,Object>> entries=(List<Map<String,Object>>)vector.get("entries");
        return entries.stream().filter(e->operation.equals(e.get("operation"))).map(e->DurableStepEvidence.decode(e.get("currentStep"))).toList();
    }
    private static List<PostgresChildSelections.SelectedStep> selected(String run,List<DurableStepEvidence> steps) {
        return steps.stream().map(step->new PostgresChildSelections.SelectedStep(run,BINDING,step)).toList();
    }
    private static DurableStepEvidence select(String run,String binding,DurableStepEvidence compact,List<PostgresChildSelections.SelectedStep> originals) {
        DurableStepEvidence selected=null;
        for(var original:originals)selected=PostgresChildSelections.selectOriginalStep(run,binding,compact,selected,original);
        return selected;
    }
    @Test void capturedScenarioBothCompactedProviderStepsRecoverTheirExactOriginalSelectedMessages()throws Exception {
        var vector=vector();String run=(String)vector.get("runId");var full=steps(vector,"materialize:result");var compact=steps(vector,"provider:result");
        assertEquals(2,full.size());assertEquals(2,compact.size());
        for(int i=0;i<2;i++) {
            var current=compact.get(i);assertTrue(current.conversation().isEmpty());
            assertThrows(IllegalArgumentException.class,current::messages); // The actual pre-fix failure remains a strict codec rule.
            var recovered=select(run,BINDING,current,selected(run,full));
            assertEquals(full.get(i),recovered);assertEquals(full.get(i).messages(),recovered.messages());
            assertEquals(current,recovered.compactAfterProvider());
        }
        var child=full.get(1).messages().stream().filter(m->m.toolResult().isPresent()).findFirst().orElseThrow();
        assertEquals(-1,PostgresChildSelections.exactPosition(full.get(0).messages(),child));
        assertTrue(PostgresChildSelections.exactPosition(select(run,BINDING,compact.get(1),selected(run,full)).messages(),child)>=0);
    }
    @Test void wrongRunOrDeploymentCannotSupplyAnOtherwiseIdenticalOriginalStep()throws Exception {
        var vector=vector();String run=(String)vector.get("runId");var full=steps(vector,"materialize:result").get(1);var compact=steps(vector,"provider:result").get(1);
        assertThrows(SessionAuthorityException.class,()->select(run,BINDING,compact,List.of(new PostgresChildSelections.SelectedStep("00000000-0000-0000-0000-000000000001",BINDING,full))));
        assertThrows(SessionAuthorityException.class,()->select(run,BINDING,compact,List.of(new PostgresChildSelections.SelectedStep(run,"b".repeat(64),full))));
    }
    @Test void wrongStepAndDuplicateMaterializationsCannotReplaceTheUniqueOriginal()throws Exception {
        var vector=vector();String run=(String)vector.get("runId");var full=steps(vector,"materialize:result");var compact=steps(vector,"provider:result").get(1);
        assertNull(select(run,BINDING,compact,selected(run,List.of(full.get(0)))));
        assertThrows(SessionAuthorityException.class,()->select(run,BINDING,compact,selected(run,List.of(full.get(1),full.get(1)))));
        assertNull(select(run,BINDING,compact,List.of()));
        var changed=new LinkedHashMap<String,Object>(full.get(1).encode());changed.put("modelOptions",Map.of("changed",true));
        var sameDigestDifferentOptions=DurableStepEvidence.decode(changed);
        assertEquals(full.get(1).stepDigest(),sameDigestDifferentOptions.stepDigest());
        assertNull(select(run,BINDING,compact,selected(run,List.of(sameDigestDifferentOptions))));
    }
    @Test void anEarlierMatchingCandidateCannotHideLaterInvalidEvidence()throws Exception {
        var vector=vector();String run=(String)vector.get("runId");var full=steps(vector,"materialize:result").get(1);
        var compact=steps(vector,"provider:result").get(1);var original=new PostgresChildSelections.SelectedStep(run,BINDING,full);
        var foreign=new PostgresChildSelections.SelectedStep("00000000-0000-0000-0000-000000000001",BINDING,full);
        assertThrows(SessionAuthorityException.class,()->select(run,BINDING,compact,List.of(original,foreign)));
        assertThrows(SessionAuthorityException.class,()->select(run,BINDING,compact,List.of(original,new PostgresChildSelections.SelectedStep(run,BINDING,compact))));
        assertThrows(SessionAuthorityException.class,()->PostgresChildSelections.selectOriginalStep(run,BINDING,full,null,original));
    }
}
