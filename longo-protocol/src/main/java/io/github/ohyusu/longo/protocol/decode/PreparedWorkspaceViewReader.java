package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedWorkspaceView;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.DateTimeException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Closed Workspace display reader. No referenced private material is resolved. */
final class PreparedWorkspaceViewReader {
    private static final Set<String> COMMON = Set.of("schema", "kind", "interactionRef", "interactionRevision",
            "preparedCallRef", "releaseRef", "toolBindingId", "implementationArtifactRef", "implementationEntrypoint",
            "implementationAbi", "target", "expectedWorkspaceDigest", "effectKind", "recoveryKind", "callExpiresAt",
            "approvalDeadline");

    private PreparedWorkspaceViewReader() {
    }

    static PreparedWorkspaceView read(RawJsonValue.ObjectValue root) {
        try {
            return readValue(root);
        } catch (IllegalArgumentException | DateTimeException invalid) {
            // Never retain attacker-controlled text or a parser exception as a cause.
            throw JsonFields.invalid();
        }
    }

    private static PreparedWorkspaceView readValue(RawJsonValue.ObjectValue root) {
        constant(root, "schema", PreparedWorkspaceView.SCHEMA);
        constant(root, "effectKind", "WRITE");
        constant(root, "recoveryKind", PreparedWorkspaceView.RECOVERY_KIND);
        Set<String> fields = new HashSet<>(COMMON);
        PreparedWorkspaceView.Operation operation;
        switch (text(root, "kind")) {
            case "WORKSPACE_MUTATION" -> {
                fields.add("changes");
                fields.add("createdDirectories");
                JsonFields.exact(root, fields, Set.of());
                operation = new PreparedWorkspaceView.Mutation(
                        array(root, "changes", 32).stream().map(PreparedWorkspaceViewReader::change).toList(),
                        array(root, "createdDirectories", 128).stream().map(JsonFields::string).toList());
            }
            case "WORKSPACE_COMMAND" -> {
                fields.add("command");
                JsonFields.exact(root, fields, Set.of());
                operation = command(object(root, "command"));
            }
            default -> throw JsonFields.invalid();
        }
        var implementation = new PreparedWorkspaceView.Implementation(text(root, "releaseRef"),
                text(root, "toolBindingId"), text(root, "implementationArtifactRef"),
                text(root, "implementationEntrypoint"), text(root, "implementationAbi"));
        return new PreparedWorkspaceView(interaction(object(root, "interactionRef")),
                JsonFields.positiveCount(JsonFields.required(root, "interactionRevision")),
                text(root, "preparedCallRef"), implementation, target(object(root, "target")),
                text(root, "expectedWorkspaceDigest"), operation,
                JsonFields.microInstant(JsonFields.required(root, "callExpiresAt")),
                JsonFields.microInstant(JsonFields.required(root, "approvalDeadline")));
    }

    private static InteractionRef interaction(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("turnRef", "interactionId"), Set.of());
        var turn = object(value, "turnRef");
        JsonFields.exact(turn, Set.of("sessionRef", "turnId"), Set.of());
        return InteractionRef.of(TurnRef.of(session(object(turn, "sessionRef")), text(turn, "turnId")),
                text(value, "interactionId"));
    }

    private static SessionRef session(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("scope", "sessionId"), Set.of());
        return SessionRef.of(text(value, "scope"), text(value, "sessionId"));
    }

    private static PreparedWorkspaceView.Target target(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("sessionRef", "storeId", "resourceOperationId", "planDigest",
                "executionDomainRef"), Set.of());
        return new PreparedWorkspaceView.Target(session(object(value, "sessionRef")), text(value, "storeId"),
                text(value, "resourceOperationId"), text(value, "planDigest"), text(value, "executionDomainRef"));
    }

    private static PreparedWorkspaceView.FileChange change(RawJsonValue value) {
        var object = JsonFields.object(value);
        JsonFields.exact(object, Set.of("path", "before", "after"), Set.of());
        return new PreparedWorkspaceView.FileChange(text(object, "path"), fileState(object(object, "before")),
                fileState(object(object, "after")));
    }

    private static PreparedWorkspaceView.FileState fileState(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("kind", "permissions"), Set.of("content"));
        List<PosixFilePermission> permissions = array(value, "permissions", 9).stream()
                .map(part -> PosixFilePermission.valueOf(JsonFields.string(part))).toList();
        if (new HashSet<>(permissions).size() != permissions.size()) {
            throw JsonFields.invalid();
        }
        return new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.valueOf(text(value, "kind")),
                JsonFields.optional(value, "content").map(part -> reference(JsonFields.object(part))),
                Set.copyOf(permissions));
    }

    private static PreparedWorkspaceView.ContentReference reference(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("digest", "byteLength"), Set.of());
        return new PreparedWorkspaceView.ContentReference(text(value, "digest"),
                JsonFields.wideUInt(JsonFields.required(value, "byteLength")));
    }

    private static PreparedWorkspaceView.Command command(RawJsonValue.ObjectValue value) {
        JsonFields.exact(value, Set.of("mode", "argv", "cwd", "stdin", "environment", "runner",
                "requestedTimeout", "effectiveTimeout", "timeoutSource"), Set.of());
        return new PreparedWorkspaceView.Command(text(value, "mode"),
                array(value, "argv", 64).stream().map(JsonFields::string).toList(), text(value, "cwd"),
                reference(object(value, "stdin")), reference(object(value, "environment")),
                reference(object(value, "runner")), Duration.parse(text(value, "requestedTimeout")),
                Duration.parse(text(value, "effectiveTimeout")), text(value, "timeoutSource"));
    }

    private static List<RawJsonValue> array(RawJsonValue.ObjectValue source, String field, int max) {
        var values = JsonFields.array(JsonFields.required(source, field)).elements();
        if (values.size() > max) {
            throw JsonFields.invalid();
        }
        return values;
    }

    private static RawJsonValue.ObjectValue object(RawJsonValue.ObjectValue source, String field) {
        return JsonFields.object(JsonFields.required(source, field));
    }

    private static String text(RawJsonValue.ObjectValue source, String field) {
        return JsonFields.string(JsonFields.required(source, field));
    }

    private static void constant(RawJsonValue.ObjectValue source, String field, String expected) {
        if (!expected.equals(text(source, field))) {
            throw JsonFields.invalid();
        }
    }
}
