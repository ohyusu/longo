package io.github.ohyusu.longo.mcp;

import static org.junit.jupiter.api.Assertions.*;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

/** Independent production-channel oracles; gates delay scheduling, never emulate channel state. */
class McpChannelRaceTest {
    @Test void revocationAfterEnqueueIsCheckedByWriterBeforeAnySecondRequestByte() throws Exception {
        FakeProcess process = new FakeProcess(false);
        McpStdioChannel channel = new McpStdioChannel(process, Duration.ofSeconds(3), Duration.ofSeconds(1));
        ExecutorService callers = Executors.newFixedThreadPool(2);
        CountDownLatch inAuthorization = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean allowed = new AtomicBoolean(true);
        AtomicInteger checks = new AtomicInteger();
        try {
            Future<?> first = callers.submit(() -> channel.request("tools/call", Map.of("name", "first"),
                    () -> { inAuthorization.countDown(); gate(release); }, () -> false, Instant.now().plusSeconds(3)));
            assertTrue(inAuthorization.await(2, TimeUnit.SECONDS));
            Future<?> second = callers.submit(() -> channel.request("tools/call", Map.of("name", "revoked"),
                    () -> { checks.incrementAndGet(); if (!allowed.get()) throw new IllegalStateException("denied"); },
                    () -> false, Instant.now().plusSeconds(3)));
            awaitPending(channel, 2);
            allowed.set(false); release.countDown();
            first.get(2, TimeUnit.SECONDS);
            McpFailure denial = cause(second);
            assertEquals("mcp.permission-denied", denial.code); assertFalse(denial.dispatched);
            assertEquals(1, checks.get()); assertEquals(1, process.output.frames.get());
            assertFalse(process.output.text().contains("revoked")); assertTrue(process.isAlive());
        } finally { release.countDown(); channel.close(); callers.shutdownNow(); assertTrue(callers.awaitTermination(2,TimeUnit.SECONDS)); }
    }

