package io.github.ohyusu.longo.api.profile;

import io.github.ohyusu.longo.api.profile.EffectiveProfile.Action;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextCapabilities;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ContextPolicy;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.Execution;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.Formats;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ForkLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.Limits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.LocalControlRecovery;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.LocalExecution;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.LocalRetention;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.MemoryLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.PgControlRecovery;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.PgExecution;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.PgRetention;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.SessionLimits;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.Value;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;

/** One current structural contract. Capability composition never authenticates or enables a runtime. */
final class EffectiveProfileContracts {
    private EffectiveProfileContracts() {}

    private static final List<GuaranteeRef> LOCAL_GUARANTEES = List.of(GuaranteeRef.of("cfa.cancel.before-start-zero-"
                    + "dispatch", 1), GuaranteeRef.of("cfa.cancel.explicit-ack", 1),
            GuaranteeRef.of("cfa.command.original-receipt", 1),
            GuaranteeRef.of("cfa.command.scope-authoritative-lookup", 1),
            GuaranteeRef.of("cfa.observation.consistent-cut", 1),
            GuaranteeRef.of("cfa.retention.open-scope-key-preservation", 1),
            GuaranteeRef.of("cfa.session.parent-create-recovery", 1),
            GuaranteeRef.of("cfa.session.serial-history-at-start", 1));

    private static final List<String> LOCAL_FORMATS = List.of("cfa.control-authority-ack/1",
            "cfa.control-integrity-conflict/1", "cfa.control-never-claimed-closure/1", "cfa.session-atomic-control/1",
            "cfa.turn-barrier/1", "compileflow-agent.command-material/v1", "compileflow-agent.command-trust/v1",
            "compileflow-agent.effect-evidence/v1", "compileflow-agent.message-payload/v1",
            "compileflow-agent.output-artifact/v1", "compileflow-agent.release/v1",
            "compileflow-agent.runtime-attestation/v1", "compileflow-agent.runtime-compatibility/v1",
            "compileflow-agent.runtime-descriptor/v1", "compileflow-agent.session-binding/v1",
            "compileflow-agent.step-material/v1", "compileflow-agent.tool-result-payload/v1");

    private static final List<String> CHILD_FORMATS = List.of(
            "cfa.child-adoption/1", "cfa.child-delivery/1", "cfa.child-work/1");

    private static final List<String> REVIEWED_SKILL_FORMATS = List.of(
            "cfa.release-execution-subject/1", "cfa.release-result-adoption/1",
            "cfa.skill-review-policy/1", "cfa.skill-review/1", "cfa.skill-snapshot/1");

    private static final List<String> PUBLICATION_FORMATS = List.of(
            "cfa.turn-publication/1", "cfa.turn-publication-view/1");

    private static final List<String> MEMORY_FORMATS=List.of("cfa.memory-adoption/1","cfa.memory-claim/1","cfa.memory-source-state/1");

    private static final List<String> MANAGED_MEMORY_FORMATS=List.of("cfa.memory-adoption/1","cfa.memory-claim/1","cfa.memory-scope-identity/1","cfa.memory-source-evidence/1","cfa.memory-source-state/1");

    private static final List<String> CONTEXT_FORMATS=List.of("cfa.context-preparation/1","cfa.context-work/2","cfa.context-state/1","cfa.context-candidate/1","cfa.context-source-manifest/1","cfa.context-adoption/1");

    private static final List<GuaranteeRef> FORK_GUARANTEES = List.of(
            GuaranteeRef.of("cfa.session.fork-no-effect-replay", 1),
            GuaranteeRef.of("cfa.session.fork-original-source", 1),
            GuaranteeRef.of("cfa.session.fork-replace-exact-exclusion", 1));

    private static final List<String> FORK_FORMATS = List.of("cfa.fork-source-view/1", "cfa.fork-source/1");

