package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

final class PostgresForkHistoryTest {
    private static final String RUN="00000000-0000-0000-0000-000000000001";
    private static final AgentMessage INPUT=AgentMessage.user(MessageId.of("input"),"Original input");
    private static final ToolCall CALL=new ToolCall(ToolCallId.of("write"),"write","{}");
    record Fixture(List<PostgresForkHistory.Fact> facts,Map<String,byte[]> bytes) {
        List<AgentMessage> read() throws Exception {return PostgresForkHistory.reconstruct(facts,f->bytes.get(f.ref()));}
    }
    @Test void onlyCreatingAForkConsumesAnotherLevelOfDepth() throws Exception {
        var fixture = fixture(List.of());
        var messages = fixture.read();
        var penultimate = new PostgresForkHistory.Prefix(15, fixture.facts(), messages, 100);
        var last = penultimate.fork();
        assertEquals(16, last.depth());
        var current = new PostgresForkHistory.Prefix(last.depth(), last.facts(), last.messages(), last.bytes());
        assertEquals(messages, current.messages());
        assertEquals(fixture.facts(), current.facts());
        var rejected = assertThrows(SessionAuthorityException.class, current::fork);
        assertEquals(SessionAuthorityException.Reason.CAPACITY_EXCEEDED, rejected.reason());
    }

    @Test void completeRunKeepsExactIdentitiesAndUnknownOutcome() throws Exception {
        var call=AgentMessage.assistant(MessageId.of("call"),"",List.of(CALL));
        var unknown=ToolResult.unknown("writer.status-unknown","May have written");
        var result=AgentMessage.tool(MessageId.of("result"),CALL.id(),"May have written",ToolResultFact.from("write",unknown),Map.of());
        assertEquals(List.of(INPUT,call,result),fixture(List.of(call,result)).read());
    }
    @Test void completeChildToolGroupSurvivesWithoutAnySubsequentProviderEmission() throws Exception {
        var collect=new ToolCall(ToolCallId.of("collect"),"child_collect","{}");
        var call=AgentMessage.assistant(MessageId.of("child-call"),"",List.of(collect));
        var delivery=ToolResult.successStructured("child output","{\"value\":\"original\"}");
        var result=AgentMessage.tool(MessageId.of("child-result"),collect.id(),"child output",ToolResultFact.from("child_collect",delivery),Map.of());
        assertEquals(List.of(INPUT,call,result),fixture(List.of(call,result)).read());
    }
    @Test void incompleteToolGroupRejectsWithoutInventingOrDroppingFacts() {
        var call=AgentMessage.assistant(MessageId.of("call"),"",List.of(CALL));
        var fixture=fixture(List.of(call));
        var failure=assertThrows(SessionAuthorityException.class,fixture::read);
        assertEquals(SessionAuthorityException.Reason.NOT_QUIESCENT,failure.reason());
        assertEquals(2,fixture.facts().size());
    }
    @Test void emissionGapAndCrossRunSubstitutionReject() {
        var fixture=fixture(List.of());var input=fixture.facts().get(0);var emission=fixture.facts().get(1);
        var gap=new PostgresForkHistory.Fact(emission.sourceScope(),emission.sourceSession(),3,emission.runId(),2L,"EMISSION",emission.schema(),emission.ref(),emission.bytes(),1);
        assertThrows(RuntimeException.class,()->new Fixture(List.of(input,gap),fixture.bytes()).read());
        var swapped=new PostgresForkHistory.Fact(emission.sourceScope(),emission.sourceSession(),2,UUID.randomUUID().toString(),1L,"EMISSION",emission.schema(),emission.ref(),emission.bytes(),1);
        assertThrows(RuntimeException.class,()->new Fixture(List.of(input,swapped),fixture.bytes()).read());
    }
    @Test void truncatedPublicationAndChangedPayloadReject() {
        var fixture=fixture(List.of());
        assertThrows(RuntimeException.class,()->new Fixture(fixture.facts().subList(0,1),fixture.bytes()).read());
        var tampered=new HashMap<>(fixture.bytes());var ref=fixture.facts().get(0).ref();var changed=tampered.get(ref).clone();changed[changed.length-1]^=1;tampered.put(ref,changed);
        assertThrows(RuntimeException.class,()->new Fixture(fixture.facts(),tampered).read());
    }
    @Test void duplicateMessageOrRunAcrossOriginalSourcesReject() {
        var fixture=fixture(List.of());var facts=new ArrayList<>(fixture.facts());facts.addAll(fixture.facts());
        assertThrows(RuntimeException.class,()->new Fixture(facts,fixture.bytes()).read());
        var sameId=fixture(List.of(AgentMessage.assistant(INPUT.id(),"Changed role",List.of())));
        assertThrows(RuntimeException.class,sameId::read);
    }
    @Test void emptyReplacementHistoryHasNoFabricatedMessages() throws Exception {
        assertEquals(List.of(),PostgresForkHistory.reconstruct(List.of(),f->{throw new AssertionError("No fact expected");}));
        assertEquals(0,new PostgresForkHistory.Snapshot(1,List.of(),List.of(),0).bytes());
    }
    @Test void protectedWrapperBindsPublicViewStorageAndHistory() {
        String view="sha256:"+"a".repeat(64),history="sha256:"+"b".repeat(64);
        byte[] wrapper=PostgresForkHistory.sourceMaterial(view,history);
        assertEquals(history,PostgresForkHistory.historyRef(wrapper,view));
        assertThrows(RuntimeException.class,()->PostgresForkHistory.historyRef(wrapper,history));
        var fields=new LinkedHashMap<String,Object>(Map.of("schema",PostgresForkHistory.SOURCE,"storage","LOCAL_JOURNAL","sourceViewRef",view,"historyRef",history));
        assertThrows(RuntimeException.class,()->PostgresForkHistory.historyRef(PostgresSessionMaterials.canonical(fields),view));
        fields.put("storage",PostgresForkHistory.STORAGE);fields.put("unexpected",true);
        assertThrows(RuntimeException.class,()->PostgresForkHistory.historyRef(PostgresSessionMaterials.canonical(fields),view));
    }
    @Test void sourceFactsMustKeepOriginalKindsAndPositiveOffsets() {
        assertThrows(RuntimeException.class,()->new PostgresForkHistory.Fact("scope","session",1,RUN,null,"MUTATION","schema","sha256:"+"a".repeat(64),10,0));
        assertThrows(RuntimeException.class,()->new PostgresForkHistory.Fact("scope","session",1,RUN,0L,"EMISSION","schema","sha256:"+"a".repeat(64),10,0));
    }
    @Test void protectedManifestEncodesInputWithoutAnInventedEmissionSequence() {
        var fixture=fixture(List.of());var mapper=JsonMapper.builder().build();
        for(var fact:fixture.facts()) {
            byte[] canonical=PostgresSessionMaterials.canonical(fact.value());
            assertEquals(fact,PostgresForkHistory.decodeFact(mapper.readValue(canonical,Map.class)));
        }
        var input=new LinkedHashMap<>(fixture.facts().get(0).value());assertFalse(input.containsKey("sequence"));input.put("sequence","0");
        assertThrows(RuntimeException.class,()->PostgresForkHistory.decodeFact(input));
        var emission=new LinkedHashMap<>(fixture.facts().get(1).value());emission.remove("sequence");
        assertThrows(RuntimeException.class,()->PostgresForkHistory.decodeFact(emission));
    }
    @Test void captureStopsAtFirstOverBudgetPayloadAndClosesOriginalCursor() {
        var queries = new CaptureQueries(130, false, false);
        var failure = assertThrows(SessionAuthorityException.class, () -> queries.capture(130));
        assertEquals(SessionAuthorityException.Reason.CAPACITY_EXCEEDED, failure.reason());
        assertEquals(129, queries.payloadReads);
        assertEquals(129, queries.nextCalls);
        assertEquals(1, queries.fetchSize);
        assertTrue(queries.resultClosed);
        assertTrue(queries.statementClosed);
        assertEquals(0, queries.transactionChanges);
    }

