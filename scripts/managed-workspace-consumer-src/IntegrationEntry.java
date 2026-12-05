package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.producthost.provider.*;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.release.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import static io.github.ohyusu.longo.producthost.session.ManagedWorkspaceServiceConfiguration.*;

/** External test composition only. All real Host/runtime/resource/control classes come from installed production JARs. */
public final class IntegrationEntry {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final ActorRef AUTHORITY=new ActorRef("default-entry-integration-only","protocol-verifier",ActorRef.Kind.SERVICE);
    @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception{
        if(args.length!=2||!Set.of("prepare","run").contains(args[0]))throw new IllegalArgumentException("prepare|run deployment.json");
        Map<String,Object> deployment=JSON.readValue(Files.readAllBytes(Path.of(args[1])),Map.class);
        Path root=Path.of((String)deployment.get("directory"));
        if(args[0].equals("prepare")){prepare(root);return;}
        System.err.println("INTEGRATION_TEST_ONLY: external composition over original installed production classes; not default Bootstrap positive qualification");
        ManagedServiceMain.run(create(root,deployment));
    }
    @SuppressWarnings("unchecked") private static void prepare(Path root)throws Exception{
        Path dir=root.resolve("private");var content=FileRetainedContent.open(root.resolve("retention/content"),root.resolve("retention/pins"));
        var publication=PreparedRelease.load(root.resolve("release"));
        var measured=MeasuredRuntime.capture(root.resolve("retention/content"),ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_SCHEMA,ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_CODEC,List.of());
        byte[] evidence=InternalMaterialCodec.encode(Map.of("schema","cfa.default-entry-integration-evidence/1","scope","INTEGRATION_TEST_ONLY",
                "releaseRef",publication.manifest().digest(),"runtimeDescriptorRef",measured.descriptor().digest(),
                "purpose","Candidate protocol, resource and restart test admission; results are recorded separately after execution",
                "excludedClaims",List.of("production-qualification","real-model-quality","HA","PITR","malicious-host-isolation")),65_536).bytes();
        var blob=new Blob(content.put(evidence),evidence.length,"application/json");
        var compatibility=new RuntimeCompatibility(publication.manifest().digest(),measured.descriptor().digest(),AUTHORITY,"default-entry-integration-candidate",
                Instant.now().truncatedTo(ChronoUnit.MICROS),List.of(blob));content.put(compatibility.bytes());
        Map<String,Object> service=JSON.readValue(Files.readAllBytes(dir.resolve("service.template.json")),Map.class);
        Map<String,Object> retention=(Map<String,Object>)service.get("retention");
        retention.put("qualificationRegistry",dir.resolve("integration-qualification-registry.json").toString());
        retention.put("qualificationAuthorities",List.of(Map.of("issuerId",AUTHORITY.issuerId(),"subjectId",AUTHORITY.subjectId(),"kind",AUTHORITY.kind().name())));
        service.put("releases",List.of(Map.of("bundle",root.resolve("release").toString(),"compatibilityRef",compatibility.digest())));
        Map<String,Object> wrapper=JSON.readValue(Files.readAllBytes(dir.resolve("profile.candidate.json")),Map.class);
        Map<String,Object> value=(Map<String,Object>)wrapper.get("value");((Map<String,Object>)value.get("execution")).put("qualificationRef",compatibility.digest());
        write(dir.resolve("profile.integration.json"),Map.of("value",value,"digest",InternalMaterialCodec.encode(value,1_048_576).digest()));
        service.put("profileFile",dir.resolve("profile.integration.json").toString());
        write(dir.resolve("integration-qualification-registry.json"),Map.of("schema",FileRuntimeQualificationReader.SCHEMA,"revision","1",
                "records",List.of(Map.of("compatibilityRef",compatibility.digest(),"status","ACTIVE","scope","INTEGRATION_TEST_ONLY"))));
        write(dir.resolve("service.integration.json"),service);
        write(root.resolve("integration-materials.json"),Map.of("scope","INTEGRATION_TEST_ONLY","compatibilityRef",compatibility.digest(),
                "releaseRef",publication.manifest().digest(),"runtimeDescriptorRef",measured.descriptor().digest(),"qualificationCreated","TEST_ONLY"));
        System.out.println("Prepared INTEGRATION_TEST_ONLY materials; no LIVE record and no process execution");
    }
    @SuppressWarnings("unchecked") private static ManagedServiceLaunch create(Path root,Map<String,Object> deployment)throws Exception{
        var owned=new ArrayList<AutoCloseable>();
        try{
            var config=new ManagedWorkspaceServiceConfiguration(root.resolve("private/service.integration.json"));var product=config.product;
            if(Runtime.version().feature()<21||!product.worker().homeDirectory().equals(Path.of(System.getProperty("user.home")).toRealPath()))throw invalid();
            var store=ProductResourceStore.openExisting(product.catalogDirectory(),product.workspaceRoot(),product.modelProfile());
            if(!store.storeId().equals(product.storeId()))throw invalid();
            var content=FileRetainedContent.open(root.resolve("retention/content"),root.resolve("retention/pins"));
            var measured=MeasuredRuntime.capture(root.resolve("retention/content"),ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_SCHEMA,ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_CODEC,List.of());
            var actual=OrderedRuntimeArtifacts.inspect(((List<String>)deployment.get("classpath")).stream().map(Path::of).toList());
            var releases=new ArrayList<ManagedWorkspaceServiceAssembly.Release>();
            for(var r:array(config.values.get("releases"),1,128)){
                var publication=PreparedRelease.load(Path.of(text(r,"bundle")));var spec=ManagedWorkspaceReleaseSpec.read(publication.definitionBytes());
                if(!spec.source().equals(config.source)||!spec.executionDomainRef().equals(product.executionDomainRef()))throw invalid();
                var opened=ManagedWorkspaceDefinitionFactory.open(publication,text(r,"compatibilityRef"),actual,
                        m->ManagedWorkspaceServiceBootstrap.model(config,m),ManagedWorkspaceServiceBootstrap.commands(config,spec));owned.add(opened);releases.add(opened.registration());
            }
            var access=new ManagedOriginalSessionAccess(config.source,config.executionScope,config.originalOwner(),config::requireCurrent);
            var registry=FileRuntimeQualificationReader.open(root.resolve("private/integration-qualification-registry.json"),content,Set.of(AUTHORITY),FileRuntimeQualificationReader.Use.INTEGRATION_TEST);
            var sec=object(config.values,"security");
            var hostConfig=new RegisteredManagedWorkspaceHost.Configuration(config.source,new SecurityAuthority(text(sec,"authorityId"),text(sec,"realmId")),
                    materialActor(config.values.get("executor")),store,access,product.executionDomainRef(),config::workspace,
                    config.disclosure(releases.stream().map(r->r.publication().manifest()).toList()),content,measured,registry,Duration.ofDays(7));
            var registrations=new ArrayList<RegisteredManagedWorkspaceHost.Registration>();
            for(var r:releases){content.put(r.defaultsBytes());registrations.add(new RegisteredManagedWorkspaceHost.Registration(r.publication().manifest(),r.publication().closure(),
                    r.compatibilityRef(),r.defaults(),r.models(),r.readResources(),r.commandConfigurations(),r.factory()));}
            var registered=RegisteredManagedWorkspaceHost.create(hostConfig,registrations);
            var protection=config.protection();var pool=config.database();owned.add(0,pool);
            var settings=new SessionContractSettings(config.profile,product.releaseRef(),protection.identity().storageNamespaceRef(),16,1024,1024,registered.catalog(),
                    config::permits,config.interactions(),registered.runtime(),Optional.of(protection),registered.runtime(),registered.runtime());
            var domain=ManagedDomain.of(DomainKey.of(config.source.tenantId(),config.source.applicationId()),config.executionScope,pool,config.inboxKey(),registered.catalog(),
                    actual.artifact(ManagedServiceMain.class).content().digest().substring(7),PostgresDurableAgentApplication.Settings.defaults(),settings,builder->{},registered.runtime())
                    .withReleaseAdmissionPolicy(registered.publications().keySet()).withOriginalSessionAssembly(config.source,original->{
                        access.bind(original);ManagedWorkspacePreload.restore(store,config::requireCurrent,registered.host()::preload);
                    });
            var endpoint=product.endpoint();
            return new ManagedServiceLaunch(List.of(domain),1,config.business(),new InetSocketAddress(endpoint.getHost(),endpoint.getPort()),16,128,
                    ()->close(owned),config.management());
        }catch(Exception|Error failure){try{close(owned);}catch(Exception cleanup){failure.addSuppressed(cleanup);}throw failure;}
    }
    private static void close(List<AutoCloseable> owned)throws Exception{Exception first=null;for(int i=owned.size()-1;i>=0;i--)try{owned.get(i).close();}catch(Exception failure){if(first==null)first=failure;else first.addSuppressed(failure);}owned.clear();if(first!=null)throw first;}
    private static void write(Path path,Object value)throws Exception{Files.write(path,JSON.writeValueAsBytes(value),StandardOpenOption.CREATE_NEW);OwnerPrivateStateFiles.ownerOnlyFile(path);}
}
