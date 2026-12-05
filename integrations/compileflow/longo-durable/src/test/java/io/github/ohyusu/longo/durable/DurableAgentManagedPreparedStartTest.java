package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.child.*;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static io.github.ohyusu.longo.durable.DurableAgentContextPreparationTest.*;
import static org.junit.jupiter.api.Assertions.*;

class DurableAgentManagedPreparedStartTest {
    @Test void childOnlyRestoresExactOriginalRootsWithoutInventingContextOrDeadline() {
        var f = new DurableAgentContextPreparationTest();
        var accepted = AT.plusNanos(123456000);
        var prepared = f.service(accepted).prepareSessionManaged(RUN, f.deployment, request(), accepted, null,
                f.history, accepted.plusSeconds(30), false, true);
        var mapper = JsonMapper.builder().build();
        var restored = mapper.readValue(mapper.writeValueAsBytes(prepared), DurableAgentManagedPreparedStart.class);
        assertEquals(prepared, restored);
        assertNull(restored.foreground().deadline());
        assertEquals(accepted, restored.foreground().acceptedAt());
        assertEquals(accepted.plusSeconds(30).truncatedTo(ChronoUnit.MILLIS), restored.childOrigin().deadline());
        int count = f.evidence.content.size();
        var nativeStart = f.service(AT.plusSeconds(86400)).prepareNative(restored);
        var branches = (DurableManagedProcess.Branches) nativeStart.input().get("managedBranches");
        assertEquals(2, branches.enabledMask());
        assertFalse(nativeStart.input().containsKey("contextController"));
        assertEquals(restored.child().orElseThrow(), nativeStart.input().get("childController"));
        assertEquals(count, f.evidence.content.size());
        assertTrue(f.model.requests().isEmpty());
        assertTrue(f.evidence.receipts.isEmpty());
    }

    @Test void combinedGraphPinsBothControllersToOneOriginalForeground() {
        var f = new DurableAgentContextPreparationTest();
        var prepared = f.service(AT).prepareSessionManaged(RUN, f.deployment, request(), AT, DEADLINE,
                f.history, CONTEXT_DEADLINE, true, true);
        var nativeStart = f.service(AT).prepareNative(prepared);
        var branches = (DurableManagedProcess.Branches) nativeStart.input().get("managedBranches");
        assertEquals(3, branches.enabledMask());
        assertEquals(prepared.childOrigin().foregroundFrameRef(), prepared.contextOrigin().foregroundFrameRef());
        assertEquals(prepared.context().orElseThrow(), nativeStart.input().get("contextController"));
        assertEquals(DurableAgentService.bundledManagedProcessDefinitionDigest(), prepared.foreground().processDefinitionDigest());
    }

    @Test void foreignInitialChildEvidenceCannotBeRelabeledByAnAdmissionEnvelope() {
        var f = new DurableAgentContextPreparationTest();
        var prepared = f.service(AT).prepareSessionManaged(RUN, f.deployment, request(), AT, DEADLINE,
                f.history, CONTEXT_DEADLINE, false, true);
        var foreign = new DurableChildControllerAuthority.Origin(1, RUN.value(), "f".repeat(64), CONTEXT_DEADLINE);
        var changed = new DurableChildContinuation(RUN.value(),f.documents.save(DurableChildFrame.loading(foreign)),"LOAD",null);
        var replaced = new DurableAgentManagedPreparedStart(1, prepared.foreground(), prepared.controllerDeadline(), Optional.empty(), Optional.of(changed));
        assertThrows(IllegalArgumentException.class, () -> f.service(AT).prepareNative(replaced));
        assertTrue(f.model.requests().isEmpty());
    }

    @Test void controllerCannotRefreshTheOriginalRunBudgetBeforeRetainingEvidence() {
        var f = new DurableAgentContextPreparationTest();
        assertThrows(IllegalArgumentException.class, () -> f.service(AT).prepareSessionManaged(RUN, f.deployment,
                request(), AT, null, f.history, AT.plus(request().limits().maxDuration()).plusMillis(1), false, true));
        assertTrue(f.evidence.content.isEmpty());
        assertTrue(f.model.requests().isEmpty());
    }
}
