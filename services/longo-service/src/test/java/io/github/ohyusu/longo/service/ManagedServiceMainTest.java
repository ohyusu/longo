package io.github.ohyusu.longo.service;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManagedServiceMainTest {
    @Test
    void repeatedCloseConfirmsTheSameAlreadyDrainedOwnerBeforeReleasingDependencies() throws Exception {
        ManagedAgentService service = emptyService();
        set(service, "closeAttempted", true);
        set(service, "cleanupUnconfirmed", true);
        set(service, "state", ManagedAgentService.State.FAILED);
        AtomicInteger resourcesClosed = new AtomicInteger();
        Object owner = owner(resourcesClosed::incrementAndGet, service);
        shutdown(owner);
        shutdown(owner);
        // An empty owner has now confirmed cleanup. The real blocked-worker case is covered by
        // ManagedCloseDrainPostgresTest.mainOwnerRetainsBorrowedResourcesForAnActuallyBlockedDelivery.
        assertThat(resourcesClosed).hasValue(1);
        assertThat(field(owner, "failed")).isEqualTo(false);
        assertThat(service.readiness().state()).isEqualTo(ManagedAgentService.State.CLOSED);
    }

    @Test
    void confirmedServiceCloseReleasesOwnedResourcesExactlyOnceAndInOrder() throws Exception {
        ManagedAgentService service = emptyService();
        AtomicInteger resourcesClosed = new AtomicInteger();
        Object owner = owner(() -> {
            assertThat(service.readiness().state()).isEqualTo(ManagedAgentService.State.CLOSED);
            resourcesClosed.incrementAndGet();
        }, service);
        shutdown(owner);
        shutdown(owner);
        assertThat(resourcesClosed).hasValue(1);
        assertThat(field(owner, "failed")).isEqualTo(false);
    }

    @Test
    void fatalResourceCleanupCannotSignalSuccessfulShutdown() throws Exception {
        AtomicInteger resourcesClosed = new AtomicInteger();
        AssertionError failure = new AssertionError("Owned resource cleanup failed");
        Object owner = owner(() -> {
            resourcesClosed.incrementAndGet();
            throw failure;
        }, emptyService());

        assertThatThrownBy(() -> shutdown(owner))
                .isInstanceOf(InvocationTargetException.class)
                .hasCause(failure);
        assertThat(field(owner, "failed")).isEqualTo(true);
        assertThat(((CountDownLatch) field(owner, "stopped")).getCount()).isZero();

        shutdown(owner);
        assertThat(resourcesClosed).hasValue(1);
        assertThat(field(owner, "failed")).isEqualTo(true);
    }

    private static ManagedAgentService emptyService() throws Exception {
        // Public assembly requires an actual registered PostgreSQL domain; this fixture isolates shutdown ownership.
        Constructor<ManagedAgentService> constructor = ManagedAgentService.class.getDeclaredConstructor(Map.class, Map.class);
        constructor.setAccessible(true);
        return constructor.newInstance(Map.of(), Map.of());
    }

    private static Object owner(AutoCloseable resources, ManagedAgentService service) throws Exception {
        Class<?> type = Class.forName(ManagedServiceMain.class.getName() + "$Owner");
        Constructor<?> constructor = type.getDeclaredConstructor(AutoCloseable.class);
        constructor.setAccessible(true);
        Object owner = constructor.newInstance(resources);
        set(owner, "service", service);
        return owner;
    }

    private static void shutdown(Object owner) throws Exception {
        Method method = owner.getClass().getDeclaredMethod("shutdown");
        method.setAccessible(true);
        method.invoke(owner);
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
