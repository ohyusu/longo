package io.github.ohyusu.longo.protocol.management;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.management.ReleaseDependencies;
import io.github.ohyusu.longo.api.management.ReleaseDependencies.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ReleaseDependenciesCodecTest {
    private static final String R = "sha256:" + "1".repeat(64);
    private static final String P = "sha256:" + "2".repeat(64);
    private static final Instant SOURCE_TIME = Instant.parse("2026-10-25T12:00:00.123456Z");
    private static final Instant LOCAL_TIME = SOURCE_TIME.plusSeconds(1);

    @Test
    void independentGoldenPreservesOverlappingCountersAndSeparateObservationTimes() throws Exception {
        String golden = "{\"coverage\":\"SOURCE_DATABASE_ONLY\",\"domainRef\":\"domain\","
                + "\"local\":{\"observedAt\":\"2026-10-25T12:00:01.123456Z\","
                + "\"qualification\":\"NOT_EVALUATED\",\"registeredRequirementCount\":\"2\","
                + "\"routingMode\":\"REGISTERED\",\"serviceState\":\"DRAINED\"}," + "\"releaseRef\":\"" + R
                + "\",\"schema\":\"compileflow-agent.release-dependencies/v1\"," + "\"source\":{\"activeWaits\":\"10\","
                + "\"commands\":{\"pending\":\"19\",\"unclosedClaims\":\"21\",\"unknown\":\"20\"},"
                + "\"effects\":{\"pending\":\"11\",\"reconciling\":\"13\",\"reviewRequired\":\"14\","
                + "\"running\":\"16\",\"unknownOutcome\":\"15\"},"
                + "\"interactions\":{\"closedKnowledgeUnknown\":\"18\",\"open\":\"16\",\"responding\":\"17\"},"
                + "\"observedAt\":\"2026-10-25T12:00:00.123456Z\","
                + "\"policy\":{\"admittedForNewSessions\":true,\"defaultForNewSessions\":true," + "\"policyRef\":\"" + P
                + "\",\"revision\":\"3\"}," + "\"projection\":{\"deliveringOutbox\":\"26\",\"laggingRuns\":\"22\","
                + "\"pendingOutbox\":\"25\",\"unreleasedAdmissions\":\"24\",\"unsettledTerminalRuns\":\"23\"},"
                + "\"retention\":{\"distinctContentObjects\":\"26\",\"materialRoots\":\"27\"},"
                + "\"runs\":{\"nonTerminal\":\"7\",\"terminal\":\"8\",\"untagged\":\"9\"},"
                + "\"sessions\":{\"newWorkClosed\":\"2\",\"open\":\"3\",\"receiptCoverageFull\":\"6\","
                + "\"sealed\":\"4\",\"total\":\"9\"},"
                + "\"turns\":{\"bound\":\"5\",\"queued\":\"4\",\"terminal\":\"6\"}}}";
        byte[] bytes = utf8(golden);
        var encoded = ManagementCodec.dependencies(observation());
        assertArrayEquals(bytes, encoded.bytes());
        assertEquals("sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                encoded.digest());
        assertEquals(observation(), ManagementCodec.readDependencies(bytes, encoded.digest()));
        assertNotEquals(observation().source().observedAt(), observation().local().observedAt());
        assertEquals(15, ManagementCodec.readDependencies(bytes).source().effects().unknownOutcome());
    }

    @Test
    void absentOnlinePolicyAndZeroObservationDoNotBecomeAStaticAdmissionDecision() {
        var source = new Source(SOURCE_TIME, Optional.empty(), new Sessions(0, 0, 0, 0, 0), new Turns(0, 0, 0),
                new Runs(0, 0, 0), 0, new Effects(0, 0, 0, 0, 0), new Interactions(0, 0, 0), new Commands(0, 0, 0),
                new Projection(0, 0, 0, 0, 0), new Retention(0, 0));
        var value = new ReleaseDependencies("domain", R, source,
                new Local(LOCAL_TIME, ServiceState.RUNNING, RoutingMode.UNTAGGED, 0, Qualification.NOT_EVALUATED),
                Coverage.SOURCE_DATABASE_ONLY);
        byte[] bytes = ManagementCodec.dependencies(value).bytes();
        assertFalse(text(bytes).contains("\"policy\""));
        assertFalse(text(bytes).contains("admittedForNewSessions"));
        assertFalse(text(bytes).contains("canRetire"));
        assertEquals(value, ManagementCodec.readDependencies(bytes));
        assertTrue(ManagementCodec.readDependencies(bytes).source().policy().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(
                utf8(text(bytes).replace("\"source\":{", "\"source\":{\"policy\":null,"))));
    }

    @Test
    void closedShapesRejectDeletionClaimsScopeInjectionAndMissingOrDuplicateCounters() {
        String valid = text(ManagementCodec.dependencies(observation()).bytes());
        for (String invalid :
                List.of(valid.replace("{\"coverage\"", "{\"canRetire\":true,\"coverage\""),
                        valid.replace("\"source\":{", "\"source\":{\"database\":\"other\","),
                        valid.replace("\"commands\":{", "\"commands\":{\"owner\":\"other\","),
                        valid.replace("\"pending\":\"19\",", ""),
                        valid.replace("\"pending\":\"19\"", "\"pending\":\"19\",\"pending\":\"19\""),
                        valid.replace("\"activeWaits\":\"10\"", "\"activeWaits\":null"),
                        valid.replace("\"local\":{", "\"local\":{\"qualified\":true,"))) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(utf8(invalid)));
        }
    }

    @Test
    void exactSchemaCoverageRoutingAndQualificationCannotBeUpgradedByTheReader() {
        String valid = text(ManagementCodec.dependencies(observation()).bytes());
        for (String invalid :
                List.of(valid.replace("/v1", "/v2"), valid.replace("SOURCE_DATABASE_ONLY", "GLOBAL_COMPLETE"),
                        valid.replace("NOT_EVALUATED", "QUALIFIED"), valid.replace("REGISTERED", "LATEST_FALLBACK"),
                        valid.replace("DRAINED", "ALL_WORK_COMPLETE"), valid.replace("sha256:", "SHA256:"),
                        valid.replace("\"admittedForNewSessions\":true", "\"admittedForNewSessions\":\"true\""),
                        valid.replace("\"admittedForNewSessions\":true", "\"admittedForNewSessions\":false"))) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(utf8(invalid)));
        }
    }

    @Test
    void exactUIntStringsMicrosecondsAndCanonicalBytesAreRequired() {
        var encoded = ManagementCodec.dependencies(observation());
        String valid = text(encoded.bytes());
        for (String scalar : List.of("10", "\"01\"", "\"-1\"", "\"1.0\"", "\"9223372036854775808\"")) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(
                    utf8(valid.replace("\"activeWaits\":\"10\"", "\"activeWaits\":" + scalar))));
        }
        String maximumWaits = "\"activeWaits\":\"9223372036854775807\"";
        assertEquals(Long.MAX_VALUE,
                ManagementCodec.readDependencies(utf8(valid.replace("\"activeWaits\":\"10\"", maximumWaits))).source().activeWaits());
        for (String invalid :
                List.of(valid + "\n", valid.replace("{\"coverage\"", "{ \"coverage\""),
                        valid.replace(".123456Z", ".1234567Z"))) {
            assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(utf8(invalid)));
        }
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(encoded.bytes(), R));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> ManagementCodec.readDependencies(
                new byte[ManagementCodec.MAX_BYTES + 1]));
    }

    @Test
    void constructorsRejectNegativeCountersImpossibleSessionPartitionAndInventedUntaggedRegistration() {
        assertThrows(IllegalArgumentException.class, () -> new Effects(0, 0, -1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Sessions(1, 1, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Sessions(Long.MAX_VALUE, Long.MAX_VALUE, 1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Sessions(1, 1, 0, 0, 2));
        assertThrows(IllegalArgumentException.class, () -> new Policy(P, 0, false, false));
        assertThrows(IllegalArgumentException.class, () -> new Policy(P, 1, false, true));
        assertThrows(IllegalArgumentException.class, () -> new Local(LOCAL_TIME, ServiceState.RUNNING,
                RoutingMode.UNTAGGED, 1, Qualification.NOT_EVALUATED));
        assertThrows(IllegalArgumentException.class, () -> new Local(LOCAL_TIME.plusNanos(1), ServiceState.RUNNING,
                RoutingMode.REGISTERED, 1, Qualification.NOT_EVALUATED));
    }

    private static ReleaseDependencies observation() {
        return new ReleaseDependencies("domain", R,
                new Source(SOURCE_TIME, Optional.of(new Policy(P, 3, true, true)), new Sessions(9, 3, 2, 4, 6),
                        new Turns(4, 5, 6), new Runs(7, 8, 9), 10, new Effects(11, 16, 15, 13, 14),
                        new Interactions(16, 17, 18), new Commands(19, 20, 21), new Projection(22, 23, 24, 25, 26),
                        new Retention(27, 26)),
                new Local(LOCAL_TIME, ServiceState.DRAINED, RoutingMode.REGISTERED, 2, Qualification.NOT_EVALUATED),
                Coverage.SOURCE_DATABASE_ONLY);
    }

    private static String text(byte[] value) {
        return new String(value, StandardCharsets.UTF_8);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
