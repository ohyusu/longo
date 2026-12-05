package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.service.*;
import io.github.ohyusu.longo.service.application.release.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import static io.github.ohyusu.longo.producthost.session.ManagedWorkspaceServiceConfiguration.*;

/** Fixed first-party file bootstrap for ManagedServiceMain. It borrows the original Product registration and store. @hidden */
public final class ManagedWorkspaceServiceBootstrap implements ManagedServiceBootstrap {
    public ManagedWorkspaceServiceBootstrap() {}

    @Override public ManagedServiceLaunch create(Path configurationFile) {
        var owned = new Ownership();
        try {
            var config = new ManagedWorkspaceServiceConfiguration(configurationFile);
            var product = config.product;
            var retained = object(config.values,"retention");
            Path contentPath=exact(Path.of(text(retained,"contentDirectory")),false,true);
            Path pins=exact(Path.of(text(retained,"pinsDirectory")),false,true);
            Path registry=exact(Path.of(text(retained,"qualificationRegistry")),true,true);
            var authorities=new HashSet<ActorRef>();
            for(var actor:array(retained.get("qualificationAuthorities"),1,64))if(!authorities.add(materialActor(actor)))throw invalid();
            var content=FileRetainedContent.open(contentPath,pins);
            var measured=MeasuredRuntime.capture(contentPath,ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_SCHEMA,
                    ManagedWorkspaceDefinition.RUNTIME_ENVIRONMENT_CODEC,List.of());
            var actual=OrderedRuntimeArtifacts.capture();
            var releases=new ArrayList<ManagedWorkspaceServiceAssembly.Release>();
            var refs=new HashSet<String>();var usedCredentials=new HashSet<CredentialRef>();
            for(var declared:array(config.values.get("releases"),1,128)) {
                fields(declared,"bundle","compatibilityRef");
                var publication=PreparedRelease.load(exact(Path.of(text(declared,"bundle")),false,true));
                var spec=ManagedWorkspaceReleaseSpec.read(publication.definitionBytes());
                if(!refs.add(publication.manifest().digest())||!spec.source().equals(config.source)
                        ||!spec.executionDomainRef().equals(product.executionDomainRef()))throw invalid();
                usedCredentials.add(spec.model().credential());
                var definition=ManagedWorkspaceDefinitionFactory.open(publication,text(declared,"compatibilityRef"),actual,
                        model->model(config,model),commands(config,spec));
                owned.add(definition);releases.add(definition.registration());
            }
            if(!usedCredentials.equals(config.credentials.keySet())||!refs.contains(product.releaseRef()))throw invalid();
            var protection=config.protection();
            var security=object(config.values,"security");
            var pool=config.database();owned.addFirst(pool);
            var domain=new ManagedWorkspaceServiceAssembly.Domain(config.source,config.executionScope,pool,config.inboxKey(),
                    actual.artifact(ManagedServiceMain.class).content().digest().substring(7),
                    PostgresDurableAgentApplication.Settings.defaults(),config.profile,protection,config::permits,
                    config.interactions(),new SecurityAuthority(text(security,"authorityId"),text(security,"realmId")),
                    materialActor(config.values.get("executor")),config.originalOwner(),config::workspace,
                    config.disclosure(releases.stream().map(value->value.publication().manifest()).toList()),
                    Duration.ofMillis(positive(retained,"journalRetentionMillis",31_536_000_000L)),builder->{});
            var endpoint=product.endpoint();
            var listener=new ManagedWorkspaceServiceAssembly.Listener(config.business(),config.management(),
                    new InetSocketAddress(endpoint.getHost(),endpoint.getPort()),16,128,owned);
            return ManagedWorkspaceServiceAssembly.create(config.productFile,domain,
                    new ManagedWorkspaceServiceAssembly.RuntimeRegistration(content,measured,registry,authorities),releases,listener);
        }catch(Exception|Error failure){
            try{owned.close();}catch(Exception|Error cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
            if(failure instanceof Error error)throw error;
            throw new IllegalStateException("Managed Workspace service bootstrap unavailable",failure);
        }
    }

    /** No system environment or navigation profile participates in execution model selection. */
    static ProductModelHandle model(ManagedWorkspaceServiceConfiguration config,ManagedWorkspaceReleaseSpec.Model model){
        return ProductModelFactory.create(modelConfiguration(config,model));
    }

    static ProductHostConfiguration modelConfiguration(ManagedWorkspaceServiceConfiguration config,ManagedWorkspaceReleaseSpec.Model model){
        config.requireCurrent();
        var provider=Arrays.stream(ProductHostConfiguration.Provider.values()).filter(v->v.id().equals(model.providerId())).findFirst().orElseThrow(ManagedWorkspaceServiceConfiguration::invalid);
        // This Product provider constructor uses exact whole-second transport windows. Never round a published window.
        if(model.responseWindowMillis()%1000!=0)throw new IllegalArgumentException("Published response window requires an exact supported provider duration");
        Map<String,String> environment=new LinkedHashMap<>();
        environment.put("LONGO_PROVIDER",provider.id());environment.put("LONGO_MODEL",model.providerModelId());
        environment.put("LONGO_BASE_URL",model.endpointUri());
        environment.put(provider.apiKeyEnvironment(),config.modelSecret(model.credential()));
        environment.put("LONGO_MODEL_TIMEOUT_SECONDS",Long.toString(model.responseWindowMillis()/1000));
        environment.put("LONGO_SESSION_DIRECTORY",config.product.catalogDirectory().toString());
        environment.put("LONGO_PRODUCT_STATE_FILE",config.product.catalogDirectory().resolve("managed-model-state.json").toString());
        if(model.options().containsKey("maxOutputTokens"))environment.put("LONGO_MAX_OUTPUT_TOKENS",model.options().get("maxOutputTokens"));
        if(model.options().containsKey("reasoningEffort")){
            String field=switch(provider){case DEEPSEEK->"LONGO_DEEPSEEK_REASONING_EFFORT";
                case OPENAI,OPENAI_COMPATIBLE->"LONGO_OPENAI_REASONING_EFFORT";default->throw invalid();};
            environment.put(field,model.options().get("reasoningEffort"));
        }
        return ProductHostConfiguration.fromEnvironment(environment,config.product.workspaceRoot());
    }

    static Map<String,Function<WorkspaceTarget,ManagedWorkspaceCommandConfiguration>> commands(
            ManagedWorkspaceServiceConfiguration config,ManagedWorkspaceReleaseSpec spec)throws Exception{
        if(!spec.commandsEnabled())return Map.of();
        var command=config.product.commands();
        if(command instanceof ManagedProductConfiguration.DisabledCommands)throw new IllegalArgumentException("Published commands require an explicit deployment backend");
        if(command instanceof ManagedProductConfiguration.OciCommands oci){
            if(oci.shellEnabled()!=spec.shellEnabled()||oci.maximumDuration().toMillis()!=spec.toolTimeoutMillis())throw invalid();
            var product=config.product;
            var store=ProductResourceStore.openExisting(product.catalogDirectory(),product.workspaceRoot(),product.modelProfile());
            var setup=product.commandSetup(store).orElseThrow(ManagedWorkspaceServiceConfiguration::invalid);
            return Map.of("run_command",target->{
                config.requireCurrent();
                try{return setup.openPrepared(target);}catch(java.io.IOException unavailable){throw new IllegalStateException("workspace.command-setup-not-ready",unavailable);}
            });
        }
        if(!(command instanceof ManagedProductConfiguration.HostCommands host))throw invalid();
        if(host.shellEnabled()!=spec.shellEnabled()||host.maximumDuration().toMillis()!=spec.toolTimeoutMillis())throw invalid();
        Path home=host.homeDirectory(), temporary=host.temporaryDirectory();
        Map<String,String> environment=new TreeMap<>(host.environment());
        environment.put("HOME",home.toString());environment.put("TMPDIR",temporary.toString());
        var selected=new ManagedWorkspaceCommandConfiguration(CommandRunner.unconfinedHost(),home,temporary,host.shellEnabled(),
                host.projectBuildSystem(),host.maximumDuration(),environment);
        // Explicit development backend: construction has no probe/recovery, and process exit never settles durable W.
        return Map.of("run_command",target->{
            config.requireCurrent();
            if(!target.storeId().equals(config.product.storeId().toString())||!target.executionDomainRef().equals(config.product.executionDomainRef()))throw invalid();
            return selected;
        });
    }

    /** A single cleanup owner survives both failed construction and ManagedServiceMain shutdown. */
    private static final class Ownership implements AutoCloseable{
        private final List<AutoCloseable> resources=new ArrayList<>();private boolean started,finished;private Throwable failure;
        synchronized void add(AutoCloseable value){if(started)throw new IllegalStateException("Managed resources already closing");resources.add(Objects.requireNonNull(value));}
        synchronized void addFirst(AutoCloseable value){if(started)throw new IllegalStateException("Managed resources already closing");resources.add(0,Objects.requireNonNull(value));}
        @Override public synchronized void close()throws Exception{
            if(started){if(!finished||failure!=null)throw new IllegalStateException("Managed resource cleanup unconfirmed",failure);return;}
            started=true;
            for(int i=resources.size()-1;i>=0;i--)try{resources.get(i).close();}catch(Exception|Error problem){if(failure==null)failure=problem;else if(failure!=problem)failure.addSuppressed(problem);}
            finished=true;if(failure instanceof Error error)throw error;if(failure!=null)throw new IllegalStateException("Managed resource cleanup unconfirmed",failure);
        }
    }
}
