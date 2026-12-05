package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.management.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import java.net.URI;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Bounded management edge with explicit management credentials. It sends each command once and
 * never converts transport uncertainty into rejection. Closing or cancelling a returned future
 * does not cancel an admitted business command; recover by the original key.
 */
public final class ManagementClient implements AutoCloseable {
    private static final String BASE = "/v1/management";
    private final Options options;
    private final SessionHttpTransport transport;
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Trusted authority, expected identity and bounded receive options; credentials are fetched per request. */
    public record Options(URI authority, Supplier<String> managementCredentials, String domainRef, IntentActor actor,
            Duration timeout, int maxResponseBytes) {
        public Options {
            authority = SessionHttpTransport.checkedAuthority(authority);
            Objects.requireNonNull(managementCredentials, "managementCredentials");
            domain(domainRef); Objects.requireNonNull(actor, "actor"); Objects.requireNonNull(timeout, "timeout");
            if (timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofMinutes(5)) > 0
                    || maxResponseBytes < 1 || maxResponseBytes > ManagementCodec.MAX_BYTES) {
                throw new IllegalArgumentException("Invalid management client bounds");
            }
        }
        @Override public String toString() { return "ManagementClient.Options[redacted]"; }
    }
    public enum Kind { POLICY_REPLACEMENT, RELEASE_EXECUTION_REVOCATION }
    /** Original lookup identity. Optional intent and kind are either both present or both absent. */
    public record LookupRef(String domainRef, IntentActor actor, String key,
            Optional<String> intentDigest, Optional<Kind> kind) {
        public LookupRef {
            domain(domainRef); Objects.requireNonNull(actor, "actor"); ManagementValues.commandKey(key);
            intentDigest = Objects.requireNonNull(intentDigest, "intentDigest").map(v -> WireScalars.digest(v, "intentDigest"));
            kind = Objects.requireNonNull(kind, "kind");
            if (intentDigest.isPresent() != kind.isPresent()) throw new IllegalArgumentException("Incomplete expected intent");
        }
        @Override public String toString() { return "ManagementClient.LookupRef[redacted]"; }
    }
    public enum UnconfirmedReason { TRANSPORT, INVALID_REPLY, AUTHORITY_UNDETERMINED }
    public sealed interface Reply<R extends ManagementReceipt> permits Accepted, Rejected, Unconfirmed {
        LookupRef lookupRef();
    }
    public record Accepted<R extends ManagementReceipt>(LookupRef lookupRef, R receipt) implements Reply<R> {
        public Accepted { Objects.requireNonNull(lookupRef); Objects.requireNonNull(receipt); }
        @Override public String toString() { return "ManagementClient.Accepted[redacted]"; }
    }
    public record Rejected<R extends ManagementReceipt>(LookupRef lookupRef, ManagementError error) implements Reply<R> {
        public Rejected { Objects.requireNonNull(lookupRef); Objects.requireNonNull(error); }
        @Override public String toString() { return "ManagementClient.Rejected[redacted]"; }
    }
    public record Unconfirmed<R extends ManagementReceipt>(LookupRef lookupRef, UnconfirmedReason reason,
            Optional<ManagementError> error) implements Reply<R> {
        public Unconfirmed { Objects.requireNonNull(lookupRef); Objects.requireNonNull(reason); Objects.requireNonNull(error); }
        @Override public String toString() { return "ManagementClient.Unconfirmed[redacted]"; }
    }
    public sealed interface Lookup permits Found, NotObserved { LookupRef lookupRef(); }
    public record Found(LookupRef lookupRef, ManagementReceipt receipt) implements Lookup {
        public Found { Objects.requireNonNull(lookupRef); Objects.requireNonNull(receipt); }
        @Override public String toString() { return "ManagementClient.Found[redacted]"; }
    }
    /** An observation of absence at the authority; it is not proof of permanent non-admission. */
    public record NotObserved(LookupRef lookupRef, ManagementError error) implements Lookup {
        public NotObserved { Objects.requireNonNull(lookupRef); Objects.requireNonNull(error); }
        @Override public String toString() { return "ManagementClient.NotObserved[redacted]"; }
    }
    public static final class ReadFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        public enum Reason { TRANSPORT, INVALID_REPLY, AUTHORITY_ERROR }
        private final Reason reason;
        private final Optional<ManagementError> error;
        private ReadFailure(Reason reason, Optional<ManagementError> error) {
            super("Management read failed: " + reason); this.reason = reason; this.error = error;
        }
        public Reason reason() { return reason; }
        public Optional<ManagementError> error() { return error; }
    }

    private ManagementClient(Options options) {
        this.options = Objects.requireNonNull(options, "options");
        transport = new SessionHttpTransport(options.authority(), options.managementCredentials(), options.timeout());
    }
    public static ManagementClient open(Options options) { return new ManagementClient(options); }
    public CompletionStage<ReleaseAdmissionPolicy> policy() {
        return read(BASE + "/release-admission-policy", response -> {
            var value = ManagementCodec.readPolicy(successBody(response));
            require(options.domainRef().equals(value.domainRef())); return value;
        });
    }
    /** NOT_REVOKED is only an execution-facet observation, not an eligibility grant. */
    public CompletionStage<ReleaseExecutionEligibility> executionEligibility(String releaseRef) {
        WireScalars.digest(releaseRef, "releaseRef");
        // A validated digest contains only safe path characters; retain its literal colon for the management route.
        return read(BASE + "/releases/" + releaseRef + "/execution-eligibility", response -> {
            var value = ManagementCodec.readEligibility(successBody(response));
            require(options.domainRef().equals(value.domainRef()) && releaseRef.equals(value.releaseRef())); return value;
        });
    }
    /** Source/local dependency observations are not retirement or deletion permission, even when all counts are zero. */
    public CompletionStage<ReleaseDependencies> dependencies(String releaseRef) {
        WireScalars.digest(releaseRef, "releaseRef");
        return read(BASE + "/releases/" + releaseRef + "/dependencies", response -> {
            var value = ManagementCodec.readDependencies(successBody(response));
            require(options.domainRef().equals(value.domainRef()) && releaseRef.equals(value.releaseRef())); return value;
        });
    }
    public LookupRef policyLookup(ReleaseAdmissionPolicyUpdate request, String key) {
        return expected(key, ManagementCodec.intent(options.domainRef(), options.actor(), request).digest(), Kind.POLICY_REPLACEMENT);
    }
    public LookupRef revocationLookup(ReleaseExecutionRevocationRequest request, String key) {
        return expected(key, ManagementCodec.revocationIntent(options.domainRef(), options.actor(), request).digest(),
                Kind.RELEASE_EXECUTION_REVOCATION);
    }
    public CompletionStage<Reply<ManagementCommandReceipt>> replacePolicy(ReleaseAdmissionPolicyUpdate request, String key) {
        var lookup = policyLookup(request, key);
        return send("PUT", BASE + "/release-admission-policy", ManagementCodec.update(request).bytes(), lookup,
                ManagementCommandReceipt.class);
    }
    public CompletionStage<Reply<ReleaseExecutionRevocationReceipt>> revokeExecution(
            ReleaseExecutionRevocationRequest request, String key) {
        var lookup = revocationLookup(request, key);
        return send("POST", BASE + "/release-execution-revocations", ManagementCodec.revocationRequest(request).bytes(),
                lookup, ReleaseExecutionRevocationReceipt.class);
    }
    /** Lookup using only the retained original key; no expected intent is invented. */
    public CompletionStage<Lookup> command(String key) {
        return command(new LookupRef(options.domainRef(), options.actor(), key, Optional.empty(), Optional.empty()));
    }
    public CompletionStage<Lookup> command(LookupRef lookup) {
        checkLookup(lookup);
        return read(BASE + "/commands/" + lookup.key(), response -> {
            if (response.statusCode() == 200) {
                var receipt = ManagementCodec.readCommandReceipt(successBody(response));
                join(lookup, receipt); return new Found(lookup, receipt);
            }
            var error = checkedError(response, lookup.key());
            if (error.code() == ManagementError.Code.NOT_OBSERVED
                    && error.admissionKnowledge() == ManagementError.AdmissionKnowledge.NOT_OBSERVED
                    && error.commandKey().filter(lookup.key()::equals).isPresent()) return new NotObserved(lookup, error);
            throw new ReadFailure(ReadFailure.Reason.AUTHORITY_ERROR, Optional.of(error));
        });
    }
    @Override public void close() { closed.set(true); }

    private LookupRef expected(String key, String digest, Kind kind) {
        return new LookupRef(options.domainRef(), options.actor(), key, Optional.of(digest), Optional.of(kind));
    }
    private void checkLookup(LookupRef lookup) {
        Objects.requireNonNull(lookup, "lookup");
        if (!options.domainRef().equals(lookup.domainRef()) || !options.actor().equals(lookup.actor())) {
            throw new IllegalArgumentException("Lookup belongs to another management identity");
        }
    }
    private <R extends ManagementReceipt> CompletionStage<Reply<R>> send(String method, String path, byte[] body,
            LookupRef lookup, Class<R> expected) {
        if (closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("Management client is closed"));
        CompletionStage<HttpResponse<byte[]>> stage;
        try { stage = transport.exchangeAsync(method, path, null, lookup.key(), body, options.maxResponseBytes()); }
        catch (RuntimeException failure) { return CompletableFuture.completedFuture(new Unconfirmed<>(lookup,
                UnconfirmedReason.TRANSPORT, Optional.empty())); }
        return detached(stage.handle((response, failure) -> {
            if (failure != null) return new Unconfirmed<R>(lookup, UnconfirmedReason.TRANSPORT, Optional.empty());
            try {
                if (response.statusCode() == 200) {
                    var receipt = ManagementCodec.readCommandReceipt(successBody(response));
                    join(lookup, receipt); require(expected.isInstance(receipt));
                    return new Accepted<R>(lookup, expected.cast(receipt));
                }
                var error = checkedError(response, lookup.key());
                require(errorApplies(lookup.kind().orElseThrow(), error.code()));
                if (error.admissionKnowledge() == ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT) {
                    return new Rejected<R>(lookup, error);
                }
                if (error.admissionKnowledge() == ManagementError.AdmissionKnowledge.UNKNOWN) {
                    return new Unconfirmed<R>(lookup, UnconfirmedReason.AUTHORITY_UNDETERMINED, Optional.of(error));
                }
            } catch (RuntimeException invalid) { /* Unrecognized replies cannot establish non-admission. */ }
            return new Unconfirmed<R>(lookup, UnconfirmedReason.INVALID_REPLY, Optional.empty());
        }));
    }
    private <T> CompletionStage<T> read(String path, Function<HttpResponse<byte[]>, T> decode) {
        if (closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("Management client is closed"));
        CompletionStage<HttpResponse<byte[]>> stage;
        try { stage = transport.exchangeAsync("GET", path, null, null, null, options.maxResponseBytes()); }
        catch (RuntimeException failure) { return CompletableFuture.failedFuture(new ReadFailure(ReadFailure.Reason.TRANSPORT, Optional.empty())); }
        return detached(stage.handle((response, failure) -> {
            if (failure != null) throw new ReadFailure(ReadFailure.Reason.TRANSPORT, Optional.empty());
            try { return decode.apply(response); }
            catch (ReadFailure known) { throw known; }
            catch (RuntimeException invalid) { throw new ReadFailure(ReadFailure.Reason.INVALID_REPLY, Optional.empty()); }
        }));
    }
    private static byte[] successBody(HttpResponse<byte[]> response) {
        require(json(response));
        if (response.statusCode() != 200) {
            throw new ReadFailure(ReadFailure.Reason.AUTHORITY_ERROR, Optional.of(checkedError(response, null)));
        }
        return response.body();
    }
    private static ManagementError checkedError(HttpResponse<byte[]> response, String key) {
        require(json(response));
        var error = ManagementCodec.readError(response.body());
        require(statusMatches(response.statusCode(), error.code()));
        require(error.commandKey().isEmpty() || key != null && error.commandKey().get().equals(key));
        return error;
    }
    private static void join(LookupRef lookup, ManagementReceipt receipt) {
        require(lookup.domainRef().equals(receipt.domainRef()) && lookup.actor().equals(receipt.actor())
                && lookup.key().equals(receipt.commandKey()));
        lookup.intentDigest().ifPresent(expected -> require(expected.equals(receipt.intentDigest())));
        lookup.kind().ifPresent(kind -> require(kind == (receipt instanceof ManagementCommandReceipt
                ? Kind.POLICY_REPLACEMENT : Kind.RELEASE_EXECUTION_REVOCATION)));
    }
    private static boolean errorApplies(Kind kind, ManagementError.Code code) {
        return switch (code) {
            case EXECUTION_REVISION_CONFLICT -> kind == Kind.RELEASE_EXECUTION_REVOCATION;
            case RELEASE_ALREADY_REVOKED -> kind == Kind.RELEASE_EXECUTION_REVOCATION || kind == Kind.POLICY_REPLACEMENT;
            case POLICY_REVISION_CONFLICT -> kind == Kind.POLICY_REPLACEMENT;
            default -> true;
        };
    }
    private static boolean json(HttpResponse<?> response) {
        var values = response.headers().allValues("Content-Type");
        return values.size() == 1 && values.get(0).split(";", 2)[0].trim().equalsIgnoreCase("application/json");
    }
    private static boolean statusMatches(int status, ManagementError.Code code) {
        return switch (code) {
            case UNAUTHENTICATED -> status == 401;
            case FORBIDDEN -> status == 403;
            case INVALID_REQUEST -> status == 400;
            case REQUEST_TOO_LARGE -> status == 413;
            case UNSUPPORTED_MEDIA_TYPE -> status == 415;
            case NOT_FOUND, NOT_OBSERVED -> status == 404;
            case KEY_INTENT_CONFLICT, POLICY_REVISION_CONFLICT, EXECUTION_REVISION_CONFLICT, RELEASE_ALREADY_REVOKED -> status == 409;
            case RELEASE_UNAVAILABLE, OUTCOME_UNKNOWN, SERVICE_UNAVAILABLE, INTEGRITY_FAILURE -> status == 503;
            case INTERNAL_ERROR -> status == 500 || status == 503;
        };
    }
    private static <T> CompletionStage<T> detached(CompletionStage<T> source) {
        var result = new CompletableFuture<T>();
        source.whenComplete((value, failure) -> { if (failure == null) result.complete(value); else result.completeExceptionally(failure); });
        return result;
    }
    private static void domain(String value) {
        WireScalars.opaqueRef(value, "domainRef");
        if (value.length() > 160) throw new IllegalArgumentException("Management domain exceeds its bound");
    }
    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("Invalid management reply");
    }
}
