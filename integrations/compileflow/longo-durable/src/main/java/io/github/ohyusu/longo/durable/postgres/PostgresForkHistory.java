package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.sql.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;

/** The original facts behind a Fork genesis; neither a copied Run nor an execution authority. */
final class PostgresForkHistory {
    static final String GENESIS = "cfa.pg-fork-source/1";
    static final String SOURCE = "cfa.fork-source/1";
    static final String STORAGE = "PG_SESSION_FACTS";
    static final String MANIFEST = "cfa.pg-fork-history/1";
    static final String COORDINATES = "PG_SESSION_FACT_POSITION";
    static final int MAX_FACTS = 65_536;
    static final long MAX_BYTES = 64L * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    record Fact(String sourceScope, String sourceSession, long position, String runId, Long sequence,
            String kind, String schema, String ref, long bytes, long publicationSequence) {
        Fact {
            WireScalars.opaqueRef(sourceScope,"sourceScope"); WireScalars.opaqueRef(sourceSession,"sourceSession");
            UUID.fromString(runId); WireScalars.digest(ref,"factRef");
            if(position<1 || bytes<5 || publicationSequence<0 || !Set.of("INPUT","EMISSION").contains(kind)
                    || kind.equals("INPUT")!=(sequence==null) || sequence!=null && sequence<1) throw integrity();
        }
        SessionRef source() { return SessionRef.of(sourceScope,sourceSession); }
        Map<String,Object> value() {
            var v=new LinkedHashMap<String,Object>();
            v.put("sourceScope",sourceScope);v.put("sourceSession",sourceSession);v.put("position",Long.toString(position));
            v.put("runId",runId);if(sequence!=null)v.put("sequence",Long.toString(sequence));v.put("kind",kind);
            v.put("schema",schema);v.put("ref",ref);v.put("bytes",Long.toString(bytes));v.put("publicationSequence",Long.toString(publicationSequence));return v;
        }
    }
    interface History {
        List<Fact> facts();
        List<AgentMessage> messages();
    }

    // An existing prefix may belong to an original Session (depth zero) or the deepest legal fork.
    record Prefix(int depth, List<Fact> facts, List<AgentMessage> messages, long bytes) implements History {
        Prefix {
            facts = List.copyOf(facts);
            messages = List.copyOf(messages);
            if (depth < 0 || depth > 16 || facts.size() > MAX_FACTS || messages.size() > MAX_FACTS
                    || bytes < 0 || bytes > MAX_BYTES) throw capacity();
        }
        Snapshot fork() { return new Snapshot(depth + 1, facts, messages, bytes); }
    }
    record Snapshot(int depth, List<Fact> facts, List<AgentMessage> messages, long bytes) implements History {
        Snapshot { facts=List.copyOf(facts);messages=List.copyOf(messages);if(depth<1||depth>16||facts.size()>MAX_FACTS||messages.size()>MAX_FACTS||bytes<0||bytes>MAX_BYTES)throw capacity(); }
    }
    private PostgresForkHistory() {}

    /** Reads one complete source prefix under its original Session lock; inherited facts retain original coordinates. */
    static Snapshot capture(Connection c,String domain,SessionContractSettings settings,SessionRef source,long head) throws SQLException {
        return readPrefix(c, domain, settings, source, head).fork();
    }