    @Test void captureAcceptsExactBudgetWithOriginalMessagesCoordinatesAndHorizon() throws Exception {
        var queries = new CaptureQueries(128, true, false);
        var snapshot = queries.capture(128);
        assertEquals(PostgresForkHistory.MAX_BYTES, snapshot.bytes());
        assertEquals(128, snapshot.facts().size());
        assertEquals(128, snapshot.messages().size());
        for (int index = 0; index < 128; index++) {
            var fact = snapshot.facts().get(index);
            assertEquals(index + 1, fact.position());
            assertEquals(new UUID(0, index + 1).toString(), fact.runId());
            assertEquals(io.github.ohyusu.longo.api.session.SessionRef.of("scope", "session"), fact.source());
            assertEquals(MessageId.of("input_" + index), snapshot.messages().get(index).id());
        }
        assertEquals(Map.of(1, "execution", 2, "session", 3, 128L, 4, PostgresForkHistory.MAX_FACTS + 1), queries.parameters);
        assertEquals(128, queries.payloadReads);
        assertEquals(1, queries.fetchSize);
        assertTrue(queries.resultClosed);
        assertTrue(queries.statementClosed);
        assertEquals(0, queries.transactionChanges);
    }

    @Test void capturePreservesDatabaseFailureAndClosesBorrowedCursor() {
        var queries = new CaptureQueries(3, false, false);
        var original = new java.sql.SQLException("original Fork source failure", "08006");
        queries.payloadFailure = original;
        assertSame(original, assertThrows(java.sql.SQLException.class, () -> queries.capture(3)));
        assertEquals(2, queries.payloadReads);
        assertTrue(queries.resultClosed);
        assertTrue(queries.statementClosed);
        assertEquals(0, queries.transactionChanges);
    }

