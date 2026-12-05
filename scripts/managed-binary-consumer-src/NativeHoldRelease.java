import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.PauseCauseRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.alibaba.compileflow.durable.api.control.ExternalControlRef;
import com.alibaba.compileflow.durable.api.control.RunHoldCommand;
import com.alibaba.compileflow.durable.api.control.RunHoldRef;
import com.alibaba.compileflow.durable.api.control.RunHoldResult;
import com.alibaba.compileflow.durable.api.control.RunHoldState;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRunControlState;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Private verifier operator, source-launched on the unchanged original A classpath.
 * Uses the existing native provider hold operation. It neither creates an engine nor
 * fabricates a Longo RESUME receipt. The audit principal does not grant authority.
 */
public final class NativeHoldRelease {
    private static final String AUTHORITY = "research-application-proof";

    public static void main(String[] args) throws Exception {
        require(args.length == 4 && System.getProperty("java.class.path").equals(args[3]),
                "STATE_RUN_REQUIREMENT_EXACT_CLASSPATH_REQUIRED");
        Path state = Path.of(args[0]);
        ProcessRunId run = new ProcessRunId(UUID.fromString(args[1]).toString());
        String requirement = args[2];
        require(requirement.matches("[0-9a-f]{64}"), "ORIGINAL_REQUIREMENT_REQUIRED");
        CommandReceipt submit = receipt(state, "submit");
        TurnRef turn = ((CommandReceipt.TurnAccepted) submit.result()).turnRef();
        CommandReceipt create = receipt(state, "create");
        require(((CommandReceipt.SessionCreated) create.result()).sessionRef().equals(turn.sessionRef()),
                "ORIGINAL_SESSION_TURN_REQUIRED");

        PGSimpleDataSource data = new PGSimpleDataSource();
        data.setURL(required("LONGO_PACKAGE_TEST_URL"));
        data.setUser(required("LONGO_PACKAGE_TEST_USER"));
        data.setPassword(required("LONGO_PACKAGE_TEST_PASSWORD"));
        PostgresDurableStore store = new PostgresDurableStore(data);
        requireEligibleExceptHolds(data, run, requirement, 2);
        RunHoldState before = store.executionHoldState(AUTHORITY, run);
        require(before.gate() == RunHoldState.Gate.PAUSED && before.activeCauses().size() == 2
                && before.policy().maxLifetimeCauses() == 2, "EXACT_ORIGINAL_NATIVE_PAUSE_REQUIRED");
        save(state, "native-release-before", before.stateBytes());
        Set<RunHoldRef> expected = new HashSet<>();
        for (String name : new String[] {"pause-a", "pause-b"}) {
            CommandReceipt pause = receipt(state, name);
            PauseCauseRef cause = ((CommandReceipt.PauseCauseTargeted) pause.result()).causeRef();
            require(pause.kind() == CommandReceipt.Kind.PAUSE_TURN && cause.turnRef().equals(turn)
                    && cause.pauseCommandRef().equals(pause.commandRef()), "ORIGINAL_PAUSE_RECEIPT_REQUIRED");
            expected.add(new RunHoldRef(run, AUTHORITY,
                    new ExternalControlRef(cause.pauseCommandRef().scope(), cause.pauseCommandRef().commandId())));
        }
        require(expected.equals(Set.copyOf(before.activeCauses())), "EXACT_ORIGINAL_CAUSES_REQUIRED");

        for (String name : new String[] {"pause-a", "pause-b"}) {
            CommandReceipt pause = receipt(state, name);
            RunHoldRef hold = new RunHoldRef(run, AUTHORITY,
                    new ExternalControlRef(pause.commandRef().scope(), pause.commandRef().commandId()));
            String origin;
            // Read-only joins bind the native cause to the saved public receipt and original Run.
            try (var c = data.getConnection(); var q = c.prepareStatement(
                    "SELECT h.cause_origin_ref,c.pause_origin_ref,c.receipt_bytes "
                    + "FROM cfa_durable_submission s JOIN cfa_durable_command c ON c.scope_id=s.scope_id "
                    + "AND c.owner_session_id=s.session_id AND c.target_turn_id=s.turn_id "
                    + "JOIN cf_durable_run_hold h ON h.run_id=s.run_id AND h.cause_scope=c.scope_ref AND h.cause_id=c.command_id "
                    + "WHERE s.scope_id=? AND s.session_id=? AND s.turn_id=? AND s.run_id=? AND s.state='BOUND' "
                    + "AND c.command_id=? AND c.kind='PAUSE_TURN' AND c.pause_release_command_id IS NULL "
                    + "AND h.state='ACTIVE' AND h.add_command_id=c.command_id AND h.release_command_id IS NULL")) {
                q.setString(1, AUTHORITY); q.setString(2, turn.sessionRef().sessionId());
                q.setString(3, turn.turnId()); q.setObject(4, UUID.fromString(run.value()));
                q.setString(5, pause.commandRef().commandId());
                try (var rows = q.executeQuery()) {
                    require(rows.next(), "ORIGINAL_ACTIVE_CAUSE_JOIN_REQUIRED");
                    origin = "sha256:" + rows.getString(1);
                    require(rows.getString(1).equals(rows.getString(2))
                            && Arrays.equals(rows.getBytes(3), CommandReceiptCodec.encode(pause).bytes())
                            && !rows.next(), "ORIGINAL_CAUSE_MATERIAL_REQUIRED");
                }
            }
            RunHoldResult added = store.findExecutionHoldResult(AUTHORITY, hold, hold.cause()).orElseThrow();
            require(added.outcome() == RunHoldResult.Outcome.ADDED && added.hold().equals(hold),
                    "ORIGINAL_NATIVE_ADD_RESULT_REQUIRED");
            RunHoldCommand request = new RunHoldCommand(hold,
                    new ExternalControlRef(hold.cause().scope(), "binary-native-release-" + hold.cause().commandId()),
                    RunHoldCommand.Operation.RELEASE, origin, new AuditPrincipal("binary-cutover-verifier-operator"),
                    "Release the original native cause after exact A stopped, to verify requirement routing; not a Longo RESUME");
            save(state, name + "-native-release-request", request.bytes());
            RunHoldResult result = store.changeExecutionHold(AUTHORITY, request);
            require(result.outcome() == RunHoldResult.Outcome.RELEASED && result.hold().equals(hold)
                    && result.command().equals(request.command()) && result.intentDigest().equals(request.intentDigest()),
                    "EXACT_NATIVE_RELEASE_RESULT_REQUIRED");
            save(state, name + "-native-release-result", result.bytes());
            require(Arrays.equals(result.bytes(), store.findExecutionHoldResult(AUTHORITY, hold, request.command())
                    .orElseThrow().bytes()) && Arrays.equals(result.bytes(), store.changeExecutionHold(AUTHORITY, request).bytes()),
                    "NATIVE_RELEASE_LOOKUP_REPLAY_MUST_PRESERVE_RESULT");
        }
        RunHoldState after = store.executionHoldState(AUTHORITY, run);
        require(after.gate() == RunHoldState.Gate.OPEN && after.activeCauses().isEmpty()
                && after.causeRevision() == before.causeRevision() + 2
                && after.runStatus() == ProcessRunStatus.RUNNABLE
                && after.systemControlState() == ProcessRunControlState.ACTIVE,
                "NATIVE_RELEASE_MUST_ONLY_OPEN_ORIGINAL_RUN");
        requireEligibleExceptHolds(data, run, requirement, 0);
        save(state, "native-release-after", after.stateBytes());
        System.out.println("NATIVE_HOLDS_RELEASED_ORIGINAL_RUN_ELIGIBLE");
    }