    private static final List<String> WORKSPACE_FORMATS = List.of(
            "cfa.interaction-adoption/1", "cfa.interaction-decision/1", "cfa.interaction-preclusion/1",
            "cfa.interaction-source/1", "compileflow-agent.approval-fact/v1", "compileflow-agent.approval-policy/v1",
            "compileflow-agent.invocation-authority/v1", "cfa.prepared-workspace-view/1",
            "cfa.prepared-workspace-operation/1",
            "compileflow-agent.workspace-command-environment/v1", "compileflow-agent.workspace-command-runner/v1");

    private static final List<String> BUSINESS_FORMATS = List.of(
            "cfa.interaction-adoption/1", "cfa.interaction-decision/1", "cfa.interaction-preclusion/1",
            "cfa.interaction-source/1", "cfa.prepared-business-operation/1", "cfa.prepared-business-view/1", "cfa.business-receipt/1",
            "compileflow-agent.approval-fact/v1", "compileflow-agent.approval-policy/v1",
            "compileflow-agent.invocation-authority/v1");

    private static final List<Action> BASE_ACTIONS =
            List.of(Action.CANCEL_TURN, Action.CLOSE_NEW_WORK, Action.SEAL_COMMANDS, Action.SUBMIT);


    private static final Comparator<GuaranteeRef> GUARANTEE_ORDER =
            Comparator.comparing(GuaranteeRef::id).thenComparingLong(GuaranteeRef::version);

    static List<Capability> capabilities(List<Capability> capabilities) {
        var result = copy(capabilities, 0, Capability.values().length, "capabilities");
        Capability previous = null;
        for (Capability capability : result) {
            require(previous == null || previous.name().compareTo(capability.name()) < 0,
                    "Capabilities must be unique and ordered");
            previous = capability;
        }
        return result;
    }

    static void validateLocalActions(List<Action> actions) {
        validateActions(actions);
        require(!actions.contains(Action.RESPOND), "Local execution does not support interactions");
    }

    static void validatePgActions(List<Action> actions) {
        validateActions(actions);
    }

    private static void validateActions(List<Action> actions) {
        require(actions.containsAll(BASE_ACTIONS), "Required execution actions are missing");
        Action previous = null;
        for (Action action : actions) {
            require(previous == null || previous.name().compareTo(action.name()) < 0,
                    "Execution actions must be unique and ordered");
            previous = action;
        }
    }

    static void validateFormats(Formats formats) {
        require(formats.wireWriter().equals("1") && formats.wireReaders().equals(List.of("1")),
                "Wire format declaration is invalid");
        require(formats.intentWriter().equals("cfa.command-intent/1")
                && formats.intentReaders().equals(List.of("cfa.command-intent/1")),
                "Intent format declaration is invalid");
        require(formats.profileWriter().equals("cfa.effective-profile/1")
                && formats.profileReaders().equals(List.of("cfa.effective-profile/1")),
                "Profile format declaration is invalid");
        validateMaterialFormats(formats.materialWriters());
        validateMaterialFormats(formats.materialReaders());
    }

    /** These views are derived together from one declaration, never inferred from one another. */
    private record Closure(List<Action> actions, List<GuaranteeRef> guarantees, List<String> materials) {}

