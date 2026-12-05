package io.github.ohyusu.longo.durable.admission;

import com.alibaba.compileflow.durable.spi.outbox.DurableOutboxSink.OutboundEvent;

import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import java.util.Arrays;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.durable.DurableAgentService;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.runtime.DurableAgentRun;
import com.alibaba.compileflow.durable.api.error.DurableErrorCode;
import com.alibaba.compileflow.durable.api.error.DurableProcessException;
import com.alibaba.compileflow.durable.api.wait.WaitToken;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.sql.DataSource;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tenant-scoped durable delivery destination. Tokens remain AES-GCM encrypted at rest and never
 * enter public approval views. The application owns the DataSource, encryption key and authorization.
 */
public final class PostgresDurableAgentInbox implements DurableAgentInbox {
    private static final int EXPIRY_BATCH_SIZE = 100;
    private final DataSource database;
    private final String tenant;
    private final SecretKey key;
    private volatile DurableAgentInbox sessionAuthority;
    private final SecureRandom random = new SecureRandom();
    // Disposable traversal hints, not ownership or durable execution state.
    private ExpiryCursor expiryCursor;
    private ExpiryCursor expiryUpperBound;
    private Instant expiryDueThrough;
    private boolean expiryCycleFailed;
    private ExpiryFailure expiryFailure;
    private final JsonMapper mapper = JsonMapper
        .builder()
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();

    /**
     * Creates a tenant-scoped destination using application-owned storage and encryption.
     *
     * @param database borrowed source of auto-commit connections; this Inbox does not close the source
     * @param tenant nonblank storage namespace of at most 160 UTF-16 code units
     * @param key persistent application-managed AES key used to authenticate retained events
     * @throws IllegalArgumentException if the tenant is outside its bounds or the key is not an AES key
     * @throws NullPointerException if any argument is null
     */
    public PostgresDurableAgentInbox(DataSource database, String tenant, SecretKey key) {
        this.database = Objects.requireNonNull(database, "database");
        this.tenant = Objects.requireNonNull(tenant, "tenant");
        if (tenant.isBlank() || tenant.length() > 160) {
            throw new IllegalArgumentException("Tenant must be nonblank and bounded");
        }
        this.key = Objects.requireNonNull(key, "key");
        if (!"AES".equals(key.getAlgorithm())) {
            throw new IllegalArgumentException("Inbox requires an application-managed AES key");
        }
    }

    /**
     * Installs the sole qualified Session writer before this Host is started.
     *
     * @param authority Session owner to receive subsequent delivery and expiry operations
     * @throws IllegalStateException if an authority is already installed or this Inbox is passed as its own owner
     * @hidden
     */
    public synchronized void installSessionAuthority(DurableAgentInbox authority) {
        if (sessionAuthority != null || authority == this) {
            throw new IllegalStateException("Inbox authority already installed");
        }
        sessionAuthority = Objects.requireNonNull(authority);
    }

