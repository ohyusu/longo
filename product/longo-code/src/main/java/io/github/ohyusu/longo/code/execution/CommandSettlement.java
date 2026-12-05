package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.workspace.WorkspaceEvidence;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import io.github.ohyusu.longo.api.tool.ToolResult;

/**
 * Explicit lifecycle facts for one command occurrence.
 */
public final class CommandSettlement {
    /** Original native occurrence and approved operation; syntax does not grant execution authority. @hidden */
    public record PreparedIdentity(String occurrenceDigest, String preparedCallRef, String commandDigest) {
        public PreparedIdentity {
            if (occurrenceDigest == null || !occurrenceDigest.matches("[a-f0-9]{64}")
                    || preparedCallRef == null || !preparedCallRef.matches("sha256:[a-f0-9]{64}")
                    || commandDigest == null || !commandDigest.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid prepared command identity");
        }
    }

    /** A retained original result and physical writer settlement are independent facts. @hidden */
    public record PreparedObservation(String occurrenceDigest, String preparedCallRef, String commandDigest,
            String checkpointState, Optional<ToolResult> result, boolean writerSettled) {
        public PreparedObservation {
            new PreparedIdentity(occurrenceDigest, preparedCallRef, commandDigest);
            Objects.requireNonNull(result);
            if (!Set.of("ABSENT", "STARTED", "FINISHED").contains(checkpointState)
                    || checkpointState.equals("FINISHED") != result.isPresent()
                    || !checkpointState.equals("FINISHED") && writerSettled)
                throw new IllegalArgumentException("Invalid prepared command observation");
        }
        public PreparedIdentity identity() { return new PreparedIdentity(occurrenceDigest, preparedCallRef, commandDigest); }
        @Override public String toString() { return "PreparedCommandObservation[" + checkpointState + "]"; }

        /** Restricted private checkpoint representation. Raw environment and stdin are never included. */
        public Map<String, Object> checkpointFields() {
            var value = new LinkedHashMap<String, Object>();
            value.put("schema", "compileflow-prepared-command/1");
            value.put("occurrenceDigest", occurrenceDigest);
            value.put("preparedCallRef", preparedCallRef);
            value.put("commandDigest", commandDigest);
            value.put("state", checkpointState);
            value.put("writerSettled", writerSettled);
            result.ifPresent(original -> {
                if (original.admission() != ToolResult.ResultAdmission.NOT_APPLICABLE)
                    throw new IllegalArgumentException("Command checkpoint precedes runtime result admission");
                var retained = new LinkedHashMap<String, Object>();
                retained.put("outcome", original.outcome().name());
                retained.put("disposition", original.disposition().name());
                retained.put("content", original.requireTextOnly());
                retained.put("errorCode", original.errorCode());
                retained.put("metadata", original.metadata());
                original.structuredJson().ifPresent(json -> retained.put("structuredJson", json));
                value.put("result", Map.copyOf(retained));
            });
            return Map.copyOf(value);
        }

        public static PreparedObservation read(Map<?, ?> value) {
            boolean finished = "FINISHED".equals(value.get("state"));
            var keys = new java.util.HashSet<>(Set.of("schema", "occurrenceDigest", "preparedCallRef", "commandDigest", "state", "writerSettled"));
            if (finished) keys.add("result");
            if (!value.keySet().equals(keys) || !"compileflow-prepared-command/1".equals(value.get("schema"))
                    || !(value.get("writerSettled") instanceof Boolean settled))
                throw new IllegalArgumentException("Invalid prepared command checkpoint");
            Optional<ToolResult> result = Optional.empty();
            if (finished) {
                if (!(value.get("result") instanceof Map<?, ?> retained)) throw new IllegalArgumentException("Missing command result");
                var resultKeys = new java.util.HashSet<>(Set.of("outcome", "disposition", "content", "errorCode", "metadata"));
                if (retained.containsKey("structuredJson")) resultKeys.add("structuredJson");
                if (!retained.keySet().equals(resultKeys) || !(retained.get("metadata") instanceof Map<?, ?> metadata))
                    throw new IllegalArgumentException("Invalid retained command result");
                var strings = new LinkedHashMap<String, String>();
                metadata.forEach((k, v) -> {
                    if (!(k instanceof String key) || !(v instanceof String text)) throw new IllegalArgumentException("Invalid command metadata");
                    strings.put(key, text);
                });
                result = Optional.of(new ToolResult(ToolResult.Outcome.valueOf(text(retained, "outcome")),
                        ToolResult.Disposition.valueOf(text(retained, "disposition")), text(retained, "content"),
                        text(retained, "errorCode"), strings, retained.containsKey("structuredJson")
                        ? Optional.of(text(retained, "structuredJson")) : Optional.empty()));
            }
            return new PreparedObservation(text(value, "occurrenceDigest"), text(value, "preparedCallRef"),
                    text(value, "commandDigest"), text(value, "state"), result, settled);
        }
        private static String text(Map<?, ?> value, String key) {
            if (!(value.get(key) instanceof String text)) throw new IllegalArgumentException("Invalid command field " + key);
            return text;
        }
    }