    private static Closure closure(String id, List<Capability> capabilities,
            Optional<ContextCapabilities> contextPolicies) {
        boolean local = id.equals("local-owner-session");
        boolean trusted = id.equals("pg-trusted-write");
        var actions = EnumSet.copyOf(BASE_ACTIONS);
        var guarantees = new TreeSet<>(GUARANTEE_ORDER);
        guarantees.addAll(LOCAL_GUARANTEES);
        var materials = new TreeSet<>(LOCAL_FORMATS);
        if (!local) {
            guarantees.addAll(List.of(
                    GuaranteeRef.of("cfa.cancel.before-bind-zero-run", 1),
                    GuaranteeRef.of("cfa.control.same-target-redelivery", 1),
                    GuaranteeRef.of("cfa.material.exact-release-recovery", 1),
                    GuaranteeRef.of("cfa.session.atomic-first-bind", 1)));
            materials.addAll(List.of("cfa.content-cleanup/1", "cfa.control-first-stop-proof/1",
                    "cfa.retention-permit/1", "cfa.source-retention-ack/1"));
        }
        if (trusted) {
            actions.add(Action.RESPOND);
            guarantees.addAll(List.of(GuaranteeRef.of("cfa.approval.exact-prepared-call", 1),
                    GuaranteeRef.of("cfa.effect.target-receipt-reconciliation", 1),
                    GuaranteeRef.of("cfa.effect.target-transactional-authorization", 1)));
            materials.addAll(List.of("cfa.interaction-adoption/1", "cfa.interaction-decision/1",
                    "cfa.interaction-preclusion/1", "cfa.interaction-source/1",
                    "compileflow-agent.approval-fact/v1", "compileflow-agent.approval-policy/v1",
                    "compileflow-agent.dispatch-evidence/v1", "compileflow-agent.invocation-authority/v1",
                    "compileflow-agent.prepared-call-view/v1", "compileflow-agent.prepared-call/v1",
                    "compileflow-agent.refund-intent/v1", "compileflow-agent.refund-result/v1",
                    "compileflow-agent.target-receipt/v1"));
        }
        for (Capability capability : capabilities) {
            switch (capability) {
                case SESSION_UPDATES -> {
                    actions.add(Action.UPDATE_SESSION);
                    materials.add(SessionConfiguration.SCHEMA);
                }
                case TURN_PAUSE -> {
                    actions.addAll(List.of(Action.PAUSE_TURN, Action.RESUME_TURN));
                    materials.add("cfa.turn-pause-application/1");
                }
                case CHILD_SESSIONS -> {
                    actions.addAll(List.of(Action.SUBMIT_CHILD, Action.SETTLE_CHILD_WORK));
                    guarantees.addAll(List.of(GuaranteeRef.of("cfa.child.same-session-follow-up", 1),
                            GuaranteeRef.of("cfa.child.exact-source-adoption", 1),
                            GuaranteeRef.of("cfa.child.required-work-barrier", 1)));
                    materials.addAll(CHILD_FORMATS);
                }
                case REVIEWED_SKILLS -> {
                    guarantees.addAll(List.of(GuaranteeRef.of("cfa.release.current-execution-admission", 1),
                            GuaranteeRef.of("cfa.release.revocation-ordered-adoption", 1),
                            GuaranteeRef.of("cfa.skill.reviewed-release-materials", 1)));
                    materials.addAll(REVIEWED_SKILL_FORMATS);
                }
                case TURN_PUBLICATION -> {
                    guarantees.add(GuaranteeRef.of("cfa.turn.publication-before-settlement", 1));
                    materials.addAll(PUBLICATION_FORMATS);
                }
                case MEMORY -> {
                    actions.addAll(List.of(Action.CONTRIBUTE_MEMORY, Action.REVOKE_MEMORY_SOURCE, Action.USE_MEMORY));
                    guarantees.addAll(List.of(GuaranteeRef.of("cfa.memory.exact-source-revision", 1),
                            GuaranteeRef.of("cfa.memory.current-use-fence", 1),
                            GuaranteeRef.of("cfa.memory.revocation-preserves-history", 1)));
                    materials.addAll(local ? MEMORY_FORMATS : MANAGED_MEMORY_FORMATS);
                }
                case CONTEXT -> {
                    actions.addAll(List.of(Action.PREPARE_CONTEXT, Action.CANCEL_CONTEXT_WORK, Action.USE_CONTEXT));
                    guarantees.addAll(List.of(GuaranteeRef.of("cfa.context.original-operation-receipt", 1),
                            GuaranteeRef.of("cfa.context.exact-prefix-adoption", 1),
                            GuaranteeRef.of("cfa.context.current-source-fence", 1)));
                    materials.addAll(CONTEXT_FORMATS);
                    if (!local) {
                        materials.add(ContextCapabilities.SCHEMA);
                    }
                }
                case SESSION_FORKS -> {
                    actions.add(Action.FORK_SESSION);
                    guarantees.addAll(FORK_GUARANTEES);
                    materials.addAll(FORK_FORMATS);
                }
                case BUSINESS_OPERATIONS -> {
                    actions.add(Action.RESPOND);
                    guarantees.add(GuaranteeRef.of("cfa.approval.exact-prepared-call", 1));
                    materials.addAll(BUSINESS_FORMATS);
                }
                case WORKSPACE_OPERATIONS -> {
                    actions.add(Action.RESPOND);
                    guarantees.add(GuaranteeRef.of("cfa.approval.exact-prepared-call", 1));
                    materials.addAll(WORKSPACE_FORMATS);
                }
            }
        }
        if (contextPolicies.stream().flatMap(c -> c.policies().stream())
                .anyMatch(p -> p.kind() == ContextPreparationRequest.Kind.SUMMARY)) {
            guarantees.add(GuaranteeRef.of("cfa.context.shared-model-budget", 1));
            materials.add("cfa.context-summary-request/1");
        }
        return new Closure(actions.stream().sorted(Comparator.comparing(Enum::name)).toList(),
                List.copyOf(guarantees), List.copyOf(materials));
    }