    @Test void cancellationWinsBeforeFirstByteAndDoesNotDestroyASiblingRequest() throws Exception {
        FakeProcess process = new FakeProcess(false);
        McpStdioChannel channel = new McpStdioChannel(process, Duration.ofSeconds(3), Duration.ofSeconds(1));
        ExecutorService callers = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            Future<?> request = callers.submit(() -> channel.request("tools/call", Map.of("name", "cancelled"),
                    () -> { entered.countDown(); gate(release); }, cancelled::get, Instant.now().plusSeconds(3)));
            assertTrue(entered.await(2, TimeUnit.SECONDS)); cancelled.set(true);
            McpFailure failure = cause(request); assertFalse(failure.dispatched);
            assertEquals(0, process.output.bytes.size()); release.countDown();
            channel.request("tools/call", Map.of("name", "sibling"));
            assertEquals(1, process.output.frames.get()); assertFalse(process.output.text().contains("cancelled"));
            assertFalse(process.output.text().contains("notifications/cancelled")); assertTrue(process.isAlive());
        } finally { release.countDown(); channel.close(); callers.shutdownNow(); assertTrue(callers.awaitTermination(2,TimeUnit.SECONDS)); }
    }

    @Test void aPartialFirstWriteStaysDispatchedUnknownAndIsNeverReplayed() throws Exception {
        FakeProcess process = new FakeProcess(true);
        McpStdioChannel channel = new McpStdioChannel(process, Duration.ofSeconds(3), Duration.ofSeconds(1));
        try {
            McpFailure failure = assertThrows(McpFailure.class, () -> channel.request("tools/call", Map.of("name", "partial")));
            assertTrue(failure.dispatched); assertEquals("mcp.transport-write",failure.code);
            assertEquals(1, process.output.calls.get()); assertEquals(1, process.output.bytes.size());
            McpFailure closed = assertThrows(McpFailure.class, () -> channel.request("tools/call", Map.of("name", "retry")));
            assertFalse(closed.dispatched); assertEquals(1, process.output.calls.get());
        } finally { channel.close(); }
    }

    @Test void deadProcessDoesNotProveAStillRunningReaderHasExited() throws Exception {
        StubbornInput input = new StubbornInput();
        FakeProcess process = new FakeProcess(input);
        McpStdioChannel channel = new McpStdioChannel(process, Duration.ofSeconds(3), Duration.ofMillis(100));
        try {
            assertTrue(input.entered.await(2, TimeUnit.SECONDS));
            McpFailure unconfirmed=assertThrows(McpFailure.class,channel::close);
            assertEquals("mcp.close-unconfirmed",unconfirmed.code);
            assertFalse(process.isAlive());
            Thread reader=(Thread)field("reader").get(channel); assertTrue(reader.isAlive());
            input.release.countDown(); channel.close(); assertFalse(reader.isAlive());
            for(String role:new String[]{"writer","stderr"})assertFalse(((Thread)field(role).get(channel)).isAlive());
        } finally { input.release.countDown(); channel.close(); }
    }
    private static McpFailure cause(Future<?> value) throws Exception {
        ExecutionException failure=assertThrows(ExecutionException.class,()->value.get(2,TimeUnit.SECONDS));
        assertInstanceOf(McpFailure.class,failure.getCause());return (McpFailure)failure.getCause();
    }
    private static Field field(String name)throws Exception {Field f=McpStdioChannel.class.getDeclaredField(name);f.setAccessible(true);return f;}
    private static void awaitPending(McpStdioChannel channel,int expected)throws Exception {
        Object lock=field("lifecycle").get(channel);Map<?,?> pending=(Map<?,?>)field("pending").get(channel);
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        for(;;){synchronized(lock){if(pending.size()==expected)return;}if(System.nanoTime()>=end)fail("requests were not enqueued");Thread.sleep(1);}
    }
    private static void gate(CountDownLatch latch){try{if(!latch.await(3,TimeUnit.SECONDS))throw new AssertionError("gate timeout");}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException(e);}}

    private static final class FakeProcess extends Process {
        final InputStream stdout;final PipedOutputStream reply;final PipedInputStream error=new PipedInputStream();
        final PipedOutputStream errorWriter;final Capture output;final AtomicBoolean alive=new AtomicBoolean(true);
        FakeProcess(boolean partial)throws IOException{PipedInputStream input=new PipedInputStream(8192);stdout=input;reply=new PipedOutputStream(input);errorWriter=new PipedOutputStream(error);output=new Capture(this,partial);}
        FakeProcess(InputStream stubborn)throws IOException{stdout=stubborn;reply=null;errorWriter=new PipedOutputStream(error);output=new Capture(this,false);alive.set(false);errorWriter.close();}
        @Override public OutputStream getOutputStream(){return output;}
        @Override public InputStream getInputStream(){return stdout;}
        @Override public InputStream getErrorStream(){return error;}
        @Override public int waitFor(){alive.set(false);return 0;}
        @Override public boolean waitFor(long timeout,TimeUnit unit){return !alive.get();}
        @Override public int exitValue(){if(alive.get())throw new IllegalThreadStateException();return 0;}
        @Override public boolean isAlive(){return alive.get();}
        @Override public void destroy(){alive.set(false);try{if(reply!=null)reply.close();errorWriter.close();}catch(IOException ignored){}}
        @Override public Process destroyForcibly(){destroy();return this;}
    }
    private static final class Capture extends OutputStream {
        final FakeProcess process;final boolean partial;final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        final AtomicInteger calls=new AtomicInteger(),frames=new AtomicInteger();
        Capture(FakeProcess process,boolean partial){this.process=process;this.partial=partial;}
        @Override public void write(int value)throws IOException{write(new byte[]{(byte)value},0,1);}
        @Override public synchronized void write(byte[] value,int offset,int length)throws IOException{
            calls.incrementAndGet();if(partial){bytes.write(value[offset]);throw new IOException("gated partial write");}
            bytes.write(value,offset,length);frames.incrementAndGet();
            var request=McpCodec.JSON.readTree(new String(value,offset,length,StandardCharsets.UTF_8));
            if(request.has("id")){byte[] response=McpCodec.JSON.writeValueAsBytes(Map.of("jsonrpc","2.0","id",request.get("id").asString(),"result",Map.of("resultType","complete")));
                process.reply.write(response);process.reply.write('\n');process.reply.flush();}
        }
        synchronized String text(){return bytes.toString(StandardCharsets.UTF_8);}
    }
    private static final class StubbornInput extends InputStream {
        final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        @Override public int read(){entered.countDown();boolean interrupted=false;for(;;){try{release.await();break;}catch(InterruptedException e){interrupted=true;}}if(interrupted)Thread.currentThread().interrupt();return -1;}
    }
}
