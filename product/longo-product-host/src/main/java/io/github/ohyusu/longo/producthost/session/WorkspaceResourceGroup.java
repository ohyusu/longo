package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** RESOURCE_OPERATION participant in the original W authority; the group is owned by the original plan. */
final class WorkspaceResourceGroup {
    enum Phase { PREPARING, RETAINED, SETTLED_TERMINAL }
    record Identity(Path dataDirectory, UUID storeId, SessionId ownerSessionId, String ownerKey,
            UUID resourceOperationId, String planDigest, UUID groupId, UUID attemptId,
            WorkspaceResourceAttempt.Action action, List<Path> requiredWorkspaces,
            Optional<WorkspaceResourceDeliveryAuthority> deliveryAuthority, Optional<String> commandSetupRef) {
        Identity(Path dataDirectory,UUID storeId,SessionId ownerSessionId,String ownerKey,UUID resourceOperationId,
                String planDigest,UUID groupId,UUID attemptId,WorkspaceResourceAttempt.Action action,List<Path> requiredWorkspaces) {
            this(dataDirectory,storeId,ownerSessionId,ownerKey,resourceOperationId,planDigest,groupId,attemptId,action,requiredWorkspaces,Optional.empty(),Optional.empty());
        }
        Identity(Path dataDirectory,UUID storeId,SessionId ownerSessionId,String ownerKey,UUID resourceOperationId,
                String planDigest,UUID groupId,UUID attemptId,WorkspaceResourceAttempt.Action action,List<Path> requiredWorkspaces,
                Optional<WorkspaceResourceDeliveryAuthority> deliveryAuthority) {
            this(dataDirectory,storeId,ownerSessionId,ownerKey,resourceOperationId,planDigest,groupId,attemptId,action,requiredWorkspaces,deliveryAuthority,Optional.empty());
        }
        Identity {
            dataDirectory = WorkspaceResourcePlan.absolute(dataDirectory);
            Objects.requireNonNull(storeId); Objects.requireNonNull(ownerSessionId);
            if (!SessionStorageKey.of(ownerSessionId).equals(ownerKey)) throw new IllegalArgumentException("Invalid resource group owner");
            Objects.requireNonNull(resourceOperationId); WorkspaceResourcePlan.digest(planDigest);
            Objects.requireNonNull(groupId); Objects.requireNonNull(attemptId); Objects.requireNonNull(action);Objects.requireNonNull(deliveryAuthority);
            Objects.requireNonNull(commandSetupRef);commandSetupRef.ifPresent(WorkspaceResourcePlan::digest);
            if(commandSetupRef.isPresent()&&action!=WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE)throw invalid();
            if((action==WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF)!=deliveryAuthority.isPresent()
                    ||deliveryAuthority.isPresent()&&!deliveryAuthority.orElseThrow().resourcePlanDigest().equals(planDigest))throw invalid();
            List<Path> exact = requiredWorkspaces.stream().map(WorkspaceResourcePlan::absolute).distinct()
                    .sorted(Comparator.comparing(Path::toString)).toList();
            if (exact.isEmpty() || exact.size() > 6 || !exact.equals(requiredWorkspaces)) throw new IllegalArgumentException("Invalid resource W set");
            requiredWorkspaces = List.copyOf(exact);
        }
        Path operationDirectory() { return WorkspaceResourceGroup.operationDirectory(dataDirectory,ownerKey,resourceOperationId,deliveryAuthority); }
        Path groupPath() { return operationDirectory().resolve("group.json"); }
        String digest() { return WorkspaceResourceDocuments.digest(encodeIdentity(this)); }
    }
    record State(Identity identity, Phase phase) {
        State { Objects.requireNonNull(identity); Objects.requireNonNull(phase); }
    }
    record Claim(Path workspace, Identity group) {}

