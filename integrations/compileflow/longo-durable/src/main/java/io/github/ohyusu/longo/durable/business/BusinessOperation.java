package io.github.ohyusu.longo.durable.business;

import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import java.util.Objects;

/**
 * Application-owned identity of an exact business intent, independent of a Run.
 * The trusted adapter supplies scope, resource and business keys after input validation.
 *
 * @param scope trusted application namespace for this business authority
 * @param resourceKey resource whose related mutations must be coordinated
 * @param businessKey stable application operation key, independent of an execution attempt
 * @param intentDigest bare SHA-256 identity of the exact bound intent
 */
public record BusinessOperation(String scope, String resourceKey, String businessKey, String intentDigest) {
    /**
     * Validates exact keys and the intent digest without normalizing their content.
     *
     * @param scope nonblank trusted namespace, at most 256 characters
     * @param resourceKey nonblank target resource key, at most 256 characters
     * @param businessKey nonblank original operation key, at most 256 characters
     * @param intentDigest lowercase bare SHA-256 digest
     * @throws IllegalArgumentException if a key is invalid or the digest is malformed
     */
    public BusinessOperation {
        scope = text(scope, "scope");
        resourceKey = text(resourceKey, "resourceKey");
        businessKey = text(businessKey, "businessKey");
        intentDigest = EvidenceDigests.require(intentDigest);
    }

    /**
     * Binds final Tool input and destination to a stable application business key.
     *
     * @param scope trusted application namespace
     * @param resourceKey exact target resource identity
     * @param businessKey stable key for the original business operation
     * @param invocation final Tool name, input kind and raw input to bind
     * @return a Run-independent identity for that exact invocation and destination
     */
    public static BusinessOperation of(String scope, String resourceKey, String businessKey, ToolInvocation invocation) {
        Objects.requireNonNull(invocation, "invocation");
        String inputKind = invocation.input().getClass().getSimpleName();
        return new BusinessOperation(scope, resourceKey, businessKey,
                digest(scope, resourceKey, businessKey, invocation.toolName(), inputKind, invocation.input().raw()));
    }

    /** Binds a pure prepared call without exposing a Run or dispatch attempt to business identity selection. */
    public static BusinessOperation of(String scope, String resourceKey, String businessKey,
            io.github.ohyusu.longo.api.tool.ToolCall finalCall) {
        Objects.requireNonNull(finalCall, "finalCall");
        return new BusinessOperation(scope, resourceKey, businessKey, digest(scope, resourceKey, businessKey,
                finalCall.toolName(), finalCall.input().getClass().getSimpleName(), finalCall.input().raw()));
    }

    /**
     * Length framing prevents ambiguous concatenation of exact identity components.
     *
     * @param values ordered non-null text components, framed by their UTF-16 lengths
     * @return the SHA-256 identity of the framed exact text
     * @throws NullPointerException if the array or any component is null
     */
    public static String digest(String... values) {
        StringBuilder framed = new StringBuilder();
        for (String value : values) {
            String exact = Objects.requireNonNull(value, "value");
            framed.append(exact.length()).append(':').append(exact);
        }
        return ExactTextDigests.sha256(framed.toString());
    }

    static String text(String value, String name) {
        String exact = Objects.requireNonNull(value, name);
        if (exact.isBlank() || exact.length() > 256 || exact.indexOf('\0') >= 0) {
            throw new IllegalArgumentException(name + " must be nonblank and at most 256 characters");
        }
        return exact;
    }
}
