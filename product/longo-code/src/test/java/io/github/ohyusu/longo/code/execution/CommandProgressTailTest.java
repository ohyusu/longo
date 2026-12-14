package io.github.ohyusu.longo.code.execution;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CommandProgressTailTest {
    @Test
    void retainsControlAndUtf8StateAcrossEveryByteAndSnapshot() {
        String input = "中\r\n\033[31m彩色\033[0m\033(BA\u009b2J\033]0;" + "hidden".repeat(1000)
                + "\033\\B\u009dtitle\u0007C\033P" + "control".repeat(1000)
                + "\u009cD\u009fdata\033\\😀\r\nend";
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        var tail = new CommandProgressTail(64);
        for (int index = 0; index < bytes.length; index++) {
            tail.append(bytes, index, 1);
            assertThat(tail.render()).doesNotContain("hidden", "control", "title", "data", "�");
            assertThat(tail.render().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(64);
        }
        assertThat(tail.render()).isEqualTo("中\n彩色ABCD😀\nend");
        assertThat(tail.totalBytes()).isEqualTo(bytes.length);
        assertThat(tail.truncated()).isTrue();
    }

    @Test
    void dropsWholeCodePointsAndDoesNotExposeIncompleteUtf8() {
        var tail = new CommandProgressTail(7);
        byte[] bytes = "abc界😀".getBytes(StandardCharsets.UTF_8);
        tail.append(bytes, 0, bytes.length - 1);
        assertThat(tail.render()).isEqualTo("abc界");
        tail.append(bytes, bytes.length - 1, 1);
        assertThat(tail.render()).isEqualTo("界😀");
        assertThat(tail.truncated()).isTrue();
        assertThat(tail.totalBytes()).isEqualTo(bytes.length);
    }

    @Test
    void keepsBlankLinesAndResumesAfterCancelledControlSequences() {
        byte[] bytes = "a\r\n\r\n\033[123\u0018b\033]hidden\u001ac\rnext\n\t😀".getBytes(StandardCharsets.UTF_8);
        var tail = new CommandProgressTail(64);
        tail.append(bytes, 0, bytes.length);
        assertThat(tail.render()).isEqualTo("a\n\nbc\nnext\n\t😀");
        assertThat(tail.truncated()).isFalse();
    }

    @Test
    void actualEofReplacesIncompleteUtf8OnlyOnceAndDiscardsLateBytes() {
        var tail = new CommandProgressTail(64);
        byte[] bytes = {'a', (byte) 0xe7, (byte) 0x95};
        tail.append(bytes, 0, bytes.length);
        assertThat(tail.render()).isEqualTo("a");
        tail.finish(); tail.finish();
        tail.append(new byte[] {'b'}, 0, 1);
        assertThat(tail.render()).isEqualTo("a�");
        assertThat(tail.totalBytes()).isEqualTo(3);
    }

    @Test
    void eofInsideUnterminatedControlStringNeverMakesItsParametersVisible() {
        var tail = new CommandProgressTail(64);
        byte[] bytes = "a\033]0;hidden".getBytes(StandardCharsets.UTF_8);
        tail.append(bytes, 0, bytes.length);
        tail.append(new byte[] {(byte) 0xe7}, 0, 1);
        tail.finish();
        assertThat(tail.render()).isEqualTo("a");
    }

    @Test
    void replacesMalformedBytesWithoutLosingLaterText() {
        var tail = new CommandProgressTail(64);
        byte[] bytes = {'a', (byte) 0xff, 'b'};
        tail.append(bytes, 0, bytes.length);
        assertThat(tail.render()).isEqualTo("a�b");
        assertThat(tail.totalBytes()).isEqualTo(3);
    }
}
