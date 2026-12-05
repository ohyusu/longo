package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.code.execution.OciResourceLimits;
import io.github.ohyusu.longo.durable.material.WorkspaceTarget;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/** Original resource-group OCI preparation. Opening an existing receipt performs no process or recovery. @hidden */
public final class ManagedWorkspaceCommandSetup implements WorkspaceResourceExecution.CommandSetup {
    private static final int MAX_BYTES = 196608;
    private enum Phase { PREPARED, ENTERED, READY, FAILED }
    public record Configuration(Path runtimeExecutable,String imageDigestReference,String platform,
            String containerWorkspacePath,OciResourceLimits resources,boolean shellEnabled,
            String projectBuildSystem,Duration maximumDuration,Map<String,String> environment) {
        public Configuration {
            runtimeExecutable=WorkspaceResourcePlan.absolute(runtimeExecutable);
            Objects.requireNonNull(imageDigestReference);Objects.requireNonNull(platform);Objects.requireNonNull(containerWorkspacePath);
            Objects.requireNonNull(resources);Objects.requireNonNull(projectBuildSystem);Objects.requireNonNull(maximumDuration);
            environment=Map.copyOf(environment);
            if(maximumDuration.isZero()||maximumDuration.isNegative())throw new IllegalArgumentException("Positive command duration required");
        }
        @Override public String toString(){return "Configuration[redacted]";}
    }
    private final ProductResourceStore store;
    private final String executionDomainRef;
    private final Configuration configuration;
    private final String configurationRef;

