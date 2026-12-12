package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.fail;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.sha;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.one;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.update;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.IntentFingerprint;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateRequest;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.postgres.PostgresSessionAuthority.Row;
import io.github.ohyusu.longo.durable.session.ControlView;
import io.github.ohyusu.longo.durable.session.SessionContractSettings;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.SelectedCommandReader;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Optional;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.UUID;

/**
 * Persists and verifies original command facts and their public projections.
 * The caller owns the connection, transaction, locking, and permission decisions.
 * Storage closes the decided command's receipt and evidence within that same transaction.
 */
final class PostgresSessionCommands {
    private PostgresSessionCommands() {
    }

    static void store(Connection c, String scope, SessionContractSettings settings, TrustedOwner owner,
            String key, CommandReceipt receipt,
            CanonicalMaterial intent, String session, String created, String turn, String disposition, Instant now,
            String basis, UUID deliveryRun, String targetContext) throws SQLException {
        long visibility = session == null
                ? 0
                : one(c, "SELECT visibility_revision FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                        scope, session)
            .number("visibility_revision");
        CanonicalMaterial bytes = CommandReceiptCodec.encode(receipt);
        String evidence = null;
        if (basis != null) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("schema", "cfa.session-atomic-control/1");
            body.put("commandRef",
                    Map.of("scope", receipt.commandRef().scope(), "commandId", receipt.commandRef().commandId()));
            body.put("target",
                    turn == null
                    ? Map.of("kind", "SESSION_BOUNDARY", "sessionRef",
                            Map.of("scope", receipt.commandRef().scope(), "sessionId", session))
                    : Map.of("kind", "TURN", "turnRef",
                            Map.of("sessionRef", Map.of("scope", receipt.commandRef().scope(), "sessionId", session),
                                    "turnId", turn)));
            body.put("operation", basis.equals("QUEUED_ATOMIC") ? "QUEUED_CANCEL" : receipt.kind().name());
            body.put("beforeRevision", Long.toString(receipt.admittedRevision() - 1));
            body.put("afterRevision", Long.toString(receipt.admittedRevision()));
            body.put("result", "APPLIED");
            body.put("observedCut",
                    Map.of("scope", receipt.commandRef().scope(), "revision", Long.toString(receipt.admittedRevision()),
                            "observedAt", WireScalars.microInstant(now)));
            if (basis.equals("QUEUED_ATOMIC")) {
                body.put("wasUnbound", true);
                body.put("deliverySeq", "0");
                body.put("termination", Map.of("reason", "CANCELLED", "at", WireScalars.microInstant(now)));
            }
            if (receipt.result() instanceof CommandReceipt.PauseCauseTargeted targeted) {
                body.put("schema",PostgresSessionPauses.SCHEMA);
                body.put("factSource","PG_SESSION_ATOMIC");
                body.put("target",PostgresSessionPauses.target(targeted.causeRef()));
                body.put("wasUnbound",true);body.put("deliveryNo","0");
                Row source = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                        scope, targeted.turnRef().sessionRef().sessionId(), targeted.turnRef().turnId());
                long active=PostgresSessionPauses.queuedCount(c,scope,targeted.turnRef());
                long after=active+(receipt.kind()==CommandReceipt.Kind.PAUSE_TURN?1:-1);
                if(after<0) throw fail(Reason.INTEGRITY_FAILURE);
                body.put("causeRevision",Long.toString(source.number("pause_revision")+1));
                body.put("gateBefore",active==0?"OPEN":"PAUSED");body.put("gateAfter",after==0?"OPEN":"PAUSED");
                body.put("ordinaryInFlight","0");
            }
            evidence = PostgresSessionMaterials
                .retain(c, settings, receipt.commandRef().scope(), "COMMAND", receipt.commandRef().commandId(),
                        (String)body.get("schema"), PostgresSessionMaterials.canonical(body))
                .substring(7);
        }
        PostgresSessionMaterials.retain(c, settings, receipt.commandRef().scope(), "COMMAND",
                receipt.commandRef().commandId(), CommandIntentCodec.INTENT_VERSION, intent.bytes());
        PostgresSessionMaterials.retain(c, settings, receipt.commandRef().scope(), "COMMAND",
                receipt.commandRef().commandId(), "cfa.command-receipt/1", bytes.bytes());
        PostgresSessionMaterials.retain(c, settings, receipt.commandRef().scope(), "COMMAND",
                receipt.commandRef().commandId(), receipt.effectiveProfile().value().schemaVersion(),
                ProfileCodec.encode(receipt.effectiveProfile().value()).bytes());
        String configurationRef = null;
        if (receipt.result() instanceof CommandReceipt.SessionUpdated updated) {
            configurationRef = digest(updated.configuration().digest());
        } else if (receipt.kind() == CommandReceipt.Kind.CREATE_SESSION || receipt.kind() == CommandReceipt.Kind.FORK_SESSION || receipt.kind() == CommandReceipt.Kind.SUBMIT) {
            configurationRef = one(c, "SELECT configuration_ref FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                    scope, created == null ? session : created).text("configuration_ref");
        }
        String pauseCause = null, pauseOrigin = null;
        boolean queuedPauseActive = false;
        if (receipt.result() instanceof CommandReceipt.PauseCauseTargeted targeted) {
            pauseCause = targeted.causeRef().pauseCommandRef().commandId();
            pauseOrigin = PostgresSessionMaterials.retain(c,settings,receipt.commandRef().scope(),"COMMAND",receipt.commandRef().commandId(),
                    PostgresSessionPauses.ORIGIN_SCHEMA,PostgresSessionPauses.origin(scope,targeted.causeRef())).substring(7);
            queuedPauseActive = receipt.kind()==CommandReceipt.Kind.PAUSE_TURN && deliveryRun==null;
        }
        update(c,
                "INSERT INTO cfa_durable_command(command_id,scope_id,scope_ref,scope_kind,command_key,kind,"
                + "owner_session_id,created_session_id,target_turn_id,intent_schema,intent_bytes,intent_"
                + "digest,trusted_context_ref,receipt_schema,receipt_bytes,receipt_digest,profile_ref,"
                + "accepted_at,admitted_revision,application,disposition_code,disposition_revision,claim_"
                + "closed,claim_closed_at,claim_close_code,ack_basis,ack_evidence_ref,delivery_run_id,next_"
                + "delivery_at,accepted_visibility_revision,configuration_ref,pause_cause_command_id,pause_origin_ref,queued_pause_active,target_context_command_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?"
                + ",?,?,?,?,?,?,?,?,?,?,?,?,?,?)", receipt.commandRef().commandId(), scope,
                receipt.commandRef().scope(), created == null ? "SESSION" : "PARENT", key, receipt.kind().name(),
                session, created, turn, CommandIntentCodec.INTENT_VERSION, intent.bytes(), digest(intent.digest()),
                digest(owner.ownerBindingRef()), "cfa.command-receipt/1", bytes.bytes(), digest(bytes.digest()),
                digest(receipt.effectiveProfile().digest()), now, receipt.admittedRevision(), disposition,
                disposition == null ? null : deliveryRun == null ? basis : "DELIVERY_PENDING",
                disposition == null ? null : receipt.admittedRevision(), deliveryRun == null,
                deliveryRun == null ? now : null,
                deliveryRun == null ? disposition == null ? "NO_DELIVERY" : basis : null,
                basis == null ? null : "SESSION_ATOMIC", evidence, deliveryRun, deliveryRun == null ? null : now,
                visibility, configurationRef, pauseCause, pauseOrigin, queuedPauseActive, targetContext);
    }