    static void validateProfile(Value value) {
        boolean local = value.id().equals("local-owner-session");
        boolean trusted = value.id().equals("pg-trusted-write");
        require(local || trusted || value.id().equals("pg-session"), "Effective profile identity is unsupported");
        require(local
                ? value.execution() instanceof LocalExecution && value.retention() instanceof LocalRetention
                        && value.controlRecovery() instanceof LocalControlRecovery
                : value.execution() instanceof PgExecution && value.retention() instanceof PgRetention
                        && value.controlRecovery() instanceof PgControlRecovery,
                "Effective profile branches do not match");
        var s = value.limits().session();
        require(s.maxAcceptedTurns() <= (local ? 1_024L : 65_536L), "Accepted turn limit exceeds its profile bound");
        require(value.supports(Capability.SESSION_UPDATES) == (s.maxSessionUpdates() > 0),
                "Session update declaration and allowance do not match");
        require(value.supports(Capability.TURN_PAUSE) == (s.maxSessionPauseCauses() > 0),
                "Pause declaration and allowance do not match");
        require(s.maxChildSessions() > 0 == (s.maxChildGoals() > 0),
                "Child Session and goal allowances must be declared together");
        require(value.supports(Capability.CHILD_SESSIONS) == (s.maxChildGoals() > 0),
                "Child declaration and allowances do not match");
        require(value.supports(Capability.MEMORY) == value.limits().memory().isPresent(),
                "Memory declaration and bounds do not match");
        require(value.supports(Capability.CONTEXT) == value.limits().context().isPresent(),
                "Context declaration and bounds do not match");
        require(value.supports(Capability.SESSION_FORKS) == value.limits().forks().isPresent(),
                "Fork declaration and bounds do not match");
        require(!local || !value.supports(Capability.REVIEWED_SKILLS) && !value.supports(Capability.TURN_PUBLICATION),
                "Reviewed execution and publication require PostgreSQL");
        require(!value.supports(Capability.WORKSPACE_OPERATIONS) || value.id().equals("pg-session"),
                "Workspace operations require the pg-session execution branch");
        require(!value.supports(Capability.BUSINESS_OPERATIONS) || value.id().equals("pg-session"),
                "Business operations require the pg-session execution branch");
        require(!(value.supports(Capability.BUSINESS_OPERATIONS) && value.supports(Capability.WORKSPACE_OPERATIONS)),
                "One registered operation runtime must own each Session");
        if (value.supports(Capability.WORKSPACE_OPERATIONS) || value.supports(Capability.BUSINESS_OPERATIONS)) {
            require(s.maxInteractionsPerTurn() >= 1 && s.maxInteractionsPerTurn() <= 8,
                    "Operation approval allowance must be 1..8 per Turn");
        } else {
            require(s.maxInteractionsPerTurn() == (trusted ? 8 : 0), "Interaction allowance does not match the profile");
        }
        boolean managedContext = !local && value.supports(Capability.CONTEXT);
        require(value.contextCapabilities().isPresent() == managedContext, "Context policies/declaration mismatch");
        if (managedContext) {
            require(value.supports(Capability.TURN_PUBLICATION), "Managed Context requires publication");
        }
        Closure expected = closure(value.id(), value.capabilities(), value.contextCapabilities());
        require(value.execution().actions().equals(expected.actions()), "Effective profile actions do not match");
        require(value.guarantees().equals(expected.guarantees()), "Effective profile guarantees do not match");
        require(value.formats().materialWriters().equals(expected.materials())
                        && value.formats().materialReaders().equals(expected.materials()),
                "Effective profile material formats do not match");
        require(s.maxAcceptedCommands() == commandCapacity(value.limits()),
                "Command capacity does not match its exact reserve formula");
    }