    @Override
    public void deliver(OutboundEvent event) {
        DurableAgentInbox authority = sessionAuthority;
        if (authority != null) {
            try {
                authority.deliver(event);
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new IllegalStateException("Session Inbox delivery failed", failure);
            }
            return;
        }
        try (Connection c = connection()) {
            persist(c, event);
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    /**
     * Same encrypted event row, using the caller's authoritative transaction.
     *
     * @param connection caller-owned transaction; this method neither commits nor closes it
     * @param event original outbox event whose identity must retain exactly the same payload on replay
     * @throws SQLException if the retained event cannot be inserted or read for identity verification
     * @hidden
     */
    public void persist(Connection connection, OutboundEvent event) throws SQLException {
        byte[] plain = mapper.writeValueAsBytes(event);
        if (plain.length > 250_000) {
            throw new IllegalArgumentException("Inbox event exceeds its byte budget");
        }
        Instant deadline =
                isApproval(event) || isQuestion(event)
                ? Instant.parse(attributes(event).get("deadline").toString())
                : null;
        String digest = EvidenceDigests.sha256(plain);
        try (var statement = connection.prepareStatement(
                "INSERT INTO cfa_durable_inbox(tenant,event_id,run_id,event_type,payload_digest,encrypted_payload,approval_deadline) "
                + "VALUES (?,?,?,?,?,?,?) ON CONFLICT (tenant,event_id) DO NOTHING")) {
            statement.setQueryTimeout(5);
            statement.setString(1, tenant);
            statement.setObject(2, event.eventId());
            statement.setString(3, event.runId().value());
            statement.setString(4, event.eventType());
            statement.setString(5, digest);
            statement.setBytes(6, encrypt(event.eventId(), plain));
            statement.setTimestamp(7, deadline == null ? null : Timestamp.from(deadline));
            statement.executeUpdate();
        }
        if (!EvidenceDigests.sha256(mapper.writeValueAsBytes(read(connection, event.eventId()))).equals(digest)) {
            throw new IllegalStateException("Conflicting Outbox event identity");
        }
    }

    /**
     * Bounded public view. A caller must authorize the Run before invoking this method.
     *
     * @param runId exact Run whose unresolved interaction events are inspected
     * @return immutable approval descriptors from the bounded event page, without Kernel Wait tokens
     */
    public List<PendingApproval> pending(RunId runId) {
        List<PendingApproval> results = new ArrayList<>();
        for (UUID eventId : ids("run_id = ? AND approval_deadline IS NOT NULL", runId.value())) {
            OutboundEvent event = read(eventId);
            if (!isApproval(event)) {
                continue;
            }
            Map<String, Object> attributes = attributes(event);
            results.add(
                    new PendingApproval(eventId, runId, attributes.get("approvalId").toString(),
                            attributes.get("requestRef").toString(),
                            Instant.parse(attributes.get("deadline").toString())));
        }
        return List.copyOf(results);
    }

    /**
     * Kernel completion is the only decision authority; a lost response is retried with the same decision.
     * The caller must authorize the Run and decision before invoking this method.
     *
     * @param runId exact Run owning the approval
     * @param eventId retained approval event identity in this Inbox
     * @param decision decision to submit to the original Kernel Wait
     * @param agents service bound to the Run's execution authority
     * @return Run observation returned by Wait completion, independently of later execution completion
     * @throws IllegalArgumentException if the event does not identify an approval for this Run
     * @throws IllegalStateException if qualified Session authority owns interaction writes
     */
    public DurableAgentRun complete(RunId runId, UUID eventId, DurableToolApprovalDecision decision,
            DurableAgentService agents) {
        requireLegacyWriter();
        OutboundEvent event = read(eventId);
        if (!event.runId().value().equals(runId.value()) || !isApproval(event)) {
            throw new IllegalArgumentException("Event does not identify this Run's approval");
        }
        return completeApproval(event, decision, agents);
    }

    private DurableAgentRun completeApproval(OutboundEvent event, DurableToolApprovalDecision decision,
            DurableAgentService agents) {
        try {
            DurableAgentRun result =
                    agents.completeApproval(new WaitToken(event.payload().get("waitToken").toString()), decision);
            resolved(event.eventId());
            return result;
        } catch (DurableProcessException failure) {
            if (settled(failure)) {
                resolved(event.eventId());
            }
            throw failure;
        }
    }

    /**
     * Bounded Run view; plaintext question bodies remain in immutable evidence.
     * The caller must authorize the Run before invoking this method.
     *
     * @param runId exact Run whose unresolved interaction events are inspected
     * @return immutable question descriptors from the bounded event page, without Kernel Wait tokens
     */
    public List<PendingQuestion> pendingQuestions(RunId runId) {
        List<PendingQuestion> results = new ArrayList<>();
        for (UUID eventId : ids("run_id = ? AND approval_deadline IS NOT NULL", runId.value())) {
            OutboundEvent event = read(eventId);
            if (!isQuestion(event)) {
                continue;
            }
            Map<String, Object> attributes = attributes(event);
            results.add(
                    new PendingQuestion(eventId, runId, attributes.get("interactionId").toString(),
                            attributes.get("requestRef").toString(),
                            Instant.parse(attributes.get("deadline").toString())));
        }
        return List.copyOf(results);
    }

    /**
     * Validates the answer against frozen options before invoking the exact Kernel Wait capability.
     * The caller must authorize the Run and answer before invoking this method.
     *
     * @param runId exact Run owning the question
     * @param eventId retained question event identity in this Inbox
     * @param answer answer to validate against the retained request and submit unchanged
     * @param agents service resolving the original request and completing its Kernel Wait
     * @return Run observation returned by Wait completion, independently of later execution completion
     * @throws IllegalArgumentException if the event or answer does not match the Run's retained question
     * @throws IllegalStateException if qualified Session authority owns interaction writes
     */
    public DurableAgentRun answer(RunId runId, UUID eventId, DurableQuestionAnswer answer, DurableAgentService agents) {
        requireLegacyWriter();
        OutboundEvent event = read(eventId);
        if (!event.runId().value().equals(runId.value()) || !isQuestion(event)) {
            throw new IllegalArgumentException("Event does not identify this Run's question");
        }
        Map<String, Object> attributes = attributes(event);
        agents
            .questionRequest(runId, attributes.get("requestRef").toString(),
                    Instant.parse(attributes.get("deadline").toString()))
            .requireAnswer(answer);
        try {
            DurableAgentRun result =
                    agents.completeQuestion(new WaitToken(event.payload().get("waitToken").toString()), answer);
            resolved(eventId);
            return result;
        } catch (DurableProcessException failure) {
            if (settled(failure)) {
                resolved(eventId);
            }
            throw failure;
        }
    }

    @Override
    public synchronized void expireDue(DurableAgentService agents) {
        if (sessionAuthority != null) {
            sessionAuthority.expireDue(agents);
            return;
        }
        List<ExpiryCursor> candidates;
        try {
            if (expiryUpperBound == null) {
                beginExpiryCycle();
            }
            candidates = expiryUpperBound == null ? List.of() : expiredInCycle();
        } catch (RuntimeException failure) {
            throw recordExpiryFailure(null, ExpiryFailure.Stage.SCAN, failure);
        }
        for (ExpiryCursor candidate : candidates) {
            ExpiryFailure.Stage stage = ExpiryFailure.Stage.READ;
            try {
                OutboundEvent event = read(candidate.eventId());
                if (!isQuestion(event) && !isApproval(event)) {
                    throw new IllegalStateException("Expired Inbox event is not an interaction");
                }
                stage = ExpiryFailure.Stage.RETIRE;
                retire(event, agents);
            } catch (RuntimeException failure) {
                ExpiryFailure diagnostic = recordExpiryFailure(candidate.eventId(), stage, failure);
                if (storageUnavailable(failure)) {
                    // Retry this exact item after storage recovers; do not hammer later items.
                    throw diagnostic;
                }
            }
            // An unreadable item remains unresolved, but cannot pin the traversal to this page.
            expiryCursor = candidate;
        }
        if (candidates.isEmpty() || Objects.equals(expiryCursor, expiryUpperBound)) {
            finishExpiryCycle();
        }
        if (expiryFailure != null) {
            throw expiryFailure;
        }
    }

    private void retire(OutboundEvent event, DurableAgentService agents) {
        if (isQuestion(event)) {
            // The existing Kernel Wait timer owns expiry. This only retires an expired public prompt.
            resolved(event.eventId());
            return;
        }
        try {
            completeApproval(event,
                    DurableToolApprovalDecision.expire("durable-deadline", "The Run approval deadline elapsed"), agents);
        } catch (DurableProcessException failure) {
            if (!settled(failure)) {
                throw failure;
            }
        }
    }

    private ExpiryFailure recordExpiryFailure(UUID eventId, ExpiryFailure.Stage stage, RuntimeException failure) {
        expiryCycleFailed = true;
        expiryFailure = new ExpiryFailure(eventId, stage, failure.getClass());
        return expiryFailure;
    }

    private void finishExpiryCycle() {
        if (!expiryCycleFailed) {
            expiryFailure = null;
        }
        expiryCursor = null;
        expiryUpperBound = null;
        expiryDueThrough = null;
    }

    private void beginExpiryCycle() {
        try (Connection connection = connection();
                var statement = connection.prepareStatement(
                        "SELECT created_at,event_id,statement_timestamp() AS due_through FROM cfa_durable_inbox "
                        + "WHERE tenant=? AND resolved=false AND approval_deadline<=statement_timestamp() "
                        + "ORDER BY created_at DESC,event_id DESC LIMIT 1")) {
            statement.setQueryTimeout(5);
            statement.setString(1, tenant);
            try (var rows = statement.executeQuery()) {
                expiryCursor = null;
                expiryCycleFailed = false;
                if (rows.next()) {
                    expiryUpperBound = new ExpiryCursor(rows.getTimestamp(1).toInstant(), rows.getObject(2, UUID.class));
                    expiryDueThrough = rows.getTimestamp(3).toInstant();
                } else {
                    expiryUpperBound = null;
                    expiryDueThrough = null;
                }
            }
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    private List<ExpiryCursor> expiredInCycle() {
        List<ExpiryCursor> found = new ArrayList<>();
        try (Connection connection = connection();
                var statement = connection.prepareStatement(
                        "SELECT created_at,event_id FROM cfa_durable_inbox WHERE tenant=? AND resolved=false "
                        + "AND approval_deadline<=? AND (created_at,event_id)<=(?,?) "
                        + (expiryCursor == null ? "" : "AND (created_at,event_id)>(?,?) ")
                        + "ORDER BY created_at,event_id LIMIT " + EXPIRY_BATCH_SIZE)) {
            statement.setQueryTimeout(5);
            statement.setString(1, tenant);
            statement.setTimestamp(2, Timestamp.from(expiryDueThrough));
            statement.setTimestamp(3, Timestamp.from(expiryUpperBound.createdAt()));
            statement.setObject(4, expiryUpperBound.eventId());
            if (expiryCursor != null) {
                statement.setTimestamp(5, Timestamp.from(expiryCursor.createdAt()));
                statement.setObject(6, expiryCursor.eventId());
            }
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.add(new ExpiryCursor(rows.getTimestamp(1).toInstant(), rows.getObject(2, UUID.class)));
                }
            }
            return found;
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    private static boolean storageUnavailable(RuntimeException failure) {
        return failure instanceof InboxStorageException
                || failure instanceof DurableProcessException durable
                && durable.getErrorCode() == DurableErrorCode.STORE_UNAVAILABLE;
    }

    private record ExpiryCursor(Instant createdAt, UUID eventId) {}

    private List<UUID> ids(String condition, String runId) {
        List<UUID> ids = new ArrayList<>();
        try (Connection connection = connection();
                var statement = connection.prepareStatement(
                        "SELECT event_id FROM cfa_durable_inbox WHERE tenant = ? AND resolved = false AND " + condition
                        + " ORDER BY created_at,event_id LIMIT 100")) {
            statement.setQueryTimeout(5);
            statement.setString(1, tenant);
            if (runId != null) {
                statement.setString(2, runId);
            }
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    ids.add(rows.getObject(1, UUID.class));
                }
            }
            return ids;
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    private OutboundEvent read(UUID id) {
        try (Connection connection = connection()) {
            return read(connection, id);
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    /**
     * Reads the original authenticated ciphertext through the authority transaction.
     *
     * @param connection caller-owned transaction; this method does not change its lifecycle
     * @param id exact event identity within this Inbox's tenant
     * @return decrypted event after ciphertext authentication, payload digest and event identity checks
     * @throws SQLException if the original encrypted event row cannot be read
     * @hidden
     */
    public OutboundEvent read(Connection connection, UUID id) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT payload_digest,encrypted_payload FROM cfa_durable_inbox WHERE tenant = ? AND event_id = ?")) {
            statement.setQueryTimeout(5);
            statement.setString(1, tenant);
            statement.setObject(2, id);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Inbox event is unavailable");
                }
                byte[] plain = decrypt(id, rows.getBytes(2));
                EvidenceDigests.verify(rows.getString(1), plain);
                OutboundEvent event = mapper.readValue(plain, OutboundEvent.class);
                if (!event.eventId().equals(id)) {
                    throw new IllegalStateException("Inbox event identity mismatch");
                }
                return event;
            }
        }
    }

    private void requireLegacyWriter() {
        if (sessionAuthority != null) {
            throw new IllegalStateException("Qualified Interaction writes require Session authority");
        }
    }

    private void resolved(UUID id) {
        try (Connection connection = connection();
                var statement = connection.prepareStatement(
                        "UPDATE cfa_durable_inbox SET resolved = true WHERE tenant = ? AND event_id = ?")) {
            statement.setQueryTimeout(5);
            statement.setString(1, tenant);
            statement.setObject(2, id);
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    private byte[] encrypt(UUID id, byte[] plain) {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, id, nonce, plain);
        return ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array();
    }

    private byte[] decrypt(UUID id, byte[] encrypted) {
        if (encrypted.length < 28 || encrypted.length > 262144) {
            throw new IllegalStateException("Invalid encrypted Inbox event");
        }
        return crypt(Cipher.DECRYPT_MODE, id, Arrays.copyOfRange(encrypted, 0, 12),
                Arrays.copyOfRange(encrypted, 12, encrypted.length));
    }

    private byte[] crypt(int mode, UUID id, byte[] nonce, byte[] bytes) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD((tenant + ":" + id).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(bytes);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Inbox encryption or authentication failed", failure);
        }
    }

    private Connection connection() throws SQLException {
        Connection connection = database.getConnection();
        try {
            if (!connection.getAutoCommit()) {
                throw new SQLException("Inbox requires auto-commit connections");
            }
            return connection;
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                // A rejected or unknown borrowed transaction must not reach a pool reset.
                // Return the handle only after invalidation is confirmed.
                connection.abort(Runnable::run);
                connection.close();
            } catch (SQLException | RuntimeException | Error cleanup) {
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private static boolean settled(DurableProcessException failure) {
        return failure.getErrorCode() == DurableErrorCode.INVALID_WAIT_TOKEN
                || failure.getErrorCode() == DurableErrorCode.WAIT_COMPLETION_MISMATCH;
    }

    private static boolean isApproval(OutboundEvent event) {
        return event.processCode().equals("durable-agent") && event.eventType().equals("WAIT_COMMITTED")
                && "toolApproval".equals(event.payload().get("elementId"));
    }

    private static boolean isQuestion(OutboundEvent event) {
        return event.processCode().equals("durable-agent") && event.eventType().equals("WAIT_COMMITTED")
                && "userQuestion".equals(event.payload().get("elementId"));
    }

    private static Map<String, Object> attributes(OutboundEvent event) {
        return AgentObservationCodec.map(event.payload().get("attributes"),
                "attributes");
    }

    private static InboxStorageException unavailable(SQLException failure) {
        return new InboxStorageException(failure);
    }

    private static final class InboxStorageException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private InboxStorageException(SQLException cause) {
            super("Durable Inbox storage is unavailable", cause);
        }
    }

    /**
     * Public descriptor of an unresolved approval event, carrying no completion capability.
     *
     * @param eventId retained Inbox event identity
     * @param runId Run that emitted the approval
     * @param approvalId logical approval identity retained in the event
     * @param requestRef reference to the original immutable approval request
     * @param deadline original absolute approval deadline; expiry is adjudicated by the Kernel
     */
    public record PendingApproval(UUID eventId, RunId runId, String approvalId, String requestRef, Instant deadline) {}

    /**
     * Public descriptor of an unresolved question event, carrying no completion capability.
     *
     * @param eventId retained Inbox event identity
     * @param runId Run that emitted the question
     * @param interactionId logical question identity retained in the event
     * @param requestRef reference to the original immutable question and its allowed answers
     * @param deadline original absolute question deadline; expiry is adjudicated by the Kernel
     */
    public record PendingQuestion(UUID eventId, RunId runId, String interactionId, String requestRef, Instant deadline) {}
}
