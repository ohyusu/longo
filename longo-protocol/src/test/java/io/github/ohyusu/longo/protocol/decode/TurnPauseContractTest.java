package io.github.ohyusu.longo.protocol.decode;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.security.MessageDigest;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class TurnPauseContractTest {
    static final SessionRef SESSION=SessionRef.of("scope","session");
    static final TurnRef TURN=TurnRef.of(SESSION,"turn");
    static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("issuer","subject",CommandIntentInput.ActorKind.HUMAN);
    static final Instant NOW=Instant.parse("2026-10-26T00:00:00.000001Z");
    static final String DIGEST="sha256:"+"a".repeat(64);

    @Test void pauseAndUpdatesComposeIndependentlyWithExactlyTwoSlotsPerCause()throws Exception {
        for(String id:List.of("local-owner-session","pg-session","pg-trusted-write")){
            var v1=profile(id);var bytes1=ProfileCodec.encode(v1.value()).bytes();
            var v2=EffectiveProfile.withSessionUpdates(v1,3);var bytes2=ProfileCodec.encode(v2.value()).bytes();
            var v3=EffectiveProfile.withTurnPauseControls(v2,4);
            assertThat(v3.value().capabilities()).containsExactly(EffectiveProfile.Capability.SESSION_UPDATES, EffectiveProfile.Capability.TURN_PAUSE);
            assertThat(v3.value().limits().session().maxSessionPauseCauses()).isEqualTo(4);
            assertThat(v3.value().limits().session().maxAcceptedCommands()).isEqualTo(v2.value().limits().session().maxAcceptedCommands()+8);
            assertThat(v3.value().limits().session().maxSessionUpdates()).isEqualTo(3);
            assertThat(ProfileCodec.encode(v1.value()).bytes()).isEqualTo(bytes1);
            assertThat(ProfileCodec.encode(v2.value()).bytes()).isEqualTo(bytes2);
            assertThat(ProfileReaderV1.readEffective(wrapper(v3),1048576)).isEqualTo(v3);
            var pauseOnly=EffectiveProfile.withTurnPauseControls(v1,4);
            assertThat(pauseOnly.value().capabilities()).containsExactly(EffectiveProfile.Capability.TURN_PAUSE);
            assertThat(pauseOnly.value().limits().session().maxSessionUpdates()).isZero();
            assertThat(pauseOnly.value().limits().session().maxAcceptedCommands()).isEqualTo(v1.value().limits().session().maxAcceptedCommands()+8);
            assertThat(pauseOnly.value().execution().actions()).doesNotContain(EffectiveProfile.Action.UPDATE_SESSION);
            assertThat(ProfileReaderV1.readEffective(wrapper(pauseOnly),1048576)).isEqualTo(pauseOnly);
            assertThat(ProfileReaderV1.readEffective(StrictJsonReader.read(wrapper(pauseOnly),1048576).root())).isEqualTo(pauseOnly);
            var reverse=EffectiveProfile.withSessionUpdates(pauseOnly,3);
            assertThat(reverse).isEqualTo(v3);
            assertThat(wrapper(reverse)).isEqualTo(wrapper(v3));
            assertThat(ProfileCodec.encode(v1.value()).bytes()).isEqualTo(bytes1);
            assertThatThrownBy(()->EffectiveProfile.withTurnPauseControls(v2,0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->EffectiveProfile.withTurnPauseControls(v2,1025)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->ProfileReaderV1.readEffective(new String(wrapper(v3),StandardCharsets.UTF_8)
                .replace(",\"TURN_PAUSE\"","").getBytes(StandardCharsets.UTF_8),1048576)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void exactOriginalCauseAndActorSurviveIntentReceiptRoundTripWithoutBlanketRelease()throws Exception {
        var profile=EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(profile("local-owner-session"),2),2);
        var ref=CommandRef.of(SESSION.scope(),"pause");var cause=new PauseCauseRef(TURN,ref);
        var pause=new CommandIntentInput.PauseTurn(TURN,ACTOR,new PauseTurnRequest(" exact \ud83c\udf10 "),Optional.empty());
        var resume=new CommandIntentInput.ResumeTurn(TURN,ACTOR,new ResumeTurnRequest(cause),Optional.empty());
        for(var input:List.<CommandIntentInput>of(pause,resume)){
            var context=input==pause?new CommandReadContext.PauseTurn(TURN,ACTOR,Optional.empty()):new CommandReadContext.ResumeTurn(TURN,ACTOR,Optional.empty());
            var decoded=SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(
                StrictJsonReader.read(CommandIntentCodec.encodeRequest(input).bytes(),16384),context);
            assertThat(decoded.canonicalIntent().bytes()).isEqualTo(CommandIntentCodec.encode(input).bytes());
            var command=input==pause?ref:CommandRef.of(SESSION.scope(),"resume");
            var receipt=CommandReceipt.of(command,input==pause?CommandReceipt.Kind.PAUSE_TURN:CommandReceipt.Kind.RESUME_TURN,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,decoded.canonicalIntent().digest()),2,NOW,profile,CommandReceipt.PauseCauseTargeted.of(TURN,cause));
            var bytes=CommandReceiptCodec.encodeAccepted(receipt).bytes();assertThat(CommandReceiptReader.readAccepted(bytes)).isEqualTo(receipt);
            assertThat(CommandReceiptCodec.encodeAccepted(CommandReceiptReader.readAccepted(bytes)).bytes()).isEqualTo(bytes);
        }
        for(String json:List.of("{}","{\"reason\":null}","{\"reason\":\"\"}","{\"reason\":\"ok\",\"kind\":\"SYSTEM\"}"))
            assertThatThrownBy(()->SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(
                StrictJsonReader.read(json.getBytes(StandardCharsets.UTF_8),16384),new CommandReadContext.PauseTurn(TURN,ACTOR,Optional.empty())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new PauseTurnRequest("\ud800")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new PauseTurnRequest("x".repeat(513))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new CommandIntentInput.ResumeTurn(TurnRef.of(SESSION,"other"),ACTOR,new ResumeTurnRequest(cause),Optional.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->CommandReceipt.of(ref,CommandReceipt.Kind.RESUME_TURN,IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,DIGEST),2,NOW,profile,CommandReceipt.PauseCauseTargeted.of(TURN,cause))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void sourceStateIsSeparateFromSessionCutAndStoppingDoesNotInventSystemPause(){
        var cut=ReadCut.of(SESSION.scope(),4,"view",NOW);var cause=new PauseCauseRef(TURN,CommandRef.of(SESSION.scope(),"pause"));
        for(var gate:TurnPauseResponse.Gate.values()){
            var active=gate==TurnPauseResponse.Gate.OPEN?List.<PauseCauseRef>of():List.of(cause);
            var source=new TurnPauseResponse.Source(TurnPauseResponse.Source.Kind.LOCAL_RUN,2,NOW,DIGEST,Optional.of(TurnView.ExecutionRef.local("run")));
            var value=new TurnPauseResponse(cut,TURN,gate,active,false,source);
            var bytes=SessionObservationCodec.encode(value).bytes();assertThat(ObservationReader.pauseState(bytes)).isEqualTo(value);
            assertThat(SessionObservationCodec.encode(ObservationReader.pauseState(bytes)).bytes()).isEqualTo(bytes);
            assertThatThrownBy(()->ObservationReader.pauseState(new String(bytes,StandardCharsets.UTF_8)
                .replace("\"causeRevision\":\"2\"","\"revision\":\"2\"").getBytes(StandardCharsets.UTF_8))).isInstanceOf(IllegalArgumentException.class);
        }
        var source=new TurnPauseResponse.Source(TurnPauseResponse.Source.Kind.SESSION_AUTHORITY,0,NOW,DIGEST,Optional.empty());
        assertThatThrownBy(()->new TurnPauseResponse(cut,TURN,TurnPauseResponse.Gate.PAUSED,List.of(),false,source)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new TurnPauseResponse(cut,TURN,TurnPauseResponse.Gate.PAUSED,List.of(cause,cause),false,source)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new TurnPauseResponse.Source(TurnPauseResponse.Source.Kind.CF_RUN,0,NOW,DIGEST,Optional.of(TurnView.ExecutionRef.local("run")))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void alreadyReleasedIsOnlyAnAdmissionRefusalAndNeverHistoricalKnowledge(){
        var known=ErrorInfo.of("ALREADY_RELEASED",ErrorInfo.Phase.ADMIT,ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,List.of(),Optional.empty(),Optional.empty(),Optional.empty());
        assertThat(ErrorEnvelopeReader.read(SessionObservationCodec.encode(known).bytes(),16384).codeSupport()).isEqualTo(ErrorEnvelopeReader.CodeSupport.KNOWN);
        for(var phase:List.of(ErrorInfo.Phase.COMMIT,ErrorInfo.Phase.UNKNOWN)){
            var uncertain=ErrorInfo.of("ALREADY_RELEASED",phase,ErrorInfo.AdmissionKnowledge.UNDETERMINED,List.of(),Optional.empty(),Optional.empty(),Optional.empty());
            assertThatThrownBy(()->ErrorEnvelopeReader.read(SessionObservationCodec.encode(uncertain).bytes(),16384)).isInstanceOf(IllegalArgumentException.class);
        }
    }
    @Test void independentCanonicalVectorsExerciseActualReadersAndWriters() throws Exception {
        try (var input=getClass().getResourceAsStream("/turn-pause-contract/index.tsv")) {
            assertThat(input).isNotNull();
            for (String line:new String(input.readAllBytes(),StandardCharsets.UTF_8).split("\n")) {
                String[] columns=line.split("\t");String name=columns[0];
                byte[] bytes;
                try(var fixture=getClass().getResourceAsStream("/turn-pause-contract/"+name+".json")) {
                    assertThat(fixture).isNotNull();bytes=fixture.readAllBytes();
                }
                assertThat(bytes.length).isEqualTo(Integer.parseInt(columns[2]));
                assertThat("sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))).isEqualTo(columns[1]);
                byte[] written;
                if(name.startsWith("profile-")) written=wrapper(ProfileReaderV1.readEffective(bytes,1048576));
                else if(name.endsWith("-receipt")) written=CommandReceiptCodec.encode(CommandReceiptReader.read(bytes)).bytes();
                else if(name.endsWith("-intent")) {
                    var root=StrictJsonReader.read(bytes,16384).root();
                    var request=(RawJsonValue.ObjectValue)root.members().get("request");
                    CommandReadContext context=name.startsWith("pause")?new CommandReadContext.PauseTurn(TURN,ACTOR,Optional.empty()):new CommandReadContext.ResumeTurn(TURN,ACTOR,Optional.empty());
                    written=CommandIntentCodec.encode(RequestReaderV1.read(request,context)).bytes();
                } else written=SessionObservationCodec.encode(ObservationReader.pauseState(bytes)).bytes();
                assertThat(written).as(name).isEqualTo(bytes);
            }
        }
        var ack=ControlObservation.Application.applied(ControlObservation.Application.Basis.PAUSE_AUTHORITY_ACK,NOW,DIGEST);
        assertThatThrownBy(()->ControlObservation.of(CommandRef.of(SESSION.scope(),"cancel"),1,CommandReceipt.TurnTargeted.of(TURN),ack)).isInstanceOf(IllegalArgumentException.class);
    }
    static byte[] wrapper(EffectiveProfile p){return ("{\"digest\":\""+p.digest()+"\",\"value\":"+new String(ProfileCodec.encode(p.value()).bytes(),StandardCharsets.UTF_8)+"}").getBytes(StandardCharsets.UTF_8);}
    static EffectiveProfile profile(String id)throws Exception{try(var in=TurnPauseContractTest.class.getResourceAsStream("/profile-contract/effective-"+id+".json")){if(in==null)throw new AssertionError("Missing original fixture");return ProfileReaderV1.readEffective(in.readAllBytes(),1048576);}}
}
