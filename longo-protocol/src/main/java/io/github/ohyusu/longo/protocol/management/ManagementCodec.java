package io.github.ohyusu.longo.protocol.management;

import io.github.ohyusu.longo.api.management.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Strict bounded management wire codec; it performs no authorization, lookup or mutation.
 */
public final class ManagementCodec {
    /**
     * Maximum byte length for one encoded or decoded management material.
     */
    public static final int MAX_BYTES = 262_144;
    /**
     * Schema identifier for a canonical release-admission intent.
     */
    public static final String INTENT_SCHEMA = "compileflow-agent.release-admission-intent/v1";
    /**
     * Schema identifier for a permanent release-execution revocation intent.
     */
    public static final String REVOCATION_INTENT_SCHEMA = "compileflow-agent.release-execution-revocation-intent/v1";
    private static final Set<String> UPDATE = Set.of("expectedRevision", "defaultReleaseRef", "admittedReleaseRefs");
    private static final Set<String> POLICY = Set.of("schema", "domainRef", "revision", "defaultReleaseRef",
            "admittedReleaseRefs", "recordedAt", "origin");
    private static final Set<String> RECEIPT = Set.of("schema", "domainRef", "commandId", "commandKey", "actor",
            "intentDigest", "acceptedAt", "policyRef", "policy");

    private ManagementCodec() {
    }

    /**
     * Encodes the exact release-admission policy snapshot without changing admission state.
     *
     * @param value immutable policy snapshot to encode
     * @return bounded canonical policy bytes and their digest
     */
    public static CanonicalMaterial policy(ReleaseAdmissionPolicy value) {
        return encode(policyFields(Objects.requireNonNull(value)));
    }

    /**
     * Reads a closed policy snapshot and requires byte-identical canonical encoding.
     *
     * @param bytes complete original policy material, copied before reading
     * @param expectedDigest expected canonical digest, or {@code null} to omit that comparison
     * @return locally valid policy snapshot, without current admission or authority proof
     */
    public static ReleaseAdmissionPolicy readPolicy(byte[] bytes, String expectedDigest) {
        byte[] exact = snapshot(bytes);
        ReleaseAdmissionPolicy value = policyValue(StrictJsonReader.read(exact, MAX_BYTES).root());
        requireCanonical(exact, policy(value), expectedDigest);
        return value;
    }

    /**
     * Reads a canonical policy snapshot without comparing an external digest.
     *
     * @param bytes complete original policy material
     * @return locally valid policy snapshot with canonical original bytes
     */
    public static ReleaseAdmissionPolicy readPolicy(byte[] bytes) {
        return readPolicy(bytes, null);
    }

    /**
     * Reads a bounded release-admission update request without applying it.
     *
     * @param bytes complete original request JSON
     * @return structurally valid request retaining the expected policy revision
     */
    public static ReleaseAdmissionPolicyUpdate readUpdate(byte[] bytes) {
        return readUpdate(StrictJsonReader.read(snapshot(bytes), MAX_BYTES));
    }

    /**
     * Reads a closed update request from an already parsed document within the management bound.
     * This first-party Host collaboration overload retains the original parsed
     * document. Application callers use {@link #readUpdate(byte[])}.
     *
     * @param document strict JSON document whose original byte length is within {@link #MAX_BYTES}
     * @return request retaining its expected revision and exact desired release set
     * @hidden
     */
    public static ReleaseAdmissionPolicyUpdate readUpdate(RawJsonDocument document) {
        if (Objects.requireNonNull(document).byteLength() > MAX_BYTES) {
            throw invalid();
        }
        return updateValue(document.root());
    }

    /**
     * Encodes a release-admission update request in canonical form.
     *
     * @param value validated request containing the expected revision and desired releases
     * @return bounded canonical request bytes and their digest
     */
    public static CanonicalMaterial update(ReleaseAdmissionPolicyUpdate value) {
        return encode(updateFields(Objects.requireNonNull(value)));
    }

    /**
     * Encodes the original actor, domain and release-admission update as a canonical intent.
     * The caller's command key is deliberately scoped outside this material.
     *
     * @param domainRef exact management domain targeted by the command
     * @param actor actor declaration bound into the original intent
     * @param update requested policy replacement, including the expected revision
     * @return bounded canonical intent bytes and their digest
     */
    public static CanonicalMaterial intent(String domainRef, IntentActor actor, ReleaseAdmissionPolicyUpdate update) {
        domain(domainRef);
        return encode(Map.of("schema", INTENT_SCHEMA, "domainRef", domainRef, "actor",
                actorFields(Objects.requireNonNull(actor)), "request", updateFields(Objects.requireNonNull(update))));
    }

