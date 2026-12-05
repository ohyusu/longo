package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Executes the production root/storage/AEAD seam through controlled JDBC, without claiming PG concurrency. */
class PostgresReleaseMaterialsTest {
    static final SessionRef SESSION=SessionRef.of("scope","session");
    static final TurnRef TURN=TurnRef.of(SESSION,"turn");
    static final String NAMESPACE="materials";

    @Test void readsCurrentCapabilityVariantsOnlyUnderTheirExactSessionOrTurnRoot() throws Exception {
        var v1=ReleaseManifest.read(SkillMaterialClosureTest.resource("release"));
        for(var release:List.of(v1,SkillMaterialClosureTest.reviewed(v1),workspace(v1))) {
            var db=new Database(release,"SESSION","session",Optional.empty());
            var settings=settings(release,Optional.empty());
            assertArrayEquals(release.bytes(),PostgresReleaseMaterials.readSession(db.connection(),settings,SESSION,release.digest()).bytes());
            assertEquals(1,db.contentReads);
            assertThrows(SessionAuthorityException.class,()->PostgresReleaseMaterials.readSession(db.connection(),settings,SessionRef.of("other","session"),release.digest()));
            assertEquals(1,db.contentReads);
            db.ownerKind="TURN";db.ownerId="turn";
            assertEquals(release.digest(),PostgresReleaseMaterials.readTurn(db.connection(),settings,TURN,release.digest()).digest());
            assertThrows(SessionAuthorityException.class,()->PostgresReleaseMaterials.readTurn(db.connection(),settings,TurnRef.of(SESSION,"another"),release.digest()));
        }
    }

    @Test void absentDuplicateAndUnsupportedRootsFailBeforeReadingContent() throws Exception {
        var release=SkillMaterialClosureTest.reviewed(ReleaseManifest.read(SkillMaterialClosureTest.resource("release")));
        var db=new Database(release,"SESSION","session",Optional.empty());var settings=settings(release,Optional.empty());
        for(var schemas:List.of(List.<String>of(),List.of(release.schema(),release.schema()),List.of("compileflow-agent.release/v2"),List.of("compileflow-agent.release/v3"),List.of("compileflow-agent.release/v999"))) {
            db.schemas=schemas;
            assertThrows(SessionAuthorityException.class,()->PostgresReleaseMaterials.readSession(db.connection(),settings,SESSION,release.digest()));
            assertEquals(0,db.contentReads);
        }
        db.schemas=List.of(ReleaseManifest.SCHEMA);db.stored[db.stored.length-1]^=1;
        assertThrows(IllegalStateException.class,()->PostgresReleaseMaterials.readSession(db.connection(),settings,SESSION,release.digest()));
        assertEquals(1,db.contentReads); // A current root never excuses different original content bytes.
    }

    static ReleaseManifest workspace(ReleaseManifest old) {
        var tool=(PgWriteToolBinding)old.toolBindings().get("refund");
        var resource=(PgResourceContract)old.resourceContracts().get("orders");
        return new ReleaseManifest(old.definition(),old.executionArtifacts(),old.modelBindings(),Map.of("workspace",
                new WorkspaceToolBinding(WorkspaceToolBinding.Operation.MUTATION,tool.contract(),tool.implementation(),
                        tool.prepareImplementation(),tool.queryImplementation(),tool.inputSchema(),tool.outputSchema(),"workspace")),
                old.policies(),old.codecs(),old.runtimeContract(),Map.of("workspace",new WorkspaceResourceContract(
                        resource.resolver(),resource.contract(),"sha256:"+"a".repeat(64))),old.credentialSlots());
    }

