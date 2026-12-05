package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.durable.material.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** The first-party Service resolver can only consume original prepared OCI evidence. No runtime process is started. */
class ManagedWorkspaceCommandBootstrapTest {
    @TempDir Path temporary;

    @Test void absentOriginalSetupCannotDispatchAndChangedProductRevokesExistingResolver() throws Exception {
        var resourceFactory=new WorkspaceResourceAdmissionTest();resourceFactory.temporary=temporary;
        try(var f=resourceFactory.fixture()) {
            var configFactory=new ManagedWorkspaceServiceConfigurationTest();
            configFactory.temporary=Files.createDirectory(temporary.resolve("deployment"));var configFiles=configFactory.fixture();
            Path root=temporary.toRealPath(),runtime=root.resolve("runtime"),marker=root.resolve("must-not-execute");
            Files.writeString(runtime,"#!/bin/sh\ntouch '"+marker+"'\n");
            Files.setPosixFilePermissions(runtime,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            var command=new LinkedHashMap<String,Object>();command.put("backend","OCI_PREPARED");command.put("runtimeExecutable",runtime.toString());
            command.put("imageDigestReference","example.invalid/coding@sha256:"+"a".repeat(64));command.put("platform","linux/arm64");
            command.put("containerWorkspacePath","/workspace");command.put("resources",Map.of("cpus","2","memory","1g","pids","512"));
            command.put("shellEnabled",false);command.put("maximumDurationMillis","30000");
            command.put("projectBuildSystem","maven");command.put("environment",Map.of("LANG","C"));
            var product=new LinkedHashMap<>(configFiles.product().value());product.put("commands",command);
            product.put("catalogDirectory",f.data().toString());product.put("storeId",f.store().storeId().toString());
            product.put("workspaceRoot",f.plan().sourceRepositoryRoot().toString());
            Files.write(configFiles.product().file(),WorkspaceResourceDocuments.encode(product,65_536));
            var config=new ManagedWorkspaceServiceConfiguration(configFiles.file());
            var model=new ManagedWorkspaceReleaseSpec.Model("fixture","fixture-model","provider-fixture-selector","https://example.invalid/v1","model-authority","model-account",
                    new CredentialRef("model-authority","model-key"),Map.of(),30_000);
            var spec=new ManagedWorkspaceReleaseSpec("1","test",config.source,config.product.executionDomainRef(),model,120_000,30_000,true,false);
            var before=snapshot(f.data());
            var resolver=ManagedWorkspaceServiceBootstrap.commands(config,spec).get("run_command");
            var target=new WorkspaceTarget(f.created().result().sessionRef(),f.store().storeId().toString(),f.plan().resourceOperationId().toString(),
                    "sha256:"+WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(f.plan())),config.product.executionDomainRef());
            assertThrows(RuntimeException.class,()->resolver.apply(target));assertFalse(Files.exists(marker));
            assertEquals(before,snapshot(f.data()),"A missing receipt cannot create resources or promote setup");
            Files.writeString(configFiles.product().file(),"\n",StandardOpenOption.APPEND);
            assertThrows(IllegalArgumentException.class,()->resolver.apply(target));assertFalse(Files.exists(marker));
            assertEquals(before,snapshot(f.data()));assertEquals(0,f.models().get());
        }
    }

    private static Map<String,String> snapshot(Path root)throws Exception {
        var values=new TreeMap<String,String>();
        try(var files=Files.walk(root)){for(var p:files.filter(Files::isRegularFile).toList())values.put(root.relativize(p).toString(),WorkspaceResourceDocuments.digest(Files.readAllBytes(p)));}
        return values;
    }
}
