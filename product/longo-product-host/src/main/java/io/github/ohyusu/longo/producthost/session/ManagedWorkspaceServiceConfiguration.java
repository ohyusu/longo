package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.http.*;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;

/** One private service deployment referring to the existing Product registration. No paths or classes come from requests. */
final class ManagedWorkspaceServiceConfiguration {
    private final Path file;
    private final byte[] original;
    private final Object fileKey;
    final JsonNode values;
    final Path productFile;
    final ManagedProductConfiguration product;
    final ScopeContext source;
    final String executionScope, ownerBinding;
    final EffectiveProfile profile;
    final Set<SessionPrincipal.Permission> businessPermissions;
    final Set<RegisteredManagedWorkspaceHost.WorkspaceAction> workspaceActions;
    final boolean approve;
    final Map<CredentialRef, Path> credentials;

    ManagedWorkspaceServiceConfiguration(Path path) throws IOException {
        file = exact(path, true, true); exact(file.getParent(), false, true);
        original = ManagedFiles.read(file, 262_144); fileKey = identity(file);
        values = WorkspaceResourceDocuments.read(original, 262_144);
        fields(values, "schema", "productConfiguration", "source", "executionScope", "database", "inboxKeyFile",
                "material", "profileFile", "security", "executor", "auth", "retention", "releases", "credentials");
        if (!text(values,"schema").equals("cfa.workspace-service-configuration/1")) throw invalid();
        productFile = exact(Path.of(text(values,"productConfiguration")), true, true);
        product = ManagedProductConfiguration.read(productFile);
        var s = object(values,"source"); fields(s,"authorityId","tenantId","applicationId");
        source = new ScopeContext(text(s,"authorityId"), text(s,"tenantId"), text(s,"applicationId"));
        executionScope = WireScalars.opaqueRef(text(values,"executionScope"),"executionScope");
        profile = ProfileReaderV1.readEffective(ManagedFiles.read(exact(Path.of(text(values,"profileFile")),true,true),1_048_576),1_048_576);
        if (!(profile.value().execution() instanceof EffectiveProfile.PgExecution pg) || !pg.transactionDomainRef().equals(executionScope)
                || !ManagedProfileCapabilities.workspaceOperations(profile)) throw invalid();
        var auth = object(values,"auth"); fields(auth,"ownerBindingRef","businessPermissions","workspaceActions","approve","management");
        ownerBinding = WireScalars.digest(text(auth,"ownerBindingRef"),"ownerBindingRef");
        businessPermissions = enumSet(auth.get("businessPermissions"), SessionPrincipal.Permission.class, 32);
        workspaceActions = enumSet(auth.get("workspaceActions"), RegisteredManagedWorkspaceHost.WorkspaceAction.class, 16);
        approve = bool(auth,"approve");
        if (!businessPermissions.contains(SessionPrincipal.Permission.READ)
                || approve && !businessPermissions.contains(SessionPrincipal.Permission.RESPOND)) throw invalid();
        array(auth.get("management"),0,64);
        Map<CredentialRef,Path> secrets = new LinkedHashMap<>();
        for (var value : array(values.get("credentials"),1,128)) {
            fields(value,"authorityId","logicalId","secretFile");
            var ref = new CredentialRef(text(value,"authorityId"),text(value,"logicalId"));
            if (secrets.putIfAbsent(ref,exact(Path.of(text(value,"secretFile")),true,true)) != null) throw invalid();
        }
        credentials = Map.copyOf(secrets);
        array(values.get("releases"),1,128);
        fields(object(values,"database"),"url","user","passwordFile");
        fields(object(values,"security"),"authorityId","realmId");
        materialActor(values.get("executor"));
        fields(object(values,"retention"),"contentDirectory","pinsDirectory","qualificationRegistry","qualificationAuthorities","journalRetentionMillis");
    }

