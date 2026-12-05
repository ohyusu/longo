package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exact registration declarations only; no native advancement, file access or deployment qualification. */
class WorkspaceRegistrationTest {
    @Test void currentRegistrationBytesBindExactWorkspaceSlotAndDomain() throws Exception {
        var bytes=resource("execution-registration/workspace-mutation-v2.json");
        var digest=text(resource("execution-registration/workspace-mutation-v2.sha256")).trim();
        var registration=ExecutionRegistration.read(bytes,digest);var release=release();
        assertEquals(ExecutionRegistration.SCHEMA,registration.schema());assertArrayEquals(bytes,registration.bytes());
        assertTrue(registration.resourceBindings().isEmpty());registration.validateRelease(release);
        var route=(ExecutionRegistration.WorkspaceRoute)registration.toolRoutes().get("workspace");
        assertEquals(WorkspaceToolBinding.Operation.MUTATION,route.operation());
        assertEquals("workspace",route.resourceBindingId());
        var requirement=ExecutionRequirement.create(release,registration,"a".repeat(64));
        assertEquals(ExecutionRequirement.SCHEMA,requirement.schema());requirement.validateRegistration(registration,"a".repeat(64));
        assertEquals(requirement,ExecutionRequirement.read(requirement.bytes(),requirement.digest()));
        assertThrows(IllegalArgumentException.class,()->requirement.validateRegistration(registration,"b".repeat(64)));
        var old=resource("execution-registration/registration.json");
        assertArrayEquals(old,ExecutionRegistration.read(old).bytes());
    }

    @Test void schemaAndRouteCannotSmuggleUnknownVersionsOrRefundFields() throws Exception {
        String good=text(resource("execution-registration/workspace-mutation-v2.json"));
        for(String bad:List.of(good.replace("cfa.execution-registration/1","cfa.execution-registration/2"),
                good.replace("cfa.execution-registration/1","cfa.execution-registration/999"),
                good.replace("WORKSPACE_MUTATION","WORKSPACE_PLUGIN"),
                good.replace("\"kind\":\"WORKSPACE_MUTATION\"","\"kind\":\"WORKSPACE_MUTATION\",\"operationNamespace\":\"refund\""),
                " "+good)) {
            assertNotEquals(good,bad);assertThrows(IllegalArgumentException.class,()->ExecutionRegistration.read(bytes(bad)));
        }
        String old=text(resource("execution-registration/registration.json"));
        assertThrows(IllegalArgumentException.class,()->ExecutionRegistration.read(bytes(old.replace("cfa.execution-registration/1","cfa.execution-registration/2"))));
    }

    @Test void changedResourceDomainOperationAndFakeCredentialBindingsAreRejected() throws Exception {
        var registration=registration();var release=release();
        var route=(ExecutionRegistration.WorkspaceRoute)registration.toolRoutes().get("workspace");
        for(var replacement:List.of(new ExecutionRegistration.WorkspaceRoute(route.toolName(),route.contribution(),
                        route.runtimeImplementationRef(),"other-slot",route.operation(),route.executionDomainRef()),
                new ExecutionRegistration.WorkspaceRoute(route.toolName(),route.contribution(),route.runtimeImplementationRef(),
                        route.resourceBindingId(),route.operation(),"sha256:"+"e".repeat(64)),
                new ExecutionRegistration.WorkspaceRoute(route.toolName(),route.contribution(),route.runtimeImplementationRef(),
                        route.resourceBindingId(),WorkspaceToolBinding.Operation.COMMAND,route.executionDomainRef()))) {
            var altered=replace(registration,Map.of(),replacement);
            assertThrows(IllegalArgumentException.class,()->altered.validateRelease(release));
        }
        var credential=ExecutionRegistration.read(resource("execution-registration/registration.json")).resourceBindings().get("orders");
        assertThrows(IllegalArgumentException.class,()->replace(registration,Map.of("workspace",credential),route));
        var fake=new ResourceBinding("workspace",credential.targetAuthorityId(),credential.tenantId(),credential.applicationId(),
                credential.accountId(),credential.namespace(),credential.credentialSlot(),credential.credentialRef(),credential.resolverContractRef(),credential.audience());
        assertThrows(IllegalArgumentException.class,()->replace(registration,Map.of("alias",fake),route));
    }

