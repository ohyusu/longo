package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;

/** Host-private complete accepted command. Never project this object into user-visible evidence or artifacts. */
public record TrustedVerifierSpec(String originalCommandDigest, String originalWorkspace, String mode,
        List<String> argv, String cwd, long requestedTimeoutMillis, long effectiveTimeoutMillis,
        String timeoutSource, String stdinBase64, Map<String,String> environment, String runnerFingerprint,
        Map<String,Object> runnerConfiguration,
        @JsonInclude(JsonInclude.Include.NON_DEFAULT) int requestedTimeoutNanosRemainder,
        @JsonInclude(JsonInclude.Include.NON_DEFAULT) int effectiveTimeoutNanosRemainder) {
    public static final int MAX_BYTES = 2 * 1024 * 1024;

    /** Constructs a specification from exact whole-millisecond timeout values. */
    public TrustedVerifierSpec(String originalCommandDigest, String originalWorkspace, String mode,
            List<String> argv, String cwd, long requestedTimeoutMillis, long effectiveTimeoutMillis,
            String timeoutSource, String stdinBase64, Map<String,String> environment, String runnerFingerprint,
            Map<String,Object> runnerConfiguration) {
        this(originalCommandDigest, originalWorkspace, mode, argv, cwd, requestedTimeoutMillis,
                effectiveTimeoutMillis, timeoutSource, stdinBase64, environment, runnerFingerprint,
                runnerConfiguration, 0, 0);
    }

    /** Preserves the accepted command's exact timeout values, including submillisecond durations. */
    public TrustedVerifierSpec(String originalCommandDigest, String originalWorkspace, String mode,
            List<String> argv, String cwd, Duration requestedTimeout, Duration effectiveTimeout,
            String timeoutSource, String stdinBase64, Map<String,String> environment, String runnerFingerprint,
            Map<String,Object> runnerConfiguration) {
        this(originalCommandDigest, originalWorkspace, mode, argv, cwd, millis(requestedTimeout),
                millis(effectiveTimeout), timeoutSource, stdinBase64, environment, runnerFingerprint,
                runnerConfiguration, requestedTimeout.getNano() % 1_000_000, effectiveTimeout.getNano() % 1_000_000);
    }

    public TrustedVerifierSpec {
        if (originalCommandDigest == null || !originalCommandDigest.matches("[a-f0-9]{64}")) throw invalid();
        if (!Path.of(originalWorkspace).isAbsolute() || !Path.of(originalWorkspace).normalize().toString().equals(originalWorkspace)) throw invalid();
        if (!Set.of("argv", "shell").contains(mode)) throw invalid();
        argv = List.copyOf(argv);
        if (mode.equals("shell")) {
            boolean unix = argv.size() == 3 && argv.subList(0, 2).equals(List.of("/bin/sh", "-lc"));
            boolean windows = argv.size() == 5 && argv.subList(0, 4).equals(List.of("cmd.exe", "/d", "/s", "/c"));
            if (!unix && !windows) throw invalid();
            String script = argv.get(argv.size() - 1);
            if (script.isBlank() || script.length() > 65_536 || script.indexOf(0) >= 0) throw invalid();
        } else if (argv.isEmpty() || argv.size() > 64
                || argv.stream().anyMatch(v -> v.isEmpty() || v.length() > 8_192 || v.indexOf(0) >= 0)
                || argv.stream().mapToInt(String::length).sum() > 65_536) throw invalid();
        if (cwd.isEmpty()) cwd = ".";
        if (Path.of(cwd).isAbsolute() || Path.of(cwd).normalize().startsWith("..") || cwd.length()>4096) throw invalid();
        Duration requestedTimeout = duration(requestedTimeoutMillis, requestedTimeoutNanosRemainder);
        Duration effectiveTimeout = duration(effectiveTimeoutMillis, effectiveTimeoutNanosRemainder);
        if (effectiveTimeout.compareTo(Duration.ofDays(1)) > 0) throw invalid();
        Objects.requireNonNull(timeoutSource); Objects.requireNonNull(runnerFingerprint);
        if (Base64.getDecoder().decode(stdinBase64).length > 262144) throw invalid();
        environment = Collections.unmodifiableMap(new TreeMap<>(environment));
        if (environment.size()>256 || environment.entrySet().stream().anyMatch(e -> e.getKey().isEmpty() || e.getKey().indexOf('=')>=0
                || e.getKey().indexOf(0)>=0 || e.getValue().indexOf(0)>=0 || e.getValue().length()>65536)) throw invalid();
        runnerConfiguration = Collections.unmodifiableMap(new TreeMap<>(runnerConfiguration));
        if (!commandDigest(mode, argv, Path.of(originalWorkspace).resolve(cwd).normalize(), environment,
                Base64.getDecoder().decode(stdinBase64), requestedTimeout, effectiveTimeout, timeoutSource,
                runnerFingerprint).equals(originalCommandDigest)) throw invalid();
    }

    /** One structural command identity shared by preparation, execution and retained-spec validation. */
    static String commandDigest(String mode, List<String> argv, Path cwd, Map<String, String> environment,
            byte[] stdin, Duration requestedTimeout, Duration effectiveTimeout, String timeoutSource,
            String runnerFingerprint) {
        return ExactTextDigests.sha256(CodeJson.write(List.of("compileflow-agent.command/v2", mode, cwd.toString(),
                argv, new TreeMap<>(environment), CodeDigests.sha256(stdin), requestedTimeout.toString(),
                effectiveTimeout.toString(), timeoutSource, runnerFingerprint)));
    }

    public Duration requestedTimeout() { return duration(requestedTimeoutMillis, requestedTimeoutNanosRemainder); }
    public Duration effectiveTimeout() { return duration(effectiveTimeoutMillis, effectiveTimeoutNanosRemainder); }
    @Override public String toString() { return "TrustedVerifierSpec[commandDigest="+originalCommandDigest+", arguments="+argv.size()+"]"; }
    public byte[] stdin() { return Base64.getDecoder().decode(stdinBase64); }
    public byte[] canonicalBytes() {
        byte[] bytes=CodeJson.write(this).getBytes(StandardCharsets.UTF_8);
        if(bytes.length>MAX_BYTES)throw invalid();return bytes;
    }
    public String digest() { return CodeDigests.sha256(canonicalBytes()); }
    public static TrustedVerifierSpec read(byte[] bytes) {
        if(bytes.length>MAX_BYTES)throw invalid();
        JsonNode n=CodeJson.object(new String(bytes,StandardCharsets.UTF_8));
        var args=new ArrayList<String>();n.get("argv").forEach(v->{if(!v.isString())throw invalid();args.add(v.stringValue());});
        var env=new TreeMap<String,String>();n.get("environment").properties().forEach(e->{if(!e.getValue().isString())throw invalid();env.put(e.getKey(),e.getValue().stringValue());});
        @SuppressWarnings("unchecked") Map<String,Object> config=new tools.jackson.databind.json.JsonMapper().convertValue(n.get("runnerConfiguration"),Map.class);
        var value=new TrustedVerifierSpec(text(n,"originalCommandDigest"),text(n,"originalWorkspace"),text(n,"mode"),args,text(n,"cwd"),
                n.get("requestedTimeoutMillis").longValue(),n.get("effectiveTimeoutMillis").longValue(),text(n,"timeoutSource"),
                text(n,"stdinBase64"),env,text(n,"runnerFingerprint"),config,
                remainder(n,"requestedTimeoutNanosRemainder"),remainder(n,"effectiveTimeoutNanosRemainder"));
        if(!Arrays.equals(bytes,value.canonicalBytes()))throw invalid();return value;
    }
    private static long millis(Duration value) {
        Objects.requireNonNull(value, "timeout");
        if (value.isZero() || value.isNegative()) throw invalid();
        try { return value.toMillis(); } catch (ArithmeticException overflow) { throw invalid(); }
    }
    private static Duration duration(long millis, int nanosRemainder) {
        if (millis < 0 || nanosRemainder < 0 || nanosRemainder >= 1_000_000
                || millis == 0 && nanosRemainder == 0) throw invalid();
        return Duration.ofMillis(millis).plusNanos(nanosRemainder);
    }
    private static int remainder(JsonNode object, String key) {
        JsonNode value = object.get(key);
        if (value == null) return 0;
        if (!value.isIntegralNumber() || !value.canConvertToInt()) throw invalid();
        return value.intValue();
    }
    private static String text(JsonNode n,String key){JsonNode v=n.get(key);if(v==null||!v.isString())throw invalid();return v.stringValue();}
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("Invalid trusted verifier specification");}
}