    /**
     * Immutable declarations reconstructed from a management command's original intent.
     *
     * @param domainRef exact management domain targeted by the command
     * @param actor actor declaration whose authority is not verified by this value
     * @param update requested policy replacement and expected prior revision
     */
    public record Intent(String domainRef, IntentActor actor, ReleaseAdmissionPolicyUpdate update) {
        /**
         * Checks the bounded domain reference and retains the non-null actor and update.
         *
         * @param domainRef exact management domain targeted by the command
         * @param actor actor declaration to retain
         * @param update requested policy replacement to retain
         */
        public Intent {
            domain(domainRef);
            Objects.requireNonNull(actor);
            Objects.requireNonNull(update);
        }

        @Override
        public String toString() {
            return "ManagementIntent[redacted]";
        }
    }

    /**
     * Reads a closed intent and verifies its canonical bytes and optional expected digest.
     *
     * @param bytes complete original intent material, copied before reading
     * @param expectedDigest expected canonical digest, or {@code null} to omit that comparison
     * @return original intent declarations without authentication or admission proof
     */
    public static Intent readIntent(byte[] bytes, String expectedDigest) {
        byte[] exact = snapshot(bytes);
        var fields = fields(StrictJsonReader.read(exact, MAX_BYTES).root(),
                Set.of("schema", "domainRef", "actor", "request"), Set.of());
        schema(fields, INTENT_SCHEMA);
        Intent result = new Intent(text(fields.get("domainRef")), actorValue(fields.get("actor")),
                updateValue(fields.get("request")));
        requireCanonical(exact, intent(result.domainRef(), result.actor(), result.update()), expectedDigest);
        return result;
    }

    /**
     * Encodes an original receipt after verifying its policy reference and reconstructed intent digest.
     * The retained policy describes this admission; it is not refreshed from current policy state.
     *
     * @param value original receipt with its accepted policy snapshot and intent identity
     * @return bounded canonical receipt bytes and their digest
     */
    public static CanonicalMaterial receipt(ManagementCommandReceipt value) {
        Objects.requireNonNull(value);
        if (!policy(value.policy()).digest().equals(value.policyRef())) {
            throw invalid();
        }
        ReleaseAdmissionPolicy original = value.policy();
        var update = new ReleaseAdmissionPolicyUpdate(original.revision() - 1, original.defaultReleaseRef(),
                original.admittedReleaseRefs());
        if (!intent(value.domainRef(), value.actor(), update).digest().equals(value.intentDigest())) {
            throw invalid();
        }
        return encode(Map.of("schema", ManagementCommandReceipt.SCHEMA, "domainRef", value.domainRef(), "commandId",
                value.commandId(), "commandKey", value.commandKey(), "actor", actorFields(value.actor()), "intentDigest",
                value.intentDigest(), "acceptedAt", WireScalars.microInstant(value.acceptedAt()), "policyRef",
                value.policyRef(), "policy", policyFields(value.policy())));
    }

    /**
     * Reads a canonical original receipt and verifies its nested policy and intent identities.
     *
     * @param bytes complete original receipt material, copied before reading
     * @param expectedDigest expected receipt digest, or {@code null} to omit that comparison
     * @return locally consistent original receipt requiring separate authority authentication
     */
    public static ManagementCommandReceipt readReceipt(byte[] bytes, String expectedDigest) {
        byte[] exact = snapshot(bytes);
        var root = StrictJsonReader.read(exact, MAX_BYTES).root();
        if (!ManagementCommandReceipt.SCHEMA.equals(wireSchema(root))) throw new UnsupportedReceiptSchemaException();
        var f = fields(root, RECEIPT, Set.of());
        schema(f, ManagementCommandReceipt.SCHEMA);
        var result = new ManagementCommandReceipt(text(f.get("domainRef")), text(f.get("commandId")),
                text(f.get("commandKey")), actorValue(f.get("actor")), text(f.get("intentDigest")),
                WireScalars.parseMicroInstant(text(f.get("acceptedAt"))), text(f.get("policyRef")),
                policyValue(f.get("policy")));
        requireCanonical(exact, receipt(result), expectedDigest);
        return result;
    }

    /**
     * Reads a canonical original receipt without comparing an external receipt digest.
     *
     * @param bytes complete original receipt material
     * @return receipt with verified local policy and intent links, without authority authentication
     */
    public static ManagementCommandReceipt readReceipt(byte[] bytes) {
        return readReceipt(bytes, null);
    }

