package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

public final class ResourceProtocolRoundTripMain {
    public static void main(String[] args)throws Exception{
        Path root=Path.of(args[1]).toRealPath();Path data=root.resolve("data");
        if(args[0].equals("write")){
            OwnerPrivateStateFiles.privateDirectory(data,"protocol fixture");
            Path source=root.resolve("source");var owner=SessionId.of("cross-jvm-\ud800");String key=SessionStorageKey.of(owner);
            UUID store=UUID.fromString("11111111-1111-4111-8111-111111111111"),operation=UUID.fromString("22222222-2222-4222-8222-222222222222");
            Path target=root.resolve("managed-workspaces").resolve(store.toString()).resolve(WorkspaceResourceDocuments.digest(source.toString().getBytes(StandardCharsets.UTF_8))).resolve(key);
            var plan=new WorkspaceResourcePlan(store,1,owner,key,operation,source,source.resolve(".git"),".",Optional.of("main"),"a".repeat(40),true,"b".repeat(64),
                    new WorkspaceResourcePlan.CheckoutPolicy(true,false,WorkspaceResourcePlan.AutoCrlf.INPUT,WorkspaceResourcePlan.Eol.CRLF),target,target.resolve(".git"),target,"refs/heads/compileflow/task",
                    new WorkspaceResourcePlan.MaterializationBudget(1000000,2000000,100,10000,1000000,20,1000,5000,1000,new BigDecimal("0.05"),1),Instant.parse("2026-10-29T00:00:00Z"));
            byte[] bytes=WorkspaceResourceDocuments.plan(plan);Path op=data.resolve("resources").resolve(key).resolve("operations").resolve(operation.toString());
            OwnerPrivateStateFiles.privateDirectory(op,"protocol fixture");write(root.resolve("plan.json"),bytes);
            var group=new WorkspaceResourceGroup.Identity(data,store,owner,key,operation,WorkspaceResourceDocuments.digest(bytes),UUID.randomUUID(),UUID.randomUUID(),
                    WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT,WorkspaceResourceGroup.required(plan,WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT));
            write(op.resolve("group.json"),WorkspaceResourceGroup.encode(new WorkspaceResourceGroup.State(group,WorkspaceResourceGroup.Phase.RETAINED)));
            var binding=new WorkspaceResourceAttempt.Binding(store,owner,key,operation,group.planDigest(),group.groupId(),group.digest(),group.attemptId(),group.action(),UUID.randomUUID(),"fixture-inode","c".repeat(64),"d".repeat(64),"cross-process-protocol-fixture");
            var state=new WorkspaceResourceAttempt.State(binding,WorkspaceResourceAttempt.Phase.ENTERED,Optional.of("original-domain"),
                    Optional.of(new WorkspaceResourceAttempt.ObservedResult("SUCCESS",Map.of("phase","SNAPSHOT_IMPORTED","baseCommit",plan.sourceBaseCommit(),"objectCount",5L,"closureDigest","e".repeat(64)))));
            write(op.resolve("attempt.json"),WorkspaceResourceAttempt.encode(state));
        }
        byte[] bytes=Files.readAllBytes(root.resolve("plan.json"));var plan=WorkspaceResourceDocuments.readPlan(bytes);
        if(!Arrays.equals(bytes,WorkspaceResourceDocuments.plan(plan)))throw new AssertionError("Plan changed across JVM");
        Path op=data.resolve("resources").resolve(plan.ownerKey()).resolve("operations").resolve(plan.resourceOperationId().toString());
        var attempt=WorkspaceResourceAttempt.read(op.resolve("attempt.json"));var group=WorkspaceResourceGroup.read(op.resolve("group.json"));
        System.out.println(WorkspaceResourceDocuments.digest(bytes)+":"+WorkspaceResourceDocuments.digest(WorkspaceResourceAttempt.encode(attempt))+":"+group.identity().digest());
    }
    private static void write(Path path,byte[] bytes)throws Exception{Files.write(path,bytes);OwnerPrivateStateFiles.ownerOnlyFile(path);}
}