    private static long commandCapacity(Limits limits) {
        var s = limits.session();
        try {
            long capacity = Math.addExact(Math.multiplyExact(2L, s.maxAcceptedTurns()), s.maxExtraCancelCommands());
            capacity = Math.addExact(capacity, Math.multiplyExact(s.maxAcceptedTurns(), s.maxInteractionsPerTurn()));
            capacity = Math.addExact(capacity, Math.addExact(2L, s.maxSessionUpdates()));
            capacity = Math.addExact(capacity, Math.multiplyExact(2L, s.maxSessionPauseCauses()));
            capacity = Math.addExact(capacity, Math.multiplyExact(2L, s.maxChildGoals()));
            if (limits.memory().isPresent()) {
                var memory = limits.memory().orElseThrow();
                capacity = Math.addExact(capacity, Math.addExact(memory.maxContributions(), memory.maxSourceRevocations()));
            }
            if (limits.context().isPresent()) {
                capacity = Math.addExact(capacity, Math.multiplyExact(2L, limits.context().orElseThrow().maxPreparations()));
            }
            return capacity;
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Command capacity exceeds its count domain");
        }
    }

    private static Formats formats(List<String> materials) {
        return Formats.of("1", List.of("1"), "cfa.command-intent/1", List.of("cfa.command-intent/1"),
                "cfa.effective-profile/1", List.of("cfa.effective-profile/1"), materials, materials);
    }

    private static Execution execution(Execution original, List<Action> actions) {
        if (original instanceof LocalExecution local) {
            return LocalExecution.of(local.authorityIncarnation(), actions);
        }
        var pg = (PgExecution) original;
        return PgExecution.of(pg.transactionDomainRef(), actions, pg.qualificationRef());
    }

    private static Limits withSession(Limits limits, SessionLimits session) {
        return Limits.of(session, limits.observation(), limits.materials(), limits.memory(), limits.context(), limits.forks());
    }

    private static SessionLimits session(SessionLimits s, long interactions, long updates, long pauses,
            long childSessions, long childGoals) {
        return SessionLimits.of(s.maxAcceptedTurns(), s.maxQueuedTurns(), s.maxActiveTurns(),
                s.maxInputBytesPerCommand(), s.maxRetainedInputBytes(), s.maxAcceptedCommands(),
                s.maxExtraCancelCommands(), interactions, updates, pauses, childSessions, childGoals);
    }

