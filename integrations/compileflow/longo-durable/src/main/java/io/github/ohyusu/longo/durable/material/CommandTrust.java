package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record CommandTrust(String scopeRef, ScopeContext scopeContext, CommandRef commandRef, ActorRef actor,
        ActorRef executionSubject, SecurityAuthority securityAuthority, Instant acceptedAt) implements Material {
    public static final String SCHEMA = "compileflow-agent.command-trust/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Validates the command scope and requires the original actor to be the execution subject.
     *
     * @param scopeRef exact command scope
     * @param scopeContext tenant and application context of the scope
     * @param commandRef command whose retained trust evidence is described
     * @param actor original actor identity
     * @param executionSubject execution identity, required to equal the original actor
     * @param securityAuthority retained security authority description
     * @param acceptedAt retained acceptance time at microsecond precision
     */
    public CommandTrust {
        scopeRef = WireScalars.opaqueRef(scopeRef, "scopeRef");
        scopeContext = Objects.requireNonNull(scopeContext, "scopeContext");
        commandRef = Objects.requireNonNull(commandRef, "commandRef");
        actor = Objects.requireNonNull(actor, "actor");
        executionSubject = Objects.requireNonNull(executionSubject, "executionSubject");
        securityAuthority = Objects.requireNonNull(securityAuthority, "securityAuthority");
        acceptedAt = MaterialValues.instant(acceptedAt);
        MaterialValues.same(scopeRef, commandRef.scope(), "command scope");
        MaterialValues.same(actor, executionSubject, "execution subject");
    }

    /**
     * Decodes canonical retained command trust evidence; noncanonical encodings are rejected.
     *
     * @param bytes exact canonical JSON bytes
     * @return validated trust associations; current authentication remains the authority owner's responsibility
     */
    public static CommandTrust read(byte[] bytes) {
        return MaterialValues.read(bytes, null, CommandTrust::from);
    }

    /**
     * Decodes canonical retained command trust evidence and optionally verifies its digest.
     *
     * @param bytes exact canonical JSON bytes
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated trust associations; current authentication remains the authority owner's responsibility
     */
    public static CommandTrust read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, CommandTrust::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static CommandTrust from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "scopeRef", "scopeContext", "commandRef", "actor", "executionSubject",
                        "securityAuthority", "acceptedAt"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new CommandTrust(MaterialValues.string(f.get("scopeRef")), ScopeContext.from(f.get("scopeContext")),
                MaterialValues.commandRef(f.get("commandRef")), ActorRef.from(f.get("actor")),
                ActorRef.from(f.get("executionSubject")), SecurityAuthority.from(f.get("securityAuthority")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("acceptedAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "scopeRef", scopeRef,
                "scopeContext", scopeContext, "commandRef", commandRef, "actor", actor, "executionSubject",
                executionSubject, "securityAuthority", securityAuthority, "acceptedAt", acceptedAt);
    }

    @Override
    public String toString() {
        return "CommandTrust[redacted]";
    }
}
