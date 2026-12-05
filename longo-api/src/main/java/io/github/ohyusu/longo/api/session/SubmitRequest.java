package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Immutable ordered input and exact optional history/config/deadline intent.
 */
public final class SubmitRequest {
    private final List<MessageContent> content;
    private final Optional<Map<String, String>> metadata;
    private final Optional<History> history;
    private final OptionalLong expectedConfigRevision;
    private final Optional<Instant> deadline;
    private final Optional<MemoryUse> memory;
    private final Optional<ContextUse> context;

    private SubmitRequest(List<MessageContent> content, Optional<Map<String, String>> metadata,
            Optional<History> history, OptionalLong revision, Optional<Instant> deadline) {
        this(content,metadata,history,revision,deadline,Optional.empty());
    }

    private SubmitRequest(List<MessageContent> content, Optional<Map<String,String>> metadata, Optional<History> history, OptionalLong revision, Optional<Instant> deadline, Optional<MemoryUse> memory) {
        this(content,metadata,history,revision,deadline,memory,Optional.empty());
    }
    private SubmitRequest(List<MessageContent> content, Optional<Map<String,String>> metadata, Optional<History> history, OptionalLong revision, Optional<Instant> deadline, Optional<MemoryUse> memory, Optional<ContextUse> context) {
        this.context=Objects.requireNonNull(context,"context");
        this.memory=Objects.requireNonNull(memory,"memory").filter(v->!v.claims().isEmpty());
        var input = new CommandIntentInput.UserInput(content, metadata);
        this.content = input.content();
        this.metadata = input.metadata();
        this.history = Objects.requireNonNull(history, "history");
        this.expectedConfigRevision = Objects.requireNonNull(revision, "revision");
        revision.ifPresent(n -> WireScalars.wideUInt(n, "revision"));
        this.deadline = Objects.requireNonNull(deadline, "deadline");
        deadline.ifPresent(WireScalars::microInstant);
    }

    /**
     * Creates an exact immutable submission intent while preserving ordered content.
     *
     * <p>Omitted options remain omitted; construction does not resolve server defaults,
     * select a history head, admit a Turn or establish permission.</p>
     *
     * @param content ordered user-input parts
     * @param metadata optional caller metadata, preserving absence separately from an empty map
     * @param history optional explicit committed-history selection policy
     * @param revision optional expected Session configuration revision
     * @param deadline optional absolute deadline with supported microsecond precision
     * @return validated immutable submission request
     */
    public static SubmitRequest of(List<MessageContent> content, Optional<Map<String, String>> metadata,
            Optional<History> history, OptionalLong revision, Optional<Instant> deadline) {
        return new SubmitRequest(content, metadata, history, revision, deadline);
    }

    /**
     * Creates a single text-part submission with all optional intent fields absent.
     *
     * @param text text content of the user input
     * @return immutable text submission request
     */
    public static SubmitRequest text(String text) {
        return of(List.of(MessageContent.text(text)), Optional.empty(), Optional.empty(), OptionalLong.empty(),
                Optional.empty());
    }

    /**
     * Returns the immutable user-input parts in their original order.
     *
     * @return ordered content list
     */
    public List<MessageContent> content() {
        return content;
    }

    /**
     * Returns the caller metadata without replacing absence by an empty map.
     *
     * @return optional immutable metadata
     */
    public Optional<Map<String, String>> metadata() {
        return metadata;
    }

    /**
     * Returns the explicit history policy when the caller supplied one.
     *
     * @return history intent, or empty for no explicit selection
     */
    public Optional<History> history() {
        return history;
    }

    /**
     * Returns the configuration revision expected at admission when specified.
     *
     * @return optional nonnegative configuration revision
     */
    public OptionalLong expectedConfigRevision() {
        return expectedConfigRevision;
    }

    /**
     * Returns the absolute deadline carried by the original intent.
     *
     * @return optional deadline timestamp
     */
    public Optional<Instant> deadline() {
        return deadline;
    }

    /**
     * Returns required exact Memory versions for this original Turn.
     *
     * @return the explicit Memory selection, or empty for NONE
     */
    public Optional<MemoryUse> memory(){return memory;}
    /**
     * Creates a new intent with the supplied exact Memory selection while preserving all other fields.
     * An empty claim selection is normalized to absence; later-use permission is checked separately.
     *
     * @param value non-null exact Memory selection
     * @return a new immutable submission with this Memory intent
     * @throws NullPointerException if value is null
     */
    public SubmitRequest withMemory(MemoryUse value){return new SubmitRequest(content,metadata,history,expectedConfigRevision,deadline,Optional.of(value),context);}
    /**
     * Creates a new intent with no required Memory claims and preserves all other fields.
     *
     * @return a new immutable submission whose Memory intent is absent
     */
    public SubmitRequest withoutMemory(){return new SubmitRequest(content,metadata,history,expectedConfigRevision,deadline,Optional.empty(),context);}

    /**
     * Returns the explicitly selected preparation candidate without resolving a newer candidate.
     *
     * @return the exact Context selection, or empty when none was requested
     */
    public Optional<ContextUse> context() { return context; }
    /**
     * Creates a new intent selecting one exact preparation candidate; it grants no adoption permit.
     *
     * @param value non-null original preparation/candidate selection
     * @return a new immutable submission preserving every other intent field
     * @throws NullPointerException if value is null
     */
    public SubmitRequest withContext(ContextUse value) { return new SubmitRequest(content,metadata,history,expectedConfigRevision,deadline,memory,Optional.of(value)); }
    /**
     * Creates a new intent without Context adoption while preserving its other original fields.
     *
     * @return a new immutable submission whose Context selection is absent
     */
    public SubmitRequest withoutContext() { return new SubmitRequest(content,metadata,history,expectedConfigRevision,deadline,memory,Optional.empty()); }

    @Override
    public String toString() {
        return "SubmitRequest[redacted]";
    }

    /**
     * An explicit committed-history selection intent for a submitted Turn.
     *
     * <p>Choosing a policy does not bind a running execution or establish that the
     * requested committed head exists.</p>
     */
    public static final class History {
        /**
         * Supported policies for choosing the Turn's committed-history input.
         */
        public enum Kind {
            /** Select the serial committed head when execution starts. */ SERIAL_COMMITTED_AT_START,
            /** Require the caller-supplied exact committed-history head. */ EXACT_COMMITTED_HEAD
        }

        private final Kind kind;
        private final OptionalLong head;

        private History(Kind kind, OptionalLong head) {
            this.kind = kind;
            this.head = head;
        }

        /**
         * Requests selection of the serial committed-history head at execution start.
         *
         * @return history intent without a caller-specified head
         */
        public static History serialCommittedAtStart() {
            return new History(Kind.SERIAL_COMMITTED_AT_START, OptionalLong.empty());
        }

        /**
         * Requests the exact nonnegative committed-history head supplied by the caller.
         *
         * @param head committed-history head to require
         * @return history intent carrying that exact head
         */
        public static History exactCommittedHead(long head) {
            return new History(Kind.EXACT_COMMITTED_HEAD, OptionalLong.of(WireScalars.wideUInt(head, "head")));
        }

        /**
         * Returns the explicit history-selection policy.
         *
         * @return history intent discriminator
         */
        public Kind kind() {
            return kind;
        }

        /**
         * Returns the caller-supplied head only for the exact-head policy.
         *
         * @return specified committed head, otherwise empty
         */
        public OptionalLong head() {
            return head;
        }
    }
}