    static EffectiveProfile negotiate(EffectiveProfile base, CreateRequest request) {
        var value = base.value();
        var prior = value.limits().session();
        request.requiredGuarantees().ifPresent(required -> {
            for (var guarantee : required) {
                if (!value.guarantees().contains(GuaranteeRef.of(guarantee.id(), guarantee.version()))) {
                    throw fail(Reason.REQUIRED_GUARANTEE_UNAVAILABLE);
                }
            }
        });
        if (request.requestedLimits().isEmpty()) {
            return base;
        }
        var requested = request.requestedLimits().orElseThrow();
        long turns = requested.maxAcceptedTurns().orElse(prior.maxAcceptedTurns());
        long queue = requested.maxQueuedTurns().orElse(Math.min(turns, prior.maxQueuedTurns()));
        long bytes = requested.maxInputBytesPerCommand().orElse(prior.maxInputBytesPerCommand());
        if (turns > prior.maxAcceptedTurns() || queue > Math.min(turns, prior.maxQueuedTurns())
                || bytes > prior.maxInputBytesPerCommand()) {
            throw fail(Reason.CAPACITY_EXCEEDED);
        }
        return EffectiveProfile.restrictSessionLimits(base, turns, queue, bytes);
    }

    static CommandReceipt match(Row old, RawJsonDocument body, CommandReadContext context) {
        var decoded = SelectedCommandReader.forVersion(old.text("intent_schema")).read(body, context);
        if (!sha(old.bytes("intent_bytes")).equals(old.text("intent_digest"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        if (!Arrays.equals(decoded.canonicalIntent().bytes(), old.bytes("intent_bytes"))) {
            throw fail(Reason.INTENT_CONFLICT);
        }
        return receipt(old);
    }

    static CommandReceipt receipt(Row row) {
        byte[] bytes = row.bytes("receipt_bytes");
        if (!sha(bytes).equals(row.text("receipt_digest"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        CommandReceipt value = CommandReceiptReader.read(bytes);
        if (!value.commandRef().commandId().equals(row.text("command_id"))
                || !value.commandRef().scope().equals(row.text("scope_ref"))
                || !value.kind().name().equals(row.text("kind"))
                || value.admittedRevision() != row.number("admitted_revision")
                || !digest(value.effectiveProfile().digest()).equals(row.text("profile_ref"))
                || !value.acceptedAt().equals(row.instant("accepted_at"))
                || !value.intentFingerprint().version().equals(row.text("intent_schema"))
                || !digest(value.intentFingerprint().digest()).equals(row.text("intent_digest"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        if (value.result() instanceof CommandReceipt.SessionCreated created
                && !created.sessionRef().sessionId().equals(row.text("created_session_id"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        if (value.result() instanceof CommandReceipt.SessionForked forked
                && !forked.sessionRef().sessionId().equals(row.text("created_session_id"))) throw fail(Reason.INTEGRITY_FAILURE);
        if (value.result() instanceof CommandReceipt.TurnAccepted accepted
                && (!accepted.turnRef().turnId().equals(row.text("target_turn_id"))
                || !accepted.turnRef().sessionRef().sessionId().equals(row.text("owner_session_id")))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        if (value.result() instanceof CommandReceipt.TurnTargeted targeted
                && (!targeted.turnRef().turnId().equals(row.text("target_turn_id"))
                || !targeted.turnRef().sessionRef().sessionId().equals(row.text("owner_session_id")))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        if (value.result() instanceof CommandReceipt.PauseCauseTargeted targeted
                && (!targeted.turnRef().turnId().equals(row.text("target_turn_id"))
                || !targeted.turnRef().sessionRef().sessionId().equals(row.text("owner_session_id"))
                || !targeted.causeRef().pauseCommandRef().commandId().equals(row.text("pause_cause_command_id")))) throw fail(Reason.INTEGRITY_FAILURE);
        if (value.result() instanceof CommandReceipt.SessionUpdated updated
                && !updated.configuration().sessionRef().sessionId().equals(row.text("owner_session_id"))) throw fail(Reason.INTEGRITY_FAILURE);
        if (value.result() instanceof CommandReceipt.ContextWorkAccepted accepted
                && (!accepted.originTurn().turnId().equals(row.text("target_turn_id"))
                || !accepted.originTurn().sessionRef().sessionId().equals(row.text("owner_session_id"))
                || !value.commandRef().commandId().equals(row.text("target_context_command_id")))) throw fail(Reason.INTEGRITY_FAILURE);
        if (value.result() instanceof CommandReceipt.ContextWorkTargeted targeted
                && (!targeted.sessionRef().sessionId().equals(row.text("owner_session_id"))
                || !targeted.preparation().commandId().equals(row.text("target_context_command_id")))) throw fail(Reason.INTEGRITY_FAILURE);
        if (value.result() instanceof CommandReceipt.ChildWorkAccepted child
                && (!child.parentTurn().turnId().equals(row.text("target_turn_id"))
                || !child.parentTurn().sessionRef().sessionId().equals(row.text("owner_session_id")))) throw fail(Reason.INTEGRITY_FAILURE);
        if (value.result() instanceof CommandReceipt.ChildWorkTargeted child
                && (!child.parentTurn().turnId().equals(row.text("target_turn_id"))
                || !child.parentTurn().sessionRef().sessionId().equals(row.text("owner_session_id")))) throw fail(Reason.INTEGRITY_FAILURE);
        return value;
    }

    static CommandReceipt receipt(CommandReceipt.Kind kind, String scope, String commandId, long revision,
            Instant now, EffectiveProfile profile, CanonicalMaterial intent, CommandReceipt.Result result) {
        return CommandReceipt.of(CommandRef.of(scope, commandId), kind,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.digest()), revision, now, profile, result);
    }

    static CommandReceipt.Kind kind(CommandReadContext context) {
        if (context instanceof CommandReadContext.Fork) return CommandReceipt.Kind.FORK_SESSION;
        if (context instanceof CommandReadContext.Create) {
            return CommandReceipt.Kind.CREATE_SESSION;
        }
        if (context instanceof CommandReadContext.Submit) {
            return CommandReceipt.Kind.SUBMIT;
        }
        if (context instanceof CommandReadContext.SubmitChild) return CommandReceipt.Kind.SUBMIT_CHILD;
        if (context instanceof CommandReadContext.SettleChildWork) return CommandReceipt.Kind.SETTLE_CHILD_WORK;
        if (context instanceof CommandReadContext.ContributeMemory) return CommandReceipt.Kind.CONTRIBUTE_MEMORY;
        if (context instanceof CommandReadContext.RevokeMemorySource) return CommandReceipt.Kind.REVOKE_MEMORY_SOURCE;
        if (context instanceof CommandReadContext.PrepareContext) return CommandReceipt.Kind.PREPARE_CONTEXT;
        if (context instanceof CommandReadContext.CancelContextWork) return CommandReceipt.Kind.CANCEL_CONTEXT_WORK;
        if (context instanceof CommandReadContext.UpdateSession) return CommandReceipt.Kind.UPDATE_SESSION;
        if (context instanceof CommandReadContext.PauseTurn) return CommandReceipt.Kind.PAUSE_TURN;
        if (context instanceof CommandReadContext.ResumeTurn) return CommandReceipt.Kind.RESUME_TURN;
        if (context instanceof CommandReadContext.Cancel) {
            return CommandReceipt.Kind.CANCEL_TURN;
        }
        if (context instanceof CommandReadContext.Respond) {
            return CommandReceipt.Kind.RESPOND;
        }
        if (context instanceof CommandReadContext.CloseNewWork) {
            return CommandReceipt.Kind.CLOSE_NEW_WORK;
        }
        if (context instanceof CommandReadContext.SealCommands) return CommandReceipt.Kind.SEAL_COMMANDS;
        throw fail(Reason.UNSUPPORTED);
    }

    static SessionRef session(CommandReadContext context) {
        if (context instanceof CommandReadContext.Submit c) {
            return c.target();
        }
        if (context instanceof CommandReadContext.SubmitChild c) return c.target().sessionRef();
        if (context instanceof CommandReadContext.SettleChildWork c) return c.target().sessionRef();
        if (context instanceof CommandReadContext.ContributeMemory c) return c.target();
        if (context instanceof CommandReadContext.RevokeMemorySource c) return c.target();
        if (context instanceof CommandReadContext.PrepareContext c) return c.target();
        if (context instanceof CommandReadContext.CancelContextWork c) return c.target();
        if (context instanceof CommandReadContext.UpdateSession c) return c.target();
        if (context instanceof CommandReadContext.PauseTurn c) return c.target().sessionRef();
        if (context instanceof CommandReadContext.ResumeTurn c) return c.target().sessionRef();
        if (context instanceof CommandReadContext.Cancel c) {
            return c.target().sessionRef();
        }
        if (context instanceof CommandReadContext.Respond c) {
            return c.target().turnRef().sessionRef();
        }
        if (context instanceof CommandReadContext.CloseNewWork c) {
            return c.target();
        }
        return ((CommandReadContext.SealCommands) context).target();
    }

    static String scope(CommandReadContext context) {
        return context instanceof CommandReadContext.Create c ? c.parentScope()
                : context instanceof CommandReadContext.Fork f ? f.parentScope() : session(context).scope();
    }

    static Optional<ControlView> controlView(Connection c, SessionContractSettings settings, Row command)
            throws SQLException {
        if (command == null || command.text("application") == null) return Optional.empty();
        var evidence = Optional.ofNullable(command.text("ack_evidence_ref")).map(v -> "sha256:" + v);
        var basis = command.text("ack_basis");
        Instant observed = command.instant("claim_closed_at");
        if (evidence.isPresent() && "RECOVERY_LIMIT".equals(command.text("claim_close_code"))) {
            // The claim was closed before a late authority response arrived. Preserve that closure time
            // for recovery and disclose the projection time from the immutable, digest-verified proof.
            String schema = switch (basis) {
                case "CANCEL_CALL_ACK" -> "cfa.control-authority-ack/1";
                case "PAUSE_AUTHORITY_ACK", "PAUSE_AUTHORITY_PRECLUDED" -> PostgresSessionPauses.SCHEMA;
                case "INTERACTION_ADOPTED" -> "cfa.interaction-adoption/1";
                case "INTERACTION_PRECLUDED" -> "cfa.interaction-preclusion/1";
                default -> throw fail(Reason.INTEGRITY_FAILURE);
            };
            observed = evidenceTime(schema, PostgresSessionMaterials.read(c, settings, evidence.orElseThrow(), schema));
        }
        return Optional.of(new ControlView(ControlView.Application.valueOf(command.text("application")),
                command.text("disposition_code"), command.number("disposition_revision"),
                Optional.ofNullable(publicBasis(basis)), Optional.ofNullable(observed), evidence));
    }

    static Instant evidenceTime(String schema, byte[] bytes) {
        var body = StrictJsonReader.read(bytes, 16 * 1024 * 1024).root().members();
        if (!(body.get("schema") instanceof RawJsonValue.StringValue actual) || !schema.equals(actual.value()))
            throw fail(Reason.INTEGRITY_FAILURE);
        RawJsonValue time;
        if ("cfa.interaction-adoption/1".equals(schema) || "cfa.interaction-preclusion/1".equals(schema)) {
            time = body.get("projectedAt");
        } else if (body.get("observedCut") instanceof RawJsonValue.ObjectValue cut) {
            time = cut.members().get("observedAt");
        } else {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        if (!(time instanceof RawJsonValue.StringValue value)) throw fail(Reason.INTEGRITY_FAILURE);
        return WireScalars.parseMicroInstant(value.value());
    }

    static String publicBasis(String basis) {
        if (basis == null) {
            return null;
        }
        return switch (basis) {
            case "CANCEL_CALL_ACK" -> "CONTROL_AUTHORITY_ACK";
            case "NEVER_CLAIMED_TERMINAL" -> "NEVER_CLAIMED_CLOSED";
            default -> basis;
        };
    }

    static String digest(String value) {
        return WireScalars.digest(value, "digest").substring(7);
    }
}
