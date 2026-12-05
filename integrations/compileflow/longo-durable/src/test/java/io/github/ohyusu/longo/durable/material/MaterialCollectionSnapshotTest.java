package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.SessionRef;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MaterialCollectionSnapshotTest {
    private static final String DIGEST = "sha256:" + "a".repeat(64);

    @Test
    void classpathRejectsGrowthBeforeSnapshotTraversal() {
        List<ArtifactReference> supplied = atIteration(artifacts(512), list -> list.add(artifact(512)));
        assertThrows(IllegalArgumentException.class, () -> execution(supplied));
    }

    @Test
    void classpathRejectsEmptySnapshotAfterSizeCheck() {
        List<ArtifactReference> supplied = atIteration(artifacts(1), List::clear);
        assertThrows(IllegalArgumentException.class, () -> execution(supplied));
    }

    @Test
    void modelBindingsRejectGrowthBeforeSnapshotTraversal() {
        Map<String, ResolvedModelBinding> supplied =
                atTraversal(models(16), map -> map.put("model16", model(16)));
        assertThrows(IllegalArgumentException.class, () -> binding(supplied));
    }

    @Test
    void modelBindingsRejectDuplicateSlotNames() {
        Map<String, ResolvedModelBinding> supplied = new IdentityHashMap<>();
        supplied.put(new String("model0"), model(0));
        supplied.put(new String("model0"), model(0));
        assertThrows(IllegalArgumentException.class, () -> binding(supplied));
    }

    @Test
    void modelBindingsRejectEmptySnapshotAfterSizeCheck() {
        Map<String, ResolvedModelBinding> supplied = atTraversal(models(1), Map::clear);
        assertThrows(IllegalArgumentException.class, () -> binding(supplied));
    }

    @Test
    void skillChunksRejectGrowthBeforeSnapshotTraversal() {
        List<Blob> supplied = atIteration(chunks(515), list -> list.add(chunk(515)));
        assertThrows(IllegalArgumentException.class, () -> skills(supplied));
    }

    @Test
    void skillChunksRejectEmptySnapshotAfterSizeCheck() {
        List<Blob> supplied = atIteration(chunks(1), List::clear);
        assertThrows(IllegalArgumentException.class, () -> skills(supplied));
    }

    @Test
    void maximumClasspathKeepsExactOrderAndOwnsItsSnapshot() {
        List<ArtifactReference> supplied = artifacts(512);
        List<ArtifactReference> expected = List.copyOf(supplied);
        ExecutionArtifacts value = execution(supplied);
        supplied.clear();
        assertEquals(expected, value.classpath());
        assertThrows(UnsupportedOperationException.class, () -> value.classpath().clear());
    }

    @Test
    void maximumModelBindingsRemainOwnedAndCanonical() {
        Map<String, ResolvedModelBinding> supplied = models(16);
        Map<String, ResolvedModelBinding> expected = Map.copyOf(supplied);
        SessionBinding value = binding(supplied);
        byte[] original = value.bytes();
        supplied.clear();
        assertEquals(expected, value.modelBindings());
        assertArrayEquals(original, SessionBinding.read(original).bytes());
        assertThrows(UnsupportedOperationException.class, () -> value.modelBindings().clear());
    }

    @Test
    void maximumSkillClosureKeepsCanonicalOrderAndOwnsItsSnapshot() {
        List<Blob> expected = chunks(515);
        List<Blob> supplied = new ArrayList<>(expected);
        Collections.reverse(supplied);
        SkillMaterials value = skills(supplied);
        supplied.clear();
        assertEquals(expected, value.chunks());
        assertThrows(UnsupportedOperationException.class, () -> value.chunks().clear());
    }

    private static ExecutionArtifacts execution(List<ArtifactReference> classpath) {
        return new ExecutionArtifacts(classpath, new ImplementationDescriptor("artifact0", "example.Main", "v1"),
                new PlatformRequirements(21, PlatformRequirements.OsFamily.LINUX, PlatformRequirements.Architecture.X86_64,
                        PlatformRequirements.JavaCompatibility.MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME,
                        List.of(), content("environment")));
    }

    private static SessionBinding binding(Map<String, ResolvedModelBinding> models) {
        return new SessionBinding(SessionRef.of("scope", "session"), DIGEST, Map.of(), models,
                DIGEST, content("defaults"), Instant.parse("2026-10-28T00:00:00Z"));
    }

    private static SkillMaterials skills(List<Blob> chunks) {
        return new SkillMaterials(chunks, content(SkillMaterials.REVIEW_POLICY_SCHEMA),
                content(SkillMaterials.REVIEW_SCHEMA), List.of());
    }

    private static SchemaContent content(String schema) {
        return new SchemaContent(schema, 1, "codec", new Blob(DIGEST, 1, "application/json"));
    }

    private static List<ArtifactReference> artifacts(int count) {
        List<ArtifactReference> result = new ArrayList<>();
        for (int i = 0; i < count; i++) result.add(artifact(i));
        return result;
    }

    private static ArtifactReference artifact(int index) {
        return new ArtifactReference("artifact" + index, new Blob(DIGEST, 1, "application/octet-stream"));
    }

    private static Map<String, ResolvedModelBinding> models(int count) {
        Map<String, ResolvedModelBinding> result = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) result.put("model" + i, model(i));
        return result;
    }

    private static ResolvedModelBinding model(int index) {
        return new ResolvedModelBinding("model" + index, "https://example.test/v1", "endpoint", "account",
                "credential", new CredentialRef("vault", "logical"), DIGEST, "audience");
    }

    private static List<Blob> chunks(int count) {
        List<Blob> result = new ArrayList<>();
        for (int i = 0; i < count; i++) result.add(chunk(i));
        return result;
    }

    private static Blob chunk(int index) {
        return new Blob("sha256:" + String.format("%064x", index), 1, "application/octet-stream");
    }

    // These ordinary concurrent collections report their real size. A one-shot hook fixes the
    // permitted mutation window between the caller's size observation and snapshot traversal.
    private static <T> List<T> atIteration(List<T> initial, Consumer<List<T>> mutation) {
        return new CopyOnWriteArrayList<T>(initial) {
            private boolean changed;
            @Override public Iterator<T> iterator() {
                if (!changed) {
                    changed = true;
                    mutation.accept(this);
                }
                return super.iterator();
            }
        };
    }

    private static Map<String, ResolvedModelBinding> atTraversal(
            Map<String, ResolvedModelBinding> initial,
            Consumer<Map<String, ResolvedModelBinding>> mutation) {
        return new ConcurrentHashMap<String, ResolvedModelBinding>(initial) {
            private boolean changed;
            @Override public void forEach(BiConsumer<? super String, ? super ResolvedModelBinding> action) {
                if (!changed) {
                    changed = true;
                    mutation.accept(this);
                }
                super.forEach(action);
            }
        };
    }
}
