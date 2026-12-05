package io.github.ohyusu.longo.code.execution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OciExecutionDomainTest {
    @TempDir
    Path temporary;

    @Test
    void recoversTheVersionOneDomainWithoutChangingItsPersistedIdentity() throws Exception {
        Path control = Files.createDirectory(temporary.resolve("control"));
        String name = "longo-agent-" + "a".repeat(32);
        String binding = "b".repeat(64);
        String containerId = "c".repeat(64);
        Path environment = Files.writeString(control.resolve("container-environment-123.list"), "HOME=/home/longo\n");
        Path record = Files.writeString(control.resolve(name + ".domain"),
                "longo-oci-domain-v1\n" + name + "\n" + binding + "\n" + containerId
                        + "\ncontainer-environment-123.list\nSTARTING\n", StandardCharsets.UTF_8);

        OciExecutionDomain domain = OciExecutionDomain.read(record, binding);

        assertThat(domain.name()).isEqualTo(name);
        assertThat(domain.containerId()).isEqualTo(containerId);
        assertThat(domain.requiresExitReceipt()).isTrue();
        domain.emptied();
        assertThat(OciExecutionDomain.read(record, binding).requiresExitReceipt()).isFalse();
        assertThat(Files.readAllLines(record)).containsExactly(
                "longo-oci-domain-v1", name, binding, containerId, environment.getFileName().toString(), "EMPTY");
        domain.removed();
        assertThat(record).doesNotExist();
        assertThat(environment).doesNotExist();
    }

    @Test
    void removesOnlyTheOwnedProbeFiles() throws Exception {
        String prefix = ".longo-bind-proof-";
        Path control = Files.createDirectory(temporary.resolve("control"));
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        String occurrence = "a".repeat(32);
        String binding = "b".repeat(64);
        Path marker = Files.writeString(control.resolve("binding-" + occurrence + ".probe"),
                binding + "\n" + occurrence + "\n", StandardCharsets.UTF_8);
        Path inbound = Files.writeString(workspace.resolve(prefix + occurrence + ".in"), "in");
        Path outbound = Files.writeString(workspace.resolve(prefix + occurrence + ".out"), "out");
        Path unrelated = Files.writeString(workspace.resolve(".longo-bind-proof-" + "c".repeat(32) + ".in"), "keep");

        OciExecutionDomain.recoverProbes(control, workspace, binding);

        assertThat(inbound).doesNotExist();
        assertThat(outbound).doesNotExist();
        assertThat(marker).doesNotExist();
        assertThat(unrelated).hasContent("keep");
    }

    @Test
    void retainsTheOwnershipRecordAndBothPathsWhenAnEarlierProbeIsPresent() throws Exception {
        Path control = Files.createDirectory(temporary.resolve("control"));
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        String occurrence = "a".repeat(32);
        String binding = "b".repeat(64);
        Path marker = OciExecutionDomain.prepareProbe(control, occurrence, binding);
        Path earlier = Files.writeString(workspace.resolve(".compileflow-agent-bind-proof-" + occurrence + ".in"), "earlier");
        Path current = Files.writeString(workspace.resolve(".longo-bind-proof-" + occurrence + ".out"), "current");

        assertThatThrownBy(() -> OciExecutionDomain.recoverProbes(control, workspace, binding))
                .isInstanceOf(java.io.IOException.class).hasMessageContaining("original version");

        assertThat(marker).hasContent(binding + "\n" + occurrence + "\n");
        assertThat(earlier).hasContent("earlier");
        assertThat(current).hasContent("current");
    }

    @Test
    void leavesUnrelatedProbeNamesUntouched() throws Exception {
        Path control = Files.createDirectory(temporary.resolve("control"));
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        String occurrence = "a".repeat(32);
        String binding = "b".repeat(64);
        Path marker = Files.writeString(control.resolve("binding-" + occurrence + ".probe"),
                binding + "\n" + occurrence + "\n", StandardCharsets.UTF_8);
        Path unrelated = Files.writeString(workspace.resolve(".other-product-bind-proof-" + occurrence + ".in"), "keep");
        Path current = Files.writeString(workspace.resolve(".longo-bind-proof-" + occurrence + ".out"), "current");

        OciExecutionDomain.recoverProbes(control, workspace, binding);

        assertThat(marker).doesNotExist();
        assertThat(unrelated).hasContent("keep");
        assertThat(current).doesNotExist();
    }

}
