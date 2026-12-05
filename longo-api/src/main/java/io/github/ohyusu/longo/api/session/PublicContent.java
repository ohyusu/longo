package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.util.List;
import java.util.Objects;

/**
 * Typed decoded public material. Factories check the structural branch and copy its value;
 * the trusted reader must separately verify exact bytes, kind, digest and declared length.
 * Constructing a branch neither authenticates its source nor authorizes disclosure.
 */
public sealed interface PublicContent
        permits PublicContent.Message, PublicContent.ToolResult, PublicContent.Artifact, PublicContent.PreparedCall,
        PublicContent.EffectEvidence {
    /**
     * Returns the exact public material identity associated with this decoded branch.
     *
     * @return material kind, digest and any declared byte length
     */
    PublicMaterialRef reference();

    /**
     * Decoded message content paired with its typed material reference.
     */
    final class Message implements PublicContent {
        private final PublicMaterialRef reference;
        private final List<MessageContent> content;

        private Message(PublicMaterialRef reference, List<MessageContent> content) {
            this.reference = check(reference, PublicMaterialRef.Kind.MESSAGE);
            this.content = List.copyOf(content);
        }

        /**
         * Creates a message content branch after checking the reference kind.
         *
         * @param reference reference declaring MESSAGE material
         * @param content decoded message content copied into an immutable list
         * @return immutable decoded branch; this does not verify material bytes
         */
        public static Message of(PublicMaterialRef reference, List<MessageContent> content) {
            return new Message(reference, content);
        }

        /**
         * Returns the exact typed reference associated with this decoded message content.
         *
         * @return the exact typed reference associated with this decoded message content
         */
        public PublicMaterialRef reference() {
            return reference;
        }

        /**
         * Returns the decoded message content.
         *
         * @return the decoded message content
         */
        public List<MessageContent> content() {
            return content;
        }
    }

    /**
     * Decoded tool-result payload paired with its typed material reference.
     */
    final class ToolResult implements PublicContent {
        private final PublicMaterialRef reference;
        private final ToolResultPayload payload;

        private ToolResult(PublicMaterialRef reference, ToolResultPayload payload) {
            this.reference = check(reference, PublicMaterialRef.Kind.TOOL_RESULT);
            this.payload = Objects.requireNonNull(payload, "payload");
        }

        /**
         * Creates a tool-result payload branch after checking the reference kind.
         *
         * @param reference reference declaring TOOL_RESULT material
         * @param payload decoded structured tool-result payload
         * @return immutable decoded branch; this does not verify material bytes
         */
        public static ToolResult of(PublicMaterialRef reference, ToolResultPayload payload) {
            return new ToolResult(reference, payload);
        }

        /**
         * Returns the exact typed reference associated with this decoded tool-result payload.
         *
         * @return the exact typed reference associated with this decoded tool-result payload
         */
        public PublicMaterialRef reference() {
            return reference;
        }

        /**
         * Returns the decoded tool-result payload.
         *
         * @return the decoded tool-result payload
         */
        public ToolResultPayload payload() {
            return payload;
        }
    }

    /**
     * Decoded artifact descriptor paired with its typed material reference.
     */
    final class Artifact implements PublicContent {
        private final PublicMaterialRef reference;
        private final ArtifactDescriptor descriptor;

        private Artifact(PublicMaterialRef reference, ArtifactDescriptor descriptor) {
            this.reference = check(reference, PublicMaterialRef.Kind.ARTIFACT_DESCRIPTOR);
            this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        }

        /**
         * Creates a artifact descriptor branch after checking the reference kind.
         *
         * @param reference reference declaring ARTIFACT_DESCRIPTOR material
         * @param descriptor decoded descriptor; its locator is not fetched by construction
         * @return immutable decoded branch; this does not verify material bytes
         */
        public static Artifact of(PublicMaterialRef reference, ArtifactDescriptor descriptor) {
            return new Artifact(reference, descriptor);
        }

        /**
         * Returns the exact typed reference associated with this decoded artifact descriptor.
         *
         * @return the exact typed reference associated with this decoded artifact descriptor
         */
        public PublicMaterialRef reference() {
            return reference;
        }

        /**
         * Returns the decoded artifact descriptor.
         *
         * @return the decoded artifact descriptor
         */
        public ArtifactDescriptor descriptor() {
            return descriptor;
        }
    }

    /**
     * Decoded prepared-call disclosure view paired with its typed material reference.
     */
    final class PreparedCall implements PublicContent {
        private final PublicMaterialRef reference;
        private final PreparedOperationView view;

        private PreparedCall(PublicMaterialRef reference, PreparedOperationView view) {
            this.reference = check(reference, PublicMaterialRef.Kind.PREPARED_CALL_VIEW);
            this.view = Objects.requireNonNull(view, "view");
        }

        /**
         * Creates a prepared-call disclosure view branch after checking the reference kind.
         *
         * @param reference reference declaring PREPARED_CALL_VIEW material
         * @param view decoded structural view; approval still targets its original prepared call
         * @return immutable decoded branch; this does not verify material bytes
         */
        public static PreparedCall of(PublicMaterialRef reference, PreparedOperationView view) {
            return new PreparedCall(reference, view);
        }

        /**
         * Returns the exact typed reference associated with this decoded prepared-call disclosure view.
         *
         * @return the exact typed reference associated with this decoded prepared-call disclosure view
         */
        public PublicMaterialRef reference() {
            return reference;
        }

        /**
         * Returns the decoded prepared-call disclosure view.
         *
         * @return the decoded prepared-call disclosure view
         */
        public PreparedOperationView view() {
            return view;
        }
    }

    /**
     * Decoded effect-evidence declaration paired with its typed material reference.
     */
    final class EffectEvidence implements PublicContent {
        private final PublicMaterialRef reference;
        private final io.github.ohyusu.longo.api.session.EffectEvidence evidence;

        private EffectEvidence(PublicMaterialRef reference,
                io.github.ohyusu.longo.api.session.EffectEvidence evidence) {
            this.reference = check(reference, PublicMaterialRef.Kind.EFFECT_EVIDENCE);
            this.evidence = Objects.requireNonNull(evidence, "evidence");
        }

        /**
         * Creates a effect-evidence declaration branch after checking the reference kind.
         *
         * @param reference reference declaring EFFECT_EVIDENCE material
         * @param evidence decoded declaration with its own knowledge and source references
         * @return immutable decoded branch; this does not verify material bytes
         */
        public static EffectEvidence of(PublicMaterialRef reference,
                io.github.ohyusu.longo.api.session.EffectEvidence evidence) {
            return new EffectEvidence(reference, evidence);
        }

        /**
         * Returns the exact typed reference associated with this decoded effect-evidence declaration.
         *
         * @return the exact typed reference associated with this decoded effect-evidence declaration
         */
        public PublicMaterialRef reference() {
            return reference;
        }

        /**
         * Returns the decoded effect-evidence declaration.
         *
         * @return the decoded effect-evidence declaration
         */
        public io.github.ohyusu.longo.api.session.EffectEvidence evidence() {
            return evidence;
        }
    }

    private static PublicMaterialRef check(PublicMaterialRef reference, PublicMaterialRef.Kind kind) {
        if (Objects.requireNonNull(reference, "reference").kind() != kind) {
            throw new IllegalArgumentException("Content kind mismatch");
        }
        return reference;
    }
}