    private static EffectiveProfile compose(String id, List<Capability> capabilities, Execution execution,
            Limits limits, EffectiveProfile.Retention retention, EffectiveProfile.ControlRecovery recovery,
            Optional<ContextCapabilities> contextPolicies) {
        Closure closure = closure(id, capabilities, contextPolicies);
        var s = limits.session();
        var reserved = SessionLimits.of(s.maxAcceptedTurns(), s.maxQueuedTurns(), s.maxActiveTurns(),
                s.maxInputBytesPerCommand(), s.maxRetainedInputBytes(), commandCapacity(limits),
                s.maxExtraCancelCommands(), s.maxInteractionsPerTurn(), s.maxSessionUpdates(),
                s.maxSessionPauseCauses(), s.maxChildSessions(), s.maxChildGoals());
        var value = Value.of(id, capabilities, execution(execution, closure.actions()), closure.guarantees(),
                withSession(limits, reserved), retention, recovery, formats(closure.materials()), contextPolicies);
        return EffectiveProfile.of(value, ProfileCodec.encode(value).digest());
    }

    private static EffectiveProfile add(Value v, Capability capability, Limits limits,
            Optional<ContextCapabilities> contextPolicies) {
        require(!v.supports(capability), "Capability is already declared");
        var capabilities = new ArrayList<>(v.capabilities());
        capabilities.add(capability);
        capabilities.sort(Comparator.comparing(Enum::name));
        return compose(v.id(), capabilities, v.execution(), limits, v.retention(), v.controlRecovery(), contextPolicies);
    }

    static EffectiveProfile local(String authorityIncarnation, Limits limits) {
        return compose("local-owner-session", List.of(), LocalExecution.of(authorityIncarnation, BASE_ACTIONS),
                limits, LocalRetention.of(), LocalControlRecovery.of(), Optional.empty());
    }

    static EffectiveProfile restrictSessionLimits(EffectiveProfile base, long turns, long queued, long inputBytes) {
        var v = Objects.requireNonNull(base, "base").value();
        var s = v.limits().session();
        require(turns <= s.maxAcceptedTurns() && queued <= Math.min(turns, s.maxQueuedTurns())
                        && inputBytes <= s.maxInputBytesPerCommand(),
                "Requested limits exceed the original profile");
        var next = SessionLimits.of(turns, queued, s.maxActiveTurns(), inputBytes, s.maxRetainedInputBytes(),
                s.maxAcceptedCommands(), Math.min(s.maxExtraCancelCommands(), Math.multiplyExact(8L, turns)),
                s.maxInteractionsPerTurn(), s.maxSessionUpdates(), s.maxSessionPauseCauses(),
                s.maxChildSessions(), s.maxChildGoals());
        return compose(v.id(), v.capabilities(), v.execution(), withSession(v.limits(), next),
                v.retention(), v.controlRecovery(), v.contextCapabilities());
    }

    static EffectiveProfile withSessionUpdates(EffectiveProfile base, long allowance) {
        var v = Objects.requireNonNull(base, "base").value(); var s = v.limits().session();
        require(allowance >= 1 && allowance <= 65_536, "Session update allowance must be 1..65536");
        return add(v, Capability.SESSION_UPDATES, withSession(v.limits(), session(s, s.maxInteractionsPerTurn(),
                allowance, s.maxSessionPauseCauses(), s.maxChildSessions(), s.maxChildGoals())), v.contextCapabilities());
    }

    static EffectiveProfile withTurnPauseControls(EffectiveProfile base, long allowance) {
        var v = Objects.requireNonNull(base, "base").value(); var s = v.limits().session();
        require(allowance >= 1 && allowance <= 1_024, "Pause allowance must be 1..1024");
        return add(v, Capability.TURN_PAUSE, withSession(v.limits(), session(s, s.maxInteractionsPerTurn(),
                s.maxSessionUpdates(), allowance, s.maxChildSessions(), s.maxChildGoals())), v.contextCapabilities());
    }

