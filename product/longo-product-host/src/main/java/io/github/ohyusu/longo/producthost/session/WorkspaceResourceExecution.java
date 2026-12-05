package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Same-operation resource advancement. W is held across one fixed worker action and independent settlement. */
final class WorkspaceResourceExecution {
    enum Outcome { SNAPSHOT_IMPORTED, READY, FAILED, RETRY_SAME, RECONCILE }
    record Result(Outcome outcome, Optional<Throwable> diagnostic) {}
    record RuntimeBinding(String workerBuildDigest,String policyDigest,String platformBinding) {
        RuntimeBinding {
            WorkspaceResourcePlan.digest(workerBuildDigest);WorkspaceResourcePlan.digest(policyDigest);
            WorkspaceResourcePlan.plain(platformBinding,1024);
        }
    }
    /** Installed fixed worker only. Implementations cannot infer settlement from exit, kill or stdout. */
    interface FixedWorker {
        RuntimeBinding binding();
        void execute(Path originalAttempt,UUID expectedAttempt);
        void revokeAndSettle(Path originalAttempt,UUID expectedAttempt);
        void verifyReady(Path originalAttempt,UUID expectedAttempt,WorkspaceResourcePlan plan,WorkspaceResourceAttempt.ObservedResult observed);
    }
    interface CommandSetup {
        CommandSetup NONE = new CommandSetup() {
            public Optional<String> configurationReference() { return Optional.empty(); }
            public void initialize(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group) { }
            public Outcome settle(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group) { return Outcome.READY; }
        };
        Optional<String> configurationReference();
        void initialize(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group) throws IOException;
        Outcome settle(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group) throws IOException;
    }
    private final ProductResourceStore store;
    private final WorkspaceResourceAdmission.CurrentResourceAccess access;
    private final FixedWorker worker;
    private final CommandSetup commandSetup;
    WorkspaceResourceExecution(ProductResourceStore store,WorkspaceResourceAdmission.CurrentResourceAccess access,FixedWorker worker) {
        this(store,access,worker,CommandSetup.NONE);
    }
    WorkspaceResourceExecution(ProductResourceStore store,WorkspaceResourceAdmission.CurrentResourceAccess access,FixedWorker worker,CommandSetup commandSetup) {
        this.store=Objects.requireNonNull(store);this.access=Objects.requireNonNull(access);this.worker=Objects.requireNonNull(worker);
        this.commandSetup=Objects.requireNonNull(commandSetup);
    }

    /** Pure observation under the original resource control; never acquires W or advances an attempt. */
    static Optional<ProductSessionService.WorkspacePreparationFailure> readPreparationFailure(
            ProductResourceStore store, WorkspaceResourcePreparation.CommittedResourcePlan committed,
            ProductSessionCatalog.WorkspacePreparation preparation) throws IOException {
        return store.withResourceControl(committed, () -> {
            var plan = committed.plan();
            Path operation = WorkspaceResourceGroup.operationDirectory(store.resourceDataDirectory(),
                    plan.ownerKey(), plan.resourceOperationId(), Optional.empty());
            Path groupPath = operation.resolve("group.json");
            if (Files.notExists(groupPath, LinkOption.NOFOLLOW_LINKS)) {
                if (preparation == ProductSessionCatalog.WorkspacePreparation.FAILED)
                    throw new IllegalStateException("Failed preparation has no current resource group");
                return Optional.empty();
            }
            var group = WorkspaceResourceGroup.read(groupPath);
            var identity = group.identity();
            if (!identity.dataDirectory().equals(store.resourceDataDirectory())
                    || !identity.storeId().equals(plan.storeId())
                    || !identity.ownerSessionId().equals(plan.ownerSessionId())
                    || !identity.ownerKey().equals(plan.ownerKey())
                    || !identity.resourceOperationId().equals(plan.resourceOperationId())
                    || !identity.planDigest().equals(committed.digest())
                    || identity.action() == WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF
                    || identity.deliveryAuthority().isPresent()
                    || !identity.requiredWorkspaces().equals(WorkspaceResourceGroup.required(plan, identity.action())))
                throw new IllegalStateException("Current preparation group differs from original resource");
            // A replacement PREPARING/RETAINED group supersedes any older failed attempt on disk.
            if (group.phase() != WorkspaceResourceGroup.Phase.SETTLED_TERMINAL) return Optional.empty();
            var attempt = WorkspaceResourceGroup.requireAttempt(group.identity(), WorkspaceResourceAttempt.read(operation.resolve("attempt.json")));
            var binding = attempt.binding();
            if (attempt.phase() != WorkspaceResourceAttempt.Phase.SETTLED)
                throw new IllegalStateException("Current preparation attempt lacks original settlement");
            if (attempt.observedResult().isEmpty()
                    || !attempt.observedResult().orElseThrow().outcome().equals("FAILED")) return Optional.empty();
            Object originalReason = attempt.observedResult().orElseThrow().facts().get("reason");
            var reason = "session.git-volume-space-budget".equals(originalReason)
                    ? ProductSessionService.WorkspacePreparationFailureReason.VOLUME_SPACE_BUDGET_EXCEEDED
                    : ProductSessionService.WorkspacePreparationFailureReason.PREPARATION_FAILED;
            return Optional.of(new ProductSessionService.WorkspacePreparationFailure(
                    binding.resourceOperationId(), binding.attemptId(), reason));
        });
    }

