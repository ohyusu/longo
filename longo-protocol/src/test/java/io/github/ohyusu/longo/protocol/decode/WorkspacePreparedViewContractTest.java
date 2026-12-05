package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.PreparedWorkspaceView;
import io.github.ohyusu.longo.api.session.PublicContent;
import io.github.ohyusu.longo.api.session.PublicMaterialRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkspacePreparedViewContractTest {
    private static final SessionRef SESSION = SessionRef.of("workspace-scope", "session-1");
    private static final InteractionRef INTERACTION = InteractionRef.of(TurnRef.of(SESSION, "turn-1"), "approval-1");
    private static final Instant EXPIRES = Instant.parse("2026-10-31T12:00:00Z");
    private static final Instant DEADLINE = Instant.parse("2026-10-31T11:00:00Z");

    @Test
    void independentMutationFixtureRetainsFullTargetExactModeAndOriginalApprovalDigest() {
        var absent = new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.ABSENT,
                Optional.empty(), Set.of());
        var regular = new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.REGULAR,
                Optional.of(ref(7, 12)), Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        var expected = view("workspace-patch", new PreparedWorkspaceView.Mutation(
                List.of(new PreparedWorkspaceView.FileChange("src/App.java", absent, regular)), List.of("src")));
        byte[] fixture = fixture("workspace-mutation.json");
        assertArrayEquals(fixture, PublicContentCodec.preparedCallView(expected).bytes());
        var decoded = read(fixture);
        assertEquals(expected, decoded.view());
        assertArrayEquals(fixture, decoded.canonicalMaterial().bytes());
        assertEquals(d(1), decoded.view().preparedCallRef());
        assertNotEquals(decoded.view().preparedCallRef(), decoded.canonicalMaterial().digest());
        assertEquals("WORKSPACE_MUTATION", ((PreparedWorkspaceView) decoded.view()).kind());
    }

    @Test
    void independentCommandFixtureRetainsNanosecondsAndOnlyPrivateInputIdentities() {
        var expected = view("workspace-command", command(Duration.ofNanos(1_000_000_001)));
        byte[] fixture = fixture("workspace-command.json");
        assertArrayEquals(fixture, PublicContentCodec.preparedCallView(expected).bytes());
        var decoded = read(fixture);
        assertEquals(expected, decoded.view());
        var value = assertInstanceOf(PreparedWorkspaceView.class, decoded.view());
        var command = assertInstanceOf(PreparedWorkspaceView.Command.class, value.operation());
        assertEquals(Duration.ofNanos(1_000_000_001), command.effectiveTimeout());
        assertEquals(ref(8, 40), command.environment());
        assertEquals(ref(9, 100), command.runner());
        assertEquals(ref(7, 3), command.stdin());
        assertNotEquals(PublicContentCodec.preparedCallView(expected).digest(),
                PublicContentCodec.preparedCallView(view("workspace-command", command(Duration.ofSeconds(1)))).digest());
        String text = new String(fixture, StandardCharsets.UTF_8);
        assertFalse(text.contains("sqlTemplateRef"));
        assertFalse(text.contains("QUERY_ORIGINAL_PERMANENT_RECEIPT"));
        for (Object item : List.of(expected, expected.target(), expected.implementation(), command,
                command.environment(), command.stdin(), command.runner(), decoded)) {
            assertEquals(item.getClass().getSimpleName() + "[redacted]", item.toString());
        }
    }

    @Test
    void buildToolMaximumKeepsBothOriginalDurationsAcrossThePublicApprovalWire() {
        var original = new PreparedWorkspaceView.Command("argv", List.of("mvn", "test"), ".", ref(7, 3),
                ref(8, 40), ref(9, 100), Duration.ofSeconds(5), Duration.ofMinutes(10), "HOST_BUILD_TOOL_MAXIMUM");
        var encoded = PublicContentCodec.preparedCallView(view("run_command", original));
        var decoded = (PreparedWorkspaceView) read(encoded.bytes()).view();
        assertEquals(original, decoded.operation());
        String json = new String(encoded.bytes(), StandardCharsets.UTF_8);
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("HOST_BUILD_TOOL_MAXIMUM", "MODEL_REQUEST"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("HOST_BUILD_TOOL_MAXIMUM", "UNKNOWN_FUTURE_POLICY"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("PT10M", "PT24H0.000000001S"));
        assertEquals(Duration.ofSeconds(5), ((PreparedWorkspaceView.Command) decoded.operation()).requestedTimeout());
        assertEquals(Duration.ofMinutes(10), ((PreparedWorkspaceView.Command) decoded.operation()).effectiveTimeout());
    }

    @Test
    void schemaAndKindDispatchIsClosedAndDoesNotTreatWorkspaceAsPg() {
        String json = textFixture("workspace-command.json");
        reject(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, json.replace("cfa.prepared-workspace-view/1", "cfa.prepared-workspace-view/99"));
        reject(MaterialReadException.Reason.UNSUPPORTED_SCHEMA, json.replace("cfa.prepared-workspace-view/1", "compileflow-agent.prepared-call-view/v2"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("cfa.prepared-workspace-view/1", "compileflow-agent.prepared-call-view/v1"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("WORKSPACE_COMMAND", "PG_REFUND_EXACT"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("WORKSPACE_COMMAND", "WORKSPACE_PLUGIN"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                textFixture("prepared-view-final-public-parameters.json").replace("compileflow-agent.prepared-call-view/v1", "cfa.prepared-workspace-view/1"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("OBSERVE_ORIGINAL_ATTEMPT", "QUERY_ORIGINAL_PERMANENT_RECEIPT"));
    }

    @Test
    void nestedExtraFieldsPrivateInputInjectionAndMalformedDurationsAreRejectedWithoutEcho() {
        String json = textFixture("workspace-command.json");
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("\"mode\":\"argv\"", "\"mode\":\"argv\",\"privateValue\":\"secret-not-on-wire\""));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("\"byteLength\":\"40\"", "\"byteLength\":\"40\",\"values\":{\"TOKEN\":\"secret-not-on-wire\"}"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("\"target\":{", "\"target\":{\"root\":\"/secret-not-on-wire\","));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("PT30S", "secret-not-on-wire"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("PT30S", "PT0S"));
        reject(MaterialReadException.Reason.NON_CANONICAL, json.replace("PT30S", "PT30.000S"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                textFixture("workspace-mutation.json").replace("\"OWNER_WRITE\"", "\"OWNER_READ\""));
    }

    @Test
    void ownerDeadlinePathAndResourceSubstitutionFailLocalAssociationChecks() {
        String json = textFixture("workspace-command.json");
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("\"sessionRef\":{\"scope\":\"workspace-scope\",\"sessionId\":\"session-1\"},\"storeId\"",
                                "\"sessionRef\":{\"scope\":\"other-scope\",\"sessionId\":\"session-1\"},\"storeId\""));
        reject(MaterialReadException.Reason.INVALID_MATERIAL, json.replace("11:00:00", "13:00:00"));
        reject(MaterialReadException.Reason.INVALID_MATERIAL,
                json.replace("00000000-0000-0000-0000-000000000001", "0-0-0-0-1"));
        String mutation = textFixture("workspace-mutation.json");
        for (String path : List.of("../App.java", "/App.java", "src/./App.java", ".GiT/config", "src//App.java")) {
            reject(MaterialReadException.Reason.INVALID_MATERIAL, mutation.replace("src/App.java", path));
        }
    }

    @Test
    void exactEmptyPermissionsRemainModeZeroAndMutationRejectsNoOpsAndConflictingPaths() {
        var zero = new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.REGULAR,
                Optional.of(ref(7, 12)), Set.of());
        var read = new PreparedWorkspaceView.FileState(PreparedWorkspaceView.FileKind.REGULAR,
                Optional.of(ref(7, 12)), Set.of(PosixFilePermission.OWNER_READ));
        var modeChange = new PreparedWorkspaceView.FileChange("src/App.java", zero, read);
        var value = view("workspace-patch", new PreparedWorkspaceView.Mutation(List.of(modeChange), List.of()));
        assertEquals(value, read(PublicContentCodec.preparedCallView(value).bytes()).view());
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceView.FileChange("src/App.java", zero, zero));
        assertThrows(IllegalArgumentException.class,
                () -> new PreparedWorkspaceView.Mutation(List.of(modeChange, modeChange), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceView.Mutation(
                List.of(modeChange, new PreparedWorkspaceView.FileChange("src/App.java/child", zero, read)), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new PreparedWorkspaceView.Mutation(List.of(modeChange), List.of("unrelated")));
        assertThrows(IllegalArgumentException.class, () -> new PreparedWorkspaceView.FileState(
                PreparedWorkspaceView.FileKind.ABSENT, Optional.of(ref(7, 0)), Set.of()));
    }

    @Test
    void contentIdentityAndCanonicalityAreRequiredBeforeTypedPublicContent() {
        byte[] bytes = fixture("workspace-command.json");
        var decoded = read(bytes);
        var publicRef = PublicMaterialRef.of(decoded.canonicalMaterial().digest(),
                PublicMaterialRef.Kind.PREPARED_CALL_VIEW, bytes.length);
        assertSame(decoded.view(), PublicContent.PreparedCall.of(publicRef, decoded.view()).view());
        assertThrows(MaterialReadException.class,
                () -> ContentMaterials.readPreparedCallView(bytes, d(1), bytes.length));
        assertThrows(MaterialReadException.class, () -> ContentMaterials.readPreparedCallView(bytes,
                decoded.canonicalMaterial().digest(), bytes.length + 1));
        reject(MaterialReadException.Reason.NON_CANONICAL, " " + new String(bytes, StandardCharsets.UTF_8));
    }

    private static PreparedWorkspaceView view(String tool, PreparedWorkspaceView.Operation operation) {
        return new PreparedWorkspaceView(INTERACTION, 3, d(1), new PreparedWorkspaceView.Implementation(
                d(2), tool, d(3), "example.WorkspaceTool", "workspace-v1"),
                new PreparedWorkspaceView.Target(SESSION, "00000000-0000-0000-0000-000000000001",
                        "00000000-0000-0000-0000-000000000002", d(4), d(5)), d(6), operation, EXPIRES, DEADLINE);
    }

    private static PreparedWorkspaceView.Command command(Duration timeout) {
        return new PreparedWorkspaceView.Command("argv", List.of("javac", "src/App.java"), ".", ref(7, 3),
                ref(8, 40), ref(9, 100), Duration.ofSeconds(30), timeout, "workspace-policy");
    }

    private static PreparedWorkspaceView.ContentReference ref(int digit, long length) {
        return new PreparedWorkspaceView.ContentReference(d(digit), length);
    }

    private static String d(int digit) {
        return "sha256:" + Integer.toString(digit).repeat(64);
    }

    private static ContentMaterials.PreparedCallMaterial read(byte[] bytes) {
        try {
            String digest = "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return ContentMaterials.readPreparedCallView(bytes, digest, bytes.length);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void reject(MaterialReadException.Reason expected, String json) {
        var failure = assertThrows(MaterialReadException.class, () -> read(json.getBytes(StandardCharsets.UTF_8)));
        assertEquals(expected, failure.reason());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(failure.toString().contains("secret-not-on-wire"));
    }

    private static String textFixture(String name) {
        return new String(fixture(name), StandardCharsets.UTF_8);
    }

    private static byte[] fixture(String name) {
        try (var stream = WorkspacePreparedViewContractTest.class.getResourceAsStream("/approval-material/" + name)) {
            assertNotNull(stream, name);
            return stream.readAllBytes();
        } catch (IOException failure) {
            throw new AssertionError(failure);
        }
    }
}
