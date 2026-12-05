package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.SessionRef;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PreparedWorkspaceMaterialTest {
    @Test void refundRoundTripKeepsExactBytesAndSourceThroughClosedDispatch() throws Exception {
        byte[] bytes = originalBytes();
        var original = PreparedCall.read(bytes);
        var decoded = assertInstanceOf(PreparedCall.class, PreparedOperations.read(bytes, original.digest()));
        assertArrayEquals(bytes, decoded.bytes());
        assertEquals(original, decoded);
        assertEquals(original.source().sourceInput(), decoded.source().sourceInput());
        assertEquals(original.source().resourceBindingId(), decoded.source().resourceBindingId());
        assertEquals(original.source().submitCommandRef(), decoded.source().submitCommandRef());
        assertEquals("QUERY_ORIGINAL_PERMANENT_RECEIPT", decoded.recoveryKind());
    }

    @Test void fileProposalCarriesExactModeAndContentButDoesNotClaimPermanentReceipt() throws Exception {
        var value = mutation();
        assertEquals(value, PreparedOperations.read(value.bytes(), value.digest()));
        for (String schema : List.of("compileflow-agent.prepared-call/v2", PreparedCall.SCHEMA)) {
            var wrongSchema = new LinkedHashMap<>(value.fields());
            wrongSchema.put("schema", schema);
            var rejected = MaterialValues.encode(wrongSchema);
            assertThrows(IllegalArgumentException.class, () -> PreparedOperations.read(rejected.bytes(), rejected.digest()));
        }
        assertEquals("OBSERVE_ORIGINAL_ATTEMPT", value.recoveryKind());
        assertEquals(Set.of(), value.changes().get(0).after().permissions(), "mode 000 is an exact regular-file mode");
        var readable = new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR,
                Optional.of(blob('b', 4)), Set.of(PosixFilePermission.OWNER_READ));
        var changed = new PreparedWorkspaceMutation(value.source(), value.target(), value.expectedWorkspaceDigest(),
                List.of(new PreparedWorkspaceMutation.FileChange("src/A.java", absent(), readable)), List.of("src"));
        assertNotEquals(value.digest(), changed.digest());
        assertThrows(UnsupportedOperationException.class, () -> value.changes().clear());
    }

    @Test void completeCommandKeepsNanosecondTimeoutIdentityAndPrivateMaterialReferences() throws Exception {
        var original = command(Duration.ofSeconds(1, 1));
        var decoded = assertInstanceOf(PreparedWorkspaceCommand.class, PreparedOperations.read(original.bytes(), original.digest()));
        assertEquals(original, decoded);
        assertEquals(Duration.ofSeconds(1, 1), decoded.command().effectiveTimeout());
        assertNotEquals(original.digest(), command(Duration.ofSeconds(1, 2)).digest());
        assertFalse(decoded.toString().contains("private-command"));
        assertFalse(decoded.command().toString().contains("private-command"));
        assertEquals(PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA, decoded.command().environment().schemaId());
    }

    @Test void sourceOwnerAndResourceIdentityCannotBeSubstituted() throws Exception {
        var original = mutation();
        var target = original.target();
        var wrong = new WorkspaceTarget(SessionRef.of("other-scope", target.sessionRef().sessionId()), target.storeId(),
                target.resourceOperationId(), target.planDigest(), target.executionDomainRef());
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceMutation(original.source(), wrong,
                original.expectedWorkspaceDigest(), original.changes(), original.createdDirectories()));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceTarget(target.sessionRef(), "1-1-1-1-1",
                target.resourceOperationId(), target.planDigest(), target.executionDomainRef()));
        assertThrows(IllegalArgumentException.class, () -> PreparedOperations.read(original.bytes(), digest('f')));
    }

    @Test void readerRejectsUnknownSchemaKindFieldsAndNoncanonicalInput() throws Exception {
        var original = mutation();
        for (var entry : Map.of("schema", "compileflow-agent.prepared-call/v999", "kind", "SHELL_PLUGIN",
                "recoveryKind", "QUERY_ORIGINAL_PERMANENT_RECEIPT").entrySet()) {
            var fields = new LinkedHashMap<>(original.fields()); fields.put(entry.getKey(), entry.getValue());
            assertThrows(IllegalArgumentException.class, () -> PreparedOperations.read(MaterialValues.encode(fields).bytes(), null));
        }
        var unknown = new LinkedHashMap<>(original.fields()); unknown.put("execute", "anything");
        assertThrows(IllegalArgumentException.class, () -> PreparedOperations.read(MaterialValues.encode(unknown).bytes(), null));
        byte[] bytes = original.bytes(); byte[] prefixed = new byte[bytes.length + 1]; prefixed[0] = ' ';
        System.arraycopy(bytes, 0, prefixed, 1, bytes.length);
        assertThrows(IllegalArgumentException.class, () -> PreparedOperations.read(prefixed, null));
    }

    @Test void pathsAndFileStatesRejectEscapeAliasingAndAmbiguousChanges() throws Exception {
        var value = mutation();
        for (String path : List.of("../A", "/A", "a//b", "a/./b", "a/../b", "C:/A", "a\\b", ".git/config", "x/.GIT/config"))
            assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceMutation.FileChange(path, absent(), regular()));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceMutation.FileState(
                PreparedWorkspaceMutation.FileKind.ABSENT, Optional.of(blob('a', 1)), Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceMutation.FileChange("A", regular(), regular()));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceMutation(value.source(), value.target(),
                value.expectedWorkspaceDigest(), List.of(value.changes().get(0), value.changes().get(0)), List.of("src")));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceMutation(value.source(), value.target(),
                value.expectedWorkspaceDigest(), value.changes(), List.of("unrelated")));
    }

    @Test void commandRejectsUnboundedInputWidenedTimeoutAndUnregisteredPrivateSchemas() throws Exception {
        var c = command(Duration.ofSeconds(1)).command();
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification("argv",
                Collections.nCopies(65, "x"), ".", c.stdin(), c.environment(), c.runner(), c.requestedTimeout(), c.effectiveTimeout(), "policy"));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification("argv",
                c.argv(), "../outside", c.stdin(), c.environment(), c.runner(), c.requestedTimeout(), c.effectiveTimeout(), "policy"));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification("shell",
                List.of("arbitrary-shell", "script"), ".", c.stdin(), c.environment(), c.runner(), c.requestedTimeout(), c.effectiveTimeout(), "policy"));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification("argv",
                c.argv(), ".", c.stdin(), c.environment(), c.runner(), Duration.ofSeconds(1), Duration.ofSeconds(2), "policy"));
        var wrong = new SchemaContent("user-plugin", 1, "workspace-private-json-v1", blob('c', 8));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification("argv",
                c.argv(), ".", c.stdin(), wrong, c.runner(), c.requestedTimeout(), c.effectiveTimeout(), "policy"));
    }

    private static PreparedWorkspaceMutation mutation() throws Exception {
        var source = PreparedCall.read(originalBytes()).source();
        return new PreparedWorkspaceMutation(source, target(source), digest('a'),
                List.of(new PreparedWorkspaceMutation.FileChange("src/A.java", absent(), regular())), List.of("src"));
    }
    @Test void buildToolMaximumRetainsRequestedAndEffectiveDurationsWithoutGrantingUnboundedExpansion() throws Exception {
        var original = command(Duration.ofSeconds(1));
        var c = original.command();
        var expanded = new PreparedWorkspaceCommand.CommandSpecification(c.mode(), c.argv(), c.cwd(), c.stdin(),
                c.environment(), c.runner(), Duration.ofSeconds(1), Duration.ofMinutes(10), "HOST_BUILD_TOOL_MAXIMUM");
        var prepared = new PreparedWorkspaceCommand(original.source(), original.target(), original.expectedWorkspaceDigest(), expanded);
        var read = PreparedWorkspaceCommand.read(prepared.bytes(), prepared.digest());
        assertEquals(Duration.ofSeconds(1), read.command().requestedTimeout());
        assertEquals(Duration.ofMinutes(10), read.command().effectiveTimeout());
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification(c.mode(), c.argv(),
                c.cwd(), c.stdin(), c.environment(), c.runner(), Duration.ofSeconds(1), Duration.ofMinutes(10), "MODEL_REQUEST"));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification(c.mode(), c.argv(),
                c.cwd(), c.stdin(), c.environment(), c.runner(), Duration.ofSeconds(1), Duration.ofDays(1).plusNanos(1), "HOST_BUILD_TOOL_MAXIMUM"));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceCommand.CommandSpecification(c.mode(), c.argv(),
                c.cwd(), c.stdin(), c.environment(), c.runner(), Duration.ofDays(1).plusNanos(1), Duration.ofSeconds(1), "HOST_MAXIMUM_CAP"));
    }

    private static PreparedWorkspaceCommand command(Duration timeout) throws Exception {
        var source = PreparedCall.read(originalBytes()).source();
        var specification = new PreparedWorkspaceCommand.CommandSpecification("argv", List.of("private-command", "test"), ".",
                blob('b', 0), new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA, 1,
                        "workspace-private-json-v1", blob('c', 8)),
                new SchemaContent(PreparedWorkspaceCommand.CommandSpecification.RUNNER_SCHEMA, 1, "workspace-private-json-v1", blob('d', 8)),
                Duration.ofSeconds(5), timeout, "policy");
        return new PreparedWorkspaceCommand(source, target(source), digest('a'), specification);
    }
    private static WorkspaceTarget target(PreparedOperationSource source) {
        return new WorkspaceTarget(source.turnRef().sessionRef(), "00000000-0000-0000-0000-000000000001",
                "00000000-0000-0000-0000-000000000002", digest('1'), digest('2'));
    }
    private static PreparedWorkspaceMutation.FileState absent() {
        return new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.ABSENT, Optional.empty(), Set.of());
    }
    private static PreparedWorkspaceMutation.FileState regular() {
        return new PreparedWorkspaceMutation.FileState(PreparedWorkspaceMutation.FileKind.REGULAR, Optional.of(blob('b', 4)), Set.of());
    }
    private static Blob blob(char c, long size) { return new Blob(digest(c), size, "application/octet-stream"); }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
    private static byte[] originalBytes() throws Exception {
        try (var input = PreparedWorkspaceMaterialTest.class.getResourceAsStream("/material-v2/prepared.json")) {
            return Objects.requireNonNull(input).readAllBytes();
        }
    }
}
