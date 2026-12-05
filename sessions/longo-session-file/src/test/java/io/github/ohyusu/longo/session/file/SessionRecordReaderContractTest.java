package io.github.ohyusu.longo.session.file;

import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionRecordReaderContractTest {
    @Test
    void crlfAcrossEveryOneByteReadIsOneSeparatorAndEofRecordIsPreserved() throws Exception {
        byte[] bytes = "a\r\nb\rc\nd".getBytes(StandardCharsets.UTF_8);
        InputStream chunks = new ByteArrayInputStream(bytes) {
            @Override
            public synchronized int read(byte[] target, int offset, int length) {
                return super.read(target, offset, Math.min(length, 1));
            }
        };
        var reader = new SessionRecordReader(chunks, 1024);
        String[] values = {"a", "b", "c", "d"};
        String[] separators = {"CRLF", "CR", "LF", "EOF"};
        for (int i = 0; i < values.length; i++) {
            var record = reader.next();
            assertThat(record).isNotNull();
            assertThat(new String(record.bytes(), StandardCharsets.UTF_8)).isEqualTo(values[i]);
            assertThat(record.separator().name()).isEqualTo(separators[i]);
        }
        assertThat(reader.next()).isNull();
        assertThat(reader.bytesRead()).isEqualTo(bytes.length);
        assertThat(HexFormat.of().formatHex(reader.digest())).isEqualTo(FileSessionFixtures.digest(bytes));
    }

    @Test
    void terminalLfAddsNoEmptyRecordButConsecutiveLfHasAnActualEmptyRecord() throws Exception {
        var reader = new SessionRecordReader(new ByteArrayInputStream("a\n\n".getBytes(StandardCharsets.UTF_8)), 1024);
        assertThat(reader.next().bytes()).containsExactly((byte) 'a');
        assertThat(reader.next().bytes()).isEmpty();
        assertThat(reader.next()).isNull();
        var single = new SessionRecordReader(new ByteArrayInputStream("a\n".getBytes(StandardCharsets.UTF_8)), 1024);
        assertThat(single.next().bytes()).containsExactly((byte) 'a');
        assertThat(single.next()).isNull();
    }

    @Test
    void excessPhysicalByteProbeIsBoundedToBPlusOne() {
        class FiniteProbe extends InputStream {
            int consumed;

            @Override
            public int read() {
                if (consumed == 1025) {
                    throw new AssertionError("read beyond the one permitted overflow byte");
                }
                consumed++;
                return 'x';
            }

            @Override
            public int read(byte[] target, int offset, int length) {
                if (length > 1025 - consumed) {
                    throw new AssertionError("requested bytes beyond B+1 allowance");
                }
                for (int i = 0; i < length; i++) {
                    target[offset + i] = (byte) read();
                }
                return length;
            }
        }
        FiniteProbe source = new FiniteProbe();
        var reader = new SessionRecordReader(source, 1024);
        assertThatThrownBy(reader::next).isNotInstanceOf(AssertionError.class);
        assertThat(source.consumed).isEqualTo(1025);
    }
}
