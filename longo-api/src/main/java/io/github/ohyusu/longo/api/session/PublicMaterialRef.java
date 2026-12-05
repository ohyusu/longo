package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Exact kind, digest and material byte length; a reference grants no disclosure authority.
 */
public final class PublicMaterialRef {
    /**
     * Closed material kinds selecting the required decoding contract.
     */
    public enum Kind {
        /**
         * Material containing message content.
         */
        MESSAGE,
        /**
         * Material containing a structured tool-result payload.
         */
        TOOL_RESULT,
        /**
         * Material describing an artifact and its controlled locator, rather than the artifact bytes.
         */
        ARTIFACT_DESCRIPTOR,
        /**
         * Material containing the public structural view of an original prepared call.
         */
        PREPARED_CALL_VIEW,
        /**
         * Material containing declared effect knowledge and its supporting references.
         */
        EFFECT_EVIDENCE
    }

    private final String digest;
    private final Kind kind;
    private final OptionalLong expectedByteLength;

    private PublicMaterialRef(String digest, Kind kind, OptionalLong length) {
        this.digest = WireScalars.digest(digest, "digest");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.expectedByteLength = Objects.requireNonNull(length, "length");
        length.ifPresent(value -> WireScalars.wideUInt(value, "byteLength"));
    }

    /**
     * Creates a material reference with an exact expected byte length.
     *
     * @param digest digest of the referenced material bytes
     * @param kind required public material decoder branch
     * @param byteLength nonnegative exact material byte length
     * @return typed reference that grants no disclosure authority
     */
    public static PublicMaterialRef of(String digest, Kind kind, long byteLength) {
        return new PublicMaterialRef(digest, kind, OptionalLong.of(byteLength));
    }

    /**
     * Creates a material reference without declaring an expected byte length.
     *
     * @param digest digest of the referenced material bytes
     * @param kind required public material decoder branch
     * @return typed reference with absent expected length
     */
    public static PublicMaterialRef of(String digest, Kind kind) {
        return new PublicMaterialRef(digest, kind, OptionalLong.empty());
    }

    /**
     * Projects an output reference into the corresponding public material kind.
     *
     * @param output output carrying the original content digest and declared material length
     * @return reference to message, tool-result or artifact-descriptor material
     */
    public static PublicMaterialRef from(OutputRef output) {
        Objects.requireNonNull(output, "output");
        return of(output.contentRef(),
                switch (output.kind()) {
                    case MESSAGE -> Kind.MESSAGE;
                    case TOOL_RESULT -> Kind.TOOL_RESULT;
                    case ARTIFACT -> Kind.ARTIFACT_DESCRIPTOR;
                }, output.byteLength());
    }

    /**
     * Returns the exact digest of the referenced material bytes.
     *
     * @return the exact digest of the referenced material bytes
     */
    public String digest() {
        return digest;
    }

    /**
     * Returns the material kind selecting its decoding contract.
     *
     * @return the material kind selecting its decoding contract
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the declared exact material byte length, or empty when no length was supplied.
     *
     * @return the declared exact material byte length, or empty when no length was supplied
     */
    public OptionalLong expectedByteLength() {
        return expectedByteLength;
    }

    @Override
    public String toString() {
        return "PublicMaterialRef[redacted]";
    }
}
