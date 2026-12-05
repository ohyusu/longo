package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.session.ArtifactDescriptor;
import io.github.ohyusu.longo.api.session.EffectEvidence;
import io.github.ohyusu.longo.api.session.PreparedBusinessView;
import io.github.ohyusu.longo.api.session.PreparedOperationView;
import io.github.ohyusu.longo.api.session.PreparedWorkspaceView;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.protocol.json.WireDecodeException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Symmetric first-party production and strict reading of public content material.
 *
 * <p>This unstable implementation establishes exact content, canonical bytes,
 * their digest, and strict nested JSON syntax. It does not validate business
 * schemas, grant resource access, authorize disclosure, adopt an execution
 * outcome or perform I/O. Internal carriers may have a narrower domain.</p>
 * @hidden
 */
public final class ContentMaterials {
    private static final int MAX_BYTES = PublicContentCodec.MAX_MATERIAL_BYTES;
    private static final int MAX_TEXT_SCALARS = 4_194_304;
    private static final String MESSAGE_SCHEMA = "compileflow-agent.message-payload/v1";
    private static final String TOOL_SCHEMA = "compileflow-agent.tool-result-payload/v1";
    private static final String ARTIFACT_SCHEMA = "compileflow-agent.output-artifact/v1";
    private static final String PREPARED_CALL_SCHEMA = "compileflow-agent.prepared-call-view/v1";
    private static final Set<String> MESSAGE_FIELDS = Set.of("schema", "content");
    private static final Set<String> TOOL_FIELDS = Set.of("schema", "parts");
    private static final Set<String> ARTIFACT_FIELDS =
            Set.of("schema", "artifactId", "mediaType", "byteLength", "contentDigest", "locator");

    private ContentMaterials() {
    }

    /**
     * Validates and encodes one immutable message-content snapshot.
     *
     * @param content nonempty ordered content with at most 256 parts
     * @return content paired with the sole writer's canonical material
     * @throws MaterialReadException when material formation fails
     */
    public static MessageMaterial adoptMessagePayload(List<MessageContent> content) {
        List<MessageContent> snapshot = copyContent(content);
        return new MessageMaterial(snapshot, encodeMessage(snapshot));
    }

    /**
     * Validates nested JSON syntax and encodes one immutable Tool payload.
     *
     * @param payload immutable narrow Tool content
     * @return payload paired with the sole writer's canonical material
     * @throws MaterialReadException when structured syntax or material formation fails
     */
    public static ToolMaterial adoptToolResultPayload(ToolResultPayload payload) {
        Objects.requireNonNull(payload, "payload");
        payload.structuredJson().ifPresent(ContentMaterials::validateStructured);
        return new ToolMaterial(payload, encodeTool(payload));
    }

    /**
     * Encodes an immutable artifact descriptor without reading its artifact.
     *
     * @param descriptor validated descriptor; its locator grants no access
     * @return descriptor paired with its canonical material
     * @throws MaterialReadException when material formation fails
     */
    public static ArtifactMaterial adoptArtifactDescriptor(ArtifactDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor");
        return new ArtifactMaterial(descriptor, encodeArtifact(descriptor));
    }

    /**
     * Encodes an immutable prepared-call view without adopting an approval.
     *
     * @param view validated display view, with only its local associations checked
     * @return view paired with its canonical material
     * @throws MaterialReadException when material formation fails
     */
    public static PreparedCallMaterial adoptPreparedCallView(PreparedOperationView view) {
        Objects.requireNonNull(view, "view");
        return new PreparedCallMaterial(view, encodePreparedCall(view));
    }

