package example.review;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.alibaba.compileflow.durable.api.command.EffectResolutionDecision;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.UUID;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.json.JsonMapper;

/** Private verifier driver: native fault/operator authority, never included on the public client classpath. */
public final class NativeEffectReviewDriver {
    private static final String DOMAIN = "research-application-proof";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("mode state-directory");
        var state = Path.of(args[1]);
        var ds = new PGSimpleDataSource();
        ds.setURL(required("LONGO_PACKAGE_TEST_URL"));
        ds.setUser(required("LONGO_PACKAGE_TEST_USER"));
        ds.setPassword(required("LONGO_PACKAGE_TEST_PASSWORD"));
        var store = new PostgresDurableStore(ds);
        var saved = state.resolve("native-review-driver.json");
        if (args[0].equals("arm")) {
            var receipt = CommandReceiptReader.read(Files.readAllBytes(state.resolve("submit.receipt.json")));
            var turn = ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
            UUID run, effect, token;
            long review;
            try (var c = ds.getConnection(); var q = c.prepareStatement(
                    "SELECT s.run_id,e.effect_id,e.lease_token,e.review_revision,e.dispatch_attempts "
                    + "FROM cfa_durable_submission s JOIN cf_durable_effect e ON e.run_id=s.run_id "
                    + "JOIN cf_durable_effect_attempt a ON a.effect_id=e.effect_id AND a.run_id=e.run_id AND a.attempt_token=e.lease_token "
                    + "WHERE s.scope_id=? AND s.session_id=? AND s.turn_id=? AND s.state='BOUND' "
                    + "AND e.element_id='provider' AND e.status='RUNNING' AND e.running_operation='DISPATCH' "
                    + "AND a.operation='DISPATCH' AND a.started_at IS NOT NULL AND e.review_required_at IS NULL")) {
                q.setString(1, DOMAIN); q.setString(2, turn.sessionRef().sessionId()); q.setString(3, turn.turnId());
                try (var rows = q.executeQuery()) {
                    require(rows.next(), "ORIGINAL_BEGUN_PROVIDER_EFFECT_REQUIRED");
                    run = rows.getObject(1, UUID.class); effect = rows.getObject(2, UUID.class); token = rows.getObject(3, UUID.class);
                    review = rows.getLong(4); require(rows.getLong(5) == 1, "NO_PREEXISTING_RETRY");
                    require(!rows.next(), "EXACT_ONE_HELD_PROVIDER_EFFECT_REQUIRED");
                }
            }
            require(store.requestEffectReview(new DurableStore.EffectLease(new ProcessRunId(run.toString()), effect, token),
                    "Controlled original provider response held; external execution remains possible"), "ORIGINAL_LEASE_TRANSITION_REQUIRED");
            try (var c = ds.getConnection(); var q = c.prepareStatement(
                    "SELECT review_revision FROM cf_durable_effect WHERE run_id=? AND effect_id=? AND status='UNKNOWN' "
                    + "AND review_required_at IS NOT NULL AND lease_token IS NULL")) {
                q.setObject(1, run); q.setObject(2, effect);
                try (var rows = q.executeQuery()) {
                    require(rows.next() && rows.getLong(1) == review + 1 && !rows.next(), "EXACT_REVIEW_REVISION_REQUIRED");
                }
            }
            Files.write(saved, JSON.writeValueAsBytes(Map.of("runId", run.toString(), "effectId", effect.toString(),
                    "expectedReviewRevision", review + 1, "decision", "FAIL_RUN", "externalExecution", "POSSIBLE")), StandardOpenOption.CREATE_NEW);
        } else if (args[0].equals("resolve")) {
            var fact = JSON.readTree(Files.readAllBytes(saved));
            var run = new ProcessRunId(fact.path("runId").asText());
            var result = store.resolveEffect(new DurableStore.EffectResolution(run, UUID.fromString(fact.path("effectId").asText()),
                    fact.path("expectedReviewRevision").asLong(), EffectResolutionDecision.FAIL_RUN, null,
                    "Test operator closes original uncertain provider work after crash; no assertion of non-execution",
                    new AuditPrincipal("research-review-test-operator"), "public-review-crash-recovery"));
            require(result.runId().equals(run) && result.activeWork().reviewRequiredEffects() == 0, "ORIGINAL_REVIEW_NOT_RESOLVED");
        } else throw new IllegalArgumentException("Unknown driver mode");
        System.out.println("NATIVE_REVIEW_DRIVER_OK " + args[0]);
    }
    private static String required(String key) { var v = System.getenv(key); if (v == null || v.isBlank()) throw new IllegalArgumentException("Missing environment " + key); return v; }
    private static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
}
