package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.management.ReleaseDependencies;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentApplication;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.durable.session.TrustedInteractionActor;
import io.github.ohyusu.longo.durable.session.InteractionAction;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionEndpoint;
import io.github.ohyusu.longo.http.ManagementEndpoint;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;

/**
 * Fixed registered-domain Managed composition using the existing CF-backed PostgreSQL application.
 * No request creates a worker, DataSource, model loop or second command ledger.
 * @hidden
 */
public final class ManagedAgentService implements SessionEndpoint, ManagementEndpoint, AutoCloseable {
    /**
     * Observed service lifecycle, separate from business execution states. @hidden
     */
    public enum State {
        ASSEMBLED,
        STARTING,
        RUNNING,
        DRAINING,
        DRAINED,
        CLOSING,
        CLOSED,
        FAILED
    }

    /**
     * Sanitized operational snapshot; it is not a database availability guarantee. @hidden
     */
    public record Readiness(State state, int registeredDomains, int runningDomains, int unhealthyDomains, boolean ready) {}

    private final Map<DomainKey, PostgresDurableAgentApplication> applications;
    private final List<PostgresDurableAgentApplication> ordered;
    private final Map<DomainKey, ManagedModelProgress> modelProgress;
    private final ReentrantLock lifecycle = new ReentrantLock();
    private volatile State state = State.ASSEMBLED;
    private boolean closeAttempted;
    private boolean cleanupUnconfirmed;

    private ManagedAgentService(Map<DomainKey, PostgresDurableAgentApplication> applications,
            Map<DomainKey, ManagedModelProgress> modelProgress) {
        this.applications = Collections.unmodifiableMap(new LinkedHashMap<>(applications));
        this.ordered = List.copyOf(applications.values());
        this.modelProgress = Map.copyOf(modelProgress);
    }

