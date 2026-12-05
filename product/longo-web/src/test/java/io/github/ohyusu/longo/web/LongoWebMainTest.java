package io.github.ohyusu.longo.web;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolSchema;
import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class LongoWebMainTest {
    @Test
    void systemBrowserStartsWithReadableInputAndClosesItWithoutOpeningABrowser() throws Exception {
        var closed = new AtomicBoolean();
        var started = new AtomicBoolean();
        LongoWebMain.SystemBrowser browser = new LongoWebMain.SystemBrowser(builder -> {
            started.set(true);
            assertThat(builder.redirectInput()).isEqualTo(ProcessBuilder.Redirect.PIPE);
            assertThat(builder.redirectOutput()).isEqualTo(ProcessBuilder.Redirect.DISCARD);
            assertThat(builder.redirectError()).isEqualTo(ProcessBuilder.Redirect.DISCARD);
            return new Process() {
                public OutputStream getOutputStream() {
                    return new ByteArrayOutputStream() {
                        public void close() {
                            closed.set(true);
                        }
                    };
                }

                public InputStream getInputStream() {
                    return InputStream.nullInputStream();
                }

                public InputStream getErrorStream() {
                    return InputStream.nullInputStream();
                }

                public int waitFor() {
                    return 0;
                }

                public int exitValue() {
                    return 0;
                }

                public void destroy() {}
            };
        });
        browser.open(URI.create("http://127.0.0.1:43123/"));
        assertThat(started).isTrue();
        assertThat(closed).isTrue();
    }

    @Test
    void validatesBoundedCommandLineWithoutStartingTheServer() {
        ByteArrayOutputStream outputBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errorBytes = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(outputBytes, true, StandardCharsets.UTF_8);
        PrintStream error = new PrintStream(errorBytes, true, StandardCharsets.UTF_8);

        assertThat(LongoWebMain.run(new String[] {"--help"}, output, error, ignored -> {})).isZero();
        assertThat(outputBytes.toString(StandardCharsets.UTF_8)).contains("--startup-frame=json");

        assertThat(LongoWebMain.run(new String[] {"--listen", "0.0.0.0"}, output, error, ignored -> {}))
            .isEqualTo(2);
        assertThat(errorBytes.toString(StandardCharsets.UTF_8)).contains("unknown argument: --listen");

        errorBytes.reset();
        assertThat(LongoWebMain.run(new String[] {"--parent-pid=41329"}, output, error, ignored -> {}))
            .isEqualTo(2);
        assertThat(errorBytes.toString(StandardCharsets.UTF_8))
            .contains("--parent-pid requires --no-open and --startup-frame=json");
    }

    @Test
    void emitsOneJavaAuthoritativeZeroTokenProviderStatusAndExits() {
        ByteArrayOutputStream outputBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errorBytes = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(outputBytes, true, StandardCharsets.UTF_8);
        PrintStream error = new PrintStream(errorBytes, true, StandardCharsets.UTF_8);
        String checkedAt = Instant.parse("2026-08-26T04:05:06Z").toString();

        assertThat(LongoWebMain.run(new String[] {"--provider-status=json"}, output, error,
                ignored -> {
                    throw new AssertionError("server must not start");
                },
                () -> new AppProtocol.ProviderStatusResult("deepseek", "deepseek-v4-flash",
                        AppProtocol.ProviderConnectionStatus.READY, checkedAt)))
            .isZero();
        assertThat(outputBytes.toString(StandardCharsets.UTF_8).trim())
            .isEqualTo(
                    "{\"provider\":\"deepseek\",\"model\":\"deepseek-v4-flash\","
                    + "\"status\":\"READY\",\"checkedAt\":\"2026-08-26T04:05:06Z\"}");
        assertThat(errorBytes.toString(StandardCharsets.UTF_8)).isEmpty();
    }

    @Test
    void rejectsProviderStatusCombinedWithServerArguments() {
        ByteArrayOutputStream outputBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errorBytes = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(outputBytes, true, StandardCharsets.UTF_8);
        PrintStream error = new PrintStream(errorBytes, true, StandardCharsets.UTF_8);

        assertThat(LongoWebMain.run(new String[] {"--provider-status=json", "--no-open"}, output, error, ignored -> {}))
            .isEqualTo(2);
        assertThat(errorBytes.toString(StandardCharsets.UTF_8))
            .contains("--provider-status=json cannot be combined with server arguments");
    }

    @Test
    void emitsOneExactHostStartupFrame() {
        assertThat(LongoWebMain.startupFrame(URI.create("http://127.0.0.1:41329/"),
                URI.create("http://127.0.0.1:41329/#token=" + "A".repeat(43)), "B".repeat(22), 12345L))
            .isEqualTo(
                    "{\"protocolVersion\":1,\"pid\":12345," + "\"port\":41329,\"epoch\":\"" + "B".repeat(22) + "\","
                    + "\"appProtocolSha256\":\"" + AppProtocolSchema.sha256() + "\"," + "\"capability\":\""
                    + "A".repeat(43) + "\"}");
    }

    @Test
    void buildsExactNoShellBrowserCommands() {
        URI uri = URI.create("http://127.0.0.1:43123/");
        assertThat(LongoWebMain.SystemBrowser.commandFor("Mac OS X", uri))
            .isEqualTo(List.of("open", uri.toASCIIString()));
        assertThat(LongoWebMain.SystemBrowser.commandFor("Windows 11", uri))
            .isEqualTo(List.of("rundll32", "url.dll,FileProtocolHandler", uri.toASCIIString()));
        assertThat(LongoWebMain.SystemBrowser.commandFor("Linux", uri))
            .isEqualTo(List.of("xdg-open", uri.toASCIIString()));
    }
}
