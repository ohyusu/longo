package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.code.execution.*;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.producthost.delivery.ProductTargetVerifier;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Only invoked by the original target-verification attempt while its complete delivery W is retained. */
final class ManagedTargetWorkspaceFactory implements ProductTargetVerifier.TargetWorkspaceFactory {
    private final ManagedProductConfiguration configuration;
    ManagedTargetWorkspaceFactory(ManagedProductConfiguration configuration){this.configuration=Objects.requireNonNull(configuration);}
    @Override public void validate(Path target,Path artifacts,TrustedVerifierSpec spec)throws IOException{
        configuration.requireCurrentRegistration();
        if(!(configuration.commands() instanceof ManagedProductConfiguration.OciCommands oci)
                ||!spec.mode().equals("argv")||spec.effectiveTimeout().compareTo(oci.maximumDuration())>0
                ||!target.toRealPath().equals(configuration.workspaceRoot()))throw new IllegalStateException("git.target-verifier-execution-policy-changed");
        Path root=OwnerPrivateStateFiles.prospectiveRealPath(artifacts);
        if(!root.startsWith(configuration.catalogDirectory())||root.startsWith(target)||target.startsWith(root))
            throw new IllegalStateException("git.original-target-artifacts-invalid");
        var c=spec.runnerConfiguration();
        if(!"OCI_CONTAINER_COMMAND".equals(c.get("mechanism"))||!oci.imageDigestReference().substring(oci.imageDigestReference().length()-64).equals(c.get("imageDigest"))
                ||!oci.platform().equals(c.get("platform"))||!Map.of("cpus",oci.resources().cpus(),"memory",oci.resources().memory(),"pids",oci.resources().pids()).equals(c.get("resources")))
            throw new IllegalStateException("git.target-verifier-execution-policy-changed");
    }
    @Override public void cleanupOriginal(Path target,Path artifacts,TrustedVerifierSpec spec)throws IOException{
        validate(target,artifacts,spec);var oci=(ManagedProductConfiguration.OciCommands)configuration.commands();
        Path root=OwnerPrivateStateFiles.prospectiveRealPath(artifacts),context=root.resolve("oci-setup-context.json");
        if(!Files.exists(context,LinkOption.NOFOLLOW_LINKS))throw new IllegalStateException("git.original-target-setup-context-missing");
        var c=new CommandRunner.OciConfiguration(oci.runtimeExecutable(),oci.imageDigestReference(),oci.platform(),oci.containerWorkspacePath(),
                target,root.resolve("execution-home"),root.resolve("execution-tmp"),root.resolve("execution-control"),oci.resources());
        byte[] original=ProductStoreLifecycle.read(context,65536);
        Path ready=root.resolve("oci-setup-ready.json");
        if(Files.exists(ready,LinkOption.NOFOLLOW_LINKS))
            CommandRunner.requireMatchingOciSetup(original,ProductStoreLifecycle.read(ready,65536));
        CommandRunner.recoverPreparedOci(c,original);
    }
    @Override public CodeWorkspace open(Path target,Path artifacts,TrustedVerifierSpec spec)throws IOException{
        validate(target,artifacts,spec);var oci=(ManagedProductConfiguration.OciCommands)configuration.commands();
        Path root=OwnerPrivateStateFiles.prospectiveRealPath(artifacts);
        var c=new CommandRunner.OciConfiguration(oci.runtimeExecutable(),oci.imageDigestReference(),oci.platform(),oci.containerWorkspacePath(),
                target,root.resolve("execution-home"),root.resolve("execution-tmp"),root.resolve("execution-control"),oci.resources());
        Path context=root.resolve("oci-setup-context.json"),ready=root.resolve("oci-setup-ready.json");
        byte[] receipt;
        if(Files.exists(ready,LinkOption.NOFOLLOW_LINKS)){
            receipt=ProductStoreLifecycle.read(ready,65536);
            CommandRunner.requireMatchingOciSetup(ProductStoreLifecycle.read(context,65536),receipt);
        }else{
            if(Files.exists(context,LinkOption.NOFOLLOW_LINKS)){
                CommandRunner.recoverPreparedOci(c,ProductStoreLifecycle.read(context,65536));
                throw new IllegalStateException("git.original-target-setup-unconfirmed");
            }
            OwnerPrivateStateFiles.privateDirectory(root,"Original target verifier artifacts");
            for(String name:List.of("execution-home","execution-tmp","execution-control"))
                OwnerPrivateStateFiles.privateDirectory(root.resolve(name),"Original target OCI directory");
            receipt=CommandRunner.prepareOci(c,bytes->WorkspaceResourcePreparation.writeExact(context,bytes));
            CommandRunner.requireMatchingOciSetup(ProductStoreLifecycle.read(context,65536),receipt);
            WorkspaceResourcePreparation.writeExact(ready,receipt);
        }
        var builder=CodeWorkspace.builder(target).artifactDirectory(root).maximumCommandDuration(oci.maximumDuration())
                .preparedContainerCommands(c,receipt);
        if(oci.shellEnabled())builder.enableShell();
        var workspace=builder.build();
        try{CommandTool.requireCompatibleRunner(workspace,spec);
            if(!workspace.commandRunner().effectiveEnvironment(oci.environment()).equals(spec.environment()))
                throw new IllegalStateException("git.target-verifier-environment-changed");
            return workspace;}
        catch(IOException|RuntimeException|Error invalid){workspace.close();throw invalid;}
    }
}
