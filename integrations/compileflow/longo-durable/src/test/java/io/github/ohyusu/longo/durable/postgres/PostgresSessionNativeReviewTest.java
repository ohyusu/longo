package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.durable.session.TurnView;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunControl;
import com.alibaba.compileflow.durable.api.run.ProcessRunControlState;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ActiveWorkSummary;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Projection/oracle unit tests only; real PostgreSQL concurrency is a separate integration gate. */
class PostgresSessionNativeReviewTest {
    private static final String DOMAIN = "native-review-test";
    private static final UUID RUN = UUID.fromString("7d2c957d-d7b4-40a4-8490-485136b6952b");
    private static final TurnRef TURN = TurnRef.of(SessionRef.of("scope", "session"), "turn");
    private static final Instant AT = Instant.parse("2026-11-05T00:00:00Z");

    @Test void unknownAutomaticRecoveryAndOrdinaryWaitDoNotInventOperatorReview() throws Exception {
        var db = new Facts();
        assertEquals(7, adopt(db, new ActiveWorkSummary(0, 0, 1, 0, 1, 0)));
        assertEquals(7, adopt(db, new ActiveWorkSummary(1, 0, 0, 0, 0, 0)));
        assertTrue(db.facts.isEmpty());
        assertEquals(TurnView.State.RUNNING, PostgresSessionNativeReview.progress("BOUND", false, false, false));
        assertEquals(TurnView.State.WAITING, PostgresSessionNativeReview.progress("BOUND", false, false, true));
    }

    @Test void reviewAdoptionAndResolutionAdvanceOnlyChangesAndRetainHistoricalCuts() throws Exception {
        var db = new Facts();
        byte[] originalReceipt = db.commandReceipt.clone();
        assertEquals(8, adopt(db, new ActiveWorkSummary(0, 0, 1, 0, 1, 1)));
        assertFalse(PostgresSessionNativeReview.atCut(db.connection(), DOMAIN, TURN, RUN, 7));
        assertTrue(PostgresSessionNativeReview.atCut(db.connection(), DOMAIN, TURN, RUN, 8));
        assertEquals(TurnView.State.BLOCKED_EFFECT_REVIEW,
                PostgresSessionNativeReview.progress("BOUND", false, true, false));
        assertEquals(8, adopt(db, new ActiveWorkSummary(0, 0, 1, 0, 1, 1)));
        assertEquals(1, db.facts.size());
        assertEquals(9, adopt(db, new ActiveWorkSummary(0, 0, 1, 0, 0, 0)));
        assertTrue(PostgresSessionNativeReview.atCut(db.connection(), DOMAIN, TURN, RUN, 8));
        assertFalse(PostgresSessionNativeReview.atCut(db.connection(), DOMAIN, TURN, RUN, 9));
        assertEquals(9, adopt(db, new ActiveWorkSummary(0, 0, 1, 0, 0, 0)));
        assertEquals(2, db.facts.size());
        assertArrayEquals(originalReceipt, db.commandReceipt);
    }

    @Test void confirmedNotExecutedReviewAlsoBlocksWithoutClaimingAnUnknownEffect() throws Exception {
        var db = new Facts();
        assertEquals(8, adopt(db, new ActiveWorkSummary(0, 0, 1, 0, 0, 1)));
        assertTrue(PostgresSessionNativeReview.atCut(db.connection(), DOMAIN, TURN, RUN, 8));
        assertEquals(TurnView.State.TERMINAL,
                PostgresSessionNativeReview.progress("TERMINAL", false, true, false));
    }

    @Test void independentBlockAndTerminalPrioritiesStayExplicit() {
        assertEquals(TurnView.State.BLOCKED_CHILD_WORK,
                PostgresSessionNativeReview.progress("BOUND", true, true, true));
        assertEquals(TurnView.State.BLOCKED_EFFECT_REVIEW,
                PostgresSessionNativeReview.progress("BOUND", false, true, true));
        assertEquals(TurnView.State.QUEUED,
                PostgresSessionNativeReview.progress("QUEUED", false, false, false));
        assertEquals(TurnView.State.RUNNING,
                PostgresSessionNativeReview.progress("BOUND", false, false, false));
    }

