package io.github.ohyusu.longo.code.evidence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class CodeEvidenceSnapshotBoundTest {
    private static final String DIGEST = "a".repeat(64);

    @Test
    void executionEvidenceRejectsGrowthBeforeItsStreamSnapshot() {
        var occurrences = new CopyOnWriteArrayList<Map<String, Object>>(occurrences(64)) {
            @Override
            public Spliterator<Map<String, Object>> spliterator() {
                concurrentGrowth(() -> add(Map.of("occurrence", 64)));
                return super.spliterator();
            }
        };

        var failure = assertThrows(IllegalArgumentException.class,
                () -> new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", occurrences, true));

        assertEquals("command occurrence evidence exceeds the product bound", failure.getMessage());
        assertEquals(65, occurrences.size());
    }

    @Test
    void recoveryRejectsGrowthBeforeItsOwnedPathSnapshots() {
        Map<String, String> originals = growingFiles("absent");
        Map<String, String> expected = growingFiles(DIGEST);

        var failure = assertThrows(IllegalArgumentException.class,
                () -> new CodeDeliveryRecoveryState(originals, expected, DIGEST));

        assertEquals("originalFiles exceeds the bounded recovery path limit", failure.getMessage());
        assertEquals(CodeDeliveryRecoveryState.MAX_FILES + 1, originals.size());
    }

    @Test
    void executionEvidenceAcceptsTheExactLimitAndOwnsItsSnapshot() {
        var supplied = occurrences(64);
        var evidence = new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", supplied, true);
        supplied.clear();

        assertEquals(64, evidence.commandOccurrences().size());
        assertEquals(63, evidence.commandOccurrences().get(63).get("occurrence"));
        assertThrows(UnsupportedOperationException.class, () -> evidence.commandOccurrences().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> evidence.commandOccurrences().get(0).put("occurrence", -1));
    }

    @Test
    void recoveryAcceptsTheExactLimitAndOwnsItsSnapshots() {
        var originals = files(CodeDeliveryRecoveryState.MAX_FILES, "absent");
        var expected = files(CodeDeliveryRecoveryState.MAX_FILES, DIGEST);
        var state = new CodeDeliveryRecoveryState(originals, expected, DIGEST);
        originals.clear();
        expected.clear();

        assertEquals(CodeDeliveryRecoveryState.MAX_FILES, state.originalFiles().size());
        assertEquals(state.originalFiles().keySet(), state.expectedFiles().keySet());
        assertThrows(UnsupportedOperationException.class, () -> state.expectedFiles().clear());
    }

    @Test
    void alreadyOversizedInputsRemainRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new CodeRunOutcome.ExecutionEvidence("WORKSPACE_WRITE", occurrences(65), true));
        assertThrows(IllegalArgumentException.class,
                () -> new CodeDeliveryRecoveryState(files(CodeDeliveryRecoveryState.MAX_FILES + 1, "absent"),
                        files(CodeDeliveryRecoveryState.MAX_FILES + 1, DIGEST), DIGEST));
    }

    private static ArrayList<Map<String, Object>> occurrences(int count) {
        var values = new ArrayList<Map<String, Object>>();
        for (int index = 0; index < count; index++) {
            values.add(Map.of("occurrence", index));
        }
        return values;
    }

    private static LinkedHashMap<String, String> files(int count, String digest) {
        var values = new LinkedHashMap<String, String>();
        for (int index = 0; index < count; index++) {
            values.put("file-" + index, digest);
        }
        return values;
    }

    private static Map<String, String> growingFiles(String digest) {
        var values = new ConcurrentHashMap<String, String>() {
            @Override
            public Set<Map.Entry<String, String>> entrySet() {
                concurrentGrowth(() -> put("file-" + CodeDeliveryRecoveryState.MAX_FILES, digest));
                return super.entrySet();
            }
        };
        values.putAll(files(CodeDeliveryRecoveryState.MAX_FILES, digest));
        return values;
    }

    private static void concurrentGrowth(Runnable growth) {
        var task = new FutureTask<Void>(() -> {
            growth.run();
            return null;
        });
        var worker = new Thread(task, "code-evidence-snapshot-growth");
        worker.start();
        try {
            task.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Snapshot growth was interrupted", interrupted);
        } catch (Exception failure) {
            throw new AssertionError("Concurrent input growth did not finish", failure);
        } finally {
            worker.interrupt();
            try {
                worker.join(2_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Snapshot growth worker was not joined", interrupted);
            }
            assertFalse(worker.isAlive(), "Snapshot growth worker did not terminate");
        }
    }
}
