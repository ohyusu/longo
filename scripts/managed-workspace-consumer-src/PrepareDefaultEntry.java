import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.session.*;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.application.release.*;
import java.nio.file.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/** Outside-service preparation only. Never creates RuntimeCompatibility or writes a qualification registry. */
public final class PrepareDefaultEntry {
    static final JsonMapper JSON=JsonMapper.builder().build();
    static Map<String,Object> input;
    static String text(String key){return Objects.requireNonNull((String)input.get(key),key);}
    static Path path(String key){return Path.of(text(key));}
    static void write(Path file,Object value)throws Exception{Files.write(file,JSON.writeValueAsBytes(value),StandardOpenOption.CREATE_NEW);OwnerPrivateStateFiles.ownerOnlyFile(file);}
    @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("One preparation input file required");
        input=JSON.readValue(Files.readAllBytes(Path.of(args[0])),Map.class);
        Path root=path("directory").toRealPath(),source=root.resolve("source"),catalog=root.resolve("catalog"),privateDir=root.resolve("private");
        List<Path> classpath=((List<String>)input.get("classpath")).stream().map(Path::of).toList();
        var actual=OrderedRuntimeArtifacts.inspect(classpath); // The helper's classes are deliberately excluded.
        var profile=ProductModelProfile.parse("deepseek","deepseek-flash","off",1024,"FIXED");
        ProductResourceStore.initializeFresh(catalog,source,profile);
        String storeId=JSON.readTree(Files.readAllBytes(catalog.resolve("store.json"))).get("storeId").stringValue();
        var scope=new ScopeContext("default-entry-source","default-entry-tenant","coding");
        String domain=InternalMaterialCodec.encode(Map.of("schema","cfa.default-entry-domain/1","storeId",storeId),4096).digest();
        var model=new ManagedWorkspaceReleaseSpec.Model("deepseek","deepseek:deepseek-flash:thinking-off","deepseek-flash",text("modelEndpoint"),"default-entry-model","local-protocol-fixture",
                new CredentialRef("default-entry-credentials","model"),Map.of("maxOutputTokens","1024","reasoningEffort","off"),30_000);
        var spec=new ManagedWorkspaceReleaseSpec("1","Use original Workspace read/search evidence before proposing exact changes. Ask approval for write_file and run_command. Verify final content before completion.",scope,domain,model,120_000,30_000,true,true);
        var release=ManagedWorkspaceDefinition.prepare(spec,actual,DeepSeekChatCompletionsModel.class);
        release.write(root.resolve("release"));OwnerPrivateStateFiles.ownerOnlyDirectory(root.resolve("release"));
        Path content=root.resolve("retention/content"),pins=root.resolve("retention/pins");
        var retained=FileRetainedContent.open(content,pins);
        for(var blob:release.closure().entrySet())if(!retained.put(blob.getValue()).equals(blob.getKey()))throw new IllegalStateException("Original closure mismatch");
        retained.put(release.manifest().bytes());
        var measured=MeasuredRuntime.capture(content,ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_SCHEMA,ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_CODEC,List.of());
        var base=ProfileReaderV1.readEffective(Files.readAllBytes(path("baseProfile")),1_048_576);
        Map<String,Object> value=JSON.readValue(ProfileCodec.encode(base.value()).bytes(),Map.class);
        ((Map<String,Object>)value.get("execution")).put("transactionDomainRef",text("executionScope"));
        base=ProfileReaderV1.readEffective(InternalMaterialCodec.encode(Map.of("value",value,"digest",InternalMaterialCodec.encode(value,1_048_576).digest()),1_048_576).bytes(),1_048_576);
        var effective=EffectiveProfile.withWorkspaceOperations(base,8);
        write(privateDir.resolve("profile.candidate.json"),Map.of("value",JSON.readValue(ProfileCodec.encode(effective.value()).bytes(),Map.class),"digest",effective.digest()));
        var actor=new CommandIntentInput.IntentActor("default-entry-actor","operator",CommandIntentInput.ActorKind.HUMAN);
        String owner=InternalMaterialCodec.encode(Map.of("issuerId",actor.issuerId(),"subjectId",actor.subjectId(),"kind",actor.kind().name()),4096).digest();
        var commands=new LinkedHashMap<String,Object>();commands.put("backend","OCI_PREPARED");commands.put("runtimeExecutable",text("ociRuntime"));
        commands.put("imageDigestReference",text("ociImage"));commands.put("platform",text("ociPlatform"));commands.put("containerWorkspacePath","/workspace");
        commands.put("resources",Map.of("cpus","2","memory","1g","pids","512"));commands.put("shellEnabled",spec.shellEnabled());commands.put("maximumDurationMillis",Long.toString(spec.toolTimeoutMillis()));
        commands.put("projectBuildSystem","unknown");commands.put("environment",Map.of("LANG","C","LC_ALL","C"));
        var product=new LinkedHashMap<String,Object>();product.put("schema","cfa.product-managed-configuration/1");product.put("endpoint",text("serviceEndpoint"));
        product.put("credentialFile",privateDir.resolve("business-token").toString());product.put("actor",Map.of("issuerId",actor.issuerId(),"subjectId",actor.subjectId(),"kind",actor.kind().name()));
        product.put("releaseRef",release.manifest().digest());product.put("storeId",storeId);product.put("catalogDirectory",catalog.toString());
        product.put("workspaceRoot",source.toString());product.put("executionDomainRef",domain);product.put("commands",commands);
        product.put("worker",Map.of("jdkHome",text("workerJdk"),"classpath",classpath.stream().map(Path::toString).toList(),"homeDirectory",root.resolve("worker-home").toString()));
        product.put("modelProfile",Map.of("provider","deepseek","model","deepseek-flash","reasoningEffort","off","maxOutputTokens",1024));
        write(privateDir.resolve("product.json"),product);
        var service=new LinkedHashMap<String,Object>();service.put("schema","cfa.workspace-service-configuration/1");service.put("productConfiguration",privateDir.resolve("product.json").toString());
        service.put("source",Map.of("authorityId",scope.authorityId(),"tenantId",scope.tenantId(),"applicationId",scope.applicationId()));service.put("executionScope",text("executionScope"));
        service.put("database",Map.of("url",text("databaseUrl"),"user",text("databaseUser"),"passwordFile",privateDir.resolve("database-password").toString()));
        service.put("inboxKeyFile",privateDir.resolve("inbox-key.base64").toString());service.put("profileFile",privateDir.resolve("profile.candidate.json").toString());
        service.put("material",Map.of("namespace","default-entry-materials","keyAuthorityId","default-entry-keys","writeKeyId","key-1","keys",List.of(Map.of("keyId","key-1","keyFile",privateDir.resolve("material-key.base64").toString()))));
        service.put("security",Map.of("authorityId","default-entry-security","realmId","coding"));service.put("executor",Map.of("issuerId","default-entry-service","subjectId","worker","kind","SERVICE"));
        service.put("auth",Map.of("ownerBindingRef",owner,"businessPermissions",List.of("CREATE_SESSION","SUBMIT","RESPOND","CANCEL_TURN","READ"),
                "workspaceActions",List.of("READ","PREPARE_MUTATION","PREPARE_COMMAND","APPLY_MUTATION","OBSERVE_MUTATION","APPLY_COMMAND","OBSERVE_COMMAND"),"approve",true,"management",List.of()));
        service.put("retention",Map.of("contentDirectory",content.toString(),"pinsDirectory",pins.toString(),"qualificationRegistry",privateDir.resolve("external-qualification-registry.json").toString(),
                "qualificationAuthorities",List.of(Map.of("issuerId","EXTERNAL_AUTHORITY_REQUIRED","subjectId","EXTERNAL_APPROVER_REQUIRED","kind","HUMAN")),"journalRetentionMillis","604800000"));
        service.put("releases",List.of(Map.of("bundle",root.resolve("release").toString(),"compatibilityRef","EXTERNAL_COMPATIBILITY_REF_REQUIRED")));
        service.put("credentials",List.of(Map.of("authorityId","default-entry-credentials","logicalId","model","secretFile",privateDir.resolve("model-token").toString())));
        write(privateDir.resolve("service.template.json"),service);
        var request=SubmitRequest.text("M3 default entry protocol: read hello.txt, search the repository for original, change only hello.txt to 'updated through original managed authority\\n' using its actual SHA-256, then run argv [/bin/sh, verify.sh] at the workspace root and read hello.txt again. Preserve the original verify.sh and all other files exactly. Report DEFAULT_ENTRY_COMPLETE only after the original verification succeeds.");
        var intent=new CommandIntentInput.Submit(SessionRef.of("unoffered-scope","unoffered-session"),actor,
                new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(),request.metadata()),Optional.empty(),OptionalLong.empty(),Optional.empty()),Optional.empty());
        write(root.resolve("submit-request.json"),JSON.readValue(CommandIntentCodec.encodeRequest(intent).bytes(),Map.class));
        write(root.resolve("qualification-request.json"),Map.of("schema","cfa.workspace-qualification-request/1","status","UNQUALIFIED_CANDIDATE",
                "releaseRef",release.manifest().digest(),"runtimeDescriptorRef",measured.descriptor().digest(),"profileRef",effective.digest(),
                "note","No RuntimeCompatibility or registry was created. Profile is a structural candidate, not a qualified profile."));
        write(root.resolve("deployment.json"),Map.of("directory",root.toString(),"java",path("serviceJdk").resolve("bin/java").toString(),"classpath",classpath.stream().map(Path::toString).toList(),
                "workerHome",root.resolve("worker-home").toString(),"productConfiguration",privateDir.resolve("product.json").toString(),
                "serviceConfiguration",privateDir.resolve("service.json").toString(),"modelPort",input.get("modelPort"),"repository",text("repository")));
        System.out.println("Prepared original bundle/configuration candidates; no service or qualification started");
    }
}