    @Test void selectedRootSchemaStillAuthenticatesEnvelopeAndOriginalDigest() throws Exception {
        var release=SkillMaterialClosureTest.reviewed(ReleaseManifest.read(SkillMaterialClosureTest.resource("release")));
        var key=new MaterialEnvelope.KeyMaterial("key-authority","key1",new SecretKeySpec(new byte[32],"AES"));
        var protection=new MaterialProtection(new MaterialEnvelope.StorageIdentity(NAMESPACE,new ScopeContext("authority","tenant","app")),key,MaterialEnvelope.KeyRing.of(key));
        var db=new Database(release,"SESSION","session",Optional.of(protection));var settings=settings(release,Optional.of(protection));
        assertEquals(release.digest(),PostgresReleaseMaterials.readSession(db.connection(),settings,SESSION,release.digest()).digest());
        db.plaintextSchema="compileflow-agent.release/v2";
        assertThrows(IllegalStateException.class,()->PostgresReleaseMaterials.readSession(db.connection(),settings,SESSION,release.digest()));
        db.plaintextSchema=release.schema();db.stored[db.stored.length-1]^=1;
        assertThrows(IllegalArgumentException.class,()->PostgresReleaseMaterials.readSession(db.connection(),settings,SESSION,release.digest()));
    }

    static SessionContractSettings settings(ReleaseManifest release,Optional<MaterialProtection> protection)throws Exception {
        var profile=ProfileReaderV1.readEffective(SkillMaterialClosureTest.resource("readonly-profile"),1_048_576);
        return new SessionContractSettings(profile,release.digest(),NAMESPACE,1,1,1,ref->Optional.empty(),(actor,owner,action)->false,
                InteractionAuthorization.DENY,InteractionMaterialResolver.UNAVAILABLE,protection);
    }
    static final class Database {
        final ReleaseManifest release;String ownerKind,ownerId,plaintextSchema;List<String> schemas;byte[] stored;String format;int contentReads;
        Database(ReleaseManifest release,String ownerKind,String ownerId,Optional<MaterialProtection> protection) {
            this.release=release;this.ownerKind=ownerKind;this.ownerId=ownerId;schemas=List.of(release.schema());plaintextSchema=protection.isPresent()?release.schema():null;
            stored=protection.map(p->MaterialEnvelope.seal(release.bytes(),release.schema(),p.identity(),p.writeKey())).orElseGet(release::bytes);
            format=protection.isPresent()?"AEAD_V1":"PLAINTEXT";
        }
        Connection connection(){return proxy(Connection.class,(p,m,a)->{
            if(m.getName().equals("prepareStatement"))return statement((String)a[0]);
            if(m.getName().equals("close"))return null;throw new AssertionError(m.getName());
        });}
        PreparedStatement statement(String sql){var parameters=new HashMap<Integer,Object>();return proxy(PreparedStatement.class,(p,m,a)->{
            if(m.getName().equals("setString")){parameters.put((Integer)a[0],a[1]);return null;}
            if(m.getName().equals("setQueryTimeout")||m.getName().equals("close"))return null;
            if(!m.getName().equals("executeQuery"))throw new AssertionError(m.getName());
            List<Object[]> values;
            if(sql.startsWith("SELECT schema_id FROM")) {
                boolean exact=Objects.equals(parameters.get(1),SESSION.scope())&&Objects.equals(parameters.get(2),ownerKind)&&Objects.equals(parameters.get(3),ownerId)&&Objects.equals(parameters.get(4),NAMESPACE)&&Objects.equals(parameters.get(5),release.digest().substring(7));
                values=exact?schemas.stream().map(s->new Object[]{s}).toList():List.of();
            }else if(sql.startsWith("SELECT content,storage_format,plaintext_schema")) {
                assertEquals(NAMESPACE,parameters.get(1));assertEquals(release.digest().substring(7),parameters.get(2));contentReads++;
                values=Collections.singletonList(new Object[]{stored,format,plaintextSchema});
            }else throw new AssertionError(sql);
            int[] index={-1};return proxy(ResultSet.class,(r,method,args)->switch(method.getName()){
                case "next"->++index[0]<values.size();case "getString","getBytes"->values.get(index[0])[(Integer)args[0]-1];case "close"->null;default->throw new AssertionError(method.getName());});
        });}
    }
    @SuppressWarnings("unchecked") static <T>T proxy(Class<T> type,InvocationHandler handler){return(T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler);}
}
