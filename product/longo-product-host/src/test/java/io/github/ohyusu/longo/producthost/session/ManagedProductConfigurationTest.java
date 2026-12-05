package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ManagedProductConfigurationTest {
    @TempDir Path temporary;

    @Test void operatorBudgetStaysFixedWhenTheProcessDefaultIsProviderManaged() throws Exception {
        var f = fixture();
        var profile = ManagedProductConfiguration.read(f.file).modelProfile();
        assertEquals(8192, profile.maxOutputTokens());
        assertEquals(io.github.ohyusu.longo.producthost.configuration.ProductModelProfile.OutputBudgetMode.FIXED,
                profile.outputBudgetMode());
        var process = io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration.fromEnvironment(
                Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-flash",
                        "DEEPSEEK_API_KEY", "fixture-key"), temporary);
        assertTrue(process.automaticDeepSeekOutputBudget());
        var effective = process.forModelProfile(profile);
        assertEquals(profile, effective.modelProfile());
        assertFalse(effective.automaticDeepSeekOutputBudget());
    }

    @Test void originalRegistrationAndFreshCredentialAreSeparateAndReadOnly() throws Exception {
        var f = fixture(); var config = ManagedProductConfiguration.read(f.file);
        assertEquals("first-token", config.clientOptions().credentials().get());
        byte[] before = Files.readAllBytes(f.file);
        Files.writeString(f.token, "rotated-token\n");
        assertEquals("rotated-token", config.clientOptions().credentials().get());
        config.requireCurrentRegistration();
        assertArrayEquals(before, Files.readAllBytes(f.file));
        assertEquals(f.value.get("storeId"), config.storeId().toString());
        assertEquals("ManagedProductConfiguration[redacted]", config.toString());
        assertFalse(config.clientOptions().toString().contains("rotated-token"));
    }

    @Test void changedOrRemovedOperatorRegistrationRevokesExistingResourceAccess() throws Exception {
        var f = fixture(); var config = ManagedProductConfiguration.read(f.file);
        Files.writeString(f.file, "\n", StandardOpenOption.APPEND);
        assertThrows(IllegalArgumentException.class, config::requireCurrentRegistration);
        Files.delete(f.file);
        assertThrows(IllegalStateException.class, config::requireCurrentRegistration);
    }

    @Test void replacementWorkspaceIdentityCannotInheritTheOriginalRegistration() throws Exception {
        var f = fixture(); var config = ManagedProductConfiguration.read(f.file);
        Path original = Path.of((String) f.value.get("workspaceRoot"));
        Files.move(original, original.resolveSibling("old-workspace"));
        Files.createDirectory(original); Files.createDirectory(original.resolve(".git"));
        assertThrows(IllegalArgumentException.class, config::requireCurrentRegistration);
    }

    @Test void unknownFieldsRemoteEndpointsAndUnboundedArtifactsAreRejectedBeforeAnyClientOpens() throws Exception {
        var f = fixture();
        for (String endpoint : List.of("http://localhost:8080", "http://127.0.0.1.example.org:8080", "https://example.org:443", "http://127.0.0.1:8080/path", "http://u:p@127.0.0.1:8080")) {
            var changed = new LinkedHashMap<>(f.value); changed.put("endpoint", endpoint); write(f.file, changed);
            assertThrows(IllegalArgumentException.class, () -> ManagedProductConfiguration.read(f.file));
        }
        var unknown = new LinkedHashMap<>(f.value); unknown.put("allowAnyWorkspace", true); write(f.file, unknown);
        assertThrows(IllegalArgumentException.class, () -> ManagedProductConfiguration.read(f.file));
        Files.writeString(f.file, " ".repeat(65_537));
        assertThrows(IllegalArgumentException.class, () -> ManagedProductConfiguration.read(f.file));
    }

    @Test void configurationAndCredentialsMustRemainPrivateNonLinks() throws Exception {
        var f = fixture();
        if (Files.getFileStore(f.file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(f.file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
            assertThrows(IllegalStateException.class, () -> ManagedProductConfiguration.read(f.file));
            OwnerPrivateStateFiles.ownerOnlyFile(f.file);
        }
        Path link = f.file.resolveSibling("config-link.json"); Files.createSymbolicLink(link, f.file);
        assertThrows(IllegalArgumentException.class, () -> ManagedProductConfiguration.read(link));
        var config = ManagedProductConfiguration.read(f.file);
        Files.delete(f.token); Files.createSymbolicLink(f.token, f.file);
        assertThrows(IllegalArgumentException.class, () -> config.clientOptions().credentials().get());
    }

    @Test void storeIdentityAndRequiredConfigurationCannotBeGuessed() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> ManagedProductConfiguration.fromEnvironment(Map.of()));
        var f = fixture(); var changed = new LinkedHashMap<>(f.value); changed.remove("storeId"); write(f.file, changed);
        assertThrows(IllegalArgumentException.class, () -> ManagedProductConfiguration.read(f.file));
    }

    @Test void workerCannotUseADifferentHomeAndLoseTheOriginalWorkspaceInventory() throws Exception {
        var f = fixture(); var config = ManagedProductConfiguration.read(f.file);
        var failure = assertThrows(IllegalArgumentException.class, () -> new ManagedSessionProductHost(config));
        assertTrue(failure.getMessage().contains("user.home"));
    }

    @Test void commandDeploymentIsExplicitAndPrivateHostDirectoriesCannotAliasSource() throws Exception {
        var f=fixture();assertInstanceOf(ManagedProductConfiguration.DisabledCommands.class,ManagedProductConfiguration.read(f.file).commands());
        Path home=Files.createDirectory(temporary.toRealPath().resolve("command-home")),tmp=Files.createDirectory(temporary.toRealPath().resolve("command-tmp"));
        OwnerPrivateStateFiles.ownerOnlyDirectory(home);OwnerPrivateStateFiles.ownerOnlyDirectory(tmp);
        var values=new LinkedHashMap<>(f.value);
        values.put("commands",Map.of("backend","HOST_UNCONFINED","homeDirectory",home.toString(),"temporaryDirectory",tmp.toString(),
                "shellEnabled",false,"maximumDurationMillis","30000","projectBuildSystem","maven","environment",Map.of("LANG","C")));write(f.file,values);
        var config=ManagedProductConfiguration.read(f.file);
        var command=assertInstanceOf(ManagedProductConfiguration.HostCommands.class,config.commands());assertEquals(Map.of("LANG","C"),command.environment());
        Files.move(home,home.resolveSibling("original-command-home"));Files.createDirectory(home);OwnerPrivateStateFiles.ownerOnlyDirectory(home);
        assertThrows(IllegalArgumentException.class,config::requireCurrentRegistration);
        values.put("commands",Map.of("backend","HOST_UNCONFINED","homeDirectory",f.value.get("workspaceRoot"),"temporaryDirectory",tmp.toString(),
                "shellEnabled",false,"maximumDurationMillis","30000","projectBuildSystem","maven","environment",Map.of()));write(f.file,values);
        assertThrows(RuntimeException.class,()->ManagedProductConfiguration.read(f.file));
    }

    @Test void pinnedOciConfigurationIsReadWithoutExecutingOrPreparingItsMechanism() throws Exception {
        var f=fixture();Path executable=temporary.toRealPath().resolve("runtime");Path marker=temporary.toRealPath().resolve("must-not-exist");
        Files.writeString(executable,"#!/bin/sh\ntouch '"+marker+"'\n");
        Files.setPosixFilePermissions(executable,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        var command=new LinkedHashMap<String,Object>();command.put("backend","OCI_PREPARED");command.put("runtimeExecutable",executable.toString());
        command.put("imageDigestReference","example.invalid/runtime@sha256:"+"a".repeat(64));command.put("platform","linux/arm64");
        command.put("containerWorkspacePath","/workspace");command.put("resources",Map.of("cpus","2","memory","1g","pids","512"));
        command.put("shellEnabled",false);command.put("maximumDurationMillis","30000");
        command.put("projectBuildSystem","maven");command.put("environment",Map.of("LANG","C"));
        var values=new LinkedHashMap<>(f.value);values.put("commands",command);write(f.file,values);
        var selected=assertInstanceOf(ManagedProductConfiguration.OciCommands.class,ManagedProductConfiguration.read(f.file).commands());
        assertEquals("2",selected.resources().cpus());assertFalse(Files.exists(marker));
        command.put("imageDigestReference","example.invalid/runtime:latest");write(f.file,values);
        assertThrows(IllegalArgumentException.class,()->ManagedProductConfiguration.read(f.file));assertFalse(Files.exists(marker));
    }

    Fixture fixture() throws Exception {
        Path root = temporary.toRealPath(); OwnerPrivateStateFiles.ownerOnlyDirectory(root);
        Path source = Files.createDirectory(root.resolve("workspace")); Files.createDirectory(source.resolve(".git"));
        Path catalog = Files.createDirectory(root.resolve("catalog")); OwnerPrivateStateFiles.ownerOnlyDirectory(catalog);
        Path home = Files.createDirectory(root.resolve("worker-home")); OwnerPrivateStateFiles.ownerOnlyDirectory(home);
        Path jdk = Files.createDirectory(root.resolve("jdk"));
        Path jar = Files.writeString(root.resolve("worker.jar"), "artifact-fixture");
        Path token = Files.writeString(root.resolve("credential"), "first-token"); OwnerPrivateStateFiles.ownerOnlyFile(token);
        var value = new LinkedHashMap<String, Object>();
        value.put("schema", "cfa.product-managed-configuration/1"); value.put("endpoint", "http://127.0.0.1:8080");
        value.put("credentialFile", token.toString()); value.put("storeId", UUID.randomUUID().toString());
        value.put("actor", Map.of("issuerId", "issuer", "subjectId", "user", "kind", "HUMAN"));
        value.put("releaseRef", "sha256:" + "1".repeat(64)); value.put("executionDomainRef", "sha256:" + "2".repeat(64));
        value.put("catalogDirectory", catalog.toString()); value.put("workspaceRoot", source.toString());
        value.put("worker", Map.of("jdkHome", jdk.toString(), "classpath", List.of(jar.toString()), "homeDirectory", home.toString()));
        value.put("modelProfile", Map.of("provider", "deepseek", "model", "display-only", "reasoningEffort", "max", "maxOutputTokens", 8192));
        value.put("commands", Map.of("backend", "DISABLED"));
        Path file = root.resolve("configuration.json"); write(file, value); OwnerPrivateStateFiles.ownerOnlyFile(file);
        return new Fixture(file, token, value);
    }
    private static void write(Path file, Map<String, Object> value) throws Exception {
        Files.write(file, WorkspaceResourceDocuments.encode(value, 65_536));
    }
    record Fixture(Path file, Path token, Map<String, Object> value) {}
}
