package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.ManagedWorkspaceHost;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedWorkspaceRuntime;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ManagedWorkspaceFileAdapterTest {
    @TempDir Path temporary;
    private static final String DOMAIN = digest('d');
    @Test void preparesExactOriginalBytesModesAndClosedSourceWithoutWritingTarget() throws Exception {
        try (var f = fixture()) {
            Map<String, byte[]> materials = new HashMap<>(); var adapter = adapter(f, materials);
            String before = Files.readString(f.plan().executionWorkspace().resolve("hello.txt"));
            String input = input(WorkspaceResourceDocuments.digest(before.getBytes(StandardCharsets.UTF_8)), "updated\n");
            var original = preparation(f, input);
            var prepared = adapter.prepare(original);
            assertEquals(original.source(), prepared.source()); assertEquals(original.target(), prepared.target());
            assertEquals(before, Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
            assertEquals(1, prepared.changes().size()); var change = prepared.changes().get(0);
            assertArrayEquals(before.getBytes(StandardCharsets.UTF_8), materials.get(change.before().content().orElseThrow().digest()));
            assertArrayEquals("updated\n".getBytes(StandardCharsets.UTF_8), materials.get(change.after().content().orElseThrow().digest()));
            assertEquals(Files.getPosixFilePermissions(f.plan().executionWorkspace().resolve("hello.txt")), change.after().permissions());
            assertEquals(prepared, PreparedWorkspaceMutation.read(prepared.bytes(), prepared.digest()));
            assertFalse(Files.exists(f.original().store().resourceDataDirectory().resolve("resources")
                    .resolve(f.plan().ownerKey()).resolve("coding")));
        }
    }
    @Test void malformedUnicodeCannotRetainReplacementMaterial() throws Exception {
        try (var f = fixture()) {
            Map<String, byte[]> materials = new HashMap<>(); var adapter = adapter(f, materials);
            Path target = f.plan().executionWorkspace().resolve("hello.txt");
            byte[] before = Files.readAllBytes(target);
            String valid = input(WorkspaceResourceDocuments.digest(before), "replacement");
            for (char surrogate : new char[] { (char) 0xd800, (char) 0xdc00 }) {
                String malformed = valid.replace("replacement", String.valueOf(surrogate));
                assertThrows(IllegalArgumentException.class, () -> adapter.prepare(preparation(f, malformed)));
                assertTrue(materials.isEmpty(), "Invalid text must fail before retaining material");
                assertArrayEquals(before, Files.readAllBytes(target));
            }
        }
    }
    @Test void supplementaryUnicodeIsRetainedAsExactUtf8() throws Exception {
        try (var f = fixture()) {
            Map<String, byte[]> materials = new HashMap<>(); var adapter = adapter(f, materials);
            Path target = f.plan().executionWorkspace().resolve("hello.txt");
            byte[] before = Files.readAllBytes(target);
            String content = "launch " + new String(Character.toChars(0x1f680)) + "\n";
            var prepared = adapter.prepare(preparation(f, input(WorkspaceResourceDocuments.digest(before), content)));
            assertArrayEquals(content.getBytes(StandardCharsets.UTF_8),
                    materials.get(prepared.changes().get(0).after().content().orElseThrow().digest()));
            assertArrayEquals(before, Files.readAllBytes(target));
        }
    }
    @Test void emptyReplacementIsRetainedAsAnExactZeroLengthBlob() throws Exception {
        try (var f = fixture()) {
            Map<String, byte[]> materials = new HashMap<>(); var adapter = adapter(f, materials);
            byte[] before = Files.readAllBytes(f.plan().executionWorkspace().resolve("hello.txt"));
            var prepared = adapter.prepare(preparation(f, input(WorkspaceResourceDocuments.digest(before), "")));
            var blob = prepared.changes().get(0).after().content().orElseThrow();
            assertEquals(0, blob.byteLength()); assertEquals("sha256:" + WorkspaceResourceDocuments.digest(new byte[0]), blob.digest());
            assertEquals(0, materials.get(blob.digest()).length);
            assertArrayEquals(before, Files.readAllBytes(f.plan().executionWorkspace().resolve("hello.txt")));
        }
    }
    @Test void duplicateOrAdditionalInputsChangedBeforeAndForeignTargetCannotPrepare() throws Exception {
        try (var f = fixture()) {
            Map<String, byte[]> materials = new HashMap<>(); var adapter = adapter(f, materials);
            String hash = WorkspaceResourceDocuments.digest(Files.readAllBytes(f.plan().executionWorkspace().resolve("hello.txt")));
            for (String input : List.of(input(hash, "updated") .replace("{", "{\"unexpected\":true,"),
                    input(hash, "updated").replace("{", "{\"path\":\"elsewhere\","), input("0".repeat(64), "updated"))) {
                assertThrows(RuntimeException.class, () -> adapter.prepare(preparation(f, input)));
            }
            var original = preparation(f, input(hash, "updated")); var t = original.target();
            var wrong = new WorkspaceTarget(t.sessionRef(), UUID.randomUUID().toString(), t.resourceOperationId(), t.planDigest(), t.executionDomainRef());
            assertThrows(IllegalStateException.class, () -> adapter.prepare(new ManagedWorkspaceHost.Preparation(original.source(), wrong, original.sourceCall())));
            assertTrue(materials.isEmpty()); assertEquals("original\n", Files.readString(f.plan().executionWorkspace().resolve("hello.txt")));
        }
    }
    private WorkspaceExecutionResourcesTest.Fixture fixture() throws Exception {
        var factory = new WorkspaceExecutionResourcesTest(); factory.temporary = temporary; return factory.fixture(true);
    }
    private static ManagedWorkspaceFileAdapter adapter(WorkspaceExecutionResourcesTest.Fixture f, Map<String, byte[]> materials) {
        return new ManagedWorkspaceFileAdapter(new WorkspaceExecutionResources(f.original().store(), f.original().access(), DOMAIN, (s, a) -> {}),
                "workspace", "write_file", new ManagedWorkspaceFileAdapter.Materials() {
                    public void retain(String digest, byte[] bytes) {
                        var old = materials.putIfAbsent(digest, bytes.clone()); if (old != null) assertArrayEquals(old, bytes);
                    }
                    public byte[] read(String digest) { return materials.get(digest).clone(); }
                }, Clock.systemUTC(), Duration.ofDays(7), FaultInjector.NONE);
    }
    private static ManagedWorkspaceHost.Preparation preparation(WorkspaceExecutionResourcesTest.Fixture f, String input) {
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8); Instant now = Instant.parse("2026-10-31T00:00:00Z");
        var source = new PreparedOperationSource(TurnRef.of(f.session(), "turn"), CommandRef.of(f.session().scope(), "submit"),
                new OccurrenceRef(new RunRef("native-domain", "run"), "preparation-effect"), digest('1'), digest('2'), digest('3'), digest('4'),
                "call", "write_file", new SchemaContent(PostgresManagedWorkspaceRuntime.TOOL_INPUT_SCHEMA, 1, "tool-input",
                new Blob("sha256:" + WorkspaceResourceDocuments.digest(bytes), bytes.length, "application/json")),
                "workspace", digest('5'), now, now.plusSeconds(600), 0);
        var target = new WorkspaceTarget(f.session(), f.plan().storeId().toString(), f.plan().resourceOperationId().toString(),
                "sha256:" + f.committed().digest(), DOMAIN);
        return new ManagedWorkspaceHost.Preparation(source, target, ToolCall.of(ToolCallId.of("call"), "write_file", ToolInput.json(input), Map.of()));
    }
    private static String input(String hash, String content) {
        return new String(WorkspaceResourceDocuments.encode(Map.of("path", "hello.txt", "expectedSha256", hash, "content", content), 4096), StandardCharsets.UTF_8);
    }
    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }
}
