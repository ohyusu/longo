package example;

import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.api.validation.DurableScheduleTime;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/** Immutable application facts; none of these records is a Run scheduler or a live authorization token. */
public final class OperationProtocol {
    private OperationProtocol() {}

    public record Request(String runId, String toolCallId, String toolName, String input,
                          String implementationDigest, Instant deadline) {
        public Request {
            runId = uuid(runId);
            toolCallId = text(toolCallId, 160);
            toolName = text(toolName, 160);
            input = text(input, 4096);
            implementationDigest = digest(implementationDigest);
            DurableScheduleTime.requireWaitDeadlineAt(deadline, "deadline");
        }
        public String requestDigest() {
            return hash("async-operation-request/v1", runId, toolCallId, toolName, input,
                    implementationDigest, deadline.toString());
        }
    }

    public record Prepared(Request request, String prepareEffectId, String operationId) {
        public Prepared {
            Objects.requireNonNull(request, "request");
            prepareEffectId = uuid(prepareEffectId);
            operationId = digest(operationId);
            if (!operationId.equals(hash("async-operation/v1", request.runId(), prepareEffectId, request.requestDigest())))
                throw new IllegalArgumentException("Operation identity does not bind the original request and Effect");
        }
        public static Prepared of(Request request, String effectId) {
            return new Prepared(request, effectId, hash("async-operation/v1", request.runId(), effectId, request.requestDigest()));
        }
    }

    public record Receipt(String operationId, String requestDigest, String result, String receiptDigest) {
        public Receipt {
            operationId = digest(operationId);
            requestDigest = digest(requestDigest);
            result = text(result, 4096);
            receiptDigest = digest(receiptDigest);
            if (!receiptDigest.equals(hash("async-operation-receipt/v1", operationId, requestDigest, result)))
                throw new IllegalArgumentException("Receipt content does not match its digest");
        }
        public static Receipt of(Prepared prepared, String result) {
            return of(prepared.operationId(), prepared.request().requestDigest(), result);
        }
        public static Receipt of(String operationId, String requestDigest, String result) {
            return new Receipt(operationId, requestDigest, result,
                    hash("async-operation-receipt/v1", operationId, requestDigest, result));
        }
    }

    /** A native timeout is an observation deadline, not proof that the external operation failed or stopped. */
    public record Outcome(String operationId, String requestDigest, WaitOutcome waitOutcome,
                          String receiptDigest, String result) {
        public Outcome {
            operationId = digest(operationId);
            requestDigest = digest(requestDigest);
            Objects.requireNonNull(waitOutcome, "waitOutcome");
            Objects.requireNonNull(receiptDigest, "receiptDigest");
            Objects.requireNonNull(result, "result");
            if (waitOutcome == WaitOutcome.COMPLETED) {
                new Receipt(operationId, requestDigest, result, receiptDigest);
            } else if (!receiptDigest.isEmpty() || !result.isEmpty()) {
                throw new IllegalArgumentException("A timed-out Wait must not adopt a late result");
            }
        }
    }

    static String uuid(String value) {
        String checked = Objects.requireNonNull(value, "identity");
        if (!UUID.fromString(checked).toString().equals(checked)) throw new IllegalArgumentException("Noncanonical UUID");
        return checked;
    }
    static String digest(String value) {
        if (!Objects.requireNonNull(value, "digest").matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid digest");
        return value;
    }
    static String text(String value, int maximum) {
        if (Objects.requireNonNull(value, "text").isBlank() || value.length() > maximum)
            throw new IllegalArgumentException("Text must be nonblank and bounded");
        if (value.indexOf(0) >= 0) throw new IllegalArgumentException("PostgreSQL text cannot contain NUL");
        utf8(value);
        return value;
    }
    private static byte[] utf8(String value) {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(value));
            byte[] result = new byte[encoded.remaining()];
            encoded.get(result);
            return result;
        } catch (CharacterCodingException malformed) {
            throw new IllegalArgumentException("Text must contain well-formed Unicode", malformed);
        }
    }
    public static String hash(String... values) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : values) {
                byte[] bytes = utf8(Objects.requireNonNull(value, "hash component"));
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
