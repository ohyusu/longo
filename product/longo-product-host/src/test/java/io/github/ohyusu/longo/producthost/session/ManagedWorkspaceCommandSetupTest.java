package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.code.execution.OciResourceLimits;
import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.code.execution.CommandTool;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.durable.material.WorkspaceTarget;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** Scripted OCI protocol and real original W authority; not container-runtime qualification. */
class ManagedWorkspaceCommandSetupTest {
    @TempDir Path temporary;
    private static final String DOMAIN="sha256:"+"d".repeat(64);

    @ParameterizedTest
    @ValueSource(booleans={true,false})
    void targetFactoryPreservesConfiguredShellPolicyAndThePreparedExecutionContract(boolean shellEnabled)throws Exception{
        var inputs=new ManagedProductConfigurationTest();
        inputs.temporary=Files.createDirectory(temporary.resolve("deployment"));var files=inputs.fixture();
        Path runtime=runtime();
        var commands=new LinkedHashMap<String,Object>();
        commands.put("backend","OCI_PREPARED");commands.put("runtimeExecutable",runtime.toString());
        commands.put("imageDigestReference","registry.example/setup@sha256:"+"a".repeat(64));
        commands.put("platform","linux/amd64");commands.put("containerWorkspacePath","/workspace");
        commands.put("resources",Map.of("cpus","1","memory","256m","pids","64"));
        commands.put("shellEnabled",shellEnabled);commands.put("maximumDurationMillis","30000");
        commands.put("projectBuildSystem","none");commands.put("environment",Map.of("LANG","C"));
        var values=new LinkedHashMap<>(files.value());values.put("commands",commands);
        Files.write(files.file(),WorkspaceResourceDocuments.encode(values,65_536));
        var configuration=ManagedProductConfiguration.read(files.file());
        var oci=(ManagedProductConfiguration.OciCommands)configuration.commands();
        Path artifacts=OwnerPrivateStateFiles.privateDirectory(configuration.catalogDirectory().resolve("target-verification"),"fixture artifacts");
        for(String name:List.of("execution-home","execution-tmp","execution-control"))
            OwnerPrivateStateFiles.privateDirectory(artifacts.resolve(name),"fixture execution directory");
        var mechanism=new CommandRunner.OciConfiguration(oci.runtimeExecutable(),oci.imageDigestReference(),oci.platform(),
                oci.containerWorkspacePath(),configuration.workspaceRoot(),artifacts.resolve("execution-home"),
                artifacts.resolve("execution-tmp"),artifacts.resolve("execution-control"),oci.resources());
        byte[] receipt=CommandRunner.prepareOci(mechanism,bytes->WorkspaceResourcePreparation.writeExact(artifacts.resolve("oci-setup-context.json"),bytes));
        WorkspaceResourcePreparation.writeExact(artifacts.resolve("oci-setup-ready.json"),receipt);
        var runner=CommandRunner.openPreparedOci(mechanism,receipt);
        var environment=runner.effectiveEnvironment(oci.environment());
        var policy=new CommandTool.PreparationPolicy(true,oci.projectBuildSystem(),oci.maximumDuration(),environment,
                runner.fingerprint(),runner.configuredEvidence());
        var paths=WorkspacePaths.open(configuration.workspaceRoot());
        var shell=CommandTool.prepare(paths,ToolInput.json("{\"argv\":[\"/bin/sh\",\"verify.sh\"],\"timeoutSeconds\":10}"),policy);
        var ordinary=CommandTool.prepare(paths,ToolInput.json("{\"argv\":[\"/usr/bin/true\"],\"timeoutSeconds\":10}"),policy);
        var selected=shellEnabled?shell:ordinary;
        String before=Files.readString(runtime.resolveSibling("docker.log"));
        var factory=new ManagedTargetWorkspaceFactory(configuration);
        try(var workspace=factory.open(configuration.workspaceRoot(),artifacts,selected)){
            assertEquals(shellEnabled,workspace.shellEnabled());
            assertEquals(Duration.ofSeconds(30),workspace.maximumCommandDuration());
            assertEquals(Duration.ofSeconds(10),selected.effectiveTimeout());
            assertEquals(runner.fingerprint(),workspace.commandRunner().fingerprint());
            assertEquals(runner.configuredEvidence(),workspace.commandRunner().configuredEvidence());
            assertEquals(environment,workspace.commandRunner().effectiveEnvironment(oci.environment()));
        }
        if(!shellEnabled)
            assertThrows(IllegalArgumentException.class,()->factory.open(configuration.workspaceRoot(),artifacts,shell));
        assertEquals(before,Files.readString(runtime.resolveSibling("docker.log")),"Original prepared target opening cannot probe or dispatch again");
    }