    enum Stage {
        CREATED,
        PREPARING,
        DISPATCHING,
        DISPATCHED,
        CAPTURING,
        PROCESS_EXITED,
        TREE_SETTLED,
        WORKSPACE_CAPTURED,
        SETTLED,
        FAILED_BEFORE_DISPATCH,
        DISPATCH_OUTCOME_UNKNOWN,
        UNKNOWN_AFTER_DISPATCH
    }

    enum DispatchStatus {
        NOT_DISPATCHED,
        UNKNOWN,
        DISPATCHED
    }

    enum ProcessStatus {
        NOT_STARTED,
        START_OUTCOME_UNKNOWN,
        RUNNING,
        EXITED,
        EXITED_WITH_LIVE_DESCENDANTS,
        TERMINATED,
        TERMINATION_UNPROVEN
    }

    enum WorkspaceStatus {
        NOT_CAPTURED,
        CAPTURED,
        CAPTURE_FAILED
    }

    private final List<Stage> history = new ArrayList<>(List.of(Stage.CREATED));
    private DispatchStatus dispatch = DispatchStatus.NOT_DISPATCHED;
    private ProcessStatus process = ProcessStatus.NOT_STARTED;
    private WorkspaceStatus workspace = WorkspaceStatus.NOT_CAPTURED;
    private String reason = "";
    private int observedDescendants;
    private boolean rootExited;
    private boolean observedTreeSettled;
    private String beforeDigest = "";
    private String afterDigest = "";

    public void advance(Stage stage) {
        history.add(stage);
    }

    public void dispatched() {
        dispatch = DispatchStatus.DISPATCHED;
        process = ProcessStatus.RUNNING;
        advance(Stage.DISPATCHED);
    }

    public void dispatchUnknown(String failure) {
        dispatch = DispatchStatus.UNKNOWN;
        process = ProcessStatus.START_OUTCOME_UNKNOWN;
        reason = failure;
        advance(Stage.DISPATCH_OUTCOME_UNKNOWN);
    }

    public void processExited(boolean liveDescendants, int descendants) {
        observedDescendants = descendants;
        rootExited = true;
        process = liveDescendants ? ProcessStatus.EXITED_WITH_LIVE_DESCENDANTS : ProcessStatus.EXITED;
        advance(Stage.PROCESS_EXITED);
    }

    public void terminationRequested(boolean rootProcessExited, boolean proven, int descendants) {
        observedDescendants = descendants;
        rootExited = rootProcessExited;
        process = proven ? ProcessStatus.TERMINATED : ProcessStatus.TERMINATION_UNPROVEN;
    }

    public void treeSettled() {
        observedTreeSettled = true;
        advance(Stage.TREE_SETTLED);
    }

    public void workspaceCaptured(WorkspaceEvidence.TreeSnapshot before, WorkspaceEvidence.TreeSnapshot after) {
        beforeDigest = before.digest();
        afterDigest = after.digest();
        workspace = before.complete() && after.complete() ? WorkspaceStatus.CAPTURED : WorkspaceStatus.CAPTURE_FAILED;
        advance(Stage.WORKSPACE_CAPTURED);
    }

    public void workspaceFailed(String failure) {
        workspace = WorkspaceStatus.CAPTURE_FAILED;
        reason = failure;
        advance(Stage.WORKSPACE_CAPTURED);
    }

    public void failedBeforeDispatch(String failure) {
        reason = failure;
        advance(Stage.FAILED_BEFORE_DISPATCH);
    }

    public void settled() {
        advance(Stage.SETTLED);
    }

    public void unknown(String failure) {
        reason = failure;
        advance(Stage.UNKNOWN_AFTER_DISPATCH);
    }

    public boolean complete() {
        return last() == Stage.SETTLED && dispatch == DispatchStatus.DISPATCHED && process == ProcessStatus.EXITED
                && workspace == WorkspaceStatus.CAPTURED;
    }

    public DispatchStatus dispatchStatus() {
        return dispatch;
    }

    public WorkspaceStatus workspaceStatus() {
        return workspace;
    }

    public ProcessStatus processStatus() {
        return process;
    }

    public Map<String, Object> toMap(boolean backendCleanupVerified) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stage", last().name());
        result.put("history", history.stream().map(Enum::name).toList());
        result.put("dispatchStatus", dispatch.name());
        result.put("processStatus", process.name());
        result.put("workspaceStatus", workspace.name());
        result.put("complete", complete());
        result.put("backendCleanupVerified", backendCleanupVerified);
        result.put("rootExited", rootExited);
        result.put("observedTreeSettled", observedTreeSettled);
        result.put("cleanupProven", observedTreeSettled && backendCleanupVerified);
        result.put("observedDescendants", observedDescendants);
        result.put("workspaceBeforeDigest", beforeDigest);
        result.put("workspaceAfterDigest", afterDigest);
        result.put("reason", reason);
        return result;
    }

    private Stage last() {
        return history.get(history.size() - 1);
    }
}