    @Test void actualBindingMustBeWriteWithOriginalAttemptObservationAndNoHandlerIsInvoked() throws Exception {
        var registration=registration();
        registration.validateDeployment(deployment(EffectKind.WRITE,true));
        assertThrows(IllegalArgumentException.class,()->registration.validateDeployment(deployment(EffectKind.READ_ONLY,true)));
        assertThrows(IllegalArgumentException.class,()->registration.validateDeployment(deployment(EffectKind.WRITE,false)));
    }

    @Test void workspaceCapabilityIsIndependentOfForkAndRetainsOnlyDeclaredCapabilities() throws Exception {
        var base=ProfileReaderV1.readEffective(resource("profile-contract/effective-pg-session.json"),1_048_576);
        var fork=EffectiveProfile.withSessionForks(base,EffectiveProfile.ForkLimits.standard());
        assertFalse(ManagedProfileCapabilities.workspaceOperations(base));assertFalse(ManagedProfileCapabilities.workspaceOperations(fork));
        var workspace=EffectiveProfile.withWorkspaceOperations(base,2);
        assertTrue(ManagedProfileCapabilities.workspaceOperations(workspace));
        assertTrue(workspace.value().limits().forks().isEmpty());
        assertFalse(workspace.value().execution().actions().contains(EffectiveProfile.Action.FORK_SESSION));
        assertFalse(ManagedProfileCapabilities.memory(workspace));
        assertFalse(ManagedProfileCapabilities.context(workspace));
        assertFalse(ManagedProfileCapabilities.child(workspace));
        var withFork=EffectiveProfile.withWorkspaceOperations(fork,2);
        assertTrue(ManagedProfileCapabilities.workspaceOperations(withFork));
        assertEquals(fork.value().limits().forks(),withFork.value().limits().forks());
        var strong=ProfileReaderV1.readEffective(resource("profile-contract/effective-pg-trusted-write.json"),1_048_576);
        assertFalse(ManagedProfileCapabilities.workspaceOperations(strong));
    }

    private static ExecutionRegistration replace(ExecutionRegistration original,Map<String,ResourceBinding> resources,
            ExecutionRegistration.WorkspaceRoute route) {
        return new ExecutionRegistration(original.releaseRef(),resources,original.modelBindings(),original.resolvedDefaults(),
                original.modelRoutes(),Map.of("workspace",route));
    }

    private static DurableAgentDeployment deployment(EffectKind kind,boolean reconcile) {
        var model=new ScriptedModel("model");
        var tool=new Tool(ToolSpec.builder("workspace").description("Registration association only")
                .inputSchema("{\"type\":\"object\"}").build(),kind,Duration.ofSeconds(1),(call,context)->{throw new AssertionError("handler invoked");});
        var agent=Agent.builder().id("registered").version("1").instructions("Registration association only").model(model).tool(tool).build();
        var resolved=new ResolvedTool(ContributionIdentity.of("harness.agent:registered","1"),tool);
        var binding=reconcile?DurableToolBinding.reconcile(resolved,"b".repeat(64),EffectRecoveryPlan.reconcile(1,3,
                        Duration.ofMillis(1),Duration.ofMinutes(5)),(call,context)->{throw new AssertionError("executor invoked");},
                        (call,context)->{throw new AssertionError("observer invoked");})
                :DurableToolBinding.manual(resolved,"b".repeat(64),(call,context)->{throw new AssertionError("executor invoked");});
        return new DurableAgentDeployment(agent,AgentHarness.builder().build(),"0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent,"a".repeat(64))),List.of(binding),
                new DurableAgentHostPolicy(Optional.empty(),Optional.empty(),"c".repeat(64)));
    }

    private static ExecutionRegistration registration()throws Exception{return ExecutionRegistration.read(resource("execution-registration/workspace-mutation-v2.json"));}
    private static ReleaseManifest release()throws Exception{return ReleaseManifest.read(resource("execution-registration/workspace-release-v3.json"));}
    private static byte[] resource(String name)throws Exception{try(var in=WorkspaceRegistrationTest.class.getResourceAsStream("/"+name)){return Objects.requireNonNull(in).readAllBytes();}}
    private static String text(byte[] value){return new String(value,StandardCharsets.UTF_8);}
    private static byte[] bytes(String value){return value.getBytes(StandardCharsets.UTF_8);}
}