    @Test void captureRequiresOriginalTransactionBeforeOpeningAStatement() {
        var queries = new CaptureQueries(0, false, true);
        assertThrows(IllegalArgumentException.class, () -> queries.capture(0));
        assertEquals(0, queries.statements);
        assertEquals(0, queries.transactionChanges);
    }

    /** Controlled JDBC cursor, with real canonical inputs for the exact-budget positive case. */
    private static final class CaptureQueries {
        private static final int ROW_BYTES = 512 * 1024;
        final int count;
        final boolean canonical, autoCommit;
        final Map<Integer, Map<String, Object>> facts = new HashMap<>();
        final byte[] opaque = new byte[ROW_BYTES];
        int payloadReads, nextCalls, fetchSize, statements, transactionChanges;
        boolean resultClosed, statementClosed;
        Map<Integer, Object> parameters;
        java.sql.SQLException payloadFailure;

        CaptureQueries(int count, boolean canonical, boolean autoCommit) {
            this.count = count; this.canonical = canonical; this.autoCommit = autoCommit;
        }

        PostgresForkHistory.Snapshot capture(long horizon) throws Exception {
            return PostgresForkHistory.capture(connection(), "execution", null,
                    io.github.ohyusu.longo.api.session.SessionRef.of("scope", "session"), horizon);
        }

        private Map<String, Object> fact(int index) {
            return facts.computeIfAbsent(index, value -> {
                byte[] payload = opaque;
                if (canonical) {
                    var id = MessageId.of("input_" + index);
                    int overhead = PostgresDurableAgentHistory.inputFact(List.of(AgentMessage.user(id, "")), 0).payload().bytes().length;
                    payload = PostgresDurableAgentHistory.inputFact(List.of(AgentMessage.user(id, "x".repeat(ROW_BYTES - overhead))), 0).payload().bytes();
                    assertEquals(ROW_BYTES, payload.length);
                }
                var row = new LinkedHashMap<String, Object>();
                row.put("position", (long) index + 1); row.put("origin_kind", "INPUT");
                row.put("schema_id", PostgresDurableAgentHistory.INPUT_SCHEMA);
                row.put("run_id", new UUID(0, index + 1)); row.put("emission_seq", null);
                row.put("digest", PostgresSessionAuthority.sha(payload)); row.put("payload", payload);
                row.put("command_scope_ref", "scope");
                return row;
            });
        }

        private java.sql.Connection connection() {
            return proxy(java.sql.Connection.class, (method, args) -> switch (method) {
                case "getAutoCommit" -> autoCommit;
                case "prepareStatement" -> statement((String) args[0]);
                case "commit", "rollback", "setAutoCommit", "close" -> {
                    transactionChanges++; throw new AssertionError("Borrowed transaction changed");
                }
                default -> throw new AssertionError("Unexpected Connection call: " + method);
            });
        }

        private java.sql.PreparedStatement statement(String sql) {
            statements++;
            boolean scan = sql.contains("position<=?");
            boolean admission = sql.contains("cfa_durable_admission");
            var bound = new HashMap<Integer, Object>();
            if (scan) parameters = bound;
            return proxy(java.sql.PreparedStatement.class, (method, args) -> switch (method) {
                case "setObject", "setString", "setLong", "setInt" -> { bound.put((Integer) args[0], args[1]); yield null; }
                case "setFetchSize" -> { if (scan) fetchSize = (Integer) args[0]; yield null; }
                case "executeQuery" -> {
                    if (scan) yield result(true, Math.min(count, ((Number) bound.get(3)).intValue()), this::fact);
                    if (admission) {
                        int index = (int) ((UUID) bound.get(3)).getLeastSignificantBits() - 1;
                        yield result(false, 1, ignored -> Map.of("publication_seq", 0L, "input_position", (long) index + 1));
                    }
                    assertTrue(sql.contains("JOIN cfa_durable_session_head"), sql);
                    int index = ((Number) bound.get(3)).intValue() - 1;
                    yield result(false, 1, ignored -> fact(index));
                }
                case "close" -> { if (scan) statementClosed = true; yield null; }
                default -> throw new AssertionError("Unexpected PreparedStatement call: " + method);
            });
        }

