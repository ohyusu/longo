package io.github.ohyusu.longo.durable.material;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class ExecutionRequirementTest {
    @Test
    void independentCanonicalVectorPreservesAnOriginalDifferentProcess() throws Exception {
        byte[] bytes = resource("requirement.json");
        String digest = new String(resource("requirement.sha256"), StandardCharsets.UTF_8).trim();
        ExecutionRequirement original = ExecutionRequirement.read(bytes, digest);
        assertArrayEquals(bytes, original.bytes());
        assertEquals("sha256:" + "4".repeat(64), original.processDefinitionRef());
        // Historical reads must not replace the original process with this JVM's bundled source.
        assertEquals("sha256:" + "3".repeat(64), original.deploymentRef());
        assertEquals(digest, original.digest());
    }

    @Test
    void readerRejectsUnknownDuplicateNoncanonicalAndFalseIdentity() throws Exception {
        String original = new String(resource("requirement.json"), StandardCharsets.UTF_8);
        String digest = new String(resource("requirement.sha256"), StandardCharsets.UTF_8).trim();
        for (String invalid :
                new String[] {" " + original, original.replace("{", "{\"extra\":\"x\","),
                original.replace("{", "{\"schema\":\"cfa.execution-requirement/1\","),
                original.replace("\"frameSchema\":\"4\"", "\"frameSchema\":\"04\""),
                original.replace("\"frameSchema\":\"4\"", "\"frameSchema\":\"5\"")}) {
            assertThrows(IllegalArgumentException.class, () -> ExecutionRequirement.read(invalid.getBytes(
                            StandardCharsets.UTF_8), digest));
        }
        assertThrows(IllegalArgumentException.class, () -> ExecutionRequirement.read(original.getBytes(
                        StandardCharsets.UTF_8), "sha256:" + "9".repeat(64)));
    }

    @Test
    void registrationAndBindingBothParticipateInTheRequiredIdentity() throws Exception {
        ExecutionRegistration registration = ExecutionRegistration.read(resource("registration.json"));
        ReleaseManifest release;
        try (var input = getClass().getResourceAsStream("/material-v2/release.json")) {
            assertNotNull(input);
            release = ReleaseManifest.read(input.readAllBytes());
        }
        ExecutionRequirement original = ExecutionRequirement.create(release, registration, "a".repeat(64));
        original.validateRegistration(registration, "a".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> original.validateRegistration(registration, "b".repeat(64)));
        assertNotEquals(original.digest(), ExecutionRequirement.create(release, registration, "b".repeat(64)).digest());
        ExecutionRegistration changed = new ExecutionRegistration("sha256:" + "7".repeat(64),
                registration.resourceBindings(), registration.modelBindings(), registration.resolvedDefaults(),
                registration.modelRoutes(), registration.toolRoutes());
        assertThrows(IllegalArgumentException.class, () -> original.validateRegistration(changed, "a".repeat(64)));
        assertThrows(IllegalArgumentException.class, () -> ExecutionRequirement.create(release, changed, "a".repeat(64)));
    }

    private static byte[] resource(String name) throws Exception {
        try (var input = ExecutionRequirementTest.class.getResourceAsStream("/execution-registration/" + name)) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }
}
