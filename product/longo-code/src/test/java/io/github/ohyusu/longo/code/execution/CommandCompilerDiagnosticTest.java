package io.github.ohyusu.longo.code.execution;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CommandCompilerDiagnosticTest {
    @Test
    void retainsOnlyTheFirstOmittedLocationAcrossArbitraryUtf8AndTerminalColorBoundaries() {
        var preview = new CommandOutputPreview(64, 48);
        String visible = "InHead.java:4: error: head\n";
        String middle = "中.ja\033[31mva\033[0m:8: 错误: 缺少定义😀\n    😀    ^\n";
        byte[] bytes = (visible + "x".repeat(70_000) + "\n" + middle + "Another.java:1: error: later\n"
                + "y".repeat(300) + "\nTail.java:9: error: tail\n").getBytes(StandardCharsets.UTF_8);
        for (int index = 0; index < bytes.length; index++) preview.append(bytes, index, 1);
        assertThat(preview.omittedCompilerDiagnostic()).isEqualTo("中.java:8: 错误: 缺少定义😀\n    😀    ^");
    }

    @Test
    void anAlreadyVisibleTailLocationAndAnOverlongUnrelatedLineAreNotRepeated() {
        var preview = new CommandOutputPreview(16, 128);
        byte[] bytes = ("z".repeat(500_000) + "\nTail.java:9: error: tail\n").getBytes(StandardCharsets.UTF_8);
        preview.append(bytes, 0, bytes.length);
        assertThat(preview.omittedCompilerDiagnostic()).isEmpty();
    }
}