    void requireCurrent() {
        try {
            exact(file,true,true); exact(file.getParent(),false,true);
            if (!fileKey.equals(identity(file)) || !Arrays.equals(original,ManagedFiles.read(file,262_144))) throw invalid();
            product.requireCurrentRegistration();
        } catch (IOException unavailable) { throw new IllegalStateException("Managed service registration unavailable",unavailable); }
    }
    TrustedOwner originalOwner() { return new TrustedOwner(product.actor(),ownerBinding,action -> permits(product.actor(),ownerBinding,action)); }
    boolean permits(CommandIntentInput.IntentActor actor,String binding,TrustedOwner.Action action) {
        requireCurrent();
        return actor.equals(product.actor()) && binding.equals(ownerBinding)
                && businessPermissions.contains(SessionPrincipal.Permission.valueOf(action.name()));
    }
    SessionRequestAuthenticator business() {
        return token -> {
            requireCurrent();
            return equalSecret(token,product.currentCredential()) ? Optional.of(new SessionPrincipal(source.tenantId(),source.applicationId(),
                    product.actor(),ownerBinding,businessPermissions)) : Optional.empty();
        };
    }
    Optional<ManagementRequestAuthenticator> management() throws IOException {
        var grants = new ArrayList<ManagementGrant>();
        for (var grant : array(object(values,"auth").get("management"),0,64)) {
            fields(grant,"actor","credentialFile","permissions");
            var actor = materialActor(grant.get("actor"));
            grants.add(new ManagementGrant(new ManagementPrincipal(source.tenantId(),source.applicationId(),
                    new CommandIntentInput.IntentActor(actor.issuerId(),actor.subjectId(),CommandIntentInput.ActorKind.valueOf(actor.kind().name())),
                    enumSet(grant.get("permissions"),ManagementPrincipal.Permission.class,8)),exact(Path.of(text(grant,"credentialFile")),true,true)));
        }
        if (grants.isEmpty()) return Optional.empty();
        return Optional.of(token -> {
            requireCurrent(); ManagementPrincipal found = null;
            for (var grant : grants) if (equalSecret(token,secret(grant.credential()))) {
                if (found != null) throw invalid(); found = grant.principal();
            }
            return Optional.ofNullable(found);
        });
    }
    private record ManagementGrant(ManagementPrincipal principal,Path credential) {}
    InteractionAuthorization interactions() {
        return (actor,interaction,action) -> { requireCurrent(); return approve && actor.equals(product.actor())
                && businessPermissions.contains(SessionPrincipal.Permission.RESPOND); };
    }
    void workspace(io.github.ohyusu.longo.api.session.SessionRef session,RegisteredManagedWorkspaceHost.WorkspaceAction action) {
        requireCurrent(); if (!workspaceActions.contains(action)) throw new IllegalStateException("Managed Workspace action unavailable");
    }
    EffectDisclosure disclosure() { return disclosure(List.of()); }
    EffectDisclosure disclosure(List<ReleaseManifest> publications) {
        var readGrants = new HashSet<EffectDisclosure.OwnerReadGrant>();
        for (var release : List.copyOf(publications)) {
            for (String name : List.of("read_file", "read_files", "list_files", "search_files")) {
                if (!release.toolBindings().containsKey(name)) continue;
                if (!(release.toolBindings().get(name) instanceof ReadToolBinding tool)
                        || !tool.resourceSlot().equals("workspace-read") || !tool.credentialSlot().equals("workspace-read-access")
                        || !(release.resourceContracts().get(tool.resourceSlot()) instanceof ReadResourceContract resource)
                        || !resource.credentialSlot().equals(tool.credentialSlot())
                        || !release.credentialSlots().containsKey(tool.credentialSlot())
                        || !release.credentialSlots().get(tool.credentialSlot()).audience().equals("original-workspace")) throw invalid();
                readGrants.add(new EffectDisclosure.OwnerReadGrant(release, name, tool.resourceSlot(),
                        resource.contract().content().digest(), tool.credentialSlot()));
            }
        }
        var ownerReads = readGrants.isEmpty() ? EffectDisclosure.DENY : EffectDisclosure.ownerAuthorizedReads(readGrants);
        String view = InternalMaterialCodec.encode(Map.of("schema","cfa.workspace-service-disclosure/1",
                "configurationRef","sha256:"+WorkspaceResourceDocuments.digest(original),
                "readGrantRef",ownerReads.viewRef(originalOwner())),65_536).digest();
        return new EffectDisclosure() {
            public String viewRef(TrustedOwner viewer) {
                requireCurrent();viewer.require(TrustedOwner.Action.READ);
                if(!ManagedWorkspaceServiceConfiguration.this.permits(viewer.actor(),viewer.ownerBindingRef(),TrustedOwner.Action.READ))throw invalid();
                return view;
            }
            public boolean permits(TrustedOwner viewer,io.github.ohyusu.longo.api.session.TurnRef turn,PreparedCall original) { return false; }
            public boolean permitsRead(TrustedOwner viewer, ReadDisclosureBinding original) {
                requireCurrent();
                return workspaceActions.contains(RegisteredManagedWorkspaceHost.WorkspaceAction.READ)
                        && viewer.currentAuthority().test(TrustedOwner.Action.READ)
                        && ManagedWorkspaceServiceConfiguration.this.permits(viewer.actor(),viewer.ownerBindingRef(),TrustedOwner.Action.READ)
                        && ownerReads.permitsRead(viewer,original);
            }
            public boolean permitsOperation(TrustedOwner viewer,io.github.ohyusu.longo.api.session.TurnRef turn,PreparedOperation original) {
                requireCurrent();
                WorkspaceTarget target = original instanceof PreparedWorkspaceMutation mutation ? mutation.target()
                        : original instanceof PreparedWorkspaceCommand command ? command.target() : null;
                return target != null && target.sessionRef().equals(turn.sessionRef()) && turn.equals(original.source().turnRef())
                        && target.storeId().equals(product.storeId().toString()) && target.executionDomainRef().equals(product.executionDomainRef())
                        && workspaceActions.contains(RegisteredManagedWorkspaceHost.WorkspaceAction.READ)
                        && viewer.currentAuthority().test(TrustedOwner.Action.READ)
                        && ManagedWorkspaceServiceConfiguration.this.permits(viewer.actor(),viewer.ownerBindingRef(),TrustedOwner.Action.READ);
            }
        };
    }
    String modelSecret(CredentialRef ref) {
        requireCurrent(); Path path = credentials.get(ref); if (path == null) throw invalid(); return secret(path);
    }
    HikariDataSource database() {
        requireCurrent(); var db = object(values,"database"); String url=text(db,"url");
        if (!url.matches("jdbc:postgresql://[A-Za-z0-9.\\[\\]:_-]+/[A-Za-z0-9_-]+")) throw invalid();
        var pool = new HikariDataSource();
        try {
            pool.setJdbcUrl(url); pool.setUsername(text(db,"user")); pool.setPassword(secret(Path.of(text(db,"passwordFile"))));
            pool.addDataSourceProperty("connectTimeout","3"); pool.addDataSourceProperty("socketTimeout","20");
            pool.setPoolName("cfa-managed-workspace-source"); pool.setMaximumPoolSize(16); pool.setMinimumIdle(0);
            pool.setConnectionTimeout(3_000); pool.setValidationTimeout(1_000); pool.setInitializationFailTimeout(-1);
            return pool;
        } catch (RuntimeException | Error failure) { pool.close(); throw failure; }
    }
    MaterialProtection protection() {
        requireCurrent(); var material=object(values,"material"); fields(material,"namespace","keyAuthorityId","writeKeyId","keys");
        String authority=text(material,"keyAuthorityId"),write=text(material,"writeKeyId");
        Map<MaterialEnvelope.KeyIdentity,SecretKey> keys=new LinkedHashMap<>(); SecretKey current=null;
        for(var item:array(material.get("keys"),1,32)) {
            fields(item,"keyId","keyFile"); String id=text(item,"keyId");
            var key=new SecretKeySpec(key(Path.of(text(item,"keyFile"))),"AES");
            if(keys.putIfAbsent(new MaterialEnvelope.KeyIdentity(authority,id),key)!=null)throw invalid();
            if(id.equals(write))current=key;
        }
        if(current==null)throw invalid();
        return new MaterialProtection(new MaterialEnvelope.StorageIdentity(text(material,"namespace"),source),
                new MaterialEnvelope.KeyMaterial(authority,write,current),new MaterialEnvelope.KeyRing(keys));
    }
    byte[] inboxKey() { requireCurrent(); return key(Path.of(text(values,"inboxKeyFile"))); }
    private static byte[] key(Path file) {
        byte[] result=Base64.getDecoder().decode(secret(file)); if(result.length!=32)throw invalid(); return result;
    }
    static String secret(Path path) {
        try {
            byte[] bytes=ManagedFiles.read(exact(path,true,true),8192); String result=new String(bytes,StandardCharsets.UTF_8).strip();
            if(result.isEmpty()||!result.matches("[\\x21-\\x7e]+"))throw invalid(); return result;
        } catch(IOException unavailable){throw new IllegalStateException("Managed private credential unavailable",unavailable);}
    }
    static Path exact(Path path,boolean file,boolean privateAccess) throws IOException {
        if(!path.isAbsolute()||!path.equals(path.normalize())||!path.equals(path.toRealPath())||Files.isSymbolicLink(path)
                || (file ? !Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) : !Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)))throw invalid();
        if(privateAccess) {
            OwnerPrivateStateFiles.requirePrivate(path,"Managed service deployment");
            var current=FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
            if(!Files.getOwner(path,LinkOption.NOFOLLOW_LINKS).equals(current))throw invalid();
        }
        return path;
    }
    static ActorRef materialActor(JsonNode node) {
        fields(node,"issuerId","subjectId","kind");return new ActorRef(text(node,"issuerId"),text(node,"subjectId"),ActorRef.Kind.valueOf(text(node,"kind")));
    }
    static List<JsonNode> array(JsonNode node,int minimum,int maximum) {
        if(node==null||!node.isArray()||node.size()<minimum||node.size()>maximum)throw invalid();
        var result=new ArrayList<JsonNode>();node.forEach(result::add);return List.copyOf(result);
    }
    static void fields(JsonNode node,String... fields){if(node==null||!node.isObject()||!node.propertyNames().equals(Set.of(fields)))throw invalid();}
    static String text(JsonNode node,String field){return WorkspaceResourceDocuments.string(node,field);}
    static JsonNode object(JsonNode node,String field){return WorkspaceResourceDocuments.object(node,field);}
    static boolean bool(JsonNode node,String field){JsonNode value=node.get(field);if(value==null||!value.isBoolean())throw invalid();return value.booleanValue();}
    static long positive(JsonNode node,String field,long maximum){long v=WireScalars.parsePositiveCount(text(node,field),field);if(v>maximum)throw invalid();return v;}
    private static <E extends Enum<E>> Set<E> enumSet(JsonNode node,Class<E> type,int maximum){
        var result=new HashSet<E>();for(var value:array(node,0,maximum)){if(!value.isString()||!result.add(Enum.valueOf(type,value.stringValue())))throw invalid();}return Set.copyOf(result);
    }
    private static Object identity(Path path)throws IOException{Object key=Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS).fileKey();if(key==null)throw invalid();return key;}
    private static boolean equalSecret(String actual,String expected){return actual!=null&&actual.length()<=8192&&MessageDigest.isEqual(actual.getBytes(StandardCharsets.UTF_8),expected.getBytes(StandardCharsets.UTF_8));}
    static IllegalArgumentException invalid(){return new IllegalArgumentException("Invalid Managed Workspace service configuration");}
    @Override public String toString(){return "ManagedWorkspaceServiceConfiguration[redacted]";}
}