    /**
     * Validates a fixed registry, then assembles actual applications without starting work.
     * Construction failure closes every application already created. Borrowed resources remain borrowed.
     * @param domains complete explicit registrations
     * @param maximumDomains configured host domain capacity, from 1 through 1024
     * @return assembled service, requiring explicit start before writes
     */
    public static ManagedAgentService assemble(List<ManagedDomain> domains, int maximumDomains) {
        if (maximumDomains < 1 || maximumDomains > 1024) {
            throw new IllegalArgumentException("Invalid domain capacity");
        }
        Objects.requireNonNull(domains, "domains");
        List<ManagedDomain> copy = new ArrayList<>();
        for (ManagedDomain domain : domains) {
            if (copy.size() == maximumDomains) {
                throw new IllegalArgumentException("Registered domain capacity exceeded");
            }
            copy.add(Objects.requireNonNull(domain, "domain"));
        }
        if (copy.isEmpty()) {
            throw new IllegalArgumentException("At least one explicit domain is required");
        }
        Set<DomainKey> keys = new HashSet<>();
        Set<String> scopes = new HashSet<>();
        Set<String> encryption = new HashSet<>();
        Set<DataSource> databases = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ManagedDomain domain : copy) {
            if (!keys.add(domain.key()) || !scopes.add(domain.executionScope()) || !databases.add(domain.database())
                    || !encryption.add(domain.keyDigest())) {
                throw new IllegalArgumentException("Duplicate routing, storage or encryption domain registration");
            }
        }
        Map<DomainKey, PostgresDurableAgentApplication> built = new LinkedHashMap<>();
        Map<DomainKey, ManagedModelProgress> progress = new LinkedHashMap<>();
        try {
            for (ManagedDomain domain : copy) {
                var observation = new ManagedModelProgress();
                progress.put(domain.key(), observation);
                built.put(domain.key(), domain.assemble(observation.delivery()));
            }
            return new ManagedAgentService(built, progress);
        } catch (RuntimeException failure) {
            closeAll(new ArrayList<>(built.values()));
            progress.values().forEach(ManagedModelProgress::close);
            throw new LifecycleException("ASSEMBLY_FAILED", failure);
        } catch (Error failure) {
            closeAll(new ArrayList<>(built.values()));
            progress.values().forEach(ManagedModelProgress::close);
            throw failure;
        }
    }

    /**
     * Starts all registered workers; a partial failure closes the complete assembled owner.
     */
    public void start() {
        lifecycle.lock();
        try {
            if (state == State.RUNNING) {
                return;
            }
            if (state != State.ASSEMBLED && state != State.DRAINED) {
                throw new LifecycleException("START_NOT_ALLOWED");
            }
            state = State.STARTING;
            try {
                for (PostgresDurableAgentApplication application : ordered) {
                    application.start();
                }
                state = State.RUNNING;
            } catch (RuntimeException failure) {
                cleanupUnconfirmed |= !closeAll(ordered);
                if (!cleanupUnconfirmed) modelProgress.values().forEach(ManagedModelProgress::close);
                closeAttempted = true;
                state = State.FAILED;
                throw new LifecycleException("START_FAILED");
            } catch (Error failure) {
                cleanupUnconfirmed |= !closeAll(ordered);
                if (!cleanupUnconfirmed) modelProgress.values().forEach(ManagedModelProgress::close);
                closeAttempted = true;
                state = State.FAILED;
                throw failure;
            }
        } finally {
            lifecycle.unlock();
        }
    }

    /**
     * Closes the new-write gate and stops owned workers without cancelling business Runs.
     * Reads remain available while drained. Already authorized calls may still finish admission.
     */
    public void drain() {
        lifecycle.lock();
        try {
            if (state == State.DRAINED) {
                return;
            }
            if (closeAttempted || state == State.CLOSED) {
                throw new LifecycleException("DRAIN_NOT_ALLOWED");
            }
            state = State.DRAINING;
            boolean success = true;
            for (int i = ordered.size() - 1; i >= 0; i--) {
                try {
                    ordered.get(i).stop();
                } catch (RuntimeException failure) {
                    success = false;
                }
            }
            state = success ? State.DRAINED : State.FAILED;
            if (!success) {
                throw new LifecycleException("DRAIN_UNCONFIRMED");
            }
        } finally {
            lifecycle.unlock();
        }
    }

    /**
     * @return current worker and recovery observations without exposing exception text or credentials
     */
    public Readiness readiness() {
        int running = 0, unhealthy = 0;
        for (PostgresDurableAgentApplication application : ordered) {
            if (application.isRunning()) {
                running++;
            }
            if (application.lastDeliveryFailure().isPresent()) {
                unhealthy++;
            }
        }
        return new Readiness(state, ordered.size(), running, unhealthy,
                state == State.RUNNING && running == ordered.size() && unhealthy == 0);
    }

    @Override
    public SessionEndpoint.Response handle(SessionPrincipal principal, SessionEndpoint.Request request,
            Predicate<SessionPrincipal.Permission> currentAuthority) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(currentAuthority, "currentAuthority");
        // Authentication and requested-action authorization precede even registry lookup.
        if (!currentAuthority.test(ManagedEndpoint.permission(request.operation()))) {
            return ManagedEndpoint.forbidden();
        }
        PostgresDurableAgentApplication application =
                applications.get(DomainKey.of(principal.tenant(), principal.application()));
        if (application == null) {
            return ManagedEndpoint.notFound();
        }
        boolean read = ManagedEndpoint.permission(request.operation()) == SessionPrincipal.Permission.READ;
        try {
            requireServing(read);
        } catch (LifecycleException unavailable) {
            // No authority was invoked. Later lifecycle races retain their uncertain outcome.
            return ManagedEndpoint.unavailableBeforeInvocation(read);
        }
        TrustedOwner owner = new TrustedOwner(principal.actor(), principal.ownerBindingRef(), action -> {
            if (!currentAuthority.test(SessionPrincipal.Permission.valueOf(action.name()))) {
                return false;
            }
            requireServing(action == TrustedOwner.Action.READ);
            return true;
        });
        TrustedInteractionActor approver = new TrustedInteractionActor(principal.actor(), action -> {
            boolean write = action == InteractionAction.RESPOND;
            if (action == InteractionAction.DELIVER_RESPONSE
                    || !currentAuthority.test(
                            write ? SessionPrincipal.Permission.RESPOND : SessionPrincipal.Permission.READ)) {
                return false;
            }
            requireServing(!write);
            return true;
        });
        return ManagedEndpoint.handle(application.sessionAuthority(), owner, approver, request,
                modelProgress.get(DomainKey.of(principal.tenant(), principal.application())));
    }

    @Override
    public ManagementEndpoint.Response handle(ManagementPrincipal principal, ManagementEndpoint.Request request,
            Predicate<ManagementPrincipal.Permission> currentAuthority) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(currentAuthority, "currentAuthority");
        var permission = switch (request.operation()) {
            case REPLACE_POLICY -> ManagementPrincipal.Permission.UPDATE_PUBLICATION_POLICY;
            case REVOKE_RELEASE_EXECUTION -> ManagementPrincipal.Permission.REVOKE_RELEASE_EXECUTION;
            case CURRENT_POLICY, COMMAND, RELEASE_DEPENDENCIES, RELEASE_EXECUTION_ELIGIBILITY ->
                    ManagementPrincipal.Permission.READ_OPERATIONS;
        };
        if (!currentAuthority.test(permission)) {
            return ManagedManagementEndpoint.forbidden(request);
        }
        var application = applications.get(DomainKey.of(principal.tenant(), principal.application()));
        if (application == null) {
            return ManagedManagementEndpoint.notFound(request);
        }
        return ManagedManagementEndpoint.handle(application, principal, request,
                () -> {
                    if (!currentAuthority.test(permission)) {
                        return false;
                    }
                    requireManagementServing(request.operation());
                    return true;
                }, () -> ReleaseDependencies.ServiceState.valueOf(state.name()));
    }

    /**
     * Assembles a borrowed operations gate over one already registered application's original Host.
     * Call this from trusted bootstrap code and mount the returned gate in the existing Java HTTP/RPC
     * service. The domain is fixed before requests arrive; this method creates no worker or resource owner.
     * Recovery remains available while draining because confirming an existing business fact does not
     * admit new business work. Every gate call still requires its authenticated principal and fresh authority.
     * @param domain exact pre-registered execution domain
     * @param access current original Run and business-resource ownership policy
     * @param proofs original binding/version business proof resolver, with no latest fallback
     * @param audit existing enterprise audit export
     * @return a gate borrowing this application's operator and Managed recovery
     */
    public io.github.ohyusu.longo.service.operations.DurableAgentOperations operations(DomainKey domain,
            io.github.ohyusu.longo.service.operations.DurableAgentOperations.AccessPolicy access,
            io.github.ohyusu.longo.service.operations.DurableAgentOperations.ProofResolver proofs,
            io.github.ohyusu.longo.service.operations.DurableAgentOperations.AuditSink audit) {
        Objects.requireNonNull(domain, "domain");
        Objects.requireNonNull(access, "access");
        var application = applications.get(domain);
        if (application == null) throw new IllegalArgumentException("Operations domain is not registered");
        var guardedAccess = new io.github.ohyusu.longo.service.operations.DurableAgentOperations.AccessPolicy() {
            @Override public boolean mayAccessRun(ManagementPrincipal principal, DomainKey requested,
                    io.github.ohyusu.longo.api.identity.RunId runId, ManagementPrincipal.Permission permission) {
                requireServing(true);
                boolean allowed = access.mayAccessRun(principal, requested, runId, permission);
                requireServing(true);
                return allowed;
            }
            @Override public boolean mayAccessTool(ManagementPrincipal principal, DomainKey requested,
                    io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection original,
                    ManagementPrincipal.Permission permission) {
                requireServing(true);
                boolean allowed = access.mayAccessTool(principal, requested, original, permission);
                requireServing(true);
                return allowed;
            }
        };
        return new io.github.ohyusu.longo.service.operations.DurableAgentOperations(domain,
                application.operator(), application.recovery(), guardedAccess, proofs, audit);
    }

    private void requireManagementServing(ManagementEndpoint.Operation operation) {
        boolean allowedDuringDrain = switch (operation) {
            case REPLACE_POLICY -> false;
            case CURRENT_POLICY, COMMAND, RELEASE_DEPENDENCIES, RELEASE_EXECUTION_ELIGIBILITY,
                    REVOKE_RELEASE_EXECUTION -> true;
        };
        if (state != State.RUNNING && !(allowedDuringDrain && (state == State.DRAINING || state == State.DRAINED))) {
            throw new LifecycleException("SERVICE_UNAVAILABLE");
        }
    }

    private void requireServing(boolean read) {
        boolean allowed = state == State.RUNNING || read && (state == State.DRAINING || state == State.DRAINED);
        if (!allowed) {
            throw new LifecycleException("SERVICE_UNAVAILABLE");
        }
    }

    /**
     * Closes owned applications in reverse order; never closes borrowed databases, models or tools.
     * A later call rechecks the same resources after an unconfirmed close. New work remains refused,
     * and model-progress delivery is retained until every application has confirmed its shutdown.
     */
    @Override
    public void close() {
        lifecycle.lock();
        try {
            if (state == State.CLOSED) {
                return;
            }
            state = State.CLOSING;
            closeAttempted = true;
            cleanupUnconfirmed = !closeAll(ordered);
            if (cleanupUnconfirmed) {
                state = State.FAILED;
                throw new LifecycleException("CLOSE_UNCONFIRMED");
            }
            modelProgress.values().forEach(ManagedModelProgress::close);
            state = State.CLOSED;
        } finally {
            lifecycle.unlock();
        }
    }

    private static boolean closeAll(List<PostgresDurableAgentApplication> applications) {
        boolean success = true;
        for (int i = applications.size() - 1; i >= 0; i--) {
            try {
                applications.get(i).close();
            } catch (RuntimeException failure) {
                success = false;
            }
        }
        return success;
    }

    /**
     * Sanitized service lifecycle failure; it never retains connection/configuration exception text. @hidden
     */
    public static final class LifecycleException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private LifecycleException(String code) {
            super(code);
        }

        private LifecycleException(String code, Throwable original) {
            super(code);
            // Retain diagnostic code locations without retaining provider messages, arguments or causes.
            List<StackTraceElement> locations = new ArrayList<>();
            for (int depth = 0; original != null && depth < 8; depth++, original = original.getCause()) {
                for (StackTraceElement frame : original.getStackTrace()) {
                    if (frame.getClassName().startsWith("io.github.ohyusu.longo.")
                            || frame.getClassName().startsWith("com.alibaba.compileflow.")) {
                        locations.add(frame);
                        break;
                    }
                }
            }
            if (!locations.isEmpty()) {
                setStackTrace(locations.toArray(StackTraceElement[]::new));
            }
        }
    }

    @Override
    public String toString() {
        return "ManagedAgentService[redacted]";
    }
}
