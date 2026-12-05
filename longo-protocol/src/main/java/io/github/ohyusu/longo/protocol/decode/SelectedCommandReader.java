package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import java.util.Objects;

/**
 * Reads commands using one explicitly selected, retained intent contract.
 *
 * <p>This is an unstable first-party implementation, not a supported extension contract.
 * It does not look up command keys, authenticate context, apply current profiles,
 * or establish admission. The authority must select the original version before
 * invoking this reader for an existing key.</p>
 */
public final class SelectedCommandReader {
    /**
     * Maximum complete original request size, independent of the canonical intent limit.
     */
    public static final int MAX_REQUEST_BYTES = 1_048_576;
    private static final String VERSION_ONE_INTENT = "cfa.command-intent/1";
    private static final SelectedCommandReader VERSION_ONE = new SelectedCommandReader();

    private SelectedCommandReader() {
    }

    /**
     * Selects exactly the requested intent version without a default or fallback.
     *
     * <p>The writer version must match this retained reader in the same build.
     * Java constant inlining means this guard does not detect arbitrary mixtures
     * of independently built reader and writer binaries.</p>
     *
     * @param exactIntentVersion exact retained intent version
     * @return immutable reader for that version
     * @throws CommandReadException when the exact version is unavailable
     */
    public static SelectedCommandReader forVersion(String exactIntentVersion) {
        Objects.requireNonNull(exactIntentVersion, "exactIntentVersion");
        if (!VERSION_ONE_INTENT.equals(exactIntentVersion)
                || !VERSION_ONE_INTENT.equals(CommandIntentCodec.INTENT_VERSION)) {
            throw new CommandReadException(CommandReadException.Reason.INTENT_VERSION_UNAVAILABLE);
        }
        return VERSION_ONE;
    }

    /**
     * Returns the exact selected version without consulting current policy.
     *
     * @return exact intent version
     */
    public String intentVersion() {
        return VERSION_ONE_INTENT;
    }

    /**
     * Reads the selected request and invokes the sole canonical intent writer once.
     *
     * <p>All wire fields are validated before carrier representation is checked.
     * The returned material describes this same input; it is not an admission
     * receipt or proof that a prior-key lookup occurred.</p>
     *
     * @param requestBody completely parsed original request
     * @param context explicit target and supplied actor context
     * @return the immutable input and its canonical intent from this invocation
     * @throws CommandReadException when request interpretation or encoding fails
     */
    public DecodedCommand read(RawJsonDocument requestBody, CommandReadContext context) {
        Objects.requireNonNull(requestBody, "requestBody");
        Objects.requireNonNull(context, "context");
        if (requestBody.byteLength() > MAX_REQUEST_BYTES) {
            throw new CommandReadException(CommandReadException.Reason.REQUEST_TOO_LARGE);
        }
        CommandIntentInput input;
        try {
            input = RequestReaderV1.read(requestBody.root(), context);
        } catch (CommandReadException exact) {
            throw exact;
        } catch (IllegalArgumentException invalid) {
            // Constructor and enum validation belongs to the request boundary.
            throw JsonFields.invalid();
        }
        CanonicalMaterial material;
        try {
            material = CommandIntentCodec.encode(input);
        } catch (IllegalArgumentException failure) {
            // The existing writer does not expose a typed capacity error. Do not
            // infer one from its message or reimplement its byte computation.
            throw new CommandReadException(CommandReadException.Reason.INTENT_NORMALIZATION_FAILED);
        }
        return new DecodedCommand(input, material);
    }

    @Override
    public String toString() {
        return "SelectedCommandReader[redacted]";
    }

    /**
     * One input and the material produced by the same successful read.
     * This is an unstable first-party value, not an authority result.
     */
    public static final class DecodedCommand {
        private final CommandIntentInput input;
        private final CanonicalMaterial canonicalIntent;

        private DecodedCommand(CommandIntentInput input, CanonicalMaterial canonicalIntent) {
            this.input = input;
            this.canonicalIntent = canonicalIntent;
        }

        /**
         * Returns the immutable decoded structural input.
         *
         * @return input without authentication or admission claims
         */
        public CommandIntentInput input() {
            return input;
        }

        /**
         * Returns the canonical bytes and digest produced for this input.
         *
         * @return immutable canonical intent material
         */
        public CanonicalMaterial canonicalIntent() {
            return canonicalIntent;
        }

        @Override
        public String toString() {
            return "DecodedCommand[redacted]";
        }
    }
}
