package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Duration;
import java.util.*;

/** One original process proposal. Recovery observes original evidence and never reruns the command. @hidden */
public record PreparedWorkspaceCommand(PreparedOperationSource source, WorkspaceTarget target,
        String expectedWorkspaceDigest, CommandSpecification command) implements PreparedOperation {
    public static final String SCHEMA = WorkspacePreparedValues.SCHEMA;
    private static final Set<String> FIELDS = Set.of("schema", "kind", "source", "target", "expectedWorkspaceDigest",
            "command", "effectKind", "recoveryKind");

    public PreparedWorkspaceCommand {
        WorkspacePreparedValues.source(source, target);
        expectedWorkspaceDigest = WireScalars.digest(expectedWorkspaceDigest, "expectedWorkspaceDigest");
        Objects.requireNonNull(command, "command");
    }

    public record CommandSpecification(String mode, List<String> argv, String cwd, Blob stdin,
            SchemaContent environment, SchemaContent runner, Duration requestedTimeout,
            Duration effectiveTimeout, String timeoutSource) {
        public static final String ENVIRONMENT_SCHEMA = "compileflow-agent.workspace-command-environment/v1";
        public static final String RUNNER_SCHEMA = "compileflow-agent.workspace-command-runner/v1";
        private static final Set<String> FIELDS = Set.of("mode", "argv", "cwd", "stdin", "environment", "runner",
                "requestedTimeout", "effectiveTimeout", "timeoutSource");
        public CommandSpecification {
            if (!Set.of("argv", "shell").contains(mode)) throw MaterialValues.invalid("command mode");
            boolean shell = mode.equals("shell");
            argv = MaterialValues.list(argv, 1, 64, false, argument -> {
                MaterialValues.text(argument, 1, shell ? 65536 : 8192, "argument");
                if (argument.indexOf('\0') >= 0) throw MaterialValues.invalid("argument");
                return argument;
            });
            if (argv.stream().mapToLong(String::length).sum() > 65536) throw MaterialValues.invalid("argument bytes");
            if (shell && !(argv.size() == 3 && argv.subList(0, 2).equals(List.of("/bin/sh", "-lc"))
                    || argv.size() == 5 && argv.subList(0, 4).equals(List.of("cmd.exe", "/d", "/s", "/c"))))
                throw MaterialValues.invalid("shell invocation");
            if (shell && argv.get(argv.size() - 1).isBlank()) throw MaterialValues.invalid("shell script");
            cwd = WorkspacePreparedValues.path(cwd, true);
            Objects.requireNonNull(stdin, "stdin");
            if (stdin.byteLength() > 262144) throw MaterialValues.invalid("stdin size");
            privateMaterial(environment, ENVIRONMENT_SCHEMA, 1024 * 1024);
            privateMaterial(runner, RUNNER_SCHEMA, 65536);
            positiveDuration(requestedTimeout); positiveDuration(effectiveTimeout);
            if (effectiveTimeout.compareTo(requestedTimeout) > 0 && !"HOST_BUILD_TOOL_MAXIMUM".equals(timeoutSource)) throw MaterialValues.invalid("effective timeout");
            timeoutSource = WireScalars.opaqueRef(timeoutSource, "timeoutSource");
        }
        private static void privateMaterial(SchemaContent material, String schema, long max) {
            Objects.requireNonNull(material, "private material");
            MaterialValues.same(schema, material.schemaId(), "private material schema");
            if (material.schemaRevision() != 1 || material.content().byteLength() > max)
                throw MaterialValues.invalid("private material bound");
        }
        private static void positiveDuration(Duration value) {
            if (Objects.requireNonNull(value, "timeout").isZero() || value.isNegative()
                    || value.compareTo(Duration.ofDays(1)) > 0) throw MaterialValues.invalid("timeout");
        }
        static CommandSpecification from(RawJsonValue input) {
            var f = MaterialValues.object(input, FIELDS);
            return new CommandSpecification(MaterialValues.string(f.get("mode")),
                    MaterialValues.array(f.get("argv"), false, MaterialValues::string), MaterialValues.string(f.get("cwd")),
                    Blob.from(f.get("stdin")), SchemaContent.from(f.get("environment")), SchemaContent.from(f.get("runner")),
                    Duration.parse(MaterialValues.string(f.get("requestedTimeout"))),
                    Duration.parse(MaterialValues.string(f.get("effectiveTimeout"))), MaterialValues.string(f.get("timeoutSource")));
        }
        Map<String, Object> fields() {
            return MaterialValues.fields("mode", mode, "argv", argv, "cwd", cwd, "stdin", stdin,
                    "environment", environment, "runner", runner, "requestedTimeout", requestedTimeout.toString(),
                    "effectiveTimeout", effectiveTimeout.toString(), "timeoutSource", timeoutSource);
        }
        @Override public String toString() { return "CommandSpecification[redacted]"; }
    }

    public String schema() { return SCHEMA; }
    public String kind() { return "WORKSPACE_COMMAND"; }
    public String effectKind() { return "WRITE"; }
    public String recoveryKind() { return WorkspacePreparedValues.RECOVERY; }
    public CanonicalMaterial value() { return MaterialValues.encode(fields()); }
    public static PreparedWorkspaceCommand read(byte[] bytes, String digest) { return MaterialValues.read(bytes, digest, PreparedWorkspaceCommand::from); }
    static PreparedWorkspaceCommand from(RawJsonValue input) {
        var f = MaterialValues.object(input, FIELDS);
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        MaterialValues.same("WORKSPACE_COMMAND", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("WRITE", MaterialValues.string(f.get("effectKind")), "effectKind");
        MaterialValues.same(WorkspacePreparedValues.RECOVERY, MaterialValues.string(f.get("recoveryKind")), "recoveryKind");
        return new PreparedWorkspaceCommand(PreparedOperationSource.from(f.get("source")), WorkspaceTarget.from(f.get("target")),
                MaterialValues.string(f.get("expectedWorkspaceDigest")), CommandSpecification.from(f.get("command")));
    }
    Map<String, Object> fields() {
        return MaterialValues.fields("schema", schema(), "kind", kind(), "source", source.fields(), "target", target.fields(),
                "expectedWorkspaceDigest", expectedWorkspaceDigest, "command", command.fields(),
                "effectKind", effectKind(), "recoveryKind", recoveryKind());
    }
    @Override public String toString() { return "PreparedWorkspaceCommand[redacted]"; }
}