    private static EffectiveProfile child(EffectiveProfile base, long sessions, long goals, boolean local) {
        var v = Objects.requireNonNull(base, "base").value(); var s = v.limits().session();
        require((v.execution() instanceof LocalExecution) == local, "Child execution branch does not match");
        require(sessions >= 1 && sessions <= 64 && goals >= 1 && goals <= 1024,
                "Child allowances are outside their bounds");
        return add(v, Capability.CHILD_SESSIONS, withSession(v.limits(), session(s, s.maxInteractionsPerTurn(),
                s.maxSessionUpdates(), s.maxSessionPauseCauses(), sessions, goals)), v.contextCapabilities());
    }

    static EffectiveProfile withChildSessions(EffectiveProfile base, long sessions, long goals) {
        return child(base, sessions, goals, true);
    }

    static EffectiveProfile withManagedChildSessions(EffectiveProfile base, long sessions, long goals) {
        return child(base, sessions, goals, false);
    }

    static EffectiveProfile withReviewedSkills(EffectiveProfile base) {
        var v = Objects.requireNonNull(base, "base").value();
        return add(v, Capability.REVIEWED_SKILLS, v.limits(), v.contextCapabilities());
    }

    static EffectiveProfile withTurnPublication(EffectiveProfile base) {
        var v = Objects.requireNonNull(base, "base").value();
        return add(v, Capability.TURN_PUBLICATION, v.limits(), v.contextCapabilities());
    }

    private static EffectiveProfile memory(EffectiveProfile base, boolean local) {
        var v = Objects.requireNonNull(base, "base").value(); var l = v.limits();
        require((v.execution() instanceof LocalExecution) == local, "Memory execution branch does not match");
        return add(v, Capability.MEMORY, Limits.of(l.session(), l.observation(), l.materials(),
                Optional.of(MemoryLimits.standard()), l.context(), l.forks()), v.contextCapabilities());
    }

    static EffectiveProfile withMemory(EffectiveProfile base) {
        return memory(base, true);
    }

    static EffectiveProfile withManagedMemory(EffectiveProfile base) {
        return memory(base, false);
    }

    static EffectiveProfile withContextOperations(EffectiveProfile base, ContextLimits bounds) {
        var v = Objects.requireNonNull(base, "base").value(); var l = v.limits();
        require(v.execution() instanceof LocalExecution, "Local Context requires Local execution");
        return add(v, Capability.CONTEXT, Limits.of(l.session(), l.observation(), l.materials(),
                l.memory(), Optional.of(Objects.requireNonNull(bounds, "bounds")), l.forks()), Optional.empty());
    }

    static EffectiveProfile withManagedRetrieval(EffectiveProfile base, ContextLimits bounds, List<String> policyIds) {
        return withManagedContextPolicies(base, bounds, ContextPreparationRequest.Kind.RETRIEVAL, policyIds);
    }

    static EffectiveProfile withManagedSummaries(EffectiveProfile base, List<String> policyIds) {
        var v = Objects.requireNonNull(base, "base").value();
        require(v.execution() instanceof PgExecution && v.supports(Capability.CONTEXT),
                "Managed Summary requires explicit Managed Context bounds");
        return withManagedSummaries(base, v.limits().context().orElseThrow(), policyIds);
    }

    static EffectiveProfile withManagedSummaries(EffectiveProfile base, ContextLimits bounds, List<String> policyIds) {
        return withManagedContextPolicies(base, bounds, ContextPreparationRequest.Kind.SUMMARY, policyIds);
    }

