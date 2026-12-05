package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Identity and content metadata of one retained output; does not fetch its bytes. Structural validation grants no authority or execution guarantee.
 */
public final class OutputRef {
    private final String outputId;
    private final Kind kind;
    private final String contentRef;
    private final long byteLength;
    private final String mediaType;

    private OutputRef(String outputId, Kind kind, String contentRef, long byteLength, String mediaType) {
        this.outputId = WireScalars.opaqueRef(outputId, "outputId");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.contentRef = WireScalars.digest(contentRef, "contentRef");
        this.byteLength = WireScalars.wideUInt(byteLength, "byteLength");
        this.mediaType = WireScalars.mediaType(mediaType);
    }

    /**
     * Creates structural metadata for one retained output without reading its content.
     *
     * @param outputId exact opaque identity of the output
     * @param kind message, tool-result or artifact output classification
     * @param contentRef digest of the referenced public material
     * @param byteLength nonnegative declared byte length of the referenced material
     * @param mediaType validated media type declared for the output
     * @return immutable output reference; possession grants no disclosure authority
     */
    public static OutputRef of(String outputId, Kind kind, String contentRef, long byteLength, String mediaType) {
        return new OutputRef(outputId, kind, contentRef, byteLength, mediaType);
    }

    /**
     * Returns the opaque identity of the retained output.
     *
     * @return the opaque identity of the retained output
     */
    public String outputId() {
        return outputId;
    }

    /**
     * Returns the public output classification selecting its material kind.
     *
     * @return the public output classification selecting its material kind
     */
    public Kind kind() {
        return kind;
    }

    /**
     * Returns the digest of the referenced public material.
     *
     * @return the digest of the referenced public material
     */
    public String contentRef() {
        return contentRef;
    }

    /**
     * Returns the declared nonnegative byte length of the referenced material.
     *
     * @return the declared nonnegative byte length of the referenced material
     */
    public long byteLength() {
        return byteLength;
    }

    /**
     * Returns the validated media type declared for the output.
     *
     * @return the validated media type declared for the output
     */
    public String mediaType() {
        return mediaType;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof OutputRef that && outputId.equals(that.outputId) && kind.equals(that.kind)
                && contentRef.equals(that.contentRef) && byteLength == that.byteLength
                && mediaType.equals(that.mediaType);
    }

    @Override
    public int hashCode() {
        return Objects.hash(outputId, kind, contentRef, byteLength, mediaType);
    }

    @Override
    public String toString() {
        return "OutputRef[redacted]";
    }

    /**
     * Public output branch used to select the corresponding material decoder.
     */
    public enum Kind {
        /**
         * A message whose referenced material contains message content.
         */
        MESSAGE,
        /**
         * A tool result whose referenced material contains its payload.
         */
        TOOL_RESULT,
        /**
         * An artifact whose referenced material is an artifact descriptor.
         */
        ARTIFACT
    }
}
