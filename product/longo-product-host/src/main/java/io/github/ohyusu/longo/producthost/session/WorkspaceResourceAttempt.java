package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Shared fixed worker/Host attempt protocol. An observed result never constitutes settlement. */
final class WorkspaceResourceAttempt {
    enum Action { SNAPSHOT_IMPORT, TARGET_MATERIALIZE, DELIVERY_IMPORT_AND_FF }
    enum Phase { PREPARED, ENTERED, REVOKED, SETTLED }
    record Binding(UUID storeId, SessionId ownerSessionId, String ownerKey, UUID resourceOperationId,
            String planDigest, UUID groupId, String groupDigest, UUID attemptId, Action action,
            UUID gateId, String gateFileIdentity, String workerBuildDigest, String policyDigest, String platformBinding,
            Optional<WorkspaceResourceDeliveryAuthority> deliveryAuthority) {
        Binding(UUID storeId,SessionId ownerSessionId,String ownerKey,UUID resourceOperationId,String planDigest,
                UUID groupId,String groupDigest,UUID attemptId,Action action,UUID gateId,String gateFileIdentity,
                String workerBuildDigest,String policyDigest,String platformBinding) {
            this(storeId,ownerSessionId,ownerKey,resourceOperationId,planDigest,groupId,groupDigest,attemptId,action,
                    gateId,gateFileIdentity,workerBuildDigest,policyDigest,platformBinding,Optional.empty());
        }
        Binding {
            Objects.requireNonNull(storeId);Objects.requireNonNull(ownerSessionId);Objects.requireNonNull(resourceOperationId);
            Objects.requireNonNull(groupId);Objects.requireNonNull(attemptId);Objects.requireNonNull(action);Objects.requireNonNull(gateId);Objects.requireNonNull(deliveryAuthority);
            if((action==Action.DELIVERY_IMPORT_AND_FF)!=deliveryAuthority.isPresent()
                    ||deliveryAuthority.isPresent()&&!deliveryAuthority.orElseThrow().resourcePlanDigest().equals(planDigest))throw invalid();
            if(!SessionStorageKey.of(ownerSessionId).equals(ownerKey))throw invalid();
            WorkspaceResourcePlan.digest(planDigest);WorkspaceResourcePlan.digest(groupDigest);
            WorkspaceResourcePlan.digest(workerBuildDigest);WorkspaceResourcePlan.digest(policyDigest);
            WorkspaceResourcePlan.plain(gateFileIdentity,1024);WorkspaceResourcePlan.plain(platformBinding,1024);
        }
    }
    record ObservedResult(String outcome, Map<String,Object> facts) {
        ObservedResult {
            if(!Set.of("SUCCESS","FAILED").contains(outcome))throw invalid();
            var canonical = new TreeMap<String,Object>();
            Objects.requireNonNull(facts).forEach((key,value) -> {
                if (key == null) throw invalid();
                // The persistent fact grammar is string, signed integer or boolean.
                if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
                    canonical.put(key, ((Number)value).longValue());
                } else if (value instanceof String || value instanceof Boolean) {
                    canonical.put(key, value);
                } else {
                    throw invalid();
                }
            });
            facts=Collections.unmodifiableMap(canonical);
            WorkspaceResourceDocuments.encode(facts,32*1024);
        }
    }
    record State(Binding binding,Phase phase,Optional<String> enteredDomainIdentity,Optional<ObservedResult> observedResult) {
        State {
            Objects.requireNonNull(binding);Objects.requireNonNull(phase);Objects.requireNonNull(enteredDomainIdentity);Objects.requireNonNull(observedResult);
            enteredDomainIdentity.ifPresent(value->WorkspaceResourcePlan.plain(value,1024));
            if((phase==Phase.PREPARED && (enteredDomainIdentity.isPresent()||observedResult.isPresent()))
                    ||(phase==Phase.ENTERED&&enteredDomainIdentity.isEmpty())
                    ||(observedResult.isPresent()&&enteredDomainIdentity.isEmpty()))throw invalid();
        }
        State entered(String domain) {
            if(phase!=Phase.PREPARED)throw invalid();return new State(binding,Phase.ENTERED,Optional.of(domain),Optional.empty());
        }
        State observed(ObservedResult result) {
            if(phase!=Phase.ENTERED||observedResult.isPresent())throw invalid();return new State(binding,phase,enteredDomainIdentity,Optional.of(result));
        }
        State revoked() {
            if(phase!=Phase.PREPARED&&phase!=Phase.ENTERED)throw invalid();
            return new State(binding,Phase.REVOKED,enteredDomainIdentity,observedResult);
        }
        State settled() {
            if(phase!=Phase.REVOKED)throw invalid();return new State(binding,Phase.SETTLED,enteredDomainIdentity,observedResult);
        }
    }
    record Grant(Path dataDirectory,Path attemptPath,Path gatePath,State state,WorkspaceResourcePlan plan,WorkspaceResourceGroup.State group) {}

    static Path dataDirectory(Path attemptPath) {
        Path path=WorkspaceResourcePlan.absolute(attemptPath);
        if(!path.getFileName().toString().equals("attempt.json"))throw invalid();
        for(int i=0;i<5;i++){path=path.getParent();if(path==null)throw invalid();}return path;
    }
    static Path operationDirectory(Path data,Binding binding) {
        return WorkspaceResourceGroup.operationDirectory(data,binding.ownerKey,binding.resourceOperationId,binding.deliveryAuthority);
    }
    static State read(Path path) throws IOException { return readDocument(path,path); }
    private static State readDocument(Path path,Path originalPath) throws IOException {
        if(!path.toRealPath().equals(path))throw invalid();
        byte[] bytes=ProductStoreLifecycle.read(path,64*1024);var n=WorkspaceResourceDocuments.read(bytes,64*1024);
        var b=WorkspaceResourceDocuments.object(n,"binding");
        var binding=new Binding(uuid(b,"storeId"),SessionId.of(WorkspaceResourceDocuments.exact(b.get("ownerSessionId"))),
                text(b,"ownerKey"),uuid(b,"resourceOperationId"),text(b,"planDigest"),uuid(b,"groupId"),text(b,"groupDigest"),uuid(b,"attemptId"),
                Action.valueOf(text(b,"action")),uuid(b,"gateId"),text(b,"gateFileIdentity"),text(b,"workerBuildDigest"),text(b,"policyDigest"),text(b,"platformBinding"),
                b.has("deliveryAuthority")?Optional.of(WorkspaceResourceDeliveryAuthority.read(WorkspaceResourceDocuments.encode(b.get("deliveryAuthority"),WorkspaceResourceDeliveryAuthority.MAX_DOCUMENT_BYTES))):Optional.empty());
        Optional<String> domain=n.has("enteredDomainIdentity")?Optional.of(text(n,"enteredDomainIdentity")):Optional.empty();
        Optional<ObservedResult> observed=Optional.empty();
        if(n.has("observedResult")){
            var result=WorkspaceResourceDocuments.object(n,"observedResult");var facts=WorkspaceResourceDocuments.object(result,"facts");
            var decoded=new LinkedHashMap<String,Object>();for(var property:facts.properties()){
                var value=property.getValue();Object scalar;
                if(value.isString())scalar=value.stringValue();else if(value.isIntegralNumber()&&value.canConvertToLong())scalar=value.longValue();
                else if(value.isBoolean())scalar=value.booleanValue();else throw invalid();decoded.put(property.getKey(),scalar);
            }
            observed=Optional.of(new ObservedResult(text(result,"outcome"),decoded));
        }
        var state=new State(binding,Phase.valueOf(text(n,"phase")),domain,observed);
        if(!operationDirectory(dataDirectory(originalPath),binding).resolve("attempt.json").equals(originalPath)||!Arrays.equals(bytes,encode(state)))throw invalid();return state;
    }
    static ObservedResult requireImportedClosure(Path currentAttemptPath,WorkspaceResourcePlan plan) throws IOException {
        Path operation=currentAttemptPath.getParent();
        State imported=readDocument(operation.resolve("snapshot-imported.json"),currentAttemptPath);
        var b=imported.binding;
        var group=WorkspaceResourceGroup.readSnapshot(operation);
        WorkspaceResourceGroup.requireAttempt(group.identity(),imported);
        if(imported.phase!=Phase.SETTLED||b.action!=Action.SNAPSHOT_IMPORT||imported.observedResult.isEmpty()
                ||!imported.observedResult.orElseThrow().outcome.equals("SUCCESS")
                ||!"SNAPSHOT_IMPORTED".equals(imported.observedResult.orElseThrow().facts.get("phase"))
                ||!b.storeId.equals(plan.storeId())||!b.ownerSessionId.equals(plan.ownerSessionId())
                ||!b.resourceOperationId.equals(plan.resourceOperationId())
                ||!b.planDigest.equals(WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(plan)))
                ||group.phase()!=WorkspaceResourceGroup.Phase.SETTLED_TERMINAL
                ||!group.identity().requiredWorkspaces().equals(WorkspaceResourceGroup.required(plan,Action.SNAPSHOT_IMPORT)))throw invalid();
        return imported.observedResult.orElseThrow();
    }

    static byte[] encode(State state) {
        var b=state.binding;var fields=new LinkedHashMap<String,Object>();fields.put("protocolVersion",2);
        var binding=new LinkedHashMap<String,Object>();binding.put("storeId",b.storeId.toString());binding.put("ownerSessionId",WorkspaceResourceDocuments.text(b.ownerSessionId.value()));
        binding.put("ownerKey",b.ownerKey);binding.put("resourceOperationId",b.resourceOperationId.toString());binding.put("planDigest",b.planDigest);
        binding.put("groupId",b.groupId.toString());binding.put("groupDigest",b.groupDigest);binding.put("attemptId",b.attemptId.toString());binding.put("action",b.action.name());
        binding.put("gateId",b.gateId.toString());binding.put("gateFileIdentity",b.gateFileIdentity);binding.put("workerBuildDigest",b.workerBuildDigest);
        binding.put("policyDigest",b.policyDigest);binding.put("platformBinding",b.platformBinding);binding.put("lockBackend","JAVA_FILE_LOCK");
        b.deliveryAuthority.ifPresent(a->binding.put("deliveryAuthority",WorkspaceResourceDocuments.read(a.canonicalBytes(),WorkspaceResourceDeliveryAuthority.MAX_DOCUMENT_BYTES)));
        fields.put("binding",binding);fields.put("phase",state.phase.name());state.enteredDomainIdentity.ifPresent(value->fields.put("enteredDomainIdentity",value));
        state.observedResult.ifPresent(value->fields.put("observedResult",Map.of("outcome",value.outcome,"facts",value.facts)));
        return WorkspaceResourceDocuments.encode(fields,64*1024);
    }
    /** Requires the already held original gate; never opens or closes that gate inode. */
    static void transition(Path path,State expected,State next) throws IOException {
        if(!expected.binding.equals(next.binding)||!read(path).equals(expected))throw invalid();
        // Each edge changes exactly the facts owned by that transition. In
        // particular, revocation and settlement cannot create, drop or rewrite
        // an entered identity or an already observed worker result.
        boolean valid=switch(expected.phase){
            case PREPARED -> next.phase==Phase.ENTERED
                    ? next.enteredDomainIdentity.map(expected::entered).filter(next::equals).isPresent()
                    : next.equals(expected.revoked());
            case ENTERED -> next.phase==Phase.REVOKED
                    ? next.equals(expected.revoked())
                    : next.phase==Phase.ENTERED && expected.observedResult.isEmpty()
                            && next.observedResult.map(expected::observed).filter(next::equals).isPresent();
            case REVOKED -> next.equals(expected.settled());
            case SETTLED -> false;
        };
        if(!valid)throw invalid();byte[] bytes=encode(next);
        OwnerPrivateStateFiles.atomicReplace(path,"Original resource attempt",out->out.write(bytes));
    }
    static String fileIdentity(Path gate) throws IOException {
        OwnerPrivateStateFiles.requirePrivateRegularFile(gate,"Original resource gate");
        Object key=Files.readAttributes(gate,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS).fileKey();
        if(key==null)throw new IOException("Resource gate filesystem identity is unavailable");return key.toString();
    }
    /** Reads full original grant without acquiring W/T/P or creating any path. Worker calls again after its gate lock. */
    static Grant requireGrant(Path attemptPath,UUID expectedAttemptId) throws IOException {
        State state=read(attemptPath);Binding b=state.binding;
        if(!b.attemptId.equals(expectedAttemptId))throw new IllegalStateException("session.resource-attempt-stale");
        Path data=dataDirectory(attemptPath);Path gate=attemptPath.resolveSibling("execution.lock");
        if(!fileIdentity(gate).equals(b.gateFileIdentity))throw invalid();
        var descriptor=WorkspaceResourceDocuments.read(ProductStoreLifecycle.read(data.resolve("store.json"),128*1024),128*1024);
        if(!text(descriptor,"state").equals("ACTIVE")||!text(descriptor,"storeId").equals(b.storeId.toString())
                ||!text(descriptor,"canonicalDataDirectory").equals(data.toString()))throw invalid();
        Path originalPackage=data.resolve("catalog-v10/sessions").resolve(b.ownerKey);
        byte[] planBytes=ProductStoreLifecycle.read(originalPackage.resolve("resource-plan.json"),WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        WorkspaceResourcePlan plan=WorkspaceResourceDocuments.readPlan(planBytes);plan.requireLayout(data);
        if(!plan.storeId().equals(b.storeId)||!plan.ownerSessionId().equals(b.ownerSessionId)||!plan.resourceOperationId().equals(b.resourceOperationId)
                ||!WorkspaceResourceDocuments.digest(planBytes).equals(b.planDigest))throw invalid();
        byte[] metadata=ProductStoreLifecycle.read(originalPackage.resolve("metadata.json"),WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        WorkspaceResourcePreparation.requireMetadataBinding(metadata,plan,b.planDigest);
        if(b.deliveryAuthority.isPresent()){
            var authority=b.deliveryAuthority.orElseThrow();authority.validateAgainst(plan);
            byte[] originalAuthority=ProductStoreLifecycle.read(attemptPath.resolveSibling("delivery-authority.json"),WorkspaceResourceDeliveryAuthority.MAX_DOCUMENT_BYTES);
            if(!Arrays.equals(originalAuthority,authority.canonicalBytes())
                    ||!WorkspaceResourceDocuments.string(WorkspaceResourceDocuments.object(WorkspaceResourceDocuments.read(metadata,WorkspaceResourcePlan.MAX_DOCUMENT_BYTES),"resourceRelation"),"workspacePreparation").equals("READY"))throw invalid();
        }
        WorkspaceResourceGroup.State group=WorkspaceResourceGroup.read(attemptPath.resolveSibling("group.json"));
        var i=group.identity();
        WorkspaceResourceGroup.requireAttempt(i,state);
        if(group.phase()!=WorkspaceResourceGroup.Phase.RETAINED
                ||!i.requiredWorkspaces().equals(WorkspaceResourceGroup.required(plan,b.action,b.deliveryAuthority)))throw invalid();
        Path authority=ProductWorkspaceOccupancy.existingAuthorityDirectory();
        for(Path workspace:i.requiredWorkspaces()){
            var claim=WorkspaceResourceGroup.readClaim(ProductWorkspaceOccupancy.lockPath(authority,workspace));
            if(claim.isEmpty()||!claim.orElseThrow().group().equals(i))throw invalid();
        }
        return new Grant(data,attemptPath,gate,state,plan,group);
    }
    private static String text(tools.jackson.databind.JsonNode n,String key){return WorkspaceResourceDocuments.string(n,key);}
    private static UUID uuid(tools.jackson.databind.JsonNode n,String key){return UUID.fromString(text(n,key));}
    private static IllegalStateException invalid(){return new IllegalStateException("session.resource-attempt-invalid");}
}