    public ManagedWorkspaceCommandSetup(ProductResourceStore store,String executionDomainRef,Configuration configuration) {
        this.store=Objects.requireNonNull(store);this.executionDomainRef=WireScalars.digest(executionDomainRef,"executionDomainRef");
        this.configuration=Objects.requireNonNull(configuration);
        var fields=new LinkedHashMap<String,Object>();fields.put("schema","cfa.oci-setup-configuration/1");
        fields.put("executionDomainRef",executionDomainRef);fields.put("runtimeExecutable",configuration.runtimeExecutable().toString());
        fields.put("image",configuration.imageDigestReference());fields.put("platform",configuration.platform());
        fields.put("containerWorkspacePath",configuration.containerWorkspacePath());
        fields.put("resources",Map.of("cpus",configuration.resources().cpus(),"memory",configuration.resources().memory(),"pids",configuration.resources().pids()));
        fields.put("shellEnabled",configuration.shellEnabled());fields.put("projectBuildSystem",configuration.projectBuildSystem());
        fields.put("maximumDuration",configuration.maximumDuration().toString());fields.put("environment",new TreeMap<>(configuration.environment()));
        configurationRef=WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.encode(fields,65536));
    }

    @Override public Optional<String> configurationReference(){return Optional.of(configurationRef);}

    @Override public void initialize(WorkspaceResourcePreparation.CommittedResourcePlan committed,WorkspaceResourceGroup.Identity group)throws IOException{
        requireGroup(group,committed.plan());
        var current=WorkspaceResourceGroup.read(group.groupPath());
        if(!current.identity().equals(group)||current.phase()!=WorkspaceResourceGroup.Phase.PREPARING)throw invalid();
        WorkspaceTarget target=target(committed,group);
        Path path=statePath(group);
        if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS)){
            OwnerPrivateStateFiles.privateDirectory(path.getParent(),"Original command setup");
            WorkspaceResourcePreparation.writeExact(path,
                    encode(new State(target,group.digest(),configurationRef,Phase.PREPARED,Optional.empty(),Optional.empty())));
        }
        State state=read(group);requireTarget(state,target);
        if(state.phase()!=Phase.PREPARED)throw invalid();
    }

    @Override public WorkspaceResourceExecution.Outcome settle(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceGroup.Identity group) throws IOException {
        requireGroup(group,committed.plan());
        requireMaterializedGroup(group, WorkspaceResourceGroup.Phase.RETAINED);
        WorkspaceTarget target=target(committed,group);
        State state=read(group);requireTarget(state,target);
        if(state.phase()==Phase.READY||state.phase()==Phase.FAILED)return confirmSettled(group);
        var oci=oci(group,committed.plan());
        if(state.phase()==Phase.ENTERED){
            // The only resumed dispatch action is cleanup of the exact saved mechanism. Never a new probe.
            return failAfterSettlement(group,state,oci);
        }
        try {
            for(Path directory:List.of(oci.executionHome(),oci.executionTemporaryDirectory(),oci.executionControlDirectory()))
                OwnerPrivateStateFiles.privateDirectory(directory,"Original OCI execution directory");
            byte[] receipt=CommandRunner.prepareOci(oci,context->{
                State before=read(group);requireTarget(before,target);
                if(before.phase()!=Phase.PREPARED)throw new IllegalStateException("Original OCI setup entry changed");
                transition(group,before,new State(target,group.digest(),configurationRef,Phase.ENTERED,
                        Optional.of(Base64.getEncoder().encodeToString(context)),Optional.empty()));
            });
            State entered=read(group);requireTarget(entered,target);
            if(entered.phase()!=Phase.ENTERED)throw new IllegalStateException("Original OCI setup context missing");
            transition(group,entered,new State(target,group.digest(),configurationRef,Phase.READY,entered.context(),
                    Optional.of(Base64.getEncoder().encodeToString(receipt))));
            return WorkspaceResourceExecution.Outcome.READY;
        } catch(IOException|RuntimeException failure) {
            State retained=read(group);requireTarget(retained,target);
            // A write may have succeeded before its confirmation was lost.
            if(retained.phase()==Phase.READY||retained.phase()==Phase.FAILED)return confirmSettled(group);
            return failAfterSettlement(group,retained,oci);
        }
    }

    private WorkspaceTarget target(WorkspaceResourcePreparation.CommittedResourcePlan committed,WorkspaceResourceGroup.Identity group){
        return new WorkspaceTarget(committed.creation().session(),group.storeId().toString(),group.resourceOperationId().toString(),
                "sha256:"+group.planDigest(),executionDomainRef);
    }

    private WorkspaceResourceExecution.Outcome failAfterSettlement(WorkspaceResourceGroup.Identity group,State state,
            CommandRunner.OciConfiguration oci) throws IOException {
        if(state.phase()==Phase.ENTERED){
            try {CommandRunner.recoverPreparedOci(oci,Base64.getDecoder().decode(state.context().orElseThrow()));}
            catch(IOException|RuntimeException uncertain){return WorkspaceResourceExecution.Outcome.RECONCILE;}
        } else if(state.phase()!=Phase.PREPARED)throw new IllegalStateException("Original OCI setup is not recoverable");
        transition(group,state,new State(state.target(),state.groupDigest(),state.configurationRef(),Phase.FAILED,state.context(),Optional.empty()));
        return WorkspaceResourceExecution.Outcome.FAILED;
    }

    /** Filesystem-only reconstruction; historical setup is not current execution authority. */
    public ManagedWorkspaceCommandConfiguration openPrepared(WorkspaceTarget target) throws IOException {
        if(!target.executionDomainRef().equals(executionDomainRef)||!target.storeId().equals(store.storeId().toString()))throw invalid();
        Path catalog=store.resourceDataDirectory().resolve("catalog-v10/sessions").resolve(ProductSessionIdentity.storageKey(target.sessionRef()));
        var plan=WorkspaceResourceDocuments.readPlan(ProductStoreLifecycle.read(catalog.resolve("resource-plan.json"),WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
        plan.requireLayout(store.resourceDataDirectory());
        if(!plan.ownerSessionId().equals(ProductSessionIdentity.alias(target.sessionRef()))||!plan.storeId().toString().equals(target.storeId())
                ||!plan.resourceOperationId().toString().equals(target.resourceOperationId())
                ||!target.planDigest().equals("sha256:"+WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(plan))))throw invalid();
        byte[] metadata=ProductStoreLifecycle.read(catalog.resolve("metadata.json"),WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        WorkspaceResourcePreparation.requireMetadataBinding(metadata,plan,target.planDigest().substring(7));
        var relation=WorkspaceResourceDocuments.object(WorkspaceResourceDocuments.read(metadata,WorkspaceResourcePlan.MAX_DOCUMENT_BYTES),"resourceRelation");
        if(!WorkspaceResourceDocuments.string(relation,"workspacePreparation").equals("READY"))throw invalid();
        Path operation=store.resourceDataDirectory().resolve("resources").resolve(plan.ownerKey()).resolve("operations").resolve(plan.resourceOperationId().toString());
        var group=WorkspaceResourceGroup.read(operation.resolve("group.json"));requireGroup(group.identity(),plan);
        requireMaterializedGroup(group.identity(), WorkspaceResourceGroup.Phase.SETTLED_TERMINAL);
        State state=read(group.identity());requireTarget(state,target);if(state.phase()!=Phase.READY)throw invalid();
        var oci=oci(group.identity(),plan);
        var runner=CommandRunner.openPreparedOci(oci,Base64.getDecoder().decode(state.receipt().orElseThrow()));
        return new ManagedWorkspaceCommandConfiguration(runner,oci.executionHome(),oci.executionTemporaryDirectory(),
                configuration.shellEnabled(),configuration.projectBuildSystem(),configuration.maximumDuration(),configuration.environment());
    }

    private static void requireMaterializedGroup(WorkspaceResourceGroup.Identity group,
            WorkspaceResourceGroup.Phase phase)throws IOException {
        var current=WorkspaceResourceGroup.read(group.groupPath());
        if(!current.identity().equals(group)||current.phase()!=phase)throw invalid();
        var attempt=WorkspaceResourceGroup.requireAttempt(group,
                WorkspaceResourceAttempt.read(group.operationDirectory().resolve("attempt.json")));
        if(attempt.phase()!=WorkspaceResourceAttempt.Phase.SETTLED
                ||attempt.observedResult().filter(result->result.outcome().equals("SUCCESS")
                        &&"TARGET_MATERIALIZED".equals(result.facts().get("phase"))).isEmpty())throw invalid();
    }

    private void requireGroup(WorkspaceResourceGroup.Identity group,WorkspaceResourcePlan plan){
        if(!group.dataDirectory().equals(store.resourceDataDirectory())||!group.storeId().equals(store.storeId())
                ||!group.resourceOperationId().equals(plan.resourceOperationId())||!group.ownerSessionId().equals(plan.ownerSessionId())
                ||!group.planDigest().equals(WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(plan)))
                ||!group.commandSetupRef().equals(configurationReference())||group.action()!=WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE
                ||!group.requiredWorkspaces().equals(WorkspaceResourceGroup.required(plan,group.action())))throw invalid();
    }
    private CommandRunner.OciConfiguration oci(WorkspaceResourceGroup.Identity group,WorkspaceResourcePlan plan){
        Path root=statePath(group).getParent();
        return new CommandRunner.OciConfiguration(configuration.runtimeExecutable(),configuration.imageDigestReference(),configuration.platform(),
                configuration.containerWorkspacePath(),plan.executionWorkspace(),root.resolve("execution-home"),root.resolve("execution-tmp"),
                root.resolve("execution-control"),configuration.resources());
    }
    private record State(WorkspaceTarget target,String groupDigest,String configurationRef,Phase phase,Optional<String> context,Optional<String> receipt) {}
    private static Path statePath(WorkspaceResourceGroup.Identity group){return group.operationDirectory().resolve("command-setup").resolve(group.groupId().toString()).resolve("setup.json");}
    private static byte[] encode(State state){
        var target=state.target();var fields=new LinkedHashMap<String,Object>();fields.put("schema","cfa.resource-command-setup/1");
        fields.put("scope",target.sessionRef().scope());fields.put("sessionId",target.sessionRef().sessionId());fields.put("storeId",target.storeId());
        fields.put("resourceOperationId",target.resourceOperationId());fields.put("planDigest",target.planDigest());fields.put("executionDomainRef",target.executionDomainRef());
        fields.put("groupDigest",state.groupDigest());fields.put("configurationRef",state.configurationRef());fields.put("phase",state.phase().name());
        state.context().ifPresent(value->fields.put("context",value));state.receipt().ifPresent(value->fields.put("receipt",value));
        return WorkspaceResourceDocuments.encode(fields,MAX_BYTES);
    }
    private static State read(WorkspaceResourceGroup.Identity group)throws IOException{
        Path path=statePath(group);if(!path.toRealPath().equals(path))throw invalid();
        byte[] bytes=ProductStoreLifecycle.read(path,MAX_BYTES);var n=WorkspaceResourceDocuments.read(bytes,MAX_BYTES);
        var target=new WorkspaceTarget(io.github.ohyusu.longo.api.session.SessionRef.of(text(n,"scope"),text(n,"sessionId")),
                text(n,"storeId"),text(n,"resourceOperationId"),text(n,"planDigest"),text(n,"executionDomainRef"));
        State state=new State(target,text(n,"groupDigest"),text(n,"configurationRef"),Phase.valueOf(text(n,"phase")),
                n.has("context")?Optional.of(text(n,"context")):Optional.empty(),n.has("receipt")?Optional.of(text(n,"receipt")):Optional.empty());
        if(!Arrays.equals(bytes,encode(state))||!state.groupDigest().equals(group.digest())
                ||!group.commandSetupRef().equals(Optional.of(state.configurationRef()))
                ||!target.storeId().equals(group.storeId().toString())||!target.resourceOperationId().equals(group.resourceOperationId().toString())
                ||!target.planDigest().equals("sha256:"+group.planDigest())||!ProductSessionIdentity.alias(target.sessionRef()).equals(group.ownerSessionId())
                ||state.phase()==Phase.PREPARED&&state.context().isPresent()
                ||(state.phase()==Phase.ENTERED||state.phase()==Phase.READY)&&state.context().isEmpty()
                ||(state.phase()==Phase.READY)!=state.receipt().isPresent())throw invalid();
        requireMaterials(state);
        return state;
    }
    private static void requireTarget(State state,WorkspaceTarget target){if(!state.target().equals(target))throw invalid();}

    private static byte[] material(String encoded) {
        byte[] decoded=Base64.getDecoder().decode(encoded);
        if(decoded.length==0||decoded.length>65_536||!Base64.getEncoder().encodeToString(decoded).equals(encoded))throw invalid();
        return decoded;
    }

    private static void requireMaterials(State state)throws IOException {
        if(state.context().isPresent())material(state.context().orElseThrow());
        if(state.phase()==Phase.READY)CommandRunner.requireMatchingOciSetup(
                material(state.context().orElseThrow()),material(state.receipt().orElseThrow()));
    }

    private static void transition(WorkspaceResourceGroup.Identity group,State expected,State next)throws IOException{
        if(!read(group).equals(expected)||!next.target().equals(expected.target())
                ||!next.groupDigest().equals(expected.groupDigest())
                ||!next.configurationRef().equals(expected.configurationRef()))throw invalid();
        boolean valid=switch(expected.phase()){
            case PREPARED -> next.phase()==Phase.ENTERED&&next.context().isPresent()&&next.receipt().isEmpty()
                    ||next.phase()==Phase.FAILED&&next.context().isEmpty()&&next.receipt().isEmpty();
            case ENTERED -> next.context().equals(expected.context())
                    &&(next.phase()==Phase.READY&&next.receipt().isPresent()
                            ||next.phase()==Phase.FAILED&&next.receipt().isEmpty());
            case READY,FAILED -> false;
        };
        if(!valid)throw invalid();
        requireMaterials(next);
        byte[] bytes=encode(next);
        OwnerPrivateStateFiles.atomicReplace(statePath(group),"Original OCI setup",out->out.write(bytes));
    }
    static WorkspaceResourceExecution.Outcome confirmSettled(WorkspaceResourceGroup.Identity group)throws IOException{
        State state=read(group);
        if(state.phase()!=Phase.READY&&state.phase()!=Phase.FAILED)throw invalid();
        try(var channel=FileChannel.open(statePath(group),StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){channel.force(true);}
        OwnerPrivateStateFiles.forceDirectory(statePath(group).getParent());
        return state.phase()==Phase.READY?WorkspaceResourceExecution.Outcome.READY:WorkspaceResourceExecution.Outcome.FAILED;
    }
    static boolean isSetupFailure(WorkspaceResourceGroup.Identity group)throws IOException{
        return Files.exists(statePath(group),LinkOption.NOFOLLOW_LINKS)&&read(group).phase()==Phase.FAILED;
    }
    private static String text(tools.jackson.databind.JsonNode n,String key){return WorkspaceResourceDocuments.string(n,key);}
    private static IllegalStateException invalid(){return new IllegalStateException("workspace.original-command-setup-invalid");}
}