        private java.sql.ResultSet result(boolean scan, int size,
                java.util.function.IntFunction<Map<String, Object>> values) {
            int[] index = {-1};
            List<String> columns = size == 0 ? List.of() : new ArrayList<>(values.apply(0).keySet());
            var metadata = proxy(java.sql.ResultSetMetaData.class, (method, args) -> switch (method) {
                case "getColumnCount" -> columns.size();
                case "getColumnLabel" -> columns.get((Integer) args[0] - 1);
                default -> throw new AssertionError("Unexpected metadata call: " + method);
            });
            return proxy(java.sql.ResultSet.class, (method, args) -> switch (method) {
                case "next" -> { if (scan) nextCalls++; yield ++index[0] < size; }
                case "getMetaData" -> metadata;
                case "getObject", "getBytes", "getString", "getLong" -> {
                    String name = args[0] instanceof Integer number ? columns.get(number - 1) : (String) args[0];
                    if (scan && name.equals("payload")) {
                        payloadReads++;
                        if (payloadFailure != null && index[0] == 1) throw payloadFailure;
                    }
                    Object value = values.apply(index[0]).get(name);
                    yield method.equals("getString") && value != null ? value.toString()
                            : method.equals("getLong") ? ((Number) value).longValue() : value;
                }
                case "close" -> { if (scan) resultClosed = true; yield null; }
                default -> throw new AssertionError("Unexpected ResultSet call: " + method);
            });
        }
    }

    @FunctionalInterface private interface JdbcCall { Object invoke(String method, Object[] args) throws Throwable; }
    private static <T> T proxy(Class<T> type, JdbcCall call) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (ignored, method, args) -> call.invoke(method.getName(), args)));
    }

    @Test void repeatedRawCallsKeepAllOriginalForkFactsAndOnlyTrimTheProviderView() throws Exception {
        var firstCall = AgentMessage.assistant(MessageId.of("first_call"), "", List.of(CALL));
        var firstResult = AgentMessage.tool(MessageId.of("first_result"), CALL.id(), "First",
                ToolResultFact.from("write", ToolResult.success("First")), Map.of());
        var firstFinal = AgentMessage.assistant(MessageId.of("first_final"), "Done", List.of());
        var first = fixture(List.of(firstCall, firstResult, firstFinal));
        var secondInput = AgentMessage.user(MessageId.of("second_input"), "Next");
        var secondCall = AgentMessage.assistant(MessageId.of("second_call"), "", List.of(CALL));
        var secondResult = AgentMessage.tool(MessageId.of("second_result"), CALL.id(), "Second",
                ToolResultFact.from("write", ToolResult.success("Second")), Map.of());
        var second = fixture("00000000-0000-0000-0000-000000000002", secondInput, 3,
                List.of(secondCall, secondResult));
        var facts = new ArrayList<>(first.facts()); facts.addAll(second.facts());
        var bytes = new HashMap<>(first.bytes()); bytes.putAll(second.bytes());
        var retained = new Fixture(List.copyOf(facts), Map.copyOf(bytes));
        var history = retained.read();
        assertEquals(List.of(INPUT, firstCall, firstResult, firstFinal, secondInput, secondCall, secondResult), history);
        assertEquals(List.of(firstFinal, secondInput, secondCall, secondResult),
                PostgresDurableAgentHistory.closedSuffix(history, 10));
        assertEquals(4, retained.facts().size());
        for (var fact : retained.facts()) {
            assertEquals(fact.ref(), "sha256:" + EvidenceDigests.sha256(retained.bytes().get(fact.ref())));
        }
    }

    private static Fixture fixture(List<AgentMessage> messages) {
        return fixture(RUN, INPUT, 1, messages);
    }
    private static Fixture fixture(String run, AgentMessage originalInput, long firstPosition, List<AgentMessage> messages) {
        var input=PostgresDurableAgentHistory.inputFact(List.of(originalInput),0);
        var emission=new DurableStore.Emission(DurableAgentEmissionSource.SCHEMA,new DurableStore.Envelope(JsonMapper.builder().build().writeValueAsBytes(Map.of(
                "schemaVersion",1,"runId",run,"sourceFrame","frame","fromMessage",2,"toMessage",2+messages.size(),"messages",AgentObservationCodec.encodeMessages(messages),"usage",Map.of(),"phase","MODEL","outcome",Map.of()))));
        var values=List.of(input,emission);var facts=new ArrayList<PostgresForkHistory.Fact>();var bytes=new HashMap<String,byte[]>();
        for(int i=0;i<values.size();i++){var value=values.get(i);byte[] payload=value.payload().bytes();String ref="sha256:"+EvidenceDigests.sha256(payload);bytes.put(ref,payload);facts.add(new PostgresForkHistory.Fact("original_scope","original_session",firstPosition+i,run,i==0?null:(long)i,i==0?"INPUT":"EMISSION",value.schema(),ref,payload.length,1));}
        return new Fixture(List.copyOf(facts),Map.copyOf(bytes));
    }
}