    static Prefix readPrefix(Connection c, String domain, SessionContractSettings settings, SessionRef source,
            long head) throws SQLException {
        if(head<0)throw integrity();
        if(c.getAutoCommit())throw new IllegalArgumentException("Fork source reads require the original transaction");
        var result=new ArrayList<Fact>();int depth=0;long position=0,total=0;
        try(var statement=c.prepareStatement("SELECT position,origin_kind,schema_id,run_id,emission_seq,digest,payload FROM cfa_durable_session_fact WHERE scope_id=? AND session_id=? AND position<=? ORDER BY position LIMIT ?")) {
            statement.setString(1,domain);statement.setString(2,source.sessionId());statement.setLong(3,head);
            statement.setInt(4,MAX_FACTS+1);statement.setFetchSize(1);
            try(var rows=statement.executeQuery()) {
                while(rows.next()) {
                    if(rows.getLong("position")!=++position||position>MAX_FACTS)throw integrity();
                    String kind=rows.getString("origin_kind");
                    byte[] payload=rows.getBytes("payload");
                    if(!"MUTATION".equals(kind)) {
                        total=Math.addExact(total,payload.length);
                        if(total>MAX_BYTES||result.size()>=MAX_FACTS)throw capacity();
                    }
                    String digest=rows.getString("digest");
                    if(!sha(payload).equals(digest))throw integrity();
                    if("MUTATION".equals(kind)) {
                        if(position!=1||!GENESIS.equals(rows.getString("schema_id")))throw integrity();
                        Snapshot prior=load(c,domain,settings,source,payload,MAX_BYTES,MAX_FACTS);
                        depth=prior.depth();
                        total=prior.bytes();result.addAll(prior.facts());continue;
                    }
                    String run=rows.getString("run_id");
                    Row admission=one(c,"SELECT input_position,publication_seq,settled_final_seq FROM cfa_durable_admission WHERE scope_id=? AND session_id=? AND run_id=?",domain,source.sessionId(),UUID.fromString(run));
                    Long publication=admission.value("publication_seq")==null?null:admission.number("publication_seq");
                    if(publication==null && admission.value("settled_final_seq")!=null)publication=admission.number("settled_final_seq");
                    if(publication==null || admission.number("input_position")+publication>head)throw fail(SessionAuthorityException.Reason.INVALID_HISTORY_HEAD);
                    Number sequence=(Number)rows.getObject("emission_seq");long seq=sequence==null?0:sequence.longValue();
                    if(admission.number("input_position")+seq!=position)throw integrity();
                    result.add(new Fact(source.scope(),source.sessionId(),position,run,seq==0?null:seq,kind,rows.getString("schema_id"),"sha256:"+digest,payload.length,publication));
                }
            }
        }
        if(position!=head)throw integrity();
        var messages=reconstruct(result, fact -> original(c,domain,fact));
        return new Prefix(depth,result,messages,total);
    }

    /** Pins exact original payloads and the immutable manifest in the target's existing retention roots. */
    static String retain(Connection c,String domain,SessionContractSettings settings,SessionRef target,Snapshot snapshot) throws SQLException {
        for(Fact fact:snapshot.facts()) {
            byte[] bytes=original(c,domain,fact);
            String retained=PostgresSessionMaterials.retain(c,settings,target.scope(),"SESSION",target.sessionId(),fact.schema(),bytes);
            if(!retained.equals(fact.ref()))throw integrity();
        }
        var material=Map.of("schema",MANIFEST,"coordinates",COORDINATES,"depth",Integer.toString(snapshot.depth()),
                "facts",snapshot.facts().stream().map(Fact::value).toList(),"sourceBytes",Long.toString(snapshot.bytes()));
        byte[] encoded=PostgresSessionMaterials.canonical(material);if(encoded.length>16*1024*1024)throw capacity();
        return PostgresSessionMaterials.retain(c,settings,target.scope(),"SESSION",target.sessionId(),MANIFEST,encoded);
    }

    static byte[] sourceMaterial(String sourceViewRef,String historyRef) {
        WireScalars.digest(sourceViewRef,"sourceViewRef");WireScalars.digest(historyRef,"historyRef");
        return PostgresSessionMaterials.canonical(Map.of("schema",SOURCE,"storage",STORAGE,"sourceViewRef",sourceViewRef,"historyRef",historyRef));
    }
    static String historyRef(byte[] material,String sourceViewRef) {
        var source=AgentObservationCodec.exactMap(JSON.readValue(material,Map.class),Set.of("schema","storage","sourceViewRef","historyRef"),"Fork source");
        if(!SOURCE.equals(source.get("schema"))||!STORAGE.equals(source.get("storage"))||!sourceViewRef.equals(source.get("sourceViewRef")))throw integrity();
        return WireScalars.digest(text(source,"historyRef"),"historyRef");
    }

    static byte[] genesis(String manifestRef) {
        WireScalars.digest(manifestRef,"manifestRef");
        return new DurableStore.Envelope(PostgresSessionMaterials.canonical(Map.of("schema",GENESIS,"coordinates",COORDINATES,"manifestRef",manifestRef))).bytes();
    }