    static Path operationDirectory(Path data,String owner,UUID resourceOperation,Optional<WorkspaceResourceDeliveryAuthority> delivery) {
        Path root=data.resolve("resources").resolve(owner);
        return delivery.map(value->root.resolve("deliveries").resolve(deliveryOperationKey(value.originalDeliveryOperationId())))
                .orElseGet(()->root.resolve("operations").resolve(resourceOperation.toString()));
    }
    static String deliveryOperationKey(String original) {
        return WorkspaceResourceDocuments.digest(original.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    static List<Path> required(WorkspaceResourcePlan p, WorkspaceResourceAttempt.Action action) {
        return required(p,action,Optional.empty());
    }
    static List<Path> required(WorkspaceResourcePlan p,WorkspaceResourceAttempt.Action action,Optional<WorkspaceResourceDeliveryAuthority> delivery) {
        if(action==WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF){
            var authority=delivery.orElseThrow(WorkspaceResourceGroup::invalid);authority.validateAgainst(p);return authority.requiredWorkspaces();
        }
        if(delivery.isPresent())throw invalid();
        var paths = new ArrayList<Path>(List.of(p.targetRepositoryRoot(),p.targetGitDirectory(),p.executionWorkspace()));
        if (action == WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT) paths.addAll(List.of(p.sourceRepositoryRoot(),
                p.sourceGitCommonDirectory(),p.sourceRepositoryRoot().resolve(p.sourceWorkspaceRelative()).normalize()));
        return paths.stream().distinct().sorted(Comparator.comparing(Path::toString)).toList();
    }

    static byte[] encode(State state) {
        var fields = new LinkedHashMap<String,Object>(); fields.put("formatVersion",1);
        fields.put("identity",identityFields(state.identity)); fields.put("groupDigest",state.identity.digest()); fields.put("phase",state.phase.name());
        return WorkspaceResourceDocuments.encode(fields,128*1024);
    }
    private static byte[] encodeIdentity(Identity value) { return WorkspaceResourceDocuments.encode(identityFields(value),128*1024); }
    private static Map<String,Object> identityFields(Identity i) {
        var fields = new LinkedHashMap<String,Object>();fields.put("dataDirectory",i.dataDirectory.toString());
        fields.put("storeId",i.storeId.toString());fields.put("ownerSessionId",WorkspaceResourceDocuments.text(i.ownerSessionId.value()));
        fields.put("ownerKey",i.ownerKey);fields.put("resourceOperationId",i.resourceOperationId.toString());fields.put("planDigest",i.planDigest);
        fields.put("groupId",i.groupId.toString());fields.put("attemptId",i.attemptId.toString());fields.put("action",i.action.name());
        fields.put("requiredWorkspaces",i.requiredWorkspaces.stream().map(Path::toString).toList());
        i.deliveryAuthority.ifPresent(a->fields.put("deliveryAuthority",WorkspaceResourceDocuments.read(a.canonicalBytes(),WorkspaceResourceDeliveryAuthority.MAX_DOCUMENT_BYTES)));
        i.commandSetupRef.ifPresent(ref->fields.put("commandSetupRef",ref));
        return fields;
    }
    static State read(Path path) throws IOException { return readDocument(path,path); }
    static State readSnapshot(Path operation) throws IOException { return readDocument(operation.resolve("snapshot-group.json"),operation.resolve("group.json")); }
    private static State readDocument(Path path,Path originalPath) throws IOException {
        if(!path.toRealPath().equals(path))throw invalid();
        byte[] bytes=ProductStoreLifecycle.read(path,128*1024);var n=WorkspaceResourceDocuments.read(bytes,128*1024);
        var i=WorkspaceResourceDocuments.object(n,"identity");
        var workspaces=i.get("requiredWorkspaces");if(workspaces==null||!workspaces.isArray()||workspaces.size()>6)throw invalid();
        var paths=new ArrayList<Path>();for(var value:workspaces){if(!value.isString())throw invalid();paths.add(Path.of(value.stringValue()));}
        var identity=new Identity(Path.of(WorkspaceResourceDocuments.string(i,"dataDirectory")),uuid(i,"storeId"),
                SessionId.of(WorkspaceResourceDocuments.exact(i.get("ownerSessionId"))),WorkspaceResourceDocuments.string(i,"ownerKey"),
                uuid(i,"resourceOperationId"),WorkspaceResourceDocuments.string(i,"planDigest"),uuid(i,"groupId"),uuid(i,"attemptId"),
                WorkspaceResourceAttempt.Action.valueOf(WorkspaceResourceDocuments.string(i,"action")),paths,
                i.has("deliveryAuthority")?Optional.of(WorkspaceResourceDeliveryAuthority.read(WorkspaceResourceDocuments.encode(i.get("deliveryAuthority"),WorkspaceResourceDeliveryAuthority.MAX_DOCUMENT_BYTES))):Optional.empty(),
                i.has("commandSetupRef")?Optional.of(WorkspaceResourceDocuments.string(i,"commandSetupRef")):Optional.empty());
        var result=new State(identity,Phase.valueOf(WorkspaceResourceDocuments.string(n,"phase")));
        if(!identity.groupPath().equals(originalPath)||!Arrays.equals(bytes,encode(result)))throw invalid();return result;
    }
    /** The caller holds the original resource control lock and required workspace locks. */
    static State begin(Identity identity) throws IOException {
        Path staged = identity.groupPath().resolveSibling("group.json.preparing");
        if (Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {
            State retained = readDocument(staged, identity.groupPath());
            Identity bound = new Identity(identity.dataDirectory(), identity.storeId(), identity.ownerSessionId(),
                    identity.ownerKey(), identity.resourceOperationId(), identity.planDigest(),
                    retained.identity().groupId(), retained.identity().attemptId(), identity.action(),
                    identity.requiredWorkspaces(), identity.deliveryAuthority(), identity.commandSetupRef());
            if (!retained.equals(new State(bound, Phase.PREPARING))) throw invalid();
            identity = bound;
        }
        var state = new State(identity, Phase.PREPARING);
        WorkspaceResourcePreparation.writeExact(identity.groupPath(), encode(state));
        return state;
    }

    /** Advances only the exact retained group; terminal publication requires the original settled attempt. */
    static State transition(State expected, Phase phase) throws IOException {
        if (!read(expected.identity.groupPath()).equals(expected)) throw invalid();
        if (expected.phase == Phase.PREPARING && phase == Phase.RETAINED) {
            // The caller has retained the complete workspace group.
        } else if (expected.phase == Phase.RETAINED && phase == Phase.SETTLED_TERMINAL) {
            requireSettledAttempt(expected.identity);
        } else {
            throw invalid();
        }
        var next = new State(expected.identity, phase);
        replace(next);
        return next;
    }

    /** Begins a distinct preparation attempt after the original terminal group has released its claims. */
    static State beginNext(State expected, Identity next) throws IOException {
        Identity original = expected.identity;
        if (expected.phase != Phase.SETTLED_TERMINAL || !read(original.groupPath()).equals(expected)
                || !original.dataDirectory.equals(next.dataDirectory) || !original.storeId.equals(next.storeId)
                || !original.ownerSessionId.equals(next.ownerSessionId) || !original.ownerKey.equals(next.ownerKey)
                || !original.resourceOperationId.equals(next.resourceOperationId) || !original.planDigest.equals(next.planDigest)
                || original.groupId.equals(next.groupId) || original.attemptId.equals(next.attemptId)
                || original.deliveryAuthority.isPresent() || next.deliveryAuthority.isPresent()
                || !(original.action == next.action || original.action == WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT
                        && next.action == WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE)) throw invalid();
        requireSettledAttempt(original);
        var state = new State(next, Phase.PREPARING);
        replace(state);
        return state;
    }

    private static void replace(State state) throws IOException {
        byte[] bytes = encode(state);
        OwnerPrivateStateFiles.atomicReplace(state.identity.groupPath(), "Original resource W group", out -> out.write(bytes));
    }

    /** All Host and Worker consumers bind to the same complete original attempt identity. */
    static WorkspaceResourceAttempt.State requireAttempt(Identity i, WorkspaceResourceAttempt.State attempt) {
        var b = attempt.binding();
        if (!i.storeId.equals(b.storeId()) || !i.ownerSessionId.equals(b.ownerSessionId()) || !i.ownerKey.equals(b.ownerKey())
                || !i.resourceOperationId.equals(b.resourceOperationId()) || !i.planDigest.equals(b.planDigest())
                || !i.groupId.equals(b.groupId()) || !i.attemptId.equals(b.attemptId()) || !i.digest().equals(b.groupDigest())
                || i.action != b.action() || !i.deliveryAuthority.equals(b.deliveryAuthority())) throw invalid();
        return attempt;
    }

    private static void requireSettledAttempt(Identity identity) throws IOException {
        var attempt = requireAttempt(identity, WorkspaceResourceAttempt.read(identity.operationDirectory().resolve("attempt.json")));
        if (attempt.phase() != WorkspaceResourceAttempt.Phase.SETTLED) throw invalid();
        if (identity.commandSetupRef.isPresent() && attempt.observedResult().filter(r -> r.outcome().equals("SUCCESS")).isPresent()) {
            ManagedWorkspaceCommandSetup.confirmSettled(identity);
        }
    }

    static void confirmTerminal(Identity identity) throws IOException {
        State state = read(identity.groupPath());
        if (!state.identity.equals(identity) || state.phase != Phase.SETTLED_TERMINAL) throw invalid();
        requireSettledAttempt(identity);
        for(Path path:List.of(identity.groupPath(),identity.operationDirectory().resolve("attempt.json"))){
            try(var channel=java.nio.channels.FileChannel.open(path,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){channel.force(true);}
        }
        OwnerPrivateStateFiles.forceDirectory(identity.operationDirectory());
    }
    static Path claimPath(Path originalLock) { return originalLock.resolveSibling(originalLock.getFileName()+".resource-operation.json"); }
    private static byte[] claim(Path workspace,Identity i) {
        var fields=new LinkedHashMap<String,Object>();fields.put("formatVersion",1);fields.put("ownerKind","RESOURCE_OPERATION");
        fields.put("workspace",workspace.toString());fields.put("dataDirectory",i.dataDirectory.toString());fields.put("storeId",i.storeId.toString());
        fields.put("ownerKey",i.ownerKey);fields.put("resourceOperationId",i.resourceOperationId.toString());fields.put("groupId",i.groupId.toString());
        fields.put("attemptId",i.attemptId.toString());fields.put("groupDigest",i.digest());
        i.deliveryAuthority.ifPresent(a->fields.put("deliveryOperationKey",deliveryOperationKey(a.originalDeliveryOperationId())));
        return WorkspaceResourceDocuments.encode(fields,4096);
    }
    static Optional<Claim> readClaim(Path originalLock) throws IOException {
        Path path=claimPath(originalLock);if(!Files.exists(path,LinkOption.NOFOLLOW_LINKS))return Optional.empty();
        byte[] bytes=ProductStoreLifecycle.read(path,4096);var n=WorkspaceResourceDocuments.read(bytes,4096);
        Path workspace=Path.of(WorkspaceResourceDocuments.string(n,"workspace"));
        Path data=Path.of(WorkspaceResourceDocuments.string(n,"dataDirectory"));
        String owner=WorkspaceResourceDocuments.string(n,"ownerKey");
        if(!owner.matches("(?:u16-)?[0-9a-f]{64}"))throw invalid();
        UUID operation=uuid(n,"resourceOperationId");
        Path groupPath;
        if(n.has("deliveryOperationKey")){
            String key=WorkspaceResourceDocuments.string(n,"deliveryOperationKey");WorkspaceResourcePlan.digest(key);
            groupPath=data.resolve("resources").resolve(owner).resolve("deliveries").resolve(key).resolve("group.json");
        }else groupPath=data.resolve("resources").resolve(owner).resolve("operations").resolve(operation.toString()).resolve("group.json");
        State group=read(groupPath);Identity identity=group.identity;
        if(!identity.requiredWorkspaces.contains(workspace)||!ProductWorkspaceOccupancy.lockPath(originalLock.getParent(),workspace).equals(originalLock)
                ||!Arrays.equals(bytes,claim(workspace,identity)))throw invalid();
        return Optional.of(new Claim(workspace,identity));
    }
    static void retainClaim(Path lock,Path workspace,Identity identity) throws IOException {
        if(!identity.requiredWorkspaces.contains(workspace)||!ProductWorkspaceOccupancy.lockPath(lock.getParent(),workspace).equals(lock))throw invalid();
        WorkspaceResourcePreparation.writeExact(claimPath(lock),claim(workspace,identity));
    }
    static void releaseClaim(Path lock,Identity original) throws IOException {
        var retained=readClaim(lock);if(retained.isEmpty())return;
        if(!retained.orElseThrow().group.equals(original)||read(original.groupPath()).phase!=Phase.SETTLED_TERMINAL)throw invalid();
        Files.delete(claimPath(lock));OwnerPrivateStateFiles.forceDirectory(lock.getParent());
    }
    private static UUID uuid(tools.jackson.databind.JsonNode n,String key){return UUID.fromString(WorkspaceResourceDocuments.string(n,key));}
    private static IllegalStateException invalid(){return new IllegalStateException("session.resource-group-invalid");}
}
