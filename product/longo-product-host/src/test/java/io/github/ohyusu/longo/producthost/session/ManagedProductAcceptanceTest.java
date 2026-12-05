package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import java.nio.file.Path;
import java.nio.file.Files;
import java.lang.reflect.Proxy;
import java.lang.reflect.InvocationTargetException;
import java.util.LinkedHashMap;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ManagedProductAcceptanceTest {
    @TempDir Path temporary;

    @Test void failedResourceSchedulingKeepsOriginalAcceptedReceiptAndDurableNavigation() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary;
        try (var f = factory.fixture()) {
            var actor = new CommandIntentInput.IntentActor("local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);
            var callbacks = new AtomicInteger();
            var assembly = ProductSessionAssembly.ephemeralDevelopment(f.access(), actor, f.store(), ref -> {})
                    .withCreationAccepted((lookup, session, kind) -> {
                        assertEquals(CommandReceipt.Kind.CREATE_SESSION, kind);
                        callbacks.incrementAndGet();
                        throw new IllegalStateException("injected resource queue unavailable");
                    });
            var scope = ParentScopeRef.of(f.created().lookupRef().scope()); var key = CommandKey.of("resource-hook");
            try (var service = new ProductSessionService(assembly)) {
                var first = service.create(scope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                var accepted = assertInstanceOf(CommandReply.Accepted.class, first.command());
                assertEquals("product.workspace-preparation-unavailable", first.projectionFailure().orElseThrow());
                var session = ((CommandReceipt.SessionCreated) accepted.result()).sessionRef();
                new ProductSessionCatalog(assembly).requireCreationProjection(session);
                var second = service.create(scope, CreateSessionRequest.defaults(), key).toCompletableFuture().join();
                assertEquals(accepted.receipt(), assertInstanceOf(CommandReply.Accepted.class, second.command()).receipt());
                assertEquals(2, callbacks.get()); assertEquals(0, f.models().get());
            }
        }
    }

    @Test void closingFacadeSkipsQueuedResourcesWithoutClosingTheOriginalAuthority() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary;
        try (var f = factory.fixture()) {
            var configurationFixture = new ManagedProductConfigurationTest();
            configurationFixture.temporary = Files.createDirectory(temporary.resolve("config"));
            var configFiles = configurationFixture.fixture();
            var value = new LinkedHashMap<>(configFiles.value());
            value.put("catalogDirectory", f.data().toString()); value.put("storeId", f.store().storeId().toString());
            value.put("workspaceRoot", f.plan().sourceRepositoryRoot().toString());
            Files.write(configFiles.file(), WorkspaceResourceDocuments.encode(value, 65_536));
            var configuration = ManagedProductConfiguration.read(configFiles.file());
            var firstRead = new CompletableFuture<CommandLookup>();
            var entered = new CountDownLatch(1); var terminated = new CountDownLatch(1);
            var lookups = new AtomicInteger();
            SessionAccess access = (SessionAccess) Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                    new Class<?>[]{SessionAccess.class}, (proxy, method, args) -> {
                        if (method.getName().equals("creationCommand")) {
                            lookups.incrementAndGet(); entered.countDown(); return firstRead;
                        }
                        try { return method.invoke(f.access(), args); }
                        catch (InvocationTargetException failed) { throw failed.getCause(); }
                    });
            var resources = new ManagedWorkspacePreparation(configuration, f.store(), access, terminated::countDown);
            var actor = new CommandIntentInput.IntentActor("local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);
            var assembly = ProductSessionAssembly.ephemeralDevelopment(access, actor, f.store(), ref -> {})
                    .withCreationAccepted(resources);
            resources.recover(assembly);
            var service = new ProductSessionService(assembly);
            var scope = ParentScopeRef.of(f.created().lookupRef().scope());
            try {
                assertInstanceOf(CommandReply.Accepted.class, service.create(scope, CreateSessionRequest.defaults(),
                        CommandKey.of("first-resource")).toCompletableFuture().join().command());
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertInstanceOf(CommandReply.Accepted.class, service.create(scope, CreateSessionRequest.defaults(),
                        CommandKey.of("queued-resource")).toCompletableFuture().join().command());
                service.close(); resources.close();
                assertFalse(terminated.await(50, TimeUnit.MILLISECONDS), "Active original read is not falsely declared settled");
                firstRead.completeExceptionally(new IllegalStateException("controlled current authority read failure"));
                assertTrue(terminated.await(5, TimeUnit.SECONDS));
                assertEquals(1, lookups.get(), "Queued resource must not enter authority or worker after close");
                assertFalse(Files.exists(f.data().resolve("catalog-v10/resource-requests")));
                assertEquals(scope.value(), f.access().creationScope().toCompletableFuture().join().scope());
                assertEquals(0, f.models().get());
            } finally {
                service.close(); resources.close(); firstRead.completeExceptionally(new IllegalStateException("test cleanup"));
            }
        }
    }
}