    /**
     * Encodes a management error declaration without proving its admission knowledge.
     *
     * @param value error code, admission declaration and optional original command key
     * @return bounded canonical error-envelope bytes and their digest
     */
    public static CanonicalMaterial error(ManagementError value) {
        Objects.requireNonNull(value);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("code", value.code().name());
        fields.put("admissionKnowledge", value.admissionKnowledge().name());
        value
            .commandKey()
            .ifPresent(key -> fields.put("commandKey", key));
        return encode(Map.of("schema", value.schema(), "error", fields));
    }

    /**
     * Reads a closed canonical management error envelope as an unauthenticated declaration.
     *
     * @param bytes complete original error envelope, copied before reading
     * @return locally valid error statements, without rejection or recovery authority
     */
    public static ManagementError readError(byte[] bytes) {
        byte[] exact = snapshot(bytes);
        var outer = fields(StrictJsonReader.read(exact, MAX_BYTES).root(), Set.of("schema", "error"), Set.of());
        schema(outer, ManagementError.SCHEMA);
        var f = fields(outer.get("error"), Set.of("code", "admissionKnowledge"), Set.of("commandKey"));
        var result = new ManagementError(ManagementError.Code.valueOf(text(f.get("code"))),
                ManagementError.AdmissionKnowledge.valueOf(text(f.get("admissionKnowledge"))),
                f.containsKey("commandKey") ? Optional.of(text(f.get("commandKey"))) : Optional.empty());
        requireCanonical(exact, error(result), null);
        return result;
    }

    /**
     * Writes a bounded dependency observation without granting execution or retirement permission.
     *
     * @param value immutable observation of release dependencies and its stated coverage
     * @return bounded canonical observation bytes and their digest
     */
    public static CanonicalMaterial dependencies(ReleaseDependencies value) {
        Objects.requireNonNull(value);
        return encode(Map.of("schema", value.schema(), "domainRef", value.domainRef(), "releaseRef", value.releaseRef(),
                "source", dependencySourceFields(value.source()), "local", dependencyLocalFields(value.local()),
                "coverage", value.coverage().name()));
    }

    /**
     * Reads a canonical dependency observation without comparing an external digest.
     *
     * @param bytes complete original dependency material
     * @return dependency observation and its stated coverage, without retirement permission
     */
    public static ReleaseDependencies readDependencies(byte[] bytes) {
        return readDependencies(bytes, null);
    }

    /**
     * Reads a closed dependency observation and verifies its canonical bytes and optional digest.
     *
     * @param bytes complete original dependency material, copied before reading
     * @param expectedDigest expected canonical digest, or {@code null} to omit that comparison
     * @return dependency observation whose statements require separate source and freshness assessment
     */
    public static ReleaseDependencies readDependencies(byte[] bytes, String expectedDigest) {
        byte[] exact = snapshot(bytes);
        var f = fields(StrictJsonReader.read(exact, MAX_BYTES).root(),
                Set.of("schema", "domainRef", "releaseRef", "source", "local", "coverage"), Set.of());
        schema(f, ReleaseDependencies.SCHEMA);
        var result = new ReleaseDependencies(text(f.get("domainRef")), text(f.get("releaseRef")),
                dependencySource(f.get("source")), dependencyLocal(f.get("local")),
                ReleaseDependencies.Coverage.valueOf(text(f.get("coverage"))));
        requireCanonical(exact, dependencies(result), expectedDigest);
        return result;
    }


