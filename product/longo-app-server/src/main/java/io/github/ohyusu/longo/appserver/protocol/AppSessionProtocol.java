package io.github.ohyusu.longo.appserver.protocol;

import java.util.List;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocol.*;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits.*;
import static io.github.ohyusu.longo.appserver.protocol.AppProtocolValues.*;

/** Original Session authority transport records; wire names are generated with AppProtocol. */
public final class AppSessionProtocol {
    private AppSessionProtocol() {}

    /** Discover the configured original Session authority without opening a task or model. */
    public record SessionAuthorityParams() {}
    public record SessionAuthorityInfo(boolean available, String mode, String intentVersion,
            Map<String, Object> defaultCreateRequest) {
        public SessionAuthorityInfo {
            defaultCreateRequest = SessionAuthorityValues.object(defaultCreateRequest);
            if (available) {
                if (!Set.of("MANAGED", "EPHEMERAL_DEVELOPMENT").contains(mode)
                        || !intentVersion.equals("cfa.command-intent/1")) throw new IllegalArgumentException("Session authority declaration");
            } else if (!mode.equals("UNAVAILABLE") || !intentVersion.isEmpty() || !defaultCreateRequest.isEmpty())
                throw new IllegalArgumentException("Unavailable Session authority declaration");
        }
        @Override public String toString() { return "SessionAuthorityInfo[redacted]"; }
    }
    /** Request is interpreted only by the exact original S1 CREATE reader, with the Host's trusted actor. */
    public record SessionCreateParams(String parentScope, String commandKey, String intentVersion,
            Map<String, Object> request, boolean retryOriginal) {
        public SessionCreateParams {
            SessionAuthorityValues.scope(parentScope); SessionAuthorityValues.key(commandKey);
            SessionAuthorityValues.version(intentVersion); request = SessionAuthorityValues.object(request);
        }
        @Override public String toString() { return "SessionCreateParams[redacted]"; }
    }
    /** Full original target and exact S1 SUBMIT request; no caller-selected execution path. */
    public record SessionSubmitParams(String scope, String sessionId, String commandKey, String intentVersion,
            Map<String, Object> request, boolean retryOriginal) {
        public SessionSubmitParams {
            SessionAuthorityValues.session(scope, sessionId); SessionAuthorityValues.key(commandKey);
            SessionAuthorityValues.version(intentVersion); request = SessionAuthorityValues.object(request);
        }
        @Override public String toString() { return "SessionSubmitParams[redacted]"; }
    }
    public record TurnCancelParams(String scope, String sessionId, String turnId, String commandKey,
            String intentVersion, boolean retryOriginal) {
        public TurnCancelParams {
            SessionAuthorityValues.turn(scope, sessionId, turnId); SessionAuthorityValues.key(commandKey);
            SessionAuthorityValues.version(intentVersion);
        }
        @Override public String toString() { return "TurnCancelParams[redacted]"; }
    }
    /** Exact S1 PAUSE body; command acceptance does not establish an observed paused gate. */
    public record TurnPauseParams(String scope, String sessionId, String turnId, String commandKey,
            String intentVersion, Map<String, Object> request, boolean retryOriginal) {
        public TurnPauseParams {
            SessionAuthorityValues.turn(scope, sessionId, turnId); SessionAuthorityValues.key(commandKey);
            SessionAuthorityValues.version(intentVersion); request = SessionAuthorityValues.object(request);
        }
        @Override public String toString() { return "TurnPauseParams[redacted]"; }
    }
    /** Exact S1 RESUME body, releasing only the retained original pause cause. */
    public record TurnResumeParams(String scope, String sessionId, String turnId, String commandKey,
            String intentVersion, Map<String, Object> request, boolean retryOriginal) {
        public TurnResumeParams {
            SessionAuthorityValues.turn(scope, sessionId, turnId); SessionAuthorityValues.key(commandKey);
            SessionAuthorityValues.version(intentVersion); request = SessionAuthorityValues.object(request);
        }
        @Override public String toString() { return "TurnResumeParams[redacted]"; }
    }
    /** Exact S1 RESPOND body, retaining expectedRevision and original prepared digest or rejection reason. */
    public record InteractionRespondParams(String scope, String sessionId, String turnId, String interactionId,
            String commandKey, String intentVersion, Map<String, Object> request, boolean retryOriginal) {
        public InteractionRespondParams {
            SessionAuthorityValues.interaction(scope, sessionId, turnId, interactionId); SessionAuthorityValues.key(commandKey);
            SessionAuthorityValues.version(intentVersion); request = SessionAuthorityValues.object(request);
        }
        @Override public String toString() { return "InteractionRespondParams[redacted]"; }
    }
    public enum SessionWorkspaceReadinessState { READY, NOT_READY, WAITING_FOR_CAPACITY, UNKNOWN }
    public enum SessionWorkspacePreparationFailureReason { VOLUME_SPACE_BUDGET_EXCEEDED, PREPARATION_FAILED }
    /** A current original preparation attempt was settled with a failed result; no retry permission is implied. */
    public record SessionWorkspacePreparationFailure(String operationId, String attemptId,
            SessionWorkspacePreparationFailureReason reasonCode) {
        public SessionWorkspacePreparationFailure {
            if (!java.util.UUID.fromString(operationId).toString().equals(operationId)
                    || !java.util.UUID.fromString(attemptId).toString().equals(attemptId))
                throw new IllegalArgumentException("Preparation failure requires canonical original UUIDs");
            Objects.requireNonNull(reasonCode);
        }
        @Override public String toString() { return "SessionWorkspacePreparationFailure[redacted]"; }
    }
    /** Current workspace observation; an absent failure is not proof of progress, and READY is not execution permission. */
    public record SessionWorkspaceReadinessResult(String scope, String sessionId, SessionWorkspaceReadinessState state,
            List<SessionWorkspacePreparationFailure> preparationFailure) {
        public SessionWorkspaceReadinessResult {
            SessionAuthorityValues.session(scope, sessionId); Objects.requireNonNull(state);
            preparationFailure = List.copyOf(preparationFailure);
            if (preparationFailure.size() > 1 || !preparationFailure.isEmpty() && state != SessionWorkspaceReadinessState.NOT_READY)
                throw new IllegalArgumentException("Preparation failure requires one settled NOT_READY observation");
        }
        public SessionWorkspaceReadinessResult(String scope, String sessionId, SessionWorkspaceReadinessState state) {
            this(scope, sessionId, state, List.of());
        }
        @Override public String toString() { return "SessionWorkspaceReadinessResult[redacted]"; }
    }
    public record SessionTargetParams(String scope, String sessionId) {
        public SessionTargetParams { SessionAuthorityValues.session(scope, sessionId); }
        @Override public String toString() { return "SessionTargetParams[redacted]"; }
    }
    public record SessionWorkspaceReviewFile(String path,String baselineDigest,String currentDigest,int additions,int deletions,String patch) {
        public SessionWorkspaceReviewFile {
            path = relativePath(path);
            if (path.indexOf('\\') >= 0 || !java.nio.file.Path.of(path).normalize().toString().equals(path)
                    || path.equals(".")) throw new IllegalArgumentException("Review path must be normalized and relative");
            SessionWorkspaceValues.fileDigest(baselineDigest); SessionWorkspaceValues.fileDigest(currentDigest);
            if (baselineDigest.equals(currentDigest) || additions < -1 || deletions < -1
                    || (additions == -1) != (deletions == -1)) throw new IllegalArgumentException("Invalid review change");
            Objects.requireNonNull(patch);
            if (patch.getBytes(StandardCharsets.UTF_8).length > 262144) throw new IllegalArgumentException("Review patch exceeds bound");
        }
        @Override public String toString() { return "SessionWorkspaceReviewFile[redacted]"; }
    }
    /** Session base-to-current workspace review; this is never a per-Turn diff. */
    public record SessionWorkspaceReviewResult(String scope,String sessionId,String reviewRef,String baseCommit,
            String workspaceDigest,List<SessionWorkspaceReviewFile> files,SessionWorkspaceVerification verification) {
        public SessionWorkspaceReviewResult {
            SessionAuthorityValues.session(scope,sessionId); SessionWorkspaceValues.reference(reviewRef);
            baseCommit = gitOid(baseCommit,"baseCommit"); workspaceDigest = sha256(workspaceDigest,"workspaceDigest");
            files=List.copyOf(files);
            if (files.size() > MAX_GIT_DELIVERY_FILES || files.stream().map(SessionWorkspaceReviewFile::path).distinct().count() != files.size()
                    || files.stream().mapToLong(file -> file.patch().getBytes(StandardCharsets.UTF_8).length).sum() > 524288)
                throw new IllegalArgumentException("Review exceeds bounded file projection");
            Objects.requireNonNull(verification);
        }
        @Override public String toString() { return "SessionWorkspaceReviewResult[redacted]"; }
    }
    public record SessionDeliveryPreviewParams(String scope,String sessionId,String reviewRef) {
        public SessionDeliveryPreviewParams { SessionAuthorityValues.session(scope,sessionId);io.github.ohyusu.longo.api.wire.WireScalars.digest(reviewRef,"reviewRef"); }
    }
    public record SessionDeliveryCommitParams(String scope,String sessionId,String reviewRef,String operationId,
            String expectedHeadOid,String expectedTreeOid,String previewDigest,String message) {
        public SessionDeliveryCommitParams {
            SessionAuthorityValues.session(scope,sessionId);io.github.ohyusu.longo.api.wire.WireScalars.digest(reviewRef,"reviewRef");
            operationId=gitOperationId(operationId); expectedHeadOid=gitOid(expectedHeadOid,"expectedHeadOid");
            expectedTreeOid=gitOid(expectedTreeOid,"expectedTreeOid"); previewDigest=optionalSha256(previewDigest,"previewDigest");
            message=taskBriefText(message,"message",8192,false);
        }
        @Override public String toString() { return "SessionDeliveryCommitParams[redacted]"; }
    }
    public enum SessionWorkspaceVerificationStatus { VERIFIED, UNAVAILABLE }
    /** Only public references to the original qualified command; never its private execution material. */
    public record SessionWorkspaceVerification(SessionWorkspaceVerificationStatus status,String kind,String commandDigest,
            String turnId,String executionId,String preparedCallRef,String reasonCode) {
        public SessionWorkspaceVerification {
            Objects.requireNonNull(status); kind=displayText(kind,"kind",128,true);
            commandDigest=optionalSha256(commandDigest,"commandDigest");
            turnId=SessionWorkspaceValues.optionalReference(turnId,"turnId");
            executionId=SessionWorkspaceValues.optionalReference(executionId,"executionId");
            Objects.requireNonNull(preparedCallRef);
            if(!preparedCallRef.isEmpty()) SessionWorkspaceValues.reference(preparedCallRef);
            reasonCode=displayText(reasonCode,"reasonCode",128,true);
            if(status==SessionWorkspaceVerificationStatus.VERIFIED
                    ? kind.isEmpty()||commandDigest.isEmpty()||turnId.isEmpty()||executionId.isEmpty()||preparedCallRef.isEmpty()||!reasonCode.isEmpty()
                    : !kind.isEmpty()||!commandDigest.isEmpty()||!turnId.isEmpty()||!executionId.isEmpty()||!preparedCallRef.isEmpty()||reasonCode.isEmpty())
                throw new IllegalArgumentException("Invalid Session verification facts");
        }
    }
    /** Public receipt identity uses the original Session and content-addressed review. */
    public record SessionDeliveryReceipt(String scope,String sessionId,String reviewRef,String operationId,String commitOid,
            String parentOid,String treeOid,String branch,String message,String committedAt) {
        public SessionDeliveryReceipt {
            SessionAuthorityValues.session(scope,sessionId);SessionWorkspaceValues.reference(reviewRef);
            operationId=gitOperationId(operationId);commitOid=gitOid(commitOid,"commitOid");parentOid=gitOid(parentOid,"parentOid");
            treeOid=gitOid(treeOid,"treeOid");branch=displayText(branch,"branch",512,false);
            message=taskBriefText(message,"message",8192,false);committedAt=instant(committedAt,"committedAt");
        }
    }
    public record SessionDeliveryPreviewResult(String scope,String sessionId,String reviewRef,GitDeliveryPreviewOutcome outcome,
            String branch,String headOid,String treeOid,String previewDigest,String suggestedMessage,String verificationKind,
            List<GitDeliveryFile> files,List<SessionDeliveryReceipt> receipt,String reasonCode,String explanation,
            GitTargetHandoff targetHandoff,GitTargetVerification targetVerification,boolean deliveryComplete) {
        public SessionDeliveryPreviewResult {
            SessionAuthorityValues.session(scope,sessionId);SessionWorkspaceValues.reference(reviewRef);Objects.requireNonNull(outcome);
            branch=displayText(branch,"branch",512,true);headOid=optionalGitOid(headOid,"headOid");treeOid=optionalGitOid(treeOid,"treeOid");
            previewDigest=optionalSha256(previewDigest,"previewDigest");
            suggestedMessage=taskBriefText(suggestedMessage,"suggestedMessage",8192,outcome!=GitDeliveryPreviewOutcome.READY);
            verificationKind=displayText(verificationKind,"verificationKind",128,true);files=gitDeliveryFiles(files);receipt=List.copyOf(receipt);
            reasonCode=displayText(reasonCode,"reasonCode",128,outcome!=GitDeliveryPreviewOutcome.UNAVAILABLE);
            explanation=displayText(explanation,"explanation",1024,outcome!=GitDeliveryPreviewOutcome.UNAVAILABLE);
            boolean ready=outcome==GitDeliveryPreviewOutcome.READY,committed=outcome==GitDeliveryPreviewOutcome.ALREADY_COMMITTED;
            if(ready!=(!branch.isEmpty()&&!headOid.isEmpty()&&!treeOid.isEmpty()&&!previewDigest.isEmpty()&&!suggestedMessage.isEmpty()&&!verificationKind.isEmpty()&&!files.isEmpty())
                    ||ready&&(!receipt.isEmpty()||!reasonCode.isEmpty()||!explanation.isEmpty())||committed!=(receipt.size()==1)
                    ||!ready&&(!branch.isEmpty()||!headOid.isEmpty()||!treeOid.isEmpty()||!previewDigest.isEmpty()||!suggestedMessage.isEmpty()||!verificationKind.isEmpty()||!files.isEmpty())
                    ||committed&&(!reasonCode.isEmpty()||!explanation.isEmpty())
                    ||outcome==GitDeliveryPreviewOutcome.UNAVAILABLE&&(!receipt.isEmpty()||reasonCode.isEmpty()||explanation.isEmpty()))
                throw new IllegalArgumentException("Invalid Session preview facts");
            SessionWorkspaceValues.target(scope,sessionId,reviewRef,receipt,targetHandoff,targetVerification,deliveryComplete);
        }
    }
    public record SessionDeliveryCommitResult(String scope,String sessionId,String reviewRef,GitDeliveryCommitOutcome outcome,
            String operationId,String currentHeadOid,List<SessionDeliveryReceipt> receipt,String reasonCode,String explanation,
            GitTargetHandoff targetHandoff,GitTargetVerification targetVerification,boolean deliveryComplete) {
        public SessionDeliveryCommitResult {
            SessionAuthorityValues.session(scope,sessionId);SessionWorkspaceValues.reference(reviewRef);Objects.requireNonNull(outcome);
            operationId=gitOperationId(operationId);currentHeadOid=optionalGitOid(currentHeadOid,"currentHeadOid");receipt=List.copyOf(receipt);
            reasonCode=displayText(reasonCode,"reasonCode",128,receipt.size()==1);explanation=displayText(explanation,"explanation",1024,receipt.size()==1);
            boolean committed=outcome==GitDeliveryCommitOutcome.COMMITTED||outcome==GitDeliveryCommitOutcome.ALREADY_COMMITTED;
            if(committed!=(receipt.size()==1)||committed&&(!reasonCode.isEmpty()||!explanation.isEmpty())
                    ||!committed&&(reasonCode.isEmpty()||explanation.isEmpty())
                    ||receipt.size()==1&&!receipt.get(0).operationId().equals(operationId))
                throw new IllegalArgumentException("Invalid Session delivery facts");
            SessionWorkspaceValues.target(scope,sessionId,reviewRef,receipt,targetHandoff,targetVerification,deliveryComplete);
        }
    }
    public record TurnTargetParams(String scope, String sessionId, String turnId) {
        public TurnTargetParams { SessionAuthorityValues.turn(scope, sessionId, turnId); }
        @Override public String toString() { return "TurnTargetParams[redacted]"; }
    }
    public record InteractionTargetParams(String scope, String sessionId, String turnId, String interactionId) {
        public InteractionTargetParams { SessionAuthorityValues.interaction(scope, sessionId, turnId, interactionId); }
        @Override public String toString() { return "InteractionTargetParams[redacted]"; }
    }
    /** Original public approval view association; expectedRevision remains an exact decimal string. */
    public record InteractionPreparedViewParams(String scope, String sessionId, String turnId, String interactionId,
            String expectedRevision, String preparedCallRef, String preparedCallViewRef) {
        public InteractionPreparedViewParams {
            SessionAuthorityValues.interaction(scope, sessionId, turnId, interactionId);
            long revision = Long.parseLong(expectedRevision);
            if (revision < 1 || !Long.toString(revision).equals(expectedRevision)) throw new IllegalArgumentException("Interaction revision");
            io.github.ohyusu.longo.api.wire.WireScalars.digest(preparedCallRef, "preparedCallRef");
            io.github.ohyusu.longo.api.wire.WireScalars.digest(preparedCallViewRef, "preparedCallViewRef");
        }
        @Override public String toString() { return "InteractionPreparedViewParams[redacted]"; }
    }
    public record SessionCommandLookupParams(String scope, String sessionId, String commandKey) {
        public SessionCommandLookupParams { SessionAuthorityValues.session(scope, sessionId); SessionAuthorityValues.key(commandKey); }
        @Override public String toString() { return "SessionCommandLookupParams[redacted]"; }
    }
    public record SessionCreationLookupParams(String parentScope, String commandKey) {
        public SessionCreationLookupParams { SessionAuthorityValues.scope(parentScope); SessionAuthorityValues.key(commandKey); }
        @Override public String toString() { return "SessionCreationLookupParams[redacted]"; }
    }
    /** Original Turn observation and optional preceding page reconstruct the fixed-cut cursor without a second ledger. */
    public record SessionOutputsParams(Map<String, Object> originalTurn, Map<String, Object> previousPage,
            int maxItems, int maxBytes) {
        public SessionOutputsParams {
            originalTurn = SessionAuthorityValues.object(originalTurn); previousPage = SessionAuthorityValues.object(previousPage);
            if (maxItems < 1 || maxItems > 100 || maxBytes < 1 || maxBytes > MAX_FRAME_BYTES - 1024)
                throw new IllegalArgumentException("Session output receive bounds");
        }
        @Override public String toString() { return "SessionOutputsParams[redacted]"; }
    }
    /** Bounded output material read. The original authority checks current disclosure permission. */
    public record SessionContentParams(String scope, String sessionId, String kind, String contentRef,
            String byteLength, int maxBytes) {
        public SessionContentParams {
            SessionAuthorityValues.session(scope, sessionId);
            if (!java.util.Set.of("MESSAGE", "TOOL_RESULT", "ARTIFACT").contains(kind))
                throw new IllegalArgumentException("Session output material kind");
            io.github.ohyusu.longo.api.wire.WireScalars.digest(contentRef, "contentRef");
            long length = Long.parseLong(byteLength);
            if (length < 0 || !Long.toString(length).equals(byteLength))
                throw new IllegalArgumentException("Session output material byte length");
            if (maxBytes < 1 || maxBytes > MAX_FRAME_BYTES - 1024)
                throw new IllegalArgumentException("Session content receive bound");
        }
        @Override public String toString() { return "SessionContentParams[redacted]"; }
    }
    /** Names mirror the already classified CommandReply branches; declarations use the original canonical codecs. */
    public enum SessionCommandDisposition { ACCEPTED, REJECTED, ACCEPTANCE_UNCONFIRMED }
    public record SessionCommandResult(SessionCommandDisposition disposition, String scope, String commandKey,
            Map<String, Object> declaration, String unconfirmedReason, String projectionFailure) {
        public SessionCommandResult {
            Objects.requireNonNull(disposition); SessionAuthorityValues.scope(scope); SessionAuthorityValues.key(commandKey);
            declaration = SessionAuthorityValues.object(declaration);
            Objects.requireNonNull(unconfirmedReason); Objects.requireNonNull(projectionFailure);
            if (disposition == SessionCommandDisposition.ACCEPTANCE_UNCONFIRMED)
                io.github.ohyusu.longo.api.session.CommandReply.AcceptanceUnconfirmed.Reason.valueOf(unconfirmedReason);
            else if (!unconfirmedReason.isEmpty()) throw new IllegalArgumentException("Unexpected unconfirmed reason");
            if (disposition == SessionCommandDisposition.ACCEPTED && !declaration.containsKey("receipt"))
                throw new IllegalArgumentException("Missing original receipt");
            if (disposition == SessionCommandDisposition.REJECTED && !declaration.containsKey("error"))
                throw new IllegalArgumentException("Missing original rejection");
            projectionFailure = optionalText(projectionFailure, "projectionFailure", 256);
        }
        @Override public String toString() { return "SessionCommandResult[redacted]"; }
    }
    /** Exact canonical S1 observation or error declaration; it is never a Product-owned state snapshot. */
    public record SessionReadResult(Map<String, Object> declaration) {
        public SessionReadResult { declaration = SessionAuthorityValues.object(declaration); }
        @Override public String toString() { return "SessionReadResult[redacted]"; }
    }

}