    private static EffectiveProfile withManagedContextPolicies(EffectiveProfile base, ContextLimits bounds,
            ContextPreparationRequest.Kind kind, List<String> policyIds) {
        var v = Objects.requireNonNull(base, "base").value(); var l = v.limits();
        require(v.execution() instanceof PgExecution, "Managed Context requires PostgreSQL");
        Objects.requireNonNull(bounds, "bounds");
        if (v.supports(Capability.CONTEXT)) {
            require(l.context().orElseThrow().equals(bounds), "Existing Context bounds do not match");
        }
        var policies = new ArrayList<>(v.contextCapabilities().map(ContextCapabilities::policies).orElse(List.of()));
        require(policies.stream().noneMatch(p -> p.kind() == kind), "Context policy kind is already declared");
        policies.addAll(copy(policyIds, 1, 16, "policyIds").stream().map(id -> new ContextPolicy(kind, id)).toList());
        policies.sort(Comparator.comparing((ContextPolicy p) -> p.kind().name()).thenComparing(ContextPolicy::policyId));
        var contextPolicies = Optional.of(new ContextCapabilities(policies, 1));
        if (v.supports(Capability.CONTEXT)) {
            return compose(v.id(), v.capabilities(), v.execution(), l, v.retention(), v.controlRecovery(), contextPolicies);
        }
        return add(v, Capability.CONTEXT, Limits.of(l.session(), l.observation(), l.materials(),
                l.memory(), Optional.of(bounds), l.forks()), contextPolicies);
    }

    static EffectiveProfile withSessionForks(EffectiveProfile base, ForkLimits bounds) {
        var v = Objects.requireNonNull(base, "base").value(); var l = v.limits();
        return add(v, Capability.SESSION_FORKS, Limits.of(l.session(), l.observation(), l.materials(),
                l.memory(), l.context(), Optional.of(Objects.requireNonNull(bounds, "bounds"))), v.contextCapabilities());
    }

    static EffectiveProfile withWorkspaceOperations(EffectiveProfile base, long allowance) {
        var v = Objects.requireNonNull(base, "base").value(); var s = v.limits().session();
        require(allowance >= 1 && allowance <= 8, "Workspace approval allowance must be 1..8 per Turn");
        return add(v, Capability.WORKSPACE_OPERATIONS, withSession(v.limits(), session(s, allowance,
                s.maxSessionUpdates(), s.maxSessionPauseCauses(), s.maxChildSessions(), s.maxChildGoals())),
                v.contextCapabilities());
    }

    static EffectiveProfile withBusinessOperations(EffectiveProfile base, long allowance) {
        var v = Objects.requireNonNull(base, "base").value(); var s = v.limits().session();
        require(allowance >= 1 && allowance <= 8, "Business approval allowance must be 1..8 per Turn");
        return add(v, Capability.BUSINESS_OPERATIONS, withSession(v.limits(), session(s, allowance,
                s.maxSessionUpdates(), s.maxSessionPauseCauses(), s.maxChildSessions(), s.maxChildGoals())),
                v.contextCapabilities());
    }

    private static void validateMaterialFormats(List<String> formats) {
        for (int index = 0; index < formats.size(); index++) {
            String value = formats.get(index);
            boolean qualified = value.startsWith("compileflow-agent.") && value.endsWith("/v1");
            boolean scoped = value.startsWith("cfa.") && (value.endsWith("/1") || value.equals("cfa.context-work/2"));
            int start = qualified ? 18 : 4;
            int end = value.length() - (qualified ? 3 : 2);
            require((qualified || scoped) && start < end, "Material format identifier is invalid");
            for (int position = start; position < end; position++) {
                char unit = value.charAt(position);
                require(unit >= 'a' && unit <= 'z' || unit == '-'
                        || scoped && (unit >= '0' && unit <= '9' || unit == '.'),
                        "Material format identifier is invalid");
            }
            require(formats.indexOf(value) == index, "Material format declaration contains duplicates");
        }
    }

    static <T> List<T> copy(List<T> values, int minimum, int maximum, String field) {
        Objects.requireNonNull(values, field);
        List<T> snapshot = new ArrayList<>();
        for (T value : values) {
            require(snapshot.size() < maximum, "Profile collection size is invalid");
            snapshot.add(Objects.requireNonNull(value, "profile collection element"));
        }
        require(snapshot.size() >= minimum && snapshot.size() <= maximum, "Profile collection size is invalid");
        return List.copyOf(snapshot);
    }

    static void require(boolean valid, String message) {
        if (!valid) {
            throw new IllegalArgumentException(message);
        }
    }
}