    private static void requireEligibleExceptHolds(PGSimpleDataSource data, ProcessRunId run,
            String requirement, int holds) throws Exception {
        try (var c = data.getConnection(); var q = c.prepareStatement(
                "SELECT r.run_id FROM cf_durable_run r WHERE r.run_id=? AND r.execution_requirement_ref=? "
                + "AND r.hold_authority_id=? AND r.status='RUNNABLE' AND r.control_state='ACTIVE' "
                + "AND r.available_at<=clock_timestamp() AND r.lease_owner IS NULL AND r.lease_token IS NULL "
                + "AND r.lease_until IS NULL AND r.termination_requested_at IS NULL AND r.purging_started_at IS NULL "
                + "AND r.continuation_envelope IS NOT NULL "
                + "AND (SELECT count(*) FROM cf_durable_run_hold h WHERE h.run_id=r.run_id AND h.state='ACTIVE')=? "
                + "AND NOT EXISTS(SELECT 1 FROM cf_durable_effect e WHERE e.run_id=r.run_id "
                + "AND (e.status IN('PENDING','RUNNING','UNKNOWN') OR e.review_required_at IS NOT NULL)) "
                + "AND NOT EXISTS(SELECT 1 FROM cf_durable_wait w WHERE w.run_id=r.run_id AND w.status='ACTIVE')")) {
            q.setObject(1, UUID.fromString(run.value())); q.setString(2, requirement);
            q.setString(3, AUTHORITY); q.setInt(4, holds);
            try (var rows = q.executeQuery()) {
                require(rows.next() && !rows.next(), "ORIGINAL_RUN_NOT_ELIGIBLE_EXCEPT_EXPECTED_HOLDS");
            }
        }
    }
    private static CommandReceipt receipt(Path state, String name) throws Exception {
        return CommandReceiptReader.read(Files.readAllBytes(state.resolve(name + ".receipt.json")));
    }
    private static void save(Path state, String name, byte[] bytes) throws Exception {
        Files.write(state.resolve(name + ".json"), bytes, StandardOpenOption.CREATE_NEW);
    }
    private static String required(String name) {
        String value = System.getenv(name);
        require(value != null && !value.isBlank(), "MISSING_PRIVATE_ENVIRONMENT"); return value;
    }
    private static void require(boolean value, String code) {
        if (!value) throw new IllegalStateException(code);
    }
}