    Result advance(WorkspaceResourcePreparation.CommittedResourcePlan committed) {
        Objects.requireNonNull(committed);
        access.requirePreparation(committed.creation().session(),committed.plan());
        Path operation=store.resourceDataDirectory().resolve("resources").resolve(committed.plan().ownerKey())
                .resolve("operations").resolve(committed.plan().resourceOperationId().toString());
        Outcome confirmedOutcome=null;
        try {
            Optional<WorkspaceResourceGroup.State> prior=Files.exists(operation.resolve("group.json"),LinkOption.NOFOLLOW_LINKS)
                    ?Optional.of(WorkspaceResourceGroup.read(operation.resolve("group.json"))):Optional.empty();
            WorkspaceResourceAttempt.Action selectedAction=prior.map(g->g.identity().action()).orElse(WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT);
            boolean replaceTerminal=false;
            if(prior.isPresent()&&prior.orElseThrow().phase()==WorkspaceResourceGroup.Phase.SETTLED_TERMINAL){
                var old=prior.orElseThrow();
                Outcome terminal;
                try(var oldNative=store.acquireResourceGroup(committed,old.identity().action(),Optional.of(old.identity()))){
                    terminal=terminalOutcome(operation,old.identity());
                    if(terminal==Outcome.SNAPSHOT_IMPORTED)WorkspaceResourcePreparation.writeExact(operation.resolve("snapshot-group.json"),WorkspaceResourceGroup.encode(old));
                    oldNative.release(old.identity());
                }
                if(terminal==Outcome.READY)return new Result(Outcome.READY,Optional.empty());
                if(terminal==Outcome.FAILED&&old.identity().commandSetupRef().isPresent()
                        &&ManagedWorkspaceCommandSetup.isSetupFailure(old.identity()))return new Result(Outcome.FAILED,Optional.empty());
                if(terminal==Outcome.SNAPSHOT_IMPORTED){
                    WorkspaceResourceAttempt.requireImportedClosure(operation.resolve("attempt.json"),committed.plan());
                    selectedAction=WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE;
                }
                replaceTerminal=true;
            }
            final WorkspaceResourceAttempt.Action action=selectedAction;
            final boolean newGroupAfterTerminal=replaceTerminal;
            final Optional<WorkspaceResourceGroup.State> originalPrior=prior;
            try(var nativeGroup=store.acquireResourceGroup(committed,action,newGroupAfterTerminal?Optional.empty():prior.map(WorkspaceResourceGroup.State::identity))) {
                WorkspaceResourceGroup.State group=store.withResourceControl(committed,()->{
                    access.requirePreparation(committed.creation().session(),committed.plan());
                    makeOperationDirectories(operation);
                    if(Files.exists(operation.resolve("group.json"),LinkOption.NOFOLLOW_LINKS)){
                        var existing=requireOriginalGroup(committed,WorkspaceResourceGroup.read(operation.resolve("group.json")));
                        if(!newGroupAfterTerminal)return existing;
                        if(!originalPrior.orElseThrow().equals(existing)||existing.phase()!=WorkspaceResourceGroup.Phase.SETTLED_TERMINAL)
                            throw new IllegalStateException("Original terminal group changed");
                        requireClaimsReleased(existing.identity());
                    }
                    var identity=new WorkspaceResourceGroup.Identity(store.resourceDataDirectory(),committed.plan().storeId(),committed.plan().ownerSessionId(),
                            committed.plan().ownerKey(),committed.plan().resourceOperationId(),committed.digest(),UUID.randomUUID(),UUID.randomUUID(),action,
                            WorkspaceResourceGroup.required(committed.plan(),action),Optional.empty(),
                            action==WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE?commandSetup.configurationReference():Optional.empty());
                    return newGroupAfterTerminal
                            ? WorkspaceResourceGroup.beginNext(originalPrior.orElseThrow(), identity)
                            : WorkspaceResourceGroup.begin(identity);
                });
                nativeGroup.requireHeld(group.identity());
                nativeGroup.retain(group.identity());
                if(group.phase()==WorkspaceResourceGroup.Phase.PREPARING){
                    if(group.identity().commandSetupRef().isPresent()){
                        Path previousAttempt=operation.resolve("attempt.json");
                        if(Files.exists(previousAttempt,LinkOption.NOFOLLOW_LINKS)){
                            var previous=WorkspaceResourceAttempt.read(previousAttempt);
                            if(previous.binding().groupId().equals(group.identity().groupId())||previous.phase()!=WorkspaceResourceAttempt.Phase.SETTLED)
                                throw new IllegalStateException("Preparing resource group already has an unsettled worker");
                        }
                        access.requirePreparation(committed.creation().session(),committed.plan());
                        commandSetup.initialize(committed,group.identity());
                    }
                    var preparing = group;
                    group = store.withResourceControl(committed, () ->
                            WorkspaceResourceGroup.transition(preparing, WorkspaceResourceGroup.Phase.RETAINED));
                }
                Path attemptPath=operation.resolve("attempt.json");
                Optional<WorkspaceResourceAttempt.State> priorAttempt=Files.exists(attemptPath,LinkOption.NOFOLLOW_LINKS)
                        ?Optional.of(WorkspaceResourceAttempt.read(attemptPath)):Optional.empty();
                boolean replacingSettledAttempt=priorAttempt.isPresent()&&!priorAttempt.orElseThrow().binding().attemptId().equals(group.identity().attemptId());
                if(replacingSettledAttempt&&priorAttempt.orElseThrow().phase()!=WorkspaceResourceAttempt.Phase.SETTLED)
                    throw new IllegalStateException("Original worker is not settled");
                boolean newAttempt=priorAttempt.isEmpty()||replacingSettledAttempt;
                WorkspaceResourceGroup.State exactGroup=group;
                WorkspaceResourceAttempt.State attempt=store.withResourceControl(committed,()->{
                    access.requirePreparation(committed.creation().session(),committed.plan());
                    if(!newAttempt){
                        var original=WorkspaceResourceGroup.requireAttempt(exactGroup.identity(),WorkspaceResourceAttempt.read(attemptPath));
                        requireRuntime(original.binding());return original;
                    }
                    Path gate=operation.resolve("execution.lock");
                    UUID gateId;
                    if(!Files.exists(gate,LinkOption.NOFOLLOW_LINKS)){
                        gateId=UUID.randomUUID();byte[] bytes=gateId.toString().getBytes(StandardCharsets.US_ASCII);
                        try(var channel=FileChannel.open(gate,Set.of(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),
                                ProductStoreLifecycle.privateAttributes(operation,false))){ByteBuffer buffer=ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);}
                        OwnerPrivateStateFiles.forceDirectory(operation);
                    } else gateId=UUID.fromString(new String(ProductStoreLifecycle.read(gate,64),StandardCharsets.US_ASCII));
                    var i=exactGroup.identity();var runtime=worker.binding();
                    var binding=new WorkspaceResourceAttempt.Binding(i.storeId(),i.ownerSessionId(),i.ownerKey(),i.resourceOperationId(),i.planDigest(),
                            i.groupId(),i.digest(),i.attemptId(),i.action(),gateId,WorkspaceResourceAttempt.fileIdentity(gate),runtime.workerBuildDigest(),runtime.policyDigest(),runtime.platformBinding());
                    var prepared=new WorkspaceResourceAttempt.State(binding,WorkspaceResourceAttempt.Phase.PREPARED,Optional.empty(),Optional.empty());
                    return prepared;
                });
                if(newAttempt){
                    // W→gate only: no T/P remains held while the original gate is acquired.
                    OwnerPrivateStateFiles.withExistingLock(operation.resolve("execution.lock"),"Original resource gate",()->{
                        byte[] bytes=WorkspaceResourceAttempt.encode(attempt);
                        if(replacingSettledAttempt){
                            if(!WorkspaceResourceAttempt.read(attemptPath).equals(priorAttempt.orElseThrow()))throw new IllegalStateException("Original settled attempt changed");
                            OwnerPrivateStateFiles.atomicReplace(attemptPath,"Original next resource attempt",out->out.write(bytes));
                        }else WorkspaceResourcePreparation.writeExact(attemptPath,bytes);
                        return null;
                    });
                }
                Throwable diagnostic=null;
                // Existing PREPARED may already have a late launch: revoke it, never dispatch a duplicate.
                if(newAttempt){
                    try{worker.execute(attemptPath,attempt.binding().attemptId());}
                    catch(RuntimeException|Error failure){diagnostic=failure;}
                }
                try{worker.revokeAndSettle(attemptPath,attempt.binding().attemptId());}
                catch(RuntimeException|Error failure){if(diagnostic==null)diagnostic=failure;else if(diagnostic!=failure)diagnostic.addSuppressed(failure);}
                WorkspaceResourceAttempt.State settled=WorkspaceResourceGroup.requireAttempt(group.identity(),WorkspaceResourceAttempt.read(attemptPath));
                if(settled.phase()!=WorkspaceResourceAttempt.Phase.SETTLED)return new Result(Outcome.RECONCILE,Optional.ofNullable(diagnostic));
                Outcome outcome;
                if(settled.observedResult().isEmpty())outcome=Outcome.RETRY_SAME;
                else if(settled.observedResult().orElseThrow().outcome().equals("FAILED")){
                    store.publishResourceOutcome(committed,settled,false);outcome=Outcome.FAILED;
                } else if(group.identity().action()==WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT){
                    writeCompletion(operation.resolve("snapshot-imported.json"),settled);outcome=Outcome.SNAPSHOT_IMPORTED;
                } else {
                    worker.verifyReady(attemptPath,settled.binding().attemptId(),committed.plan(),settled.observedResult().orElseThrow());
                    access.requirePreparation(committed.creation().session(),committed.plan());
                    outcome=commandSetup.settle(committed,group.identity());
                    if(outcome==Outcome.RECONCILE)return new Result(outcome,Optional.ofNullable(diagnostic));
                    if(outcome!=Outcome.READY&&outcome!=Outcome.FAILED)throw new IllegalStateException("Invalid command setup outcome");
                    store.publishResourceOutcome(committed,settled,outcome==Outcome.READY);
                    if(outcome==Outcome.READY)writeCompletion(operation.resolve("target-materialized.json"),settled);
                }
                confirmedOutcome=outcome;
                store.withResourceControl(committed,()->{
                    var terminal = WorkspaceResourceGroup.transition(exactGroup, WorkspaceResourceGroup.Phase.SETTLED_TERMINAL);
                    if(outcome==Outcome.SNAPSHOT_IMPORTED)WorkspaceResourcePreparation.writeExact(operation.resolve("snapshot-group.json"),WorkspaceResourceGroup.encode(terminal));
                    return null;
                });
                nativeGroup.release(group.identity());
                return new Result(outcome,Optional.ofNullable(diagnostic));
            }
        } catch(IOException|RuntimeException failure){return new Result(confirmedOutcome==null?Outcome.RECONCILE:confirmedOutcome,Optional.of(failure));}
    }

    private void requireRuntime(WorkspaceResourceAttempt.Binding original){
        var current=worker.binding();
        if(!original.workerBuildDigest().equals(current.workerBuildDigest())||!original.policyDigest().equals(current.policyDigest())
                ||!original.platformBinding().equals(current.platformBinding()))throw new IllegalStateException("Original worker runtime is unavailable");
    }
    private static void requireClaimsReleased(WorkspaceResourceGroup.Identity original)throws IOException{
        Path authority=ProductWorkspaceOccupancy.authorityDirectory();
        OwnerPrivateStateFiles.withLock(authority.resolve("inventory.lock"),"Workspace inventory lock",()->{
            for(Path workspace:original.requiredWorkspaces()){
                var claim=WorkspaceResourceGroup.readClaim(ProductWorkspaceOccupancy.lockPath(authority,workspace));
                if(claim.isPresent()&&claim.orElseThrow().group().equals(original))throw new IllegalStateException("Original terminal claims remain");
            }
            return null;
        });
    }

    private WorkspaceResourceGroup.State requireOriginalGroup(WorkspaceResourcePreparation.CommittedResourcePlan committed,WorkspaceResourceGroup.State group){
        var i=group.identity();if(!i.storeId().equals(committed.plan().storeId())||!i.ownerSessionId().equals(committed.plan().ownerSessionId())
                ||!i.resourceOperationId().equals(committed.plan().resourceOperationId())||!i.planDigest().equals(committed.digest()))throw new IllegalStateException("Resource group changed");
        if(group.phase()!=WorkspaceResourceGroup.Phase.SETTLED_TERMINAL&&i.action()==WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE
                &&!i.commandSetupRef().equals(commandSetup.configurationReference()))throw new IllegalStateException("Original command setup configuration is unavailable");return group;
    }
    private static void writeCompletion(Path target,WorkspaceResourceAttempt.State settled)throws IOException{
        WorkspaceResourcePreparation.writeExact(target,WorkspaceResourceAttempt.encode(settled));
    }
    private static Outcome terminalOutcome(Path operation,WorkspaceResourceGroup.Identity group)throws IOException{
        var attempt=WorkspaceResourceAttempt.read(operation.resolve("attempt.json"));
        WorkspaceResourceGroup.requireAttempt(group,attempt);
        if(attempt.phase()!=WorkspaceResourceAttempt.Phase.SETTLED)throw new IllegalStateException("Terminal group has no settlement");
        if(attempt.observedResult().isEmpty())return Outcome.RETRY_SAME;
        if(attempt.observedResult().orElseThrow().outcome().equals("FAILED"))return Outcome.FAILED;
        if(group.commandSetupRef().isPresent())return ManagedWorkspaceCommandSetup.confirmSettled(group);
        return group.action()==WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT?Outcome.SNAPSHOT_IMPORTED:Outcome.READY;
    }
    private void makeOperationDirectories(Path operation)throws IOException{
        Path resources=store.resourceDataDirectory().resolve("resources");
        for(Path path:List.of(operation.getParent().getParent(),operation.getParent(),operation)){
            if(!path.startsWith(resources))throw new IllegalArgumentException("Resource operation escaped store");
            if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(path,ProductStoreLifecycle.privateAttributes(path.getParent(),true));
            if(!path.toRealPath().equals(path)||!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))throw new IllegalStateException("Resource control directory changed");
            OwnerPrivateStateFiles.requirePrivate(path,"Resource control directory");OwnerPrivateStateFiles.forceDirectory(path);OwnerPrivateStateFiles.forceDirectory(path.getParent());
        }
    }
}
