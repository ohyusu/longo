package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.*;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionViewCodec;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.*;
import java.sql.*;
import java.util.*;

/** Complete original child cut, borrowed inside the original parent transaction. @hidden */
final class PostgresChildDelivery {
    private PostgresChildDelivery() {}

    /** Replays the original complete material; an arbitrary digest or a later child cut cannot replace it. */
    static ChildWorkResponse.Delivery decode(byte[] bytes) {
        Map<String,Object> body=PostgresChildController.readMap(bytes);
        if(!body.keySet().equals(Set.of("schema","source","outputs","effects","outputText","deliveryRef"))
                ||!"cfa.child-delivery/1".equals(body.get("schema")))throw integrity();
        var source=ObservationReader.turn(SessionViewCodec.encode(body.get("source")));
        if(!(body.get("outputs") instanceof List<?> outputValues)||!(body.get("effects") instanceof List<?> effectValues)
                ||outputValues.size()>4096||effectValues.size()>4096)throw integrity();
        List<OutputRef> outputs=new ArrayList<>();List<EffectObservation> effects=new ArrayList<>();
        for(int i=0;i<outputValues.size();i+=100)outputs.addAll(ObservationReader.outputs(SessionViewCodec.encode(Map.of("apiVersion","1",
                "readCut",Map.of("scope",source.readCut().scope(),"revision",Long.toString(source.readCut().revision()),"viewRef",source.readCut().viewRef(),"observedAt",WireScalars.microInstant(source.readCut().observedAt())),"collectionRef",source.turn().outputs().collectionRef(),"items",outputValues.subList(i,Math.min(i+100,outputValues.size()))))).items());
        for(int i=0;i<effectValues.size();i+=100)effects.addAll(ObservationReader.effects(SessionViewCodec.encode(Map.of("apiVersion","1",
                "readCut",Map.of("scope",source.readCut().scope(),"revision",Long.toString(source.readCut().revision()),"viewRef",source.readCut().viewRef(),"observedAt",WireScalars.microInstant(source.readCut().observedAt())),"collectionRef",source.turn().effects().collectionRef(),"items",effectValues.subList(i,Math.min(i+100,effectValues.size()))))).items());
        if(!(body.get("outputText") instanceof String text)||!(body.get("deliveryRef") instanceof String ref))throw integrity();
        var delivery=new ChildWorkResponse.Delivery(source,outputs,effects,text,ref);
        if(!ChildWorkCodec.deliveryMaterial(source,delivery.outputs(),delivery.effects(),text).digest().equals(ref))throw integrity();
        return delivery;
    }

    static Optional<ChildWorkResponse.Delivery> read(Connection c, PostgresChildTarget target, TurnRef child)
            throws SQLException {
        target.owner.require(TrustedOwner.Action.READ);
        var authority=target.authority;
        var read=authority.readSession(c,target.owner,child.sessionRef());
        var row=one(c,"SELECT state,terminal_barrier_at,barrier_evidence_ref,run_id FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=? FOR UPDATE",
                read.head().text("scope_id"),child.sessionRef().sessionId(),child.turnId());
        if(!"TERMINAL".equals(row.text("state")))return Optional.empty();
        if(row.value("terminal_barrier_at")==null||row.text("barrier_evidence_ref")==null)throw integrity();
        if(row.value("run_id")!=null) {
            var admission=one(c,"SELECT released_at,release_barrier_ref FROM cfa_durable_admission WHERE scope_id=? AND session_id=? AND run_id=?",
                    read.head().text("scope_id"),child.sessionRef().sessionId(),row.value("run_id"));
            if(admission.value("released_at")==null||admission.text("release_barrier_ref")==null)throw integrity();
        }
        var cut=authority.cut(c,target.owner,child.sessionRef().scope(),read.head().number("revision"),read.head().number("visibility_revision"));
        var view=authority.turnView(c,target.owner,child,cut,null,read);
        var source=ObservationReader.turn(SessionViewCodec.encode(Map.of("apiVersion","1","readCut",SessionViewCodec.cut(cut),"turn",SessionViewCodec.turnValue(view))));
        if(source.turn().progress().state()!=io.github.ohyusu.longo.api.session.TurnView.Progress.State.TERMINAL)throw integrity();
        List<OutputRef> outputs=new ArrayList<>();List<EffectObservation> effects=new ArrayList<>();
        StringBuilder text=new StringBuilder();Optional<String> next=Optional.empty();Set<String> visited=new HashSet<>();
        do {
            var page=read.observations().outputs(c,target.owner,child,cut,next);
            if(!source.turn().outputs().collectionRef().equals(page.collectionRef())||page.totalCount()!=source.turn().outputs().count())throw integrity();
            for(var item:page.items()) {
                var output=OutputRef.of(item.outputId(),OutputRef.Kind.valueOf(item.kind()),item.contentRef(),item.byteLength(),item.mediaType());
                outputs.add(output);if(outputs.size()>4096)throw integrity();
                if(output.kind()==OutputRef.Kind.MESSAGE) {
                    var material=read.observations().material(c,target.owner,child.sessionRef().scope(),output.contentRef());
                    var message=ContentMaterials.readMessagePayload(material.bytes(),output.contentRef(),output.byteLength());
                    for(var part:message.content()) {
                        if(!(part instanceof MessageContent.Text value))throw new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);
                        if(text.length()!=0)text.append('\n');text.append(value.value());if(text.length()>1_048_576)throw integrity();
                    }
                }
            }
            next=page.nextPageRef();if(next.isPresent()&&!visited.add(next.orElseThrow()))throw integrity();
        }while(next.isPresent());
        if(outputs.size()!=source.turn().outputs().count())throw integrity();
        visited.clear();
        do {
            var page=read.observations().effects(c,target.owner,child,cut,next);
            if(!source.turn().effects().collectionRef().equals(page.collectionRef()))throw integrity();
            Map<String,Object> body=new LinkedHashMap<>();body.put("apiVersion","1");body.put("collectionRef",page.collectionRef());
            body.put("readCut",SessionViewCodec.cut(page.readCut()));body.put("items",page.items());page.nextPageRef().ifPresent(v->body.put("nextPageRef",v));
            effects.addAll(ObservationReader.effects(SessionViewCodec.encode(body)).items());if(effects.size()>4096)throw integrity();
            next=page.nextPageRef();if(next.isPresent()&&!visited.add(next.orElseThrow()))throw integrity();
        }while(next.isPresent());
        target.owner.require(TrustedOwner.Action.READ);
        var material=ChildWorkCodec.deliveryMaterial(source,outputs,effects,text.toString());
        return Optional.of(new ChildWorkResponse.Delivery(source,outputs,effects,text.toString(),material.digest()));
    }
    private static SessionAuthorityException integrity(){return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
}