    @Test void adoptedFactDigestAndOriginalTurnCannotBeReinterpreted() throws Exception {
        var db = new Facts();
        adopt(db, new ActiveWorkSummary(0, 0, 1, 0, 1, 1));
        var fact = db.facts.get(0);
        db.facts.set(0, new Fact(fact.revision, fact.bytes, "sha256:" + "0".repeat(64)));
        assertThrows(io.github.ohyusu.longo.durable.session.SessionAuthorityException.class,
                () -> PostgresSessionNativeReview.atCut(db.connection(), DOMAIN, TURN, RUN, 8));
        db.facts.set(0, fact);
        var another = TurnRef.of(TURN.sessionRef(), "another-turn");
        assertThrows(io.github.ohyusu.longo.durable.session.SessionAuthorityException.class,
                () -> PostgresSessionNativeReview.atCut(db.connection(), DOMAIN, another, RUN, 8));
    }

    @Test void reviewProjectionCannotUseAnotherNativeRun() {
        var db = new Facts();
        assertThrows(RuntimeException.class, () -> PostgresSessionNativeReview.refresh(db.connection(), DOMAIN,
                TURN, UUID.randomUUID(), nativeRun(new ActiveWorkSummary(0, 0, 1, 0, 1, 1)), 7));
        assertTrue(db.facts.isEmpty());
        assertEquals(7, db.revision);
    }

    private static long adopt(Facts db, ActiveWorkSummary work) throws Exception {
        return PostgresSessionNativeReview.refresh(db.connection(), DOMAIN, TURN, RUN, nativeRun(work), db.revision);
    }

    private static ProcessRun nativeRun(ActiveWorkSummary work) {
        return new ProcessRun(new ProcessRunId(RUN.toString()), "native-review", "fixture", null,
                ProcessRunStatus.WAITING, new ProcessRunControl(ProcessRunControlState.ACTIVE, 0), work, AT,
                null, null, null, null, AT, AT, null);
    }

    private record Fact(long revision, byte[] bytes, String digest) {}
    private static final class Facts {
        final List<Fact> facts = new ArrayList<>();
        final byte[] commandReceipt = "original immutable accepted receipt".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        long revision = 7;

        Connection connection() {
            return proxy(Connection.class, (p, m, a) -> {
                if (m.getName().equals("prepareStatement")) return statement((String) a[0]);
                throw new AssertionError("Projection must not own transaction/lifecycle: " + m.getName());
            });
        }
        PreparedStatement statement(String sql) {
            assertFalse(sql.contains("cf_durable_"), "The projection cannot query native tables itself");
            assertFalse(sql.contains("cfa_durable_command"), "Original receipts are immutable");
            Map<Integer, Object> values = new HashMap<>();
            return proxy(PreparedStatement.class, (p, m, a) -> switch (m.getName()) {
                case "setString", "setLong", "setObject", "setBytes" -> { values.put((Integer) a[0], a[1]); yield null; }
                case "close" -> null;
                case "executeQuery" -> {
                    assertTrue(sql.contains("kind=? AND revision<=?"));
                    long cut = ((Number) values.get(4)).longValue();
                    Fact fact = facts.stream().filter(f -> f.revision <= cut).reduce((first, last) -> last).orElse(null);
                    int[] position = {0};
                    yield proxy(ResultSet.class, (r, method, args) -> switch (method.getName()) {
                        case "next" -> ++position[0] == 1 && fact != null;
                        case "getBytes" -> fact.bytes;
                        case "getString" -> fact.digest;
                        case "close" -> null;
                        default -> throw new AssertionError(method.getName());
                    });
                }
                case "executeUpdate" -> {
                    if (sql.startsWith("UPDATE cfa_durable_session_head")) {
                        assertEquals(revision, ((Number) values.get(5)).longValue());
                        revision = ((Number) values.get(1)).longValue();
                    } else if (sql.startsWith("UPDATE cfa_durable_submission")) {
                        assertEquals(RUN, values.get(5));
                        assertTrue(sql.endsWith("state='BOUND'"));
                    } else {
                        assertTrue(sql.startsWith("INSERT INTO cfa_durable_session_revision_fact"));
                        assertEquals(PostgresSessionNativeReview.KIND, values.get(4));
                        facts.add(new Fact(((Number) values.get(3)).longValue(), (byte[]) values.get(5), (String) values.get(6)));
                    }
                    yield 1;
                }
                default -> throw new AssertionError(m.getName());
            });
        }
    }
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
