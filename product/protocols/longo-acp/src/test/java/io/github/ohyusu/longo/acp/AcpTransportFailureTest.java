package io.github.ohyusu.longo.acp;

import com.agentclientprotocol.sdk.agent.transport.StdioAcpAgentTransport;
import com.agentclientprotocol.sdk.json.AcpJsonMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AcpTransportFailureTest {
    @Test
    void awaitPropagatesAnAsynchronousOfficialWriterFailureAfterStartReturned() throws Exception {
        var writing = new CountDownLatch(1);
        var failWrite = new CountDownLatch(1);
        var expected = new IOException("controlled writer failure");
        var output = new OutputStream() {
            @Override public void write(int value) throws IOException {
                writing.countDown();
                try {
                    if (!failWrite.await(5, TimeUnit.SECONDS)) throw new IOException("Writer gate timed out");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
                throw expected;
            }
        };
        String initialize = "{\"jsonrpc\":\"2.0\",\"id\":\"initialize\",\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":1,\"clientCapabilities\":{}}}\n";
        var transport = new StdioAcpAgentTransport(AcpJsonMapper.createDefault(),
                new ByteArrayInputStream(initialize.getBytes(StandardCharsets.UTF_8)), output);
        var caller = Executors.newSingleThreadExecutor();
        try (var edge = new LongoAcpAgent(transport, (request, key) -> {
            throw new AssertionError("Initialization cannot create a Session");
        }, 1, SessionFixture.BOUND)) {
            try {
                edge.start();
                assertTrue(writing.await(5, TimeUnit.SECONDS), "the official writer must attempt the response");
                var waiting = caller.submit(edge::await);
                failWrite.countDown();
                var failed = assertThrows(ExecutionException.class, () -> waiting.get(5, TimeUnit.SECONDS));
                var reported = assertInstanceOf(IllegalStateException.class, failed.getCause());
                Throwable cause = reported;
                while (cause.getCause() != null) cause = cause.getCause();
                assertSame(expected, cause);
            } finally {
                failWrite.countDown();
            }
        } finally {
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
