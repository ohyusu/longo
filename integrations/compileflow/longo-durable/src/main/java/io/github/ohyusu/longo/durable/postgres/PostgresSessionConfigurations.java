package io.github.ohyusu.longo.durable.postgres;

import java.sql.ResultSet;
import java.util.NoSuchElementException;
import java.util.Objects;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresMaterialStorage;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.ManagedProfileCapabilities;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.SessionConfigurationReader;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;

/**
 * Original configuration facts in the original Session/Turn authority transaction.
 * @hidden
 */
public final class PostgresSessionConfigurations {
    private PostgresSessionConfigurations() {}

    /**
     * Reads the current pointer only for admission or the current configuration observation.
     * @param c caller-owned transaction for the authorized Session observation or admission
     * @param settings Session contract and original protected material store
     * @param executionScope exact source execution domain
     * @param session exact Session whose current configuration is requested
     * @return the verified current configuration, or empty for the original profile without configuration capability
     * @throws SQLException if the original Session or configuration material cannot be read
     */
    public static Optional<SessionConfiguration> current(Connection c, SessionContractSettings settings,
            String executionScope, SessionRef session) throws SQLException {
        Head head = head(c, executionScope, session);
        if (!ManagedProfileCapabilities.configuration(head.profile())) {
            if (head.current() != null || head.initial() != null || head.revision() != 0 || head.allowance() != 0) throw failure();
            return Optional.empty();
        }
        SessionConfiguration result = retained(c, settings, executionScope, session, head.current(), head);
        if (result.revision() != head.revision()) throw failure();
        return Optional.of(result);
    }

    /** Retains immutable configuration bytes, never replaces another version or an original receipt. */
    static String retain(Connection c, SessionContractSettings settings, SessionConfiguration configuration,
            String ownerKind, String ownerId) throws SQLException {
        String ref = PostgresSessionMaterials.retain(c, settings, configuration.sessionRef().scope(), ownerKind,
                ownerId, SessionConfiguration.SCHEMA, configuration.bytes());
        same(ref, configuration.digest());
        return ref;
    }

