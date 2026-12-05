package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import java.util.Objects;
import java.util.Optional;

/**
 * Closed declaration of one command exchange. Public factories validate structural values only;
 * they do not verify the source, request fingerprint or authority. A trusted access implementation
 * performs those checks before returning a classified reply. No branch implies completed work or effects.
 *
 * @param <R> immutable receipt-result type expected for the requested command
 */
public sealed interface CommandReply<R extends CommandReceipt.Result>
        permits CommandReply.Accepted, CommandReply.Rejected, CommandReply.AcceptanceUnconfirmed {
    /**
     * Returns the original lookup identity retained for this command exchange.
     *
     * @return original scope and caller key, including when acceptance is unconfirmed
     */
    CommandLookupRef lookupRef();

    /**
     * An original receipt declaration. A trusted access implementation checks the request and configured authority.
     *
     * @param <R> expected immutable result branch contained in the original receipt
     */
    final class Accepted<R extends CommandReceipt.Result> implements CommandReply<R> {
        private final CommandLookupRef lookupRef;
        private final CommandReceipt receipt;
        private final R result;

        private Accepted(CommandLookupRef lookupRef, CommandReceipt receipt, Class<R> type) {
            this.lookupRef = Objects.requireNonNull(lookupRef, "lookupRef");
            this.receipt = Objects.requireNonNull(receipt, "receipt");
            if (!lookupRef.scope().equals(receipt.commandRef().scope())) {
                throw new IllegalArgumentException("Receipt scope mismatch");
            }
            this.result = Objects.requireNonNull(type, "type").cast(receipt.result());
        }

        /**
         * Creates an accepted reply after checking the receipt scope and result type.
         * Authentication and request-fingerprint checks remain the access implementation's responsibility.
         *
         * @param <R> expected receipt-result type
         * @param lookup original command lookup identity
         * @param receipt immutable original admission receipt
         * @param type runtime class of the expected result branch
         * @return structurally checked accepted reply
         */
        public static <R extends CommandReceipt.Result> Accepted<R> of(CommandLookupRef lookup, CommandReceipt receipt,
                Class<R> type) {
            return new Accepted<>(lookup, receipt, type);
        }

        /**
         * Returns the original command lookup identity.
         *
         * @return the original command lookup identity
         */
        public CommandLookupRef lookupRef() {
            return lookupRef;
        }

        /**
         * Returns the immutable original admission receipt.
         *
         * @return the immutable original admission receipt
         */
        public CommandReceipt receipt() {
            return receipt;
        }

        /**
         * Returns the original receipt result cast to the requested branch.
         *
         * @return the original receipt result cast to the requested branch
         */
        public R result() {
            return result;
        }

        @Override
        public String toString() {
            return "Accepted[redacted]";
        }
    }

    /**
     * A rejection declaration requiring negative-attempt or conflicting-key knowledge.
     * Construction does not authenticate it. A key conflict never erases the original command.
     *
     * @param <R> requested receipt-result type; this rejection carries no result
     */
    final class Rejected<R extends CommandReceipt.Result> implements CommandReply<R> {
        private final CommandLookupRef lookupRef;
        private final ErrorInfo error;

        private Rejected(CommandLookupRef lookup, ErrorInfo error) {
            this.lookupRef = Objects.requireNonNull(lookup, "lookup");
            this.error = Objects.requireNonNull(error, "error");
            if (error.admissionKnowledge() != ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT
                    && error.admissionKnowledge() != ErrorInfo.AdmissionKnowledge.KEY_OCCUPIED_BY_OTHER_INTENT) {
                throw new IllegalArgumentException("Rejection requires explicit attempt or conflicting-key knowledge");
            }
        }

        /**
         * Creates a rejection only for a declared non-accepted attempt or a key occupied by another intent.
         *
         * @param <R> requested receipt-result type
         * @param lookup unchanged original lookup scope and key
         * @param error error declaring NOT_ACCEPTED_THIS_ATTEMPT or KEY_OCCUPIED_BY_OTHER_INTENT
         * @return rejection declaration without an assigned result
         */
        public static <R extends CommandReceipt.Result> Rejected<R> of(CommandLookupRef lookup, ErrorInfo error) {
            return new Rejected<>(lookup, error);
        }

        /**
         * Returns the original lookup identity whose attempt was rejected.
         *
         * @return the original lookup identity whose attempt was rejected
         */
        public CommandLookupRef lookupRef() {
            return lookupRef;
        }

        /**
         * Returns the explicit rejection or conflicting-key declaration.
         *
         * @return the explicit rejection or conflicting-key declaration
         */
        public ErrorInfo error() {
            return error;
        }

        @Override
        public String toString() {
            return "Rejected[redacted]";
        }
    }

    /**
     * No verified admission decision; retain this original lookup and never infer a safe retry.
     *
     * @param <R> requested receipt-result type; no accepted result is established
     */
    final class AcceptanceUnconfirmed<R extends CommandReceipt.Result> implements CommandReply<R> {
        /**
         * Why this exchange could not establish a verified admission decision.
         */
        public enum Reason {
            /**
             * Transport did not establish a verified acceptance or rejection.
             */
            TRANSPORT,
            /**
             * The received reply could not be validated as an admission decision.
             */
            INVALID_REPLY,
            /**
             * The authority did not disclose the admission decision.
             */
            AUTHORITY_UNDISCLOSED,
            /**
             * The authority could not establish a definite admission decision.
             */
            AUTHORITY_UNDETERMINED,
            /**
             * The client closed before a verified admission decision was available.
             */
            CLIENT_CLOSED
        }

        private final CommandLookupRef lookupRef;
        private final Reason reason;
        private final Optional<ErrorInfo> declaration;

        private AcceptanceUnconfirmed(CommandLookupRef lookup, Reason reason, Optional<ErrorInfo> declaration) {
            this.lookupRef = Objects.requireNonNull(lookup, "lookup");
            this.reason = Objects.requireNonNull(reason, "reason");
            this.declaration = Objects.requireNonNull(declaration, "declaration");
        }

        /**
         * Retains an unresolved exchange without classifying it as rejected or authorizing a new attempt.
         *
         * @param <R> requested receipt-result type
         * @param lookup original lookup retained for later reconciliation
         * @param reason why admission remains unconfirmed
         * @param declaration optional error declaration, without converting it into a verified decision
         * @return unconfirmed-acceptance reply
         */
        public static <R extends CommandReceipt.Result> AcceptanceUnconfirmed<R> of(CommandLookupRef lookup,
                Reason reason, Optional<ErrorInfo> declaration) {
            return new AcceptanceUnconfirmed<>(lookup, reason, declaration);
        }

        /**
         * Returns the original lookup identity needed for reconciliation.
         *
         * @return the original lookup identity needed for reconciliation
         */
        public CommandLookupRef lookupRef() {
            return lookupRef;
        }

        /**
         * Returns the reason admission could not be confirmed.
         *
         * @return the reason admission could not be confirmed
         */
        public Reason reason() {
            return reason;
        }

        /**
         * Returns the optional error declaration accompanying the unresolved exchange.
         *
         * @return the optional error declaration accompanying the unresolved exchange
         */
        public Optional<ErrorInfo> errorDeclaration() {
            return declaration;
        }

        @Override
        public String toString() {
            return "AcceptanceUnconfirmed[redacted]";
        }
    }
}