    /** A reader cannot interpret this receipt version; this says nothing about command admission. */
    public static final class UnsupportedReceiptSchemaException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        private UnsupportedReceiptSchemaException() { super("UNSUPPORTED_MANAGEMENT_RECEIPT_SCHEMA"); }
    }

    /**
     * Encodes a separately versioned permanent execution revocation request.
     *
     * @param value request naming the release and expected execution revision
     * @return bounded canonical request material
     */
    public static CanonicalMaterial revocationRequest(ReleaseExecutionRevocationRequest value) {
        Objects.requireNonNull(value);
        return encode(Map.of("schema", ReleaseExecutionRevocationRequest.SCHEMA,
                "expectedExecutionRevision", Long.toString(value.expectedExecutionRevision()), "releaseRef", value.releaseRef()));
    }
    /**
     * Reads a bounded revocation request without admitting a management command.
     *
     * @param bytes UTF-8 request bytes
     * @return the decoded versioned revocation request
     */
    public static ReleaseExecutionRevocationRequest readRevocationRequest(byte[] bytes) {
        return readRevocationRequest(StrictJsonReader.read(snapshot(bytes), MAX_BYTES));
    }
    /**
     * Reads a parsed revocation request, rechecking its byte limit and closed schema.
     * This first-party Host collaboration overload retains the original parsed
     * document. Application callers use {@link #readRevocationRequest(byte[])}.
     *
     * @param document JSON document retaining its original byte length
     * @return the decoded request
     * @hidden
     */
    public static ReleaseExecutionRevocationRequest readRevocationRequest(RawJsonDocument document) {
        if (Objects.requireNonNull(document).byteLength() > MAX_BYTES) throw invalid();
        return revocationRequestValue(document.root());
    }
    private static ReleaseExecutionRevocationRequest revocationRequestValue(RawJsonValue value) {
        var f = fields(value, Set.of("schema", "expectedExecutionRevision", "releaseRef"), Set.of());
        schema(f, ReleaseExecutionRevocationRequest.SCHEMA);
        return new ReleaseExecutionRevocationRequest(count(f, "expectedExecutionRevision"), text(f.get("releaseRef")));
    }
    /**
     * Encodes an original revocation intent bound to its management domain and actor.
     *
     * @param domainRef management domain that owns the command
     * @param actor actor declaration included in the canonical intent
     * @param request exact release and expected execution revision
     * @return canonical intent material used for identity comparison
     */
    public static CanonicalMaterial revocationIntent(String domainRef, IntentActor actor,
            ReleaseExecutionRevocationRequest request) {
        domain(domainRef); Objects.requireNonNull(request);
        return encode(Map.of("schema", REVOCATION_INTENT_SCHEMA, "domainRef", domainRef, "actor", actorFields(Objects.requireNonNull(actor)),
                "request", Map.of("schema", ReleaseExecutionRevocationRequest.SCHEMA,
                        "expectedExecutionRevision", Long.toString(request.expectedExecutionRevision()), "releaseRef", request.releaseRef())));
    }
    /**
     * Structurally validated original revocation intent; constructing it performs no authorization.
     *
     * @param domainRef owning management domain
     * @param actor original actor declaration
     * @param request original revocation request
     */
    public record RevocationIntent(String domainRef, IntentActor actor, ReleaseExecutionRevocationRequest request) {
        /**
         * Validates the domain and retains non-null actor and request values.
         *
         * @param domainRef owning management domain
         * @param actor actor declaration to retain
         * @param request original revocation request
         */
        public RevocationIntent { domain(domainRef); Objects.requireNonNull(actor); Objects.requireNonNull(request); }
        @Override public String toString() { return "ManagementRevocationIntent[redacted]"; }
    }
    /**
     * Reads exact canonical revocation-intent bytes and optionally checks their expected digest.
     *
     * @param bytes bounded canonical intent bytes
     * @param expectedDigest expected material digest, or null when no external digest is supplied
     * @return the decoded original intent without checking current execution eligibility
     */
    public static RevocationIntent readRevocationIntent(byte[] bytes, String expectedDigest) {
        byte[] exact = snapshot(bytes);
        var f = fields(StrictJsonReader.read(exact, MAX_BYTES).root(), Set.of("schema", "domainRef", "actor", "request"), Set.of());
        schema(f, REVOCATION_INTENT_SCHEMA);
        var value = new RevocationIntent(text(f.get("domainRef")), actorValue(f.get("actor")), revocationRequestValue(f.get("request")));
        requireCanonical(exact, revocationIntent(value.domainRef(), value.actor(), value.request()), expectedDigest);
        return value;
    }
    /**
     * Encodes complete immutable result material, independent of current policy or qualification.
     *
     * @param value accepted release-execution revocation result
     * @return canonical result material
     */
    public static CanonicalMaterial revocationResult(ReleaseExecutionRevocationReceipt.Result value) {
        return encode(revocationResultFields(Objects.requireNonNull(value)));
    }
    private static Map<String, Object> revocationResultFields(ReleaseExecutionRevocationReceipt.Result value) {
        return Map.of("kind", ReleaseExecutionRevocationReceipt.Result.KIND, "releaseRef", value.releaseRef(),
                "executionRevision", Long.toString(value.executionRevision()), "subjectRef", value.subjectRef());
    }
    private static ReleaseExecutionRevocationReceipt.Result revocationResultValue(RawJsonValue value) {
        var f = fields(value, Set.of("kind", "releaseRef", "executionRevision", "subjectRef"), Set.of());
        if (!ReleaseExecutionRevocationReceipt.Result.KIND.equals(text(f.get("kind")))) throw invalid();
        return new ReleaseExecutionRevocationReceipt.Result(text(f.get("releaseRef")),
                WireScalars.parsePositiveCount(text(f.get("executionRevision")), "executionRevision"), text(f.get("subjectRef")));
    }
    /**
     * Encodes either supported management receipt while preserving its exact result kind.
     * Revocation receipt references are checked against the canonical intent and result.
     *
     * @param value publication-policy or execution-revocation receipt
     * @return canonical receipt material
     */
    public static CanonicalMaterial receipt(ManagementReceipt value) {
        Objects.requireNonNull(value);
        if (value instanceof ManagementCommandReceipt policy) return receipt(policy);
        var revoke = (ReleaseExecutionRevocationReceipt) value;
        var request = new ReleaseExecutionRevocationRequest(revoke.result().executionRevision() - 1, revoke.result().releaseRef());
        if (!revocationResult(revoke.result()).digest().equals(revoke.resultRef())
                || !revocationIntent(revoke.domainRef(), revoke.actor(), request).digest().equals(revoke.intentDigest())) throw invalid();
        return encode(Map.of("schema", revoke.schema(), "domainRef", revoke.domainRef(), "commandId", revoke.commandId(),
                "commandKey", revoke.commandKey(), "actor", actorFields(revoke.actor()), "intentDigest", revoke.intentDigest(),
                "acceptedAt", WireScalars.microInstant(revoke.acceptedAt()), "resultRef", revoke.resultRef(), "result", revocationResultFields(revoke.result())));
    }
    /**
     * Reads a supported canonical management receipt without an externally supplied digest.
     *
     * @param bytes bounded canonical receipt bytes
     * @return the schema-specific receipt; admission is not inferred for unsupported schemas
     */
    public static ManagementReceipt readCommandReceipt(byte[] bytes) { return readCommandReceipt(bytes, null); }
    /**
     * Reads a canonical management receipt and optionally checks its material digest.
     * An unsupported receipt schema is rejected without making a claim about original command admission.
     *
     * @param bytes bounded canonical receipt bytes
     * @param expectedDigest expected receipt digest, or null when no external digest is supplied
     * @return the original publication-policy or execution-revocation receipt
     */
    public static ManagementReceipt readCommandReceipt(byte[] bytes, String expectedDigest) {
        byte[] exact = snapshot(bytes); var root = StrictJsonReader.read(exact, MAX_BYTES).root(); String schema = wireSchema(root);
        if (ManagementCommandReceipt.SCHEMA.equals(schema)) return readReceipt(exact, expectedDigest);
        if (!ReleaseExecutionRevocationReceipt.SCHEMA.equals(schema)) throw new UnsupportedReceiptSchemaException();
        var f = fields(root, Set.of("schema", "domainRef", "commandId", "commandKey", "actor", "intentDigest", "acceptedAt", "resultRef", "result"), Set.of());
        var value = new ReleaseExecutionRevocationReceipt(text(f.get("domainRef")), text(f.get("commandId")), text(f.get("commandKey")),
                actorValue(f.get("actor")), text(f.get("intentDigest")), WireScalars.parseMicroInstant(text(f.get("acceptedAt"))),
                text(f.get("resultRef")), revocationResultValue(f.get("result")));
        requireCanonical(exact, receipt(value), expectedDigest); return value;
    }
    /**
     * Encodes an execution-eligibility observation at its original observation time.
     * Encoding does not consult current policy or grant execution qualification.
     *
     * @param value observed release eligibility with execution revision and optional revocation reference
     * @return canonical eligibility material
     */
    public static CanonicalMaterial eligibility(ReleaseExecutionEligibility value) {
        Objects.requireNonNull(value); var f = new LinkedHashMap<String, Object>();
        f.put("schema", ReleaseExecutionEligibility.SCHEMA); f.put("domainRef", value.domainRef()); f.put("releaseRef", value.releaseRef());
        f.put("executionRevision", Long.toString(value.executionRevision())); f.put("state", value.state().name());
        f.put("observedAt", WireScalars.microInstant(value.observedAt())); value.revocationReceiptRef().ifPresent(v -> f.put("revocationReceiptRef", v));
        return encode(f);
    }
    /**
     * Reads a canonical execution-eligibility observation without an externally supplied digest.
     *
     * @param bytes bounded canonical eligibility bytes
     * @return the historical eligibility observation
     */
    public static ReleaseExecutionEligibility readEligibility(byte[] bytes) { return readEligibility(bytes, null); }
    /**
     * Reads a canonical execution-eligibility observation and optionally checks its material digest.
     *
     * @param bytes bounded canonical eligibility bytes
     * @param expectedDigest expected observation digest, or null when no external digest is supplied
     * @return the declared eligibility at its retained observation time
     */
    public static ReleaseExecutionEligibility readEligibility(byte[] bytes, String expectedDigest) {
        byte[] exact = snapshot(bytes); var f = fields(StrictJsonReader.read(exact, MAX_BYTES).root(),
                Set.of("schema", "domainRef", "releaseRef", "executionRevision", "state", "observedAt"), Set.of("revocationReceiptRef"));
        schema(f, ReleaseExecutionEligibility.SCHEMA);
        var value = new ReleaseExecutionEligibility(text(f.get("domainRef")), text(f.get("releaseRef")), count(f, "executionRevision"),
                ReleaseExecutionEligibility.State.valueOf(text(f.get("state"))), WireScalars.parseMicroInstant(text(f.get("observedAt"))),
                f.containsKey("revocationReceiptRef") ? Optional.of(text(f.get("revocationReceiptRef"))) : Optional.empty());
        requireCanonical(exact, eligibility(value), expectedDigest); return value;
    }
    private static String wireSchema(RawJsonValue root) {
        if (!(root instanceof RawJsonValue.ObjectValue object)) throw invalid();
        return text(object.members().get("schema"));
    }

    private static Map<String, Object> dependencySourceFields(ReleaseDependencies.Source value) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("observedAt", WireScalars.microInstant(value.observedAt()));
        value
            .policy()
            .ifPresent(policy -> result.put("policy",
                    Map.of("policyRef", policy.policyRef(), "revision", Long.toString(policy.revision()),
                            "admittedForNewSessions", policy.admittedForNewSessions(), "defaultForNewSessions",
                            policy.defaultForNewSessions())));
        result.put("activeWaits", Long.toString(value.activeWaits()));
        result.put("sessions",
                Map.of("total", Long.toString(value.sessions().total()), "open", Long.toString(value.sessions().open()),
                        "newWorkClosed", Long.toString(value.sessions().newWorkClosed()), "sealed",
                        Long.toString(value.sessions().sealed()), "receiptCoverageFull",
                        Long.toString(value.sessions().receiptCoverageFull())));
        result.put("turns",
                Map.of("queued", Long.toString(value.turns().queued()), "bound", Long.toString(value.turns().bound()),
                        "terminal", Long.toString(value.turns().terminal())));
        result.put("runs",
                Map.of("nonTerminal", Long.toString(value.runs().nonTerminal()), "terminal",
                        Long.toString(value.runs().terminal()), "untagged",
                        Long.toString(value.runs().untagged())));
        result.put("effects",
                Map.of("pending", Long.toString(value.effects().pending()), "running",
                        Long.toString(value.effects().running()), "unknownOutcome",
                        Long.toString(value.effects().unknownOutcome()), "reconciling",
                        Long.toString(value.effects().reconciling()), "reviewRequired",
                        Long.toString(value.effects().reviewRequired())));
        result.put("interactions",
                Map.of("open", Long.toString(value.interactions().open()), "responding",
                        Long.toString(value.interactions().responding()), "closedKnowledgeUnknown",
                        Long.toString(value.interactions().closedKnowledgeUnknown())));
        result.put("commands",
                Map.of("pending", Long.toString(value.commands().pending()), "unknown",
                        Long.toString(value.commands().unknown()), "unclosedClaims",
                        Long.toString(value.commands().unclosedClaims())));
        result.put("projection",
                Map.of("laggingRuns", Long.toString(value.projection().laggingRuns()), "unsettledTerminalRuns",
                        Long.toString(value.projection().unsettledTerminalRuns()), "unreleasedAdmissions",
                        Long.toString(value.projection().unreleasedAdmissions()), "pendingOutbox",
                        Long.toString(value.projection().pendingOutbox()), "deliveringOutbox",
                        Long.toString(value.projection().deliveringOutbox())));
        result.put("retention",
                Map.of("materialRoots", Long.toString(value.retention().materialRoots()), "distinctContentObjects",
                        Long.toString(value.retention().distinctContentObjects())));
        return result;
    }

    private static ReleaseDependencies.Source dependencySource(RawJsonValue value) {
        var f = fields(value,
                Set.of("observedAt", "sessions", "turns", "runs", "activeWaits", "effects", "interactions", "commands",
                        "projection", "retention"), Set.of("policy"));
        return new ReleaseDependencies.Source(WireScalars.parseMicroInstant(text(f.get("observedAt"))),
                f.containsKey("policy") ? Optional.of(dependencyPolicy(f.get("policy"))) : Optional.empty(),
                dependencySessions(f.get("sessions")), dependencyTurns(f.get("turns")), dependencyRuns(f.get("runs")),
                count(f, "activeWaits"), dependencyEffects(f.get("effects")),
                dependencyInteractions(f.get("interactions")), dependencyCommands(f.get("commands")),
                dependencyProjection(f.get("projection")), dependencyRetention(f.get("retention")));
    }

    private static ReleaseDependencies.Policy dependencyPolicy(RawJsonValue value) {
        var f =
                fields(value, Set.of("policyRef", "revision", "admittedForNewSessions", "defaultForNewSessions"),
                        Set.of());
        return new ReleaseDependencies.Policy(text(f.get("policyRef")),
                WireScalars.parsePositiveCount(text(f.get("revision")), "policy revision"),
                bool(f.get("admittedForNewSessions")), bool(f.get("defaultForNewSessions")));
    }

    private static Map<String, Object> dependencyLocalFields(ReleaseDependencies.Local value) {
        return Map.of("observedAt", WireScalars.microInstant(value.observedAt()), "serviceState",
                value.serviceState().name(), "routingMode", value.routingMode().name(), "registeredRequirementCount",
                Long.toString(value.registeredRequirementCount()), "qualification", value.qualification().name());
    }

    private static ReleaseDependencies.Local dependencyLocal(RawJsonValue value) {
        var f = fields(value,
                Set.of("observedAt", "serviceState", "routingMode", "registeredRequirementCount", "qualification"),
                Set.of());
        return new ReleaseDependencies.Local(WireScalars.parseMicroInstant(text(f.get("observedAt"))),
                ReleaseDependencies.ServiceState.valueOf(text(f.get("serviceState"))),
                ReleaseDependencies.RoutingMode.valueOf(text(f.get("routingMode"))),
                count(f, "registeredRequirementCount"),
                ReleaseDependencies.Qualification.valueOf(text(f.get("qualification"))));
    }

    private static ReleaseDependencies.Sessions dependencySessions(RawJsonValue value) {
        var f = fields(value, Set.of("total", "open", "newWorkClosed", "sealed", "receiptCoverageFull"), Set.of());
        return new ReleaseDependencies.Sessions(count(f, "total"), count(f, "open"), count(f, "newWorkClosed"),
                count(f, "sealed"), count(f, "receiptCoverageFull"));
    }

    private static ReleaseDependencies.Turns dependencyTurns(RawJsonValue value) {
        var f = fields(value, Set.of("queued", "bound", "terminal"), Set.of());
        return new ReleaseDependencies.Turns(count(f, "queued"), count(f, "bound"), count(f, "terminal"));
    }

    private static ReleaseDependencies.Runs dependencyRuns(RawJsonValue value) {
        var f = fields(value, Set.of("nonTerminal", "terminal", "untagged"), Set.of());
        return new ReleaseDependencies.Runs(count(f, "nonTerminal"), count(f, "terminal"), count(f, "untagged"));
    }

    private static ReleaseDependencies.Effects dependencyEffects(RawJsonValue value) {
        var f = fields(value, Set.of("pending", "running", "unknownOutcome", "reconciling", "reviewRequired"), Set.of());
        return new ReleaseDependencies.Effects(count(f, "pending"), count(f, "running"), count(f, "unknownOutcome"),
                count(f, "reconciling"), count(f, "reviewRequired"));
    }

    private static ReleaseDependencies.Interactions dependencyInteractions(RawJsonValue value) {
        var f = fields(value, Set.of("open", "responding", "closedKnowledgeUnknown"), Set.of());
        return new ReleaseDependencies.Interactions(count(f, "open"), count(f, "responding"),
                count(f, "closedKnowledgeUnknown"));
    }

    private static ReleaseDependencies.Commands dependencyCommands(RawJsonValue value) {
        var f = fields(value, Set.of("pending", "unknown", "unclosedClaims"), Set.of());
        return new ReleaseDependencies.Commands(count(f, "pending"), count(f, "unknown"), count(f, "unclosedClaims"));
    }

    private static ReleaseDependencies.Projection dependencyProjection(RawJsonValue value) {
        var f = fields(value,
                Set.of("laggingRuns", "unsettledTerminalRuns", "unreleasedAdmissions", "pendingOutbox",
                        "deliveringOutbox"), Set.of());
        return new ReleaseDependencies.Projection(count(f, "laggingRuns"), count(f, "unsettledTerminalRuns"),
                count(f, "unreleasedAdmissions"), count(f, "pendingOutbox"), count(f, "deliveringOutbox"));
    }

    private static ReleaseDependencies.Retention dependencyRetention(RawJsonValue value) {
        var f = fields(value, Set.of("materialRoots", "distinctContentObjects"), Set.of());
        return new ReleaseDependencies.Retention(count(f, "materialRoots"), count(f, "distinctContentObjects"));
    }

    private static long count(Map<String, RawJsonValue> fields, String name) {
        return WireScalars.parseWideUInt(text(fields.get(name)), name);
    }

    private static boolean bool(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.BooleanValue booleanValue)) {
            throw invalid();
        }
        return booleanValue.value();
    }

    private static Map<String, Object> policyFields(ReleaseAdmissionPolicy value) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schema", value.schema());
        result.put("domainRef", value.domainRef());
        result.put("revision", Long.toString(value.revision()));
        result.put("defaultReleaseRef", value.defaultReleaseRef());
        result.put("admittedReleaseRefs", value.admittedReleaseRefs());
        result.put("recordedAt", WireScalars.microInstant(value.recordedAt()));
        result.put("origin", value.origin().name());
        value
            .actor()
            .ifPresent(actor -> result.put("actor", actorFields(actor)));
        return result;
    }

    private static ReleaseAdmissionPolicy policyValue(RawJsonValue input) {
        var f = fields(input, POLICY, Set.of("actor"));
        schema(f, ReleaseAdmissionPolicy.SCHEMA);
        return new ReleaseAdmissionPolicy(text(f.get("domainRef")),
                WireScalars.parsePositiveCount(text(f.get("revision")), "revision"), text(f.get("defaultReleaseRef")),
                strings(f.get("admittedReleaseRefs")), WireScalars.parseMicroInstant(text(f.get("recordedAt"))),
                ReleaseAdmissionPolicy.Origin.valueOf(text(f.get("origin"))),
                f.containsKey("actor") ? Optional.of(actorValue(f.get("actor"))) : Optional.empty());
    }

    private static Map<String, Object> updateFields(ReleaseAdmissionPolicyUpdate value) {
        return Map.of("expectedRevision", Long.toString(value.expectedRevision()), "defaultReleaseRef",
                value.defaultReleaseRef(), "admittedReleaseRefs", value.admittedReleaseRefs());
    }

    private static ReleaseAdmissionPolicyUpdate updateValue(RawJsonValue input) {
        var f = fields(input, UPDATE, Set.of());
        return new ReleaseAdmissionPolicyUpdate(WireScalars.parsePositiveCount(text(f.get("expectedRevision")),
                        "expectedRevision"), text(f.get("defaultReleaseRef")), strings(f.get("admittedReleaseRefs")));
    }

    private static Map<String, Object> actorFields(IntentActor actor) {
        return Map.of("issuerId", actor.issuerId(), "subjectId", actor.subjectId(), "kind", actor.kind().name());
    }

    private static IntentActor actorValue(RawJsonValue input) {
        var f = fields(input, Set.of("issuerId", "subjectId", "kind"), Set.of());
        return new IntentActor(text(f.get("issuerId")), text(f.get("subjectId")), ActorKind.valueOf(text(f.get("kind"))));
    }

    private static Map<String, RawJsonValue> fields(RawJsonValue value, Set<String> required, Set<String> optional) {
        if (!(value instanceof RawJsonValue.ObjectValue object)) {
            throw invalid();
        }
        Map<String, RawJsonValue> fields = object.members();
        if (!fields.keySet().containsAll(required)
                || fields.keySet().stream().anyMatch(key -> !required.contains(key) && !optional.contains(key))) {
            throw invalid();
        }
        return fields;
    }

    private static List<String> strings(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.ArrayValue array) || array.elements().size() > 1024) {
            throw invalid();
        }
        return array.elements().stream().map(ManagementCodec::text).toList();
    }

    private static String text(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.StringValue string)) {
            throw invalid();
        }
        return string.value();
    }

    private static void schema(Map<String, RawJsonValue> fields, String schema) {
        if (!schema.equals(text(fields.get("schema")))) {
            throw invalid();
        }
    }

    private static void domain(String value) {
        WireScalars.opaqueRef(value, "domainRef");
        if (value.length() > 160) {
            throw invalid();
        }
    }

    private static CanonicalMaterial encode(Map<String, ?> fields) {
        return InternalMaterialCodec.encode(fields, MAX_BYTES);
    }

    private static byte[] snapshot(byte[] bytes) {
        Objects.requireNonNull(bytes);
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw invalid();
        }
        return bytes.clone();
    }

    private static void requireCanonical(byte[] exact, CanonicalMaterial canonical, String expected) {
        if (!Arrays.equals(exact, canonical.bytes())
                || expected != null && !canonical.digest().equals(WireScalars.digest(expected, "expectedDigest"))) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid management wire value");
    }
}