    /**
     * Verifies a native Run through its exact original admission and SUBMIT, including full original limits.
     * Historical reads never resolve the current configuration pointer. Only an original profile without configuration capability and
     * absent admission and submission references returns empty; missing declared configuration evidence fails closed.
     *
     * @param c caller-owned transaction used to join original admission and SUBMIT facts
     * @param settings Session contract and protected original material store
     * @param executionScope exact source execution domain
     * @param frame native Run frame whose original binding, history, and limits are verified
     * @return the Run's original configuration, or empty only for an original profile without configuration capability
     * @throws SQLException if the original source facts or configuration bytes cannot be read
     */
    public static Optional<SessionConfiguration> verifyRun(Connection c, SessionContractSettings settings,
            String executionScope, DurableAgentFrame frame) throws SQLException {
        try (var s = c.prepareStatement("SELECT h.command_scope_ref,t.session_id,t.turn_id,t.configuration_ref,"
                + "a.configuration_ref AS admission_configuration_ref,t.request_payload,t.submit_command_id,t.definition_id,"
                + "c.receipt_bytes,c.receipt_digest,c.configuration_ref AS command_configuration_ref,a.canonical_intent,t.canonical_intent AS submission_intent "
                + "FROM cfa_durable_admission a JOIN cfa_durable_submission t ON t.scope_id=a.scope_id "
                + "AND t.run_id=a.run_id AND t.request_id=a.request_id AND t.turn_id=a.turn_id "
                + "AND t.submit_command_id=a.submit_command_id "
                + "JOIN cfa_durable_session_head h ON h.scope_id=t.scope_id AND h.session_id=t.session_id "
                + "JOIN cfa_durable_command c ON c.command_id=t.submit_command_id AND c.scope_id=t.scope_id "
                + "AND c.owner_session_id=t.session_id AND c.target_turn_id=t.turn_id "
                + "WHERE a.scope_id=? AND a.run_id=?::uuid")) {
            s.setString(1, executionScope); s.setString(2, frame.agentRunId()); s.setQueryTimeout(10);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw failure();
                SessionRef session = SessionRef.of(r.getString("command_scope_ref"), r.getString("session_id"));
                TurnRef turn = TurnRef.of(session, r.getString("turn_id"));
                String ref = r.getString("configuration_ref");
                same(ref, r.getString("admission_configuration_ref"));
                same(ref, r.getString("command_configuration_ref"));
                byte[] bytes = r.getBytes("request_payload");
                if (!Arrays.equals(bytes, r.getBytes("canonical_intent")) || !Arrays.equals(bytes, r.getBytes("submission_intent"))) throw failure();
                DurableAgentCommand command = DurableAgentCommand.decode(bytes);
                same(command.requestId(), r.getString("submit_command_id"));
                same(command.sessionId(), session.sessionId());
                same(command.definitionDigest(), r.getString("definition_id"));
                same(command.definitionDigest(), frame.bindingDigest());
                if (frame.invocationHistory() == null) throw failure();
                same(session.sessionId(), frame.invocationHistory().sessionId());
                same(SessionConfigurationCodec.limits(command.request().limits()),
                        SessionConfigurationCodec.limits(AgentRunLimitsCodec.decode(frame.runLimits())));
                CommandReceipt receipt = receipt(r.getBytes("receipt_bytes"), r.getString("receipt_digest"));
                if (!(receipt.result() instanceof CommandReceipt.TurnAccepted accepted)) throw failure();
                same(accepted.turnRef(), turn);
                Head head = head(c, executionScope, session);
                same(receipt.effectiveProfile(), head.profile());
                if (r.next()) throw failure();
                if (!ManagedProfileCapabilities.configuration(head.profile())) {
                    if (ref != null) throw failure();
                    return Optional.empty();
                }
                SessionConfiguration configuration = retained(c, settings, executionScope, session, ref, head);
                if (configuration.effectiveAfterCommandRevision() >= receipt.admittedRevision()) throw failure();
                requireRoot(c, settings, session, "TURN", turn.turnId(), configuration.digest());
                same(SessionConfigurationCodec.limits(configuration.runLimits()), SessionConfigurationCodec.limits(command.request().limits()));
                return Optional.of(configuration);
            }
        } catch (IllegalArgumentException malformed) { throw failure(); }
    }

    static Optional<SessionConfiguration> forSubmission(Connection c, SessionContractSettings settings,
            String executionScope, TurnRef turn, String bareRef, DurableAgentCommand command) throws SQLException {
        Head head = head(c, executionScope, turn.sessionRef());
        try (var statement = c.prepareStatement("SELECT t.configuration_ref,c.configuration_ref,t.request_payload,"
                + "c.receipt_bytes,c.receipt_digest FROM cfa_durable_submission t JOIN cfa_durable_command c "
                + "ON c.command_id=t.submit_command_id AND c.scope_id=t.scope_id AND c.owner_session_id=t.session_id "
                + "AND c.target_turn_id=t.turn_id AND c.kind='SUBMIT' "
                + "WHERE t.scope_id=? AND t.session_id=? AND t.turn_id=? AND t.submit_command_id=?")) {
            statement.setString(1, executionScope); statement.setString(2, turn.sessionRef().sessionId());
            statement.setString(3, turn.turnId()); statement.setString(4, command.requestId()); statement.setQueryTimeout(10);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) throw failure();
                same(bareRef, rows.getString(1)); same(bareRef, rows.getString(2));
                if (!Arrays.equals(command.encode(), rows.getBytes(3))) throw failure();
                CommandReceipt accepted = receipt(rows.getBytes(4), rows.getString(5));
                if (!(accepted.result() instanceof CommandReceipt.TurnAccepted result)) throw failure();
                same(result.turnRef(), turn); same(accepted.effectiveProfile(), head.profile());
                if (rows.next()) throw failure();
                if (!ManagedProfileCapabilities.configuration(head.profile())) {
                    if (bareRef != null) throw failure();
                    return Optional.empty();
                }
                SessionConfiguration configuration = retained(c, settings, executionScope, turn.sessionRef(), bareRef, head);
                if (configuration.effectiveAfterCommandRevision() >= accepted.admittedRevision()) throw failure();
                requireRoot(c, settings, turn.sessionRef(), "TURN", turn.turnId(), configuration.digest());
                same(SessionConfigurationCodec.limits(configuration.runLimits()), SessionConfigurationCodec.limits(command.request().limits()));
                return Optional.of(configuration);
            }
        }
    }

    private static SessionConfiguration retained(Connection c, SessionContractSettings settings, String scope,
            SessionRef session, String bareRef, Head head) throws SQLException {
        if (bareRef == null || head.initial() == null || head.allowance() != head.profile().value().limits().session().maxSessionUpdates()) throw failure();
        SessionConfiguration result = material(c, settings, session, bareRef);
        if (result.revision() > head.allowance()) throw failure();
        // One statement observes the entire original prefix, including the initial SESSION root.
        // The selected configuration supplies the cut; a later head never widens a historical read.
        // LEFT JOIN preserves missing evidence, and one extra row detects an unexpected command.
        try (var statement = c.prepareStatement(
                "WITH configuration_prefix AS ("
                + "SELECT ?::text AS configuration_ref,NULL::text AS command_id,0::bigint AS admitted_revision "
                + "UNION ALL SELECT configuration_ref::text,command_id::text,admitted_revision FROM cfa_durable_command "
                + "WHERE scope_id=? AND owner_session_id=? AND scope_ref=? AND kind='UPDATE_SESSION' AND admitted_revision<=? "
                + "ORDER BY admitted_revision,command_id LIMIT ?) "
                + "SELECT p.configuration_ref,p.command_id,p.admitted_revision,c.receipt_bytes,c.receipt_digest,"
                + "c.intent_bytes,c.intent_digest,c.profile_ref,c.accepted_at,"
                + "s.digest AS session_root,r.digest AS command_root,m.content,m.storage_format,m.plaintext_schema "
                + "FROM configuration_prefix p LEFT JOIN cfa_durable_command c ON c.command_id=p.command_id "
                + "LEFT JOIN cfa_durable_material_root s ON s.tenant=? AND s.scope_ref=? AND s.owner_kind='SESSION' "
                + "AND s.owner_id=? AND s.digest=p.configuration_ref AND s.schema_id=? "
                + "LEFT JOIN cfa_durable_material_root r ON r.tenant=? AND r.scope_ref=? AND r.owner_kind='COMMAND' "
                + "AND r.owner_id=p.command_id AND r.digest=p.configuration_ref AND r.schema_id=? "
                + "LEFT JOIN cfa_durable_content m ON m.tenant=? AND m.digest=p.configuration_ref "
                + "ORDER BY p.admitted_revision,p.command_id")) {
            statement.setString(1, head.initial());
            statement.setString(2, scope); statement.setString(3, session.sessionId()); statement.setString(4, session.scope());
            statement.setLong(5, result.effectiveAfterCommandRevision());
            statement.setInt(6, Math.toIntExact(result.revision() + 2));
            statement.setString(7, settings.storageNamespaceRef()); statement.setString(8, session.scope());
            statement.setString(9, session.sessionId()); statement.setString(10, SessionConfiguration.SCHEMA);
            statement.setString(11, settings.storageNamespaceRef()); statement.setString(12, session.scope());
            statement.setString(13, SessionConfiguration.SCHEMA); statement.setString(14, settings.storageNamespaceRef());
            statement.setQueryTimeout(10);
            // Authority callers already own a transaction; pgJDBC fetches bounded row batches.
            statement.setFetchSize(64);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || rows.getString("command_id") != null || rows.getLong("admitted_revision") != 0) throw failure();
                same(rows.getString("configuration_ref"), head.initial());
                SessionConfiguration initial = material(rows, settings, session);
                if (initial.revision() != 0) throw failure();
                SessionConfiguration prior = initial;
                long updates = 0;
                while (rows.next()) {
                    if (++updates > result.revision()) throw failure();
                    same(rows.getString("configuration_ref"), rows.getString("command_root"));
                    SessionConfiguration value = material(rows, settings, session);
                    if (value.revision() != prior.revision() + 1) throw failure();
                    same(SessionConfigurationCodec.limits(initial.ceiling()), SessionConfigurationCodec.limits(value.ceiling()));
                    var originalCommand = value.commandRef().orElseThrow();
                    same(originalCommand.commandId(), rows.getString("command_id"));
                    same(value.effectiveAfterCommandRevision(), rows.getLong("admitted_revision"));
                    same(head.profile().digest(), "sha256:" + rows.getString("profile_ref"));
                    CommandReceipt receipt = receipt(rows.getBytes("receipt_bytes"), rows.getString("receipt_digest"));
                    if (!(receipt.result() instanceof CommandReceipt.SessionUpdated update)) throw failure();
                    same(receipt.commandRef(), originalCommand); same(receipt.admittedRevision(), value.effectiveAfterCommandRevision());
                    same(receipt.acceptedAt(), rows.getTimestamp("accepted_at").toInstant());
                    same(update.configuration(), value); same(receipt.effectiveProfile(), head.profile());
                    byte[] intentBytes = rows.getBytes("intent_bytes");
                    same(EvidenceDigests.sha256(intentBytes), rows.getString("intent_digest"));
                    var root = StrictJsonReader.read(intentBytes, 1_048_576).root();
                    var actor = (RawJsonValue.ObjectValue) root.members().get("actor");
                    var trusted = new CommandIntentInput.IntentActor(text(actor,"issuerId"), text(actor,"subjectId"),
                            CommandIntentInput.ActorKind.valueOf(text(actor,"kind")));
                    var request = SessionConfigurationReader.request((RawJsonValue.ObjectValue) root.members().get("request"));
                    var intent = CommandIntentCodec.encode(new CommandIntentInput.UpdateSession(session, trusted, request, Optional.empty()));
                    if (!Arrays.equals(intent.bytes(), intentBytes)) throw failure();
                    same(intent.digest(), receipt.intentFingerprint().digest());
                    same(prior.updated(request, originalCommand, value.effectiveAfterCommandRevision()), value);
                    prior = value;
                }
                if (updates != result.revision()) throw failure();
                same(prior, result);
                return result;
            }
        } catch (IllegalArgumentException | ClassCastException | NoSuchElementException | NullPointerException malformed) {
            throw failure();
        }
    }

    private static SessionConfiguration material(ResultSet row, SessionContractSettings settings,
            SessionRef session) throws SQLException {
        try {
            String bareRef = row.getString("configuration_ref");
            same(bareRef, row.getString("session_root"));
            byte[] bytes = PostgresMaterialStorage.decodeStored(settings.storageNamespaceRef(), settings.materialProtection(),
                    bareRef, SessionConfiguration.SCHEMA, row.getBytes("content"), row.getString("storage_format"),
                    row.getString("plaintext_schema"));
            SessionConfiguration value = SessionConfigurationReader.read(bytes, "sha256:" + bareRef);
            same(value.sessionRef(), session);
            return value;
        } catch (RuntimeException malformed) { throw failure(); }
    }

    private record Head(String current, String initial, long revision, long allowance, long accepted, EffectiveProfile profile) {}
    private static Head head(Connection c, String scope, SessionRef session) throws SQLException {
        try (var s = c.prepareStatement("SELECT h.configuration_ref,h.initial_configuration_ref,h.configuration_revision,h.max_session_updates,"
                + "c.receipt_bytes,c.receipt_digest,h.profile_ref,h.accepted_update_count,c.configuration_ref AS create_configuration_ref FROM cfa_durable_session_head h "
                + "JOIN cfa_durable_command c ON c.command_id=h.create_command_id AND c.scope_id=h.scope_id "
                + "AND c.created_session_id=h.session_id WHERE h.scope_id=? AND h.session_id=? AND h.command_scope_ref=?")) {
            s.setString(1,scope); s.setString(2,session.sessionId()); s.setString(3,session.scope()); s.setQueryTimeout(10);
            try (var r=s.executeQuery()) {
                if (!r.next()) throw failure();
                CommandReceipt receipt=receipt(r.getBytes(5),r.getString(6));
                SessionRef created=receipt.result() instanceof CommandReceipt.SessionCreated value?value.sessionRef()
                        :receipt.result() instanceof CommandReceipt.SessionForked value?value.sessionRef():null;
                if(created==null)throw failure();
                same(created,session); same(receipt.effectiveProfile().digest(),"sha256:"+r.getString(7));
                Head result=new Head(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4),r.getLong(8),receipt.effectiveProfile());
                same(result.initial(), r.getString("create_configuration_ref"));
                if (result.revision() != result.accepted() || result.revision() > result.allowance()
                        || result.allowance() != result.profile().value().limits().session().maxSessionUpdates()) throw failure();
                if (!ManagedProfileCapabilities.configuration(result.profile())) {
                    if (result.current() != null || result.initial() != null || result.revision() != 0 || result.allowance() != 0) throw failure();
                } else if (result.current() == null || result.initial() == null || result.allowance() < 1) throw failure();
                if(r.next())throw failure(); return result;
            }
        }
    }
    private static SessionConfiguration material(Connection c,SessionContractSettings settings,SessionRef session,String bareRef)throws SQLException {
        try {
            String ref=WireScalars.digest("sha256:"+bareRef,"configurationRef");
            requireRoot(c,settings,session,"SESSION",session.sessionId(),ref);
            SessionConfiguration value=SessionConfigurationReader.read(PostgresSessionMaterials.read(c,settings,ref,SessionConfiguration.SCHEMA),ref);
            same(value.sessionRef(),session);return value;
        } catch (RuntimeException malformed) { throw failure(); }
    }
    private static void requireRoot(Connection c,SessionContractSettings settings,SessionRef session,String kind,String owner,String ref)throws SQLException {
        try(var s=c.prepareStatement("SELECT 1 FROM cfa_durable_material_root WHERE tenant=? AND scope_ref=? AND owner_kind=? AND owner_id=? AND digest=? AND schema_id=?")) {
            s.setString(1,settings.storageNamespaceRef());s.setString(2,session.scope());s.setString(3,kind);s.setString(4,owner);
            s.setString(5,ref.substring(7));s.setString(6,SessionConfiguration.SCHEMA);s.setQueryTimeout(10);
            try(var r=s.executeQuery()){if(!r.next()||r.next())throw failure();}
        }
    }
    private static CommandReceipt receipt(byte[] bytes,String hash) {
        try { same(EvidenceDigests.sha256(bytes),hash);return CommandReceiptReader.read(bytes); }
        catch (RuntimeException malformed) { throw failure(); }
    }
    private static String text(RawJsonValue.ObjectValue value,String field){return ((RawJsonValue.StringValue)value.members().get(field)).value();}
    private static void same(Object a,Object b){if(!Objects.equals(a,b))throw failure();}
    private static SessionAuthorityException failure(){return new SessionAuthorityException(SessionAuthorityException.Reason.INTEGRITY_FAILURE);}
}