    /**
     * Verifies an exact message-payload/v1 material without normalizing its bytes.
     *
     * @param bytes complete original material, copied before verification
     * @param expectedDigest exact lower-case sha256 digest including its prefix
     * @param expectedByteLength complete expected material length
     * @return validated content and byte-identical canonical material
     * @throws MaterialReadException when identity, syntax, shape or canonicality fails
     */
    public static MessageMaterial readMessagePayload(byte[] bytes, String expectedDigest, long expectedByteLength) {
        byte[] snapshot = verifiedSnapshot(bytes, expectedDigest, expectedByteLength);
        RawJsonValue.ObjectValue root = readRoot(snapshot);
        RawJsonValue.ArrayValue content;
        boolean representable;
        try {
            requireSchema(root, MESSAGE_SCHEMA);
            JsonFields.exact(root, MESSAGE_FIELDS, Set.of());
            content = JsonFields.array(JsonFields.required(root, "content"));
            representable = ContentReaderV1.validateMessageContent(content);
        } catch (CommandReadException failure) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        requireRepresentable(representable);
        List<MessageContent> decoded;
        try {
            decoded = ContentReaderV1.readMessageContent(content);
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE);
        }
        CanonicalMaterial canonical = encodeMessage(decoded);
        requireCanonical(snapshot, canonical);
        return new MessageMaterial(decoded, canonical);
    }

    /**
     * Verifies exact tool-result-payload/v1 bytes, including nested JSON syntax.
     *
     * @param bytes complete original material, copied before verification
     * @param expectedDigest exact lower-case sha256 digest including its prefix
     * @param expectedByteLength complete expected material length
     * @return validated narrow payload and byte-identical canonical material
     * @throws MaterialReadException when identity, syntax, shape or canonicality fails
     */
    public static ToolMaterial readToolResultPayload(byte[] bytes, String expectedDigest, long expectedByteLength) {
        byte[] snapshot = verifiedSnapshot(bytes, expectedDigest, expectedByteLength);
        RawJsonValue.ObjectValue root = readRoot(snapshot);
        RawJsonValue.ArrayValue parts;
        Optional<String> structured;
        boolean representable;
        try {
            requireSchema(root, TOOL_SCHEMA);
            JsonFields.exact(root, TOOL_FIELDS, Set.of("structuredJson"));
            parts = JsonFields.array(JsonFields.required(root, "parts"));
            representable = ContentReaderV1.validateToolParts(parts);
            structured = JsonFields
                .optional(root, "structuredJson")
                .map(value -> JsonFields.scalar(value, text -> WireScalars.unicode(text, "structuredJson",
                        MAX_TEXT_SCALARS)));
            if (parts.elements().isEmpty() && structured.isEmpty()) {
                throw JsonFields.invalid();
            }
        } catch (CommandReadException failure) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        // Validate all wire content before reporting any carrier capability gap.
        structured.ifPresent(ContentMaterials::validateStructured);
        representable &= structured
            .map(text -> text.length() <= MAX_TEXT_SCALARS)
            .orElse(true);
        requireRepresentable(representable);
        ToolResultPayload decoded;
        try {
            decoded = ToolResultPayload.of(ContentReaderV1.readToolParts(parts), structured);
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE);
        }
        CanonicalMaterial canonical = encodeTool(decoded);
        requireCanonical(snapshot, canonical);
        return new ToolMaterial(decoded, canonical);
    }

    /**
     * Verifies exact output-artifact/v1 descriptor bytes without resolving a locator.
     *
     * @param bytes complete original descriptor material, copied before verification
     * @param expectedDigest exact lower-case sha256 digest including its prefix
     * @param expectedByteLength complete expected descriptor material length
     * @return validated descriptor and byte-identical canonical material
     * @throws MaterialReadException when identity, shape, representation or canonicality fails
     */
    public static ArtifactMaterial readArtifactDescriptor(byte[] bytes, String expectedDigest, long expectedByteLength) {
        byte[] snapshot = verifiedSnapshot(bytes, expectedDigest, expectedByteLength);
        RawJsonValue.ObjectValue root = readRoot(snapshot);
        String artifactId;
        String mediaType;
        long byteLength;
        String contentDigest;
        RawJsonValue.ObjectValue locator;
        boolean representable;
        try {
            requireSchema(root, ARTIFACT_SCHEMA);
            JsonFields.exact(root, ARTIFACT_FIELDS, Set.of());
            artifactId = JsonFields.scalar(JsonFields.required(root, "artifactId"), text -> WireScalars.opaqueRef(text,
                    "artifactId"));
            mediaType = JsonFields.scalar(JsonFields.required(root, "mediaType"), WireScalars::mediaType);
            byteLength = JsonFields.wideUInt(JsonFields.required(root, "byteLength"));
            contentDigest = JsonFields.scalar(JsonFields.required(root, "contentDigest"), text -> WireScalars.digest(text,
                    "contentDigest"));
            locator = JsonFields.object(JsonFields.required(root, "locator"));
            representable = ContentReaderV1.validateReference(locator);
            if (!mediaType.equals(JsonFields.string(JsonFields.required(locator, "mediaType")))) {
                throw JsonFields.invalid();
            }
        } catch (CommandReadException failure) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        requireRepresentable(representable);
        ResourceDescriptor.Reference reference;
        try {
            reference = ContentReaderV1.readReference(locator);
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE);
        }
        ArtifactDescriptor decoded;
        try {
            decoded = ArtifactDescriptor.of(artifactId, mediaType, byteLength, contentDigest, reference);
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        CanonicalMaterial canonical = encodeArtifact(decoded);
        requireCanonical(snapshot, canonical);
        return new ArtifactMaterial(decoded, canonical);
    }

    /**
     * Verifies exact public prepared-view bytes across the closed schemas and their local associations.
     *
     * @param bytes complete original view material, copied before verification
     * @param expectedDigest exact lower-case sha256 digest including its prefix
     * @param expectedByteLength complete expected view material length
     * @return validated view and byte-identical canonical material
     * @throws MaterialReadException when identity, shape, associations or canonicality fail
     */
    public static PreparedCallMaterial readPreparedCallView(byte[] bytes, String expectedDigest,
            long expectedByteLength) {
        byte[] snapshot = verifiedSnapshot(bytes, expectedDigest, expectedByteLength);
        RawJsonValue.ObjectValue root = readRoot(snapshot);
        PreparedOperationView decoded;
        try {
            String schema = JsonFields.string(JsonFields.required(root, "schema"));
            decoded = switch (schema) {
                case PREPARED_CALL_SCHEMA -> PreparedCallViewReaderV1.read(root);
                case PreparedWorkspaceView.SCHEMA -> PreparedWorkspaceViewReader.read(root);
                case PreparedBusinessView.SCHEMA -> PreparedBusinessViewReaderV1.read(root);
                default -> throw failure(MaterialReadException.Reason.UNSUPPORTED_SCHEMA);
            };
        } catch (CommandReadException failure) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        CanonicalMaterial canonical = encodePreparedCall(decoded);
        requireCanonical(snapshot, canonical);
        return new PreparedCallMaterial(decoded, canonical);
    }

    /**
     * Encodes validated public evidence without resolving or adopting its sources.
     *
     * @param evidence immutable evidence whose local knowledge laws have already been checked
     * @return evidence paired with the sole writer's canonical material
     * @throws MaterialReadException when material formation fails
     */
    public static EffectEvidenceMaterial adoptEffectEvidence(EffectEvidence evidence) {
        Objects.requireNonNull(evidence, "evidence");
        return new EffectEvidenceMaterial(evidence, encodeEffectEvidence(evidence));
    }

    /**
     * Verifies exact canonical effect-evidence/v1 bytes, digest, length, closed shape and knowledge laws.
     * Successful reading does not establish the truth or authority of the referenced sources.
     *
     * @param bytes complete original evidence material, copied before verification
     * @param expectedDigest exact lower-case SHA-256 digest including its prefix
     * @param expectedByteLength complete expected evidence material length
     * @return validated evidence and byte-identical canonical material
     * @throws MaterialReadException when the bound, identity, shape, knowledge laws or canonicality fail
     */
    public static EffectEvidenceMaterial readEffectEvidence(byte[] bytes, String expectedDigest,
            long expectedByteLength) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length > PublicContentCodec.MAX_EFFECT_EVIDENCE_BYTES
                || expectedByteLength > PublicContentCodec.MAX_EFFECT_EVIDENCE_BYTES) {
            throw failure(MaterialReadException.Reason.BYTE_LIMIT);
        }
        byte[] snapshot = verifiedSnapshot(bytes, expectedDigest, expectedByteLength);
        RawJsonValue.ObjectValue root = readRoot(snapshot);
        EffectEvidence decoded;
        try {
            requireSchema(root, EffectEvidence.SCHEMA);
            decoded = EffectEvidenceReaderV1.read(root);
        } catch (CommandReadException invalid) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        CanonicalMaterial canonical = encodeEffectEvidence(decoded);
        requireCanonical(snapshot, canonical);
        return new EffectEvidenceMaterial(decoded, canonical);
    }

    private static List<MessageContent> copyContent(List<MessageContent> source) {
        Objects.requireNonNull(source, "content");
        if (source.size() < 1 || source.size() > 256) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        List<MessageContent> copy = new ArrayList<>();
        for (MessageContent part : source) {
            if (copy.size() == 256) {
                throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
            }
            copy.add(Objects.requireNonNull(part, "content part"));
        }
        if (copy.isEmpty()) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
        return List.copyOf(copy);
    }

    private static byte[] verifiedSnapshot(byte[] bytes, String expectedDigest, long expectedByteLength) {
        Objects.requireNonNull(bytes, "bytes");
        Objects.requireNonNull(expectedDigest, "expectedDigest");
        if (bytes.length > MAX_BYTES || expectedByteLength > MAX_BYTES) {
            throw failure(MaterialReadException.Reason.BYTE_LIMIT);
        }
        if (expectedByteLength != bytes.length) {
            throw failure(MaterialReadException.Reason.LENGTH_MISMATCH);
        }
        byte[] snapshot = bytes.clone();
        try {
            WireScalars.digest(expectedDigest, "expectedDigest");
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.DIGEST_MISMATCH);
        }
        try {
            String actual = "sha256:" + HexFormat
                        .of()
                        .formatHex(MessageDigest.getInstance("SHA-256").digest(snapshot));
            if (!actual.equals(expectedDigest)) {
                throw failure(MaterialReadException.Reason.DIGEST_MISMATCH);
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", null);
        }
        return snapshot;
    }

    private static RawJsonValue.ObjectValue readRoot(byte[] bytes) {
        try {
            return StrictJsonReader.read(bytes, MAX_BYTES).root();
        } catch (WireDecodeException failure) {
            throw failure(MaterialReadException.Reason.INVALID_MATERIAL);
        }
    }

    private static void requireSchema(RawJsonValue.ObjectValue root, String expectedSchema) {
        String schema = JsonFields.string(JsonFields.required(root, "schema"));
        if (!schema.equals(expectedSchema)) {
            throw failure(MaterialReadException.Reason.UNSUPPORTED_SCHEMA);
        }
    }

    private static void validateStructured(String text) {
        try {
            StrictJsonReader.validateValue(text, MAX_BYTES);
        } catch (WireDecodeException failure) {
            throw failure(MaterialReadException.Reason.INVALID_STRUCTURED_JSON);
        }
    }

    private static CanonicalMaterial encodeMessage(List<MessageContent> content) {
        try {
            return PublicContentCodec.messagePayload(content);
        } catch (IllegalArgumentException failure) {
            // The sole writer has no typed budget error; never inspect its message.
            throw failure(MaterialReadException.Reason.ENCODING_FAILED);
        }
    }

    private static CanonicalMaterial encodeTool(ToolResultPayload payload) {
        try {
            return PublicContentCodec.toolResultPayload(payload);
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.ENCODING_FAILED);
        }
    }

    private static CanonicalMaterial encodeArtifact(ArtifactDescriptor descriptor) {
        try {
            return PublicContentCodec.artifactDescriptor(descriptor);
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.ENCODING_FAILED);
        }
    }

    private static CanonicalMaterial encodePreparedCall(PreparedOperationView view) {
        try {
            return PublicContentCodec.preparedCallView(view);
        } catch (IllegalArgumentException failure) {
            throw failure(MaterialReadException.Reason.ENCODING_FAILED);
        }
    }

    private static CanonicalMaterial encodeEffectEvidence(EffectEvidence evidence) {
        try {
            return PublicContentCodec.effectEvidence(evidence);
        } catch (IllegalArgumentException invalid) {
            throw failure(MaterialReadException.Reason.ENCODING_FAILED);
        }
    }

    private static void requireRepresentable(boolean representable) {
        if (!representable) {
            throw failure(MaterialReadException.Reason.CONTENT_REPRESENTATION_UNAVAILABLE);
        }
    }

    private static void requireCanonical(byte[] original, CanonicalMaterial material) {
        if (!Arrays.equals(original, material.bytes())) {
            throw failure(MaterialReadException.Reason.NON_CANONICAL);
        }
    }

    private static MaterialReadException failure(MaterialReadException.Reason reason) {
        return new MaterialReadException(reason);
    }

    /**
     * Immutable content and its material from the same successful operation.
     * @hidden
     */
    public static final class MessageMaterial {
        private final List<MessageContent> content;
        private final CanonicalMaterial canonicalMaterial;

        private MessageMaterial(List<MessageContent> content, CanonicalMaterial canonicalMaterial) {
            this.content = List.copyOf(content);
            this.canonicalMaterial = canonicalMaterial;
        }

        /**
         * Returns the immutable ordered message content from the successful operation.
         *
         * @return immutable ordered message content
         */
        public List<MessageContent> content() {
            return content;
        }

        /**
         * Returns the canonical material paired with this message content.
         *
         * @return canonical content bytes and their digest
         */
        public CanonicalMaterial canonicalMaterial() {
            return canonicalMaterial;
        }

        @Override
        public String toString() {
            return "MessageMaterial[redacted]";
        }
    }

    /**
     * Immutable narrow payload and its material from the same successful operation.
     * @hidden
     */
    public static final class ToolMaterial {
        private final ToolResultPayload payload;
        private final CanonicalMaterial canonicalMaterial;

        private ToolMaterial(ToolResultPayload payload, CanonicalMaterial canonicalMaterial) {
            this.payload = payload;
            this.canonicalMaterial = canonicalMaterial;
        }

        /**
         * Returns the immutable narrow Tool payload from the successful operation.
         *
         * @return validated Tool payload, without adoption of a business outcome
         */
        public ToolResultPayload payload() {
            return payload;
        }

        /**
         * Returns the canonical material paired with this Tool payload.
         *
         * @return canonical payload bytes and their digest
         */
        public CanonicalMaterial canonicalMaterial() {
            return canonicalMaterial;
        }

        @Override
        public String toString() {
            return "ToolMaterial[redacted]";
        }
    }

    /**
     * Immutable artifact descriptor and the material formed from that descriptor.
     * @hidden
     */
    public static final class ArtifactMaterial {
        private final ArtifactDescriptor descriptor;
        private final CanonicalMaterial canonicalMaterial;

        private ArtifactMaterial(ArtifactDescriptor descriptor, CanonicalMaterial canonicalMaterial) {
            this.descriptor = descriptor;
            this.canonicalMaterial = canonicalMaterial;
        }

        /**
         * Returns the immutable artifact descriptor without resolving its locator.
         *
         * @return descriptor whose referenced artifact has not been read
         */
        public ArtifactDescriptor descriptor() {
            return descriptor;
        }

        /**
         * Returns the canonical material formed from the artifact descriptor.
         *
         * @return canonical descriptor bytes and their digest
         */
        public CanonicalMaterial canonicalMaterial() {
            return canonicalMaterial;
        }

        @Override
        public String toString() {
            return "ArtifactMaterial[redacted]";
        }
    }

    /**
     * Immutable approval display view and the material formed from that view.
     * @hidden
     */
    public static final class PreparedCallMaterial {
        private final PreparedOperationView view;
        private final CanonicalMaterial canonicalMaterial;

        private PreparedCallMaterial(PreparedOperationView view, CanonicalMaterial canonicalMaterial) {
            this.view = view;
            this.canonicalMaterial = canonicalMaterial;
        }

        /**
         * Returns the immutable prepared-call display view.
         *
         * @return display view, without approval or execution authority
         */
        public PreparedOperationView view() {
            return view;
        }

        /**
         * Returns the canonical material formed from the prepared-call view.
         *
         * @return canonical display-view bytes and their digest
         */
        public CanonicalMaterial canonicalMaterial() {
            return canonicalMaterial;
        }

        @Override
        public String toString() {
            return "PreparedCallMaterial[redacted]";
        }
    }

    /**
     * Exact public evidence and its verified canonical bytes.
     */
    public static final class EffectEvidenceMaterial {
        private final EffectEvidence evidence;
        private final CanonicalMaterial canonicalMaterial;

        private EffectEvidenceMaterial(EffectEvidence evidence, CanonicalMaterial canonicalMaterial) {
            this.evidence = evidence;
            this.canonicalMaterial = canonicalMaterial;
        }

        /**
         * Returns the public effect evidence from the successful operation.
         *
         * @return locally validated evidence, without adoption of its referenced sources
         */
        public EffectEvidence evidence() {
            return evidence;
        }

        /**
         * Returns the canonical material paired with this public effect evidence.
         *
         * @return canonical evidence bytes and their digest
         */
        public CanonicalMaterial canonicalMaterial() {
            return canonicalMaterial;
        }

        @Override
        public String toString() {
            return "EffectEvidenceMaterial[redacted]";
        }
    }
}