    @Test void fullOriginalWSpansSetupAndOnlyTheSettledReceiptEnablesPureOpen()throws Exception{
        try(var f=fixture()){
            Path runtime=runtime();var setup=setup(f,runtime);var worker=worker(f);
            var guarded=new WorkspaceResourceExecution.CommandSetup(){
                public Optional<String> configurationReference(){return setup.configurationReference();}
                public void initialize(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group)throws java.io.IOException{setup.initialize(plan,group);}
                public WorkspaceResourceExecution.Outcome settle(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group)throws java.io.IOException{
                    for(Path path:f.required())assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(path));
                    return setup.settle(plan,group);
                }
            };
            var execution=new WorkspaceResourceExecution(f.original().store(),(s,p)->{},worker,guarded);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,execution.advance(f.committed()).outcome());
            var result=execution.advance(f.committed());
            assertEquals(WorkspaceResourceExecution.Outcome.READY,result.outcome(),result.diagnostic().toString());
            String before=Files.readString(runtime.resolveSibling("docker.log"));var files=snapshot(f.original().data());
            var first=setup.openPrepared(target(f));var second=setup(f,runtime).openPrepared(target(f));
            assertEquals(first.runner().fingerprint(),second.runner().fingerprint());
            assertEquals(before,Files.readString(runtime.resolveSibling("docker.log")));assertEquals(files,snapshot(f.original().data()));
            for(Path path:f.required())try(var lease=WorkspaceRunLeases.acquireRunLease(path)){assertNotNull(lease);}
            assertThrows(Exception.class,()->setup.openPrepared(new WorkspaceTarget(
                    io.github.ohyusu.longo.api.session.SessionRef.of("other",f.session().sessionId()),target(f).storeId(),
                    target(f).resourceOperationId(),target(f).planDigest(),DOMAIN)));
        }
    }

    @Test void preparedOpenRequiresTheOriginalSettledAttemptAndMatchingContext()throws Exception{
        try(var f=fixture()){
            Path runtime=runtime();var setup=setup(f,runtime);var execution=new WorkspaceResourceExecution(
                    f.original().store(),(s,p)->{},worker(f),setup);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,execution.advance(f.committed()).outcome());
            var result=execution.advance(f.committed());
            assertEquals(WorkspaceResourceExecution.Outcome.READY,result.outcome(),result.diagnostic().toString());
            var group=WorkspaceResourceGroup.read(operation(f).resolve("group.json"));
            Path attemptPath=operation(f).resolve("attempt.json");
            var settled=WorkspaceResourceAttempt.read(attemptPath);
            byte[] originalAttempt=Files.readAllBytes(attemptPath);
            var entered=new WorkspaceResourceAttempt.State(settled.binding(),WorkspaceResourceAttempt.Phase.ENTERED,
                    settled.enteredDomainIdentity(),settled.observedResult());
            String before=Files.readString(runtime.resolveSibling("docker.log"));
            Files.write(attemptPath,WorkspaceResourceAttempt.encode(entered));
            assertThrows(IllegalStateException.class,()->setup.openPrepared(target(f)));
            Files.write(attemptPath,originalAttempt);
            Path setupPath=operation(f).resolve("command-setup").resolve(group.identity().groupId().toString()).resolve("setup.json");
            byte[] originalSetup=Files.readAllBytes(setupPath);
            var fields=(tools.jackson.databind.node.ObjectNode) WorkspaceResourceDocuments.read(originalSetup,196608);
            byte[] context=Base64.getDecoder().decode(fields.get("context").stringValue());
            String altered=new String(context,java.nio.charset.StandardCharsets.UTF_8)
                    .replace("unix:///var/run/fixture.sock","unix:///var/run/unrelated.sock");
            assertNotEquals(new String(context,java.nio.charset.StandardCharsets.UTF_8),altered);
            fields.put("context",Base64.getEncoder().encodeToString(altered.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            Files.write(setupPath,WorkspaceResourceDocuments.encode(fields,196608));
            var damaged=snapshot(f.original().data());
            assertThrows(java.io.IOException.class,()->setup.openPrepared(target(f)));
            assertEquals(damaged,snapshot(f.original().data()));
            assertEquals(before,Files.readString(runtime.resolveSibling("docker.log")));
            Files.write(setupPath,originalSetup);
            assertDoesNotThrow(()->setup.openPrepared(target(f)));
            assertEquals(before,Files.readString(runtime.resolveSibling("docker.log")));
        }
    }

    @Test void enteredUnconfirmedSetupKeepsOriginalWAndRecoveryNeverReprobesOrAdoptsChangedConfiguration()throws Exception{
        try(var f=fixture()){
            Path runtime=runtime();Files.writeString(runtime.resolveSibling("docker.rm-fails"),"fault");
            var setup=setup(f,runtime);var worker=worker(f);var execution=new WorkspaceResourceExecution(f.original().store(),(s,p)->{},worker,setup);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,execution.advance(f.committed()).outcome());
            assertEquals(WorkspaceResourceExecution.Outcome.RECONCILE,execution.advance(f.committed()).outcome());
            var group=WorkspaceResourceGroup.read(operation(f).resolve("group.json"));
            assertEquals(WorkspaceResourceGroup.Phase.RETAINED,group.phase());
            for(Path path:f.required())assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(path));
            String before=Files.readString(runtime.resolveSibling("docker.log"));
            assertEquals(WorkspaceResourceExecution.Outcome.RECONCILE,new WorkspaceResourceExecution(f.original().store(),(s,p)->{},worker).advance(f.committed()).outcome());
            assertEquals(before,Files.readString(runtime.resolveSibling("docker.log")));
            Files.delete(runtime.resolveSibling("docker.rm-fails"));
            assertEquals(WorkspaceResourceExecution.Outcome.FAILED,execution.advance(f.committed()).outcome());
            String recovered=Files.readString(runtime.resolveSibling("docker.log"));
            assertFalse(recovered.substring(before.length()).contains("create\n"));
            assertFalse(recovered.substring(before.length()).contains("context\n"));
            assertEquals(group.identity(),WorkspaceResourceGroup.read(operation(f).resolve("group.json")).identity());
            assertEquals(WorkspaceResourceExecution.Outcome.FAILED,new WorkspaceResourceExecution(f.original().store(),(s,p)->{},worker).advance(f.committed()).outcome());
            assertEquals(recovered,Files.readString(runtime.resolveSibling("docker.log")));
            for(Path path:f.required())try(var lease=WorkspaceRunLeases.acquireRunLease(path)){assertNotNull(lease);}
            assertThrows(RuntimeException.class,()->setup.openPrepared(target(f)));
        }
    }

    @Test void absentPreparedMarkerOrChangedConfigurationCannotCreateAnExecutionMechanism()throws Exception{
        try(var f=fixture()){
            Path runtime=runtime();var setup=setup(f,runtime);var before=snapshot(f.original().data());
            assertThrows(Exception.class,()->setup.openPrepared(target(f)));
            assertEquals(before,snapshot(f.original().data()));assertFalse(Files.exists(runtime.resolveSibling("docker.log")));
        }
    }

    @Test void preparedBeforeGitSurvivesACrashBeforeSetupAndMissingMarkerNeverStartsAnotherProbe()throws Exception{
        try(var f=fixture()){
            Path runtime=runtime();var setup=setup(f,runtime);var worker=worker(f);
            var stopped=new WorkspaceResourceExecution.CommandSetup(){
                public Optional<String> configurationReference(){return setup.configurationReference();}
                public void initialize(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group)throws java.io.IOException{setup.initialize(plan,group);}
                public WorkspaceResourceExecution.Outcome settle(WorkspaceResourcePreparation.CommittedResourcePlan plan,WorkspaceResourceGroup.Identity group){return WorkspaceResourceExecution.Outcome.RECONCILE;}
            };
            var execution=new WorkspaceResourceExecution(f.original().store(),(s,p)->{},worker,stopped);
            assertEquals(WorkspaceResourceExecution.Outcome.SNAPSHOT_IMPORTED,execution.advance(f.committed()).outcome());
            assertEquals(WorkspaceResourceExecution.Outcome.RECONCILE,execution.advance(f.committed()).outcome());
            var group=WorkspaceResourceGroup.read(operation(f).resolve("group.json"));
            Path marker=operation(f).resolve("command-setup").resolve(group.identity().groupId().toString()).resolve("setup.json");
            byte[] saved=Files.readAllBytes(marker);Files.delete(marker);
            assertEquals(WorkspaceResourceExecution.Outcome.RECONCILE,new WorkspaceResourceExecution(f.original().store(),(s,p)->{},worker,setup).advance(f.committed()).outcome());
            assertFalse(Files.exists(runtime.resolveSibling("docker.log")));
            for(Path path:f.required())assertThrows(IllegalStateException.class,()->WorkspaceRunLeases.acquireRunLease(path));
            WorkspaceResourcePreparation.writeExact(marker,saved);
            var resumed=new WorkspaceResourceExecution(f.original().store(),(s,p)->{},worker,setup).advance(f.committed());
            assertEquals(WorkspaceResourceExecution.Outcome.READY,resumed.outcome(),resumed.diagnostic().toString());
            assertEquals(1,Files.readAllLines(runtime.resolveSibling("docker.log")).stream().filter("create"::equals).count());
        }
    }

    private WorkspaceExecutionResourcesTest.Fixture fixture()throws Exception{
        var factory=new WorkspaceExecutionResourcesTest();factory.temporary=temporary;return factory.fixture(false);
    }
    private ManagedWorkspaceCommandSetup setup(WorkspaceExecutionResourcesTest.Fixture f,Path runtime){
        return new ManagedWorkspaceCommandSetup(f.original().store(),DOMAIN,new ManagedWorkspaceCommandSetup.Configuration(runtime,
                "registry.example/setup@sha256:"+"a".repeat(64),"linux/amd64","/workspace",new OciResourceLimits("1","256m",64),
                false,"none",Duration.ofSeconds(10),Map.of("LANG","C")));
    }
    private WorkspaceResourceExecution.FixedWorker worker(WorkspaceExecutionResourcesTest.Fixture f){
        var delegate=new WorkspaceResourceExecutionTest.ScriptedWorker();
        return new WorkspaceResourceExecution.FixedWorker(){
            public WorkspaceResourceExecution.RuntimeBinding binding(){return delegate.binding();}
            public void execute(Path path,UUID attempt){delegate.execute(path,attempt);}
            public void revokeAndSettle(Path path,UUID attempt){delegate.revokeAndSettle(path,attempt);}
            public void verifyReady(Path path,UUID attempt,WorkspaceResourcePlan plan,WorkspaceResourceAttempt.ObservedResult observed){
                delegate.verifyReady(path,attempt,plan,observed);
                try{OwnerPrivateStateFiles.privateDirectory(plan.targetGitDirectory(),"fixture Git");OwnerPrivateStateFiles.privateDirectory(plan.executionWorkspace(),"fixture workspace");}
                catch(java.io.IOException failure){throw new IllegalStateException(failure);}
            }
        };
    }
    private static WorkspaceTarget target(WorkspaceExecutionResourcesTest.Fixture f){return new WorkspaceTarget(f.session(),f.plan().storeId().toString(),f.plan().resourceOperationId().toString(),"sha256:"+f.committed().digest(),DOMAIN);}
    private static Path operation(WorkspaceExecutionResourcesTest.Fixture f){return f.original().data().resolve("resources").resolve(f.plan().ownerKey()).resolve("operations").resolve(f.plan().resourceOperationId().toString());}
    private static Map<String,String> snapshot(Path root)throws Exception{
        var result=new TreeMap<String,String>();try(var entries=Files.walk(root)){for(Path path:entries.toList())result.put(root.relativize(path).toString(),Files.isDirectory(path)?"directory":WorkspaceResourceDocuments.digest(Files.readAllBytes(path)));}return result;
    }
    private Path runtime()throws Exception{
        Path runtime=temporary.toRealPath().resolve("docker");
        Files.writeString(runtime,"""
                #!/bin/sh
                set -eu
                printf '%s\\n' "$@" >> "$0.log"
                if [ "${1-}" = context ]; then printf 'unix:///var/run/fixture.sock\\n'; exit 0; fi
                case "${1-}" in --host=*) shift;; esac
                case "${1-}" in
                  rm) [ ! -f "$0.rm-fails" ]; touch "$0.removed"; exit 0;;
                  kill) exit 0;;
                  ps) if [ -f "$0.rm-fails" ]; then printf '%064d\\n' 0; fi; exit 0;;
                  wait) printf '0\\n'; exit 0;;
                  inspect) [ ! -f "$0.removed" ]; printf '%064d\\n' 0; exit 0;;
                  start)
                    input=$(sed -n '1p' "$0.proof"); output=$(sed -n '2p' "$0.proof")
                    [ "$(cat "$input")" = "$(sed -n '3p' "$0.proof")" ]
                    printf '%s' "$(sed -n '4p' "$0.proof")" > "$output"
                    for tool in java javac mvn python python3 git gradle node npm bun which; do printf 'compileflow-command\\t%s\\t/usr/bin/%s\\n' "$tool" "$tool"; done
                    exit 0;;
                esac
                [ "$1" = create ]; shift
                while [ "$#" -gt 0 ]; do
                  case "$1" in
                    --cidfile=*) cid=${1#--cidfile=};;
                    --mount) shift; case "$1" in *target=/workspace,*) workspace=${1#*source=}; workspace=${workspace%%,target=*};; esac;;
                    --*) ;;
                    *) shift; break;;
                  esac
                  shift
                done
                printf '%s\\n' "$workspace${4#/workspace}" "$workspace${5#/workspace}" "$6" "$7" > "$0.proof"
                printf '%064d\\n' 0 > "$cid"
                rm -f "$0.removed"
                """);
        Files.setPosixFilePermissions(runtime,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));return runtime;
    }
}
