package example.managedsummary;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.evidence.PostgresModelAttemptStore;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.*;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.zaxxer.hikari.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;

/** Controlled development Host using original public author and original runtime-owned Summary authority. */
public final class ManagedSummaryHost {
    private static final String DOMAIN="summary-http-execution",NAMESPACE="summary-http-materials";
    private static final ScopeContext SCOPE=new ScopeContext("summary-source","summary-tenant","summary-application");
    private static final IntentActor ACTOR=new IntentActor("context-consumer","context-owner",ActorKind.SERVICE);
    private static final String OWNER=InternalMaterialCodec.encode(Map.of("owner","context-owner"),1024).digest();
    private ManagedSummaryHost(){}
    public static void main(String[] args)throws Exception{
        require(args.length==2,"Exact mode/config required");
        if(args[0].equals("install")){ManagedApplications.adminInstall(Path.of(args[1]));return;}
        JsonNode config=SummaryApplicationFactory.JSON.readTree(bounded(Path.of(args[1]),65536));
        require(config.propertyNames().equals(Set.of("schema","bundleDirectory","definitionFile","profileFile","controlDirectory","jdbcUrl","jdbcUser","jdbcPasswordFile","businessTokenFile","modelCredentialFile","materialKeyFile","inboxKeyFile","listenPort")),"Host configuration fields");
        require(text(config,"schema").equals("example.managed-summary-host/1"),"Host configuration schema");
        Path controls=Path.of(text(config,"controlDirectory"));require(Files.isDirectory(controls,LinkOption.NOFOLLOW_LINKS),"Dedicated controls directory required");Path bundle=Path.of(text(config,"bundleDirectory"));
        if(args[0].equals("prepare")){
            var prepared=ManagedApplications.prepareSummary(new SummaryApplicationFactory(null,controls),bounded(Path.of(text(config,"definitionFile")),65536));
            prepared.write(bundle);System.out.println("PREPARED "+prepared.releaseRef());return;
        }
        require(args[0].equals("serve"),"Unknown Host mode");
        var pool=new HikariConfig();require(text(config,"jdbcUrl").startsWith("jdbc:postgresql://127.0.0.1:"),"Owned loopback PG required");
        pool.setJdbcUrl(text(config,"jdbcUrl"));pool.setUsername(text(config,"jdbcUser"));pool.setPassword(secret(config,"jdbcPasswordFile"));pool.setMaximumPoolSize(12);pool.setMinimumIdle(0);pool.setPoolName("managed-summary-example");
        var database=new HikariDataSource(pool);ManagedApplications.Opened opened=null;boolean launched=false;
        try{
            var models=PostgresModelAttemptStore.managed(database,NAMESPACE,20);
            var factory=new SummaryApplicationFactory(models,controls);var prepared=ManagedApplications.load(factory,bundle);
            opened=ManagedApplications.open(prepared,factory,ref->{require(ref.equals(SummaryApplicationFactory.CREDENTIAL),"Undeclared credential");try{return secret(config,"modelCredentialFile");}catch(Exception e){throw new IllegalStateException("Model credential unavailable");}},SCOPE);
            var retrieval=new PostgresContextRetrievalBindings(List.of(),q->true,Duration.ofMinutes(2));
            var registered=RegisteredManagedExecutionHost.create(List.of(opened.publication()),retrieval,models,new PostgresManagedRuntime.SummarySettings(
                List.of(new ContextOptions.SummaryPolicy("summary","s1",SummaryApplicationFactory.SUMMARY_INSTRUCTIONS,q->true)),q->ACTOR.equals(q.actor()),Duration.ofMinutes(2)));
            var runtime=registered.runtime();
            var key=new MaterialEnvelope.KeyMaterial("summary-http-key","k1",new SecretKeySpec(key(config,"materialKeyFile"),"AES"));
            var protection=new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE,SCOPE),key,MaterialEnvelope.KeyRing.of(key));
            var settings=new SessionContractSettings(profile(Path.of(text(config,"profileFile"))),prepared.releaseRef(),NAMESPACE,2,32,32,registered.catalog(),(actor,owner,action)->ACTOR.equals(actor)&&OWNER.equals(owner),InteractionAuthorization.DENY,InteractionMaterialResolver.UNAVAILABLE,Optional.of(protection),EffectDisclosure.ownerAuthorizedReads(new HashSet<>(opened.ownerReadGrants())),runtime);
            var actual=OrderedRuntimeArtifacts.capture();
            var domain=ManagedDomain.of(DomainKey.of(SCOPE.tenantId(),SCOPE.applicationId()),DOMAIN,database,key(config,"inboxKeyFile"),registered.catalog(),actual.artifact(ManagedServiceMain.class).content().digest().substring(7),new PostgresDurableAgentApplication.Settings(100,32,8,Duration.ofMillis(20)),settings,
                builder->builder.runtimeMode(ProcessRuntimeMode.INTERPRETED).stopPolicy(ProcessStopPolicy.boundedDrain(Duration.ofSeconds(2),"summary-example-shutdown"))
                    .worker(new DurableProcessEngineConfig.Worker(true,"summary-http-worker",Duration.ofSeconds(3),Duration.ofMillis(20),Duration.ofMillis(100),10000,32,2,4,2)),runtime);
            var permissions=Set.of(SessionPrincipal.Permission.CREATE_SESSION,SessionPrincipal.Permission.SUBMIT,SessionPrincipal.Permission.READ,SessionPrincipal.Permission.PREPARE_CONTEXT,SessionPrincipal.Permission.CANCEL_CONTEXT_WORK,SessionPrincipal.Permission.USE_CONTEXT);
            String business=secret(config,"businessTokenFile");var application=opened;
            var launch=new ManagedServiceLaunch(List.of(domain),1,token->token.equals(business)?Optional.of(new SessionPrincipal(SCOPE.tenantId(),SCOPE.applicationId(),ACTOR,OWNER,permissions)):Optional.empty(),new InetSocketAddress("127.0.0.1",config.get("listenPort").intValue()),16,128,()->{
                application.close();database.close();long pid=ProcessHandle.current().pid();Files.write(controls.resolve("host-resources-closed-"+pid+".json"),SummaryApplicationFactory.JSON.writeValueAsBytes(Map.of("schema","example.managed-summary-stop/1","pid",pid,"startedAt",ProcessHandle.current().info().startInstant().orElseThrow().toString(),"closedAt",Instant.now().toString())),StandardOpenOption.CREATE_NEW);
            });
            System.out.println("MODE CONTROLLED_DEVELOPMENT; production and model quality NOT_EVALUATED");launched=true;ManagedServiceMain.run(launch);
        }finally{if(!launched){if(opened!=null)opened.close();database.close();}}
    }
    @SuppressWarnings("unchecked") private static EffectiveProfile profile(Path file)throws Exception{
        Map<String,Object> value=SummaryApplicationFactory.JSON.readValue(bounded(file,65536),Map.class);
        var declaration=InternalMaterialCodec.encode(Map.of("schema","example.summary-profile-input/1","mode","CONTROLLED_DEVELOPMENT","productionQualification","NOT_EVALUATED","executionScope",DOMAIN,"originalTemplate",InternalMaterialCodec.encode(value,65536).digest()),65536);
        var execution=(Map<String,Object>)value.get("execution");execution.put("transactionDomainRef",DOMAIN);execution.put("qualificationRef",declaration.digest());
        var canonical=InternalMaterialCodec.encode(value,65536);var base=ProfileReaderV1.readEffective(InternalMaterialCodec.encode(Map.of("value",value,"digest",canonical.digest()),65536).bytes(),65536);
        return EffectiveProfile.withManagedSummaries(EffectiveProfile.withTurnPublication(base),
                EffectiveProfile.ContextLimits.standard(),List.of("summary"));
    }
    private static byte[] key(JsonNode c,String field)throws Exception{byte[] bytes=bounded(Path.of(text(c,field)),32);require(bytes.length==32,"Persistent 32-byte key required");return bytes;}
    private static String secret(JsonNode c,String field)throws Exception{return new String(bounded(Path.of(text(c,field)),16384),StandardCharsets.UTF_8).strip();}
    private static String text(JsonNode c,String field){var value=c.get(field);require(value!=null&&value.isString()&&!value.stringValue().isBlank(),"Text field required");return value.stringValue();}
    private static byte[] bounded(Path file,int maximum)throws Exception{require(Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS),"Regular input required");try(var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){byte[] bytes=input.readNBytes(maximum+1);require(bytes.length<=maximum,"Input bound");return bytes;}}
    private static void require(boolean value,String reason){if(!value)throw new IllegalArgumentException(reason);}
}
