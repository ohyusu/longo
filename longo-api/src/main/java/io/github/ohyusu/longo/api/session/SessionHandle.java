package io.github.ohyusu.longo.api.session;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Borrowed Session view. Closing this handle detaches locally and never cancels, seals or deletes business work.
 */
public interface SessionHandle extends AutoCloseable {
    /**
     * Admits bounded preparation under the original command key; acceptance is not adoption.
     * A supported implementation still applies its current authority and profile requirements.
     *
     * @param request exact bounded preparation intent, including its original source revisions and policy
     * @param key original caller-selected command key retained for lookup or explicit retry
     * @return stage classifying preparation admission; the default implementation fails as unsupported
     */
    default CompletionStage<CommandReply<CommandReceipt.ContextWorkAccepted>> prepareContext(ContextPreparationRequest request, CommandKey key) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("REQUIRED_GUARANTEE_UNSUPPORTED"));
    }
    /**
     * Reads original operation facts under current disclosure permission.
     * Reading does not admit a replacement preparation or adopt its candidate.
     *
     * @param preparation exact original Context preparation command reference
     * @return stage yielding original work facts; the default implementation fails as unsupported
     */
    default CompletionStage<ContextWorkResponse> contextWork(CommandRef preparation) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("REQUIRED_GUARANTEE_UNSUPPORTED"));
    }
    /**
     * Requests cancellation without claiming remote work did not occur.
     * Acceptance is separate from the original operation's final adoption and effects.
     *
     * @param preparation exact original preparation command to target
     * @param key original caller-selected cancellation-command key
     * @return stage classifying cancellation admission; the default implementation fails as unsupported
     */
    default CompletionStage<CommandReply<CommandReceipt.ContextWorkTargeted>> cancelContextWork(CommandRef preparation, CommandKey key) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("REQUIRED_GUARANTEE_UNSUPPORTED"));
    }
    /**
     * Reads current revisions without starting a preparation.
     *
     * @return stage yielding Context and committed-history revisions at an authorized cut; the default implementation fails as unsupported
     */
    default CompletionStage<ContextStateResponse> contextState() {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("REQUIRED_GUARANTEE_UNSUPPORTED"));
    }

    /**
     * Contributes an explicit Memory claim or conditional correction under its original command key.
     * The declared claim kind is not proof of truth or a grant of source permission.
     *
     * @param request exact claim assertion, source references and optional expected claim revision
     * @param key original caller-selected contribution-command key
     * @return stage classifying the contribution and identifying any committed claim; the default implementation fails as unsupported
     */
    default CompletionStage<CommandReply<CommandReceipt.MemoryClaimCommitted>> contributeMemory(MemoryWriteRequest request,CommandKey key){return CompletableFuture.failedFuture(new UnsupportedOperationException("Memory not supported"));}
    /**
     * Requests permanent revocation of one source's Memory use.
     * Original conversation and business-effect facts remain retained.
     *
     * @param request exact Memory scope, original source identity and expected source revision
     * @param key original caller-selected revocation-command key
     * @return stage classifying revocation of that source; the default implementation fails as unsupported
     */
    default CompletionStage<CommandReply<CommandReceipt.MemorySourceRevoked>> revokeMemorySource(MemoryRevokeRequest request,CommandKey key){return CompletableFuture.failedFuture(new UnsupportedOperationException("Memory not supported"));}
    /**
     * Reads the Memory scope observation available to this Session without admitting a write.
     *
     * @return stage yielding the authorized scope observation; the default implementation fails as unsupported
     */
    default CompletionStage<MemoryScopeResponse> memory(){return CompletableFuture.failedFuture(new UnsupportedOperationException("Memory not supported"));}

    /**
     * Returns the complete Session identity retained by this borrowed handle.
     *
     * @return exact Session reference
     */
    SessionRef ref();

    /**
     * Reads current configuration without admitting work or retaining a Session snapshot.
     *
     * @return stage yielding configuration at an explicit authorized read cut
     */
    CompletionStage<SessionConfigurationResponse> configuration();

    /**
     * Requests an atomic default-limit update for later SUBMIT admissions.
     *
     * <p>Already admitted Turns retain their original configuration. Acceptance of the
     * command and observation of current configuration are distinct facts.</p>
     *
     * @param request conditional changes against the expected configuration revision
     * @param key original caller-selected command key
     * @return stage classifying update admission
     */
    CompletionStage<CommandReply<CommandReceipt.SessionUpdated>> updateSession(UpdateSessionRequest request, CommandKey key);

    /**
     * Submits the exact ordered input and optional history, configuration and deadline intent.
     *
     * <p>An accepted receipt identifies a Turn; it does not establish binding,
     * execution, successful verification, delivery or effects.</p>
     *
     * @param request immutable input intent to admit
     * @param key original caller-selected command key
     * @return stage classifying submission admission
     */
    CompletionStage<CommandReply<CommandReceipt.TurnAccepted>> submit(SubmitRequest request, CommandKey key);

    /**
     * Requests one USER pause cause for the target Turn.
     *
     * <p>Acceptance and ordinary-admission settlement are separate facts; inspect
     * {@link #pauseState(TurnRef)} for the current gate and source.</p>
     *
     * @param target complete Turn identity within this Session
     * @param request USER pause intent
     * @param key original caller-selected command key
     * @return stage classifying pause-command admission
     */
    CompletionStage<CommandReply<CommandReceipt.PauseCauseTargeted>> pauseTurn(TurnRef target, PauseTurnRequest request, CommandKey key);

    /**
     * Requests release of only the referenced pause cause.
     *
     * <p>Current permission and the original actor still apply. Other causes and a
     * stopping or terminal state are not cleared by this command.</p>
     *
     * @param target complete Turn identity within this Session
     * @param request exact cause-release intent
     * @param key original caller-selected command key
     * @return stage classifying resume-command admission
     */
    CompletionStage<CommandReply<CommandReceipt.PauseCauseTargeted>> resumeTurn(TurnRef target, ResumeTurnRequest request, CommandKey key);

    /**
     * Reads the Turn's ordinary-admission gate, active causes and source fingerprint.
     *
     * @param target complete Turn identity within this Session
     * @return stage yielding pause state without admitting a control command
     */
    CompletionStage<TurnPauseResponse> pauseState(TurnRef target);

    /**
     * Requests cancellation of the target Turn.
     *
     * <p>Command acceptance does not prove terminal adoption and does not undo an
     * already applied business effect.</p>
     *
     * @param target complete Turn identity within this Session
     * @param key original caller-selected command key
     * @return stage classifying cancellation admission
     */
    CompletionStage<CommandReply<CommandReceipt.TurnTargeted>> cancelTurn(TurnRef target, CommandKey key);

    /**
     * Responds to the exact interaction revision and, for approval, original PreparedCall.
     *
     * <p>Acceptance is separate from control adoption and effect execution.</p>
     *
     * @param target complete interaction identity within this Session
     * @param request conditional approval or rejection intent
     * @param key original caller-selected command key
     * @return stage classifying response admission
     */
    CompletionStage<CommandReply<CommandReceipt.InteractionTargeted>> respond(InteractionRef target,
            RespondRequest request, CommandKey key);

    /**
     * Requests the Session boundary that closes admission of new work.
     *
     * <p>The command receipt does not imply termination of already admitted Turns.</p>
     *
     * @param key original caller-selected command key
     * @return stage classifying the boundary command's admission
     */
    CompletionStage<CommandReply<CommandReceipt.SessionBoundaryTargeted>> closeNewWork(CommandKey key);

    /**
     * Requests the sealed command boundary for this Session.
     *
     * <p>Observe the boundary separately from its original admission receipt; this
     * operation is unrelated to local handle disposal.</p>
     *
     * @param key original caller-selected command key
     * @return stage classifying the seal command's admission
     */
    CompletionStage<CommandReply<CommandReceipt.SessionBoundaryTargeted>> sealCommands(CommandKey key);

    /**
     * Looks up an original command using its preserved key in this Session's scope.
     *
     * <p>Absence is limited to the returned read cut and receipt coverage. A read
     * failure never rewrites earlier admission knowledge.</p>
     *
     * @param key original key used for the command
     * @return stage yielding the command lookup observation
     */
    CompletionStage<CommandLookup> command(CommandKey key);

    /**
     * Reads the target Turn at an explicit authority cut.
     *
     * @param target complete Turn identity within this Session
     * @return stage yielding an immutable Turn observation
     */
    CompletionStage<TurnResponse> turn(TurnRef target);

    /**
     * Reads a bounded current model text preview under the original Turn's current read authority.
     * Implementations without a transient observation owner still authorize the Turn before
     * returning no preview. Observation closure is never final-result or cancellation proof.
     * @param target complete original Turn identity
     * @return optional current text prefix; detaching this observation never cancels execution
     */
    default CompletionStage<ModelProgressResponse> modelProgress(TurnRef target) {
        return turn(target).thenApply(value -> ModelProgressResponse.unavailable(value.turn().turnRef()));
    }

    /**
     * Reads the target interaction without making an approval or rejection decision.
     *
     * @param target complete interaction identity within this Session
     * @return stage yielding the interaction observation
     */
    CompletionStage<InteractionResponse> interaction(InteractionRef target);

    /**
     * Reads an output page associated with the cursor's fixed collection and cut.
     *
     * @param cursor cursor obtained from the original Turn observation or preceding page
     * @param page requested page bound
     * @return stage yielding outputs in authority-supplied order
     */
    CompletionStage<OutputPage> outputs(OutputCursor cursor, PageReadLimits page);

    /**
     * Reads an effect page associated with the cursor's fixed collection and cut.
     *
     * <p>Unknown effect knowledge remains unknown; reading a page is not a business dispatch.</p>
     *
     * @param cursor cursor obtained from the original Turn observation or preceding page
     * @param page requested page bound
     * @return stage yielding immutable effect observations
     */
    CompletionStage<EffectPage> effects(EffectCursor cursor, PageReadLimits page);

    /**
     * Reads bounded public material of the expected kind and identity.
     *
     * <p>A reference alone grants no disclosure permission; current authorization
     * still governs the read.</p>
     *
     * @param ref typed content identity to read
     * @param options explicit content-read limits
     * @return stage yielding the validated public material
     */
    CompletionStage<PublicContent> content(PublicMaterialRef ref, ContentReadOptions options);

    /**
     * Obtains an immutable Session snapshot manifest with fixed collections and a tail cursor.
     *
     * <p>Retention and expiry do not grant future disclosure authority.</p>
     *
     * @return stage yielding the manifest at its declared read cut
     */
    CompletionStage<SessionSnapshot> snapshot();

    /**
     * Reads a page bound to the original Session snapshot, collection and full cut.
     *
     * @param page page reference derived from that snapshot or a validated predecessor page
     * @return stage yielding the associated immutable page
     */
    CompletionStage<SnapshotPage> snapshotPage(SnapshotPageRef page);

    /**
     * Reads an event page after the cursor's observed sequence boundary.
     *
     * @param cursor cursor preserving Session and disclosure-view provenance
     * @param page requested page bound
     * @return stage yielding ordered events and the next continuation
     */
    CompletionStage<EventPage> events(EventCursor cursor, PageReadLimits page);

    /**
     * Admits required child work under this original parent Turn; child admission is observed separately.
     *
     * @param parentTurn complete original parent Turn identity in this Session
     * @param request exact child destination and submission intent
     * @param key original parent-side child-work command key
     * @return stage classifying parent-side work admission; the default implementation fails as unsupported
     */
    default CompletionStage<CommandReply<CommandReceipt.ChildWorkAccepted>> submitChild(TurnRef parentTurn, ChildSubmitRequest request, CommandKey key) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("REQUIRED_GUARANTEE_UNSUPPORTED"));
    }
    /**
     * Reads one original child work command without applying it.
     *
     * @param originalChildCommand exact original parent-side child-work command reference
     * @return stage yielding original child-work facts; the default implementation fails as unsupported
     */
    default CompletionStage<ChildWorkResponse> childWork(CommandRef originalChildCommand) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("REQUIRED_GUARANTEE_UNSUPPORTED"));
    }
    /**
     * Targets exact unresolved work for explicit non-success disposition. Acceptance is not physical stop.
     *
     * @param parentTurn complete original parent Turn identity in this Session
     * @param request expected work revision and exact unresolved members to settle
     * @param key original caller-selected settlement-command key
     * @return stage classifying the targeted settlement; the default implementation fails as unsupported
     */
    default CompletionStage<CommandReply<CommandReceipt.ChildWorkTargeted>> settleChildWork(TurnRef parentTurn, ChildSettlementRequest request, CommandKey key) {
        return CompletableFuture.failedFuture(new UnsupportedOperationException("REQUIRED_GUARANTEE_UNSUPPORTED"));
    }

    /**
     * Detaches this borrowed handle locally without cancelling, sealing or deleting business work.
     */
    @Override
    void close();
}