    static Snapshot load(Connection c,String domain,SessionContractSettings settings,SessionRef target,byte[] envelope,long maximumBytes,int maximumFacts) throws SQLException {
        if(maximumBytes<0||maximumBytes>MAX_BYTES||maximumFacts<0||maximumFacts>MAX_FACTS)throw new IllegalArgumentException("Invalid Fork history bound");
        Map<String,Object> genesis=AgentObservationCodec.exactMap(JSON.readValue(DurableStore.Envelope.fromStoredBytes(envelope).payload(),Map.class),Set.of("schema","coordinates","manifestRef"),"Fork genesis");
        if(!GENESIS.equals(genesis.get("schema"))||!COORDINATES.equals(genesis.get("coordinates")))throw integrity();
        String ref=(String)genesis.get("manifestRef");WireScalars.digest(ref,"manifestRef");
        requireRoot(c,settings,target,ref,SOURCE);
        Row fork=one(c,"SELECT * FROM cfa_durable_session_fork WHERE scope_id=? AND session_id=?",domain,target.sessionId());
        if(!ref.equals("sha256:"+fork.text("manifest_ref")))throw integrity();
        String view="sha256:"+fork.text("source_view_ref");
        requireRoot(c,settings,target,view,"cfa.fork-source-view/1");
        byte[] viewBytes=PostgresSessionMaterials.read(c,settings,view,"cfa.fork-source-view/1");
        var receipt=PostgresSessionCommands.receipt(one(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",domain,fork.text("fork_command_id")));
        if(!(receipt.result() instanceof io.github.ohyusu.longo.api.session.CommandReceipt.SessionForked created)
                ||!created.sessionRef().equals(target)||created.targetInitialHistoryHead()!=1||!created.source().viewRef().equals(view)
                ||!Arrays.equals(viewBytes,io.github.ohyusu.longo.api.wire.ForkCodec.sourceView(created.source()).bytes()))throw integrity();
        ref=historyRef(PostgresSessionMaterials.read(c,settings,ref,SOURCE),view);
        requireRoot(c,settings,target,ref,MANIFEST);
        Map<String,Object> body=AgentObservationCodec.exactMap(JSON.readValue(PostgresSessionMaterials.read(c,settings,ref,MANIFEST),Map.class),Set.of("schema","coordinates","depth","facts","sourceBytes"),"Fork history");
        if(!MANIFEST.equals(body.get("schema"))||!COORDINATES.equals(body.get("coordinates"))||!(body.get("facts") instanceof List<?> encoded)||encoded.size()>MAX_FACTS)throw integrity();
        if(encoded.size()>maximumFacts)throw capacity();
        var facts=new ArrayList<Fact>();long total=0;
        for(Object value:encoded) {
            Fact fact=decodeFact(value);
            total=Math.addExact(total,fact.bytes());if(total>maximumBytes)throw capacity();facts.add(fact);
        }
        if(total!=number(body,"sourceBytes"))throw integrity();
        List<AgentMessage> messages=reconstruct(facts,fact->{requireRoot(c,settings,target,fact.ref(),fact.schema());byte[] bytes=PostgresSessionMaterials.read(c,settings,fact.ref(),fact.schema());if(bytes.length!=fact.bytes())throw integrity();return bytes;});
        return new Snapshot(Math.toIntExact(number(body,"depth")),facts,messages,total);
    }
    static Fact decodeFact(Object value) {
        if(!(value instanceof Map<?,?> raw))throw integrity();
        var fields=new HashSet<>(Set.of("sourceScope","sourceSession","position","runId","kind","schema","ref","bytes","publicationSequence"));
        boolean input="INPUT".equals(raw.get("kind"));if(!input)fields.add("sequence");
        var fact=AgentObservationCodec.exactMap(value,fields,"Fork fact");
        return new Fact(text(fact,"sourceScope"),text(fact,"sourceSession"),number(fact,"position"),text(fact,"runId"),input?null:number(fact,"sequence"),text(fact,"kind"),text(fact,"schema"),text(fact,"ref"),number(fact,"bytes"),number(fact,"publicationSequence"));
    }
    static Optional<Snapshot> initial(Connection c,String domain,SessionContractSettings settings,SessionRef target) throws SQLException {
        List<Row> first=rows(c,"SELECT * FROM cfa_durable_session_fact WHERE scope_id=? AND session_id=? AND position=1",domain,target.sessionId());
        if(first.isEmpty()||!"MUTATION".equals(first.get(0).text("origin_kind")))return Optional.empty();
        Row row=first.get(0);if(!GENESIS.equals(row.text("schema_id"))||!sha(row.bytes("payload")).equals(row.text("digest")))throw integrity();
        return Optional.of(load(c,domain,settings,target,row.bytes("payload"),MAX_BYTES,MAX_FACTS));
    }
    @FunctionalInterface interface Payload { byte[] read(Fact fact) throws SQLException; }
    static List<AgentMessage> reconstruct(List<Fact> facts,Payload payload) throws SQLException {
        var result=new ArrayList<AgentMessage>();var identities=new HashSet<String>();var runs=new HashSet<String>();
        for(int i=0;i<facts.size();) {
            Fact input=facts.get(i++);if(!input.kind().equals("INPUT")||!runs.add(input.runId()))throw integrity();
            var emissions=new ArrayList<DurableStore.Emission>();
            for(long sequence=1;sequence<=input.publicationSequence();sequence++) {
                if(i>=facts.size())throw integrity();Fact fact=facts.get(i++);
                if(!fact.kind().equals("EMISSION")||!fact.source().equals(input.source())||!fact.runId().equals(input.runId())
                        ||fact.sequence()!=sequence||fact.position()!=input.position()+sequence||fact.publicationSequence()!=input.publicationSequence())throw integrity();
                emissions.add(emission(fact,payload));
            }
            var originalInput=emission(input,payload);
            var run=PostgresDurableAgentHistory.closedRun(new ProcessRunId(input.runId()),originalInput,emissions);
            int canonicalCount=encodedMessageCount(originalInput);
            for(var accepted:emissions)canonicalCount=Math.addExact(canonicalCount,encodedMessageCount(accepted));
            if(run.size()!=canonicalCount)throw fail(SessionAuthorityException.Reason.NOT_QUIESCENT);
            for(AgentMessage message:run)if(!identities.add(message.id().value()))throw integrity();
            result.addAll(run);if(result.size()>MAX_FACTS)throw capacity();
        }
        return List.copyOf(result);
    }
    private static int encodedMessageCount(DurableStore.Emission value) {
        Map<?,?> body=JSON.readValue(value.payload().payload(),Map.class);
        if(!(body.get("messages") instanceof List<?> messages))throw integrity();return messages.size();
    }
    private static DurableStore.Emission emission(Fact fact,Payload payload)throws SQLException {
        byte[] bytes=payload.read(fact);if(bytes.length!=fact.bytes()||!("sha256:"+sha(bytes)).equals(fact.ref()))throw integrity();
        return new DurableStore.Emission(fact.schema(),DurableStore.Envelope.fromStoredBytes(bytes));
    }
    private static byte[] original(Connection c,String domain,Fact fact)throws SQLException {
        Row row=one(c,"SELECT f.*,h.command_scope_ref FROM cfa_durable_session_fact f JOIN cfa_durable_session_head h USING(scope_id,session_id) WHERE f.scope_id=? AND f.session_id=? AND f.position=?",domain,fact.sourceSession(),fact.position());
        if(!fact.sourceScope().equals(row.text("command_scope_ref"))||!fact.runId().equals(row.text("run_id"))||!fact.kind().equals(row.text("origin_kind"))
                ||!fact.schema().equals(row.text("schema_id"))||!fact.ref().equals("sha256:"+row.text("digest"))||!Objects.equals(fact.sequence(),row.value("emission_seq")))throw integrity();
        byte[] bytes=row.bytes("payload");if(bytes.length!=fact.bytes()||!sha(bytes).equals(row.text("digest")))throw integrity();return bytes;
    }
    private static void requireRoot(Connection c,SessionContractSettings settings,SessionRef target,String ref,String schema)throws SQLException {
        if(count(c,"SELECT count(*) FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? AND owner_kind='SESSION' AND owner_id=? AND digest=? AND schema_id=?",settings.storageNamespaceRef(),target.scope(),target.sessionId(),ref.substring(7),schema)!=1)throw integrity();
    }
    private static String text(Map<String,Object> value,String field){return AgentObservationCodec.text(value,field);}
    private static long number(Map<String,Object> value,String field){return Long.parseLong(text(value,field));}
    private static SessionAuthorityException integrity(){return fail(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
    private static SessionAuthorityException capacity(){return fail(SessionAuthorityException.Reason.CAPACITY_EXCEEDED);}
}
