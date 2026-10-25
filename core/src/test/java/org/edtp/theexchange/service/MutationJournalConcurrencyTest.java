package org.edtp.theexchange.service;

import org.edtp.theexchange.storage.DatabaseManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MutationJournalConcurrencyTest {
    @TempDir Path directory;

    private LoopbackMutationTestCluster cluster() throws Exception {
        return new LoopbackMutationTestCluster(directory, 30_000, true, 8, true,
                ObservedDatabase::new);
    }

    @Test
    void normalSuccessDoesNotAccessRecoveryDatabase() throws Exception {
        try (var cluster = cluster()) {
            ObservedDatabase a = (ObservedDatabase) cluster.a.database;
            ObservedDatabase b = (ObservedDatabase) cluster.b.database;
            var receipt = cluster.executeFromA(cluster.putRequest("fast", 0)).get(5, TimeUnit.SECONDS);
            assertTrue(receipt.result().isSuccess());
            receipt.acknowledgeSettlement();
            awaitClosed(cluster);
            cluster.a.coordinator.checkpointOutstanding();
            cluster.b.coordinator.checkpointOutstanding();
            assertEquals(0, a.writes.get() + b.writes.get());
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void delayedCheckpointCannotResurrectSettledTake(boolean inbound, boolean pending) throws Exception {
        try (var cluster = cluster()) {
            var node = inbound ? cluster.b : cluster.a;
            ObservedDatabase db = (ObservedDatabase) node.database;
            cluster.seedRemote(0, cluster.item("minecraft:stone", 1));
            var request = cluster.takeRequest("checkpoint-race", 0, "minecraft:stone", 1, 1);
            if (pending) cluster.b.inventory.pauseExecution(request.getTransactionId());
            var result = cluster.executeFromA(request);
            if (pending) cluster.b.inventory.awaitExecutionStarted(request.getTransactionId());
            else result.get(5, TimeUnit.SECONDS);
            db.pauseNextLock.set(true);
            var checkpoint = CompletableFuture.runAsync(node.coordinator::checkpointOutstanding);
            try {
                await(db.paused);
                if (pending) cluster.b.inventory.completeExecution(request.getTransactionId());
                var receipt = result.get(5, TimeUnit.SECONDS);
                assertTrue(receipt.result().isSuccess());
                assertEquals(1, receipt.result().getTransferredItem().getCount());
                receipt.acknowledgeSettlement();
                awaitClosed(cluster);
            } finally {
                db.release.countDown();
                checkpoint.get(5, TimeUnit.SECONDS);
            }
            // Drain writes submitted during the first checkpoint as well.
            cluster.a.coordinator.checkpointOutstanding();
            cluster.b.coordinator.checkpointOutstanding();
            assertTrue(cluster.a.journal.loadAll().isEmpty(), "closed transaction was resurrected");
            assertTrue(cluster.b.journal.loadAll().isEmpty(), "closed inbound transaction was resurrected");
            try (var restored = new MutationTransactionCoordinator(30_000, null, cluster.a.journal, cluster.a.vault)) {
                assertEquals(0, restored.outboundCount());
                assertTrue(cluster.a.vault.list(request.getPlayerUuid()).isEmpty(),
                        "the already delivered TAKE must not be delivered again on restart");
            }
            assertEquals(1, cluster.b.inventory.commits(request.getTransactionId()));
        }
    }

    @Test
    void closeDrainsCheckpointsQueuedBehindASlowWrite() throws Exception {
        try (var cluster = cluster()) {
            ObservedDatabase db = (ObservedDatabase) cluster.a.database;
            var request = cluster.putRequest("close-checkpoint", 0);
            cluster.b.inventory.pauseExecution(request.getTransactionId());
            var result = cluster.executeFromA(request);
            cluster.b.inventory.awaitExecutionStarted(request.getTransactionId());
            db.pauseNextLock.set(true);
            var checkpoint = CompletableFuture.runAsync(cluster.a.coordinator::checkpointOutstanding);
            CompletableFuture<Void> closing = null;
            try {
                await(db.paused);
                cluster.b.inventory.completeExecution(request.getTransactionId());
                assertTrue(result.get(5, TimeUnit.SECONDS).result().isSuccess());
                cluster.a.manager.shutdown();
                closing = CompletableFuture.runAsync(cluster.a.coordinator::close);
                var closeResult = closing;
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> closeResult.get(200, TimeUnit.MILLISECONDS));
            } finally {
                db.release.countDown();
                checkpoint.get(5, TimeUnit.SECONDS);
                if (closing != null) closing.get(5, TimeUnit.SECONDS);
            }
            var entries = cluster.a.journal.loadAll();
            assertEquals(1, entries.size());
            assertEquals("DECIDED", entries.getFirst().state());
            assertTrue(entries.getFirst().result().isSuccess());
            assertEquals(request.getTransactionId(), entries.getFirst().request().getTransactionId());
        }
    }

    @Test
    void slowDatabaseDoesNotBlockHealthyTransactions() throws Exception {
        try (var cluster = cluster()) {
            var first = cluster.executeFromA(cluster.putRequest("first", 0)).get(5, TimeUnit.SECONDS);
            assertTrue(first.result().isSuccess());
            cluster.a.database.lock();
            try {
                first.acknowledgeSettlement();
                var second = cluster.executeFromA(cluster.putRequest("second", 1)).get(2, TimeUnit.SECONDS);
                assertTrue(second.result().isSuccess());
                second.acknowledgeSettlement();
                awaitClosed(cluster);
            } finally {
                cluster.a.database.unlock();
            }
            assertEquals(2, cluster.remoteCommits());
        }
    }

    private static void awaitClosed(LoopbackMutationTestCluster cluster) {
        LoopbackMutationTestCluster.await(() -> cluster.a.coordinator.outboundCount() == 0
                        && cluster.b.coordinator.inboundCount() == 0,
                Duration.ofSeconds(5), "transactions did not close");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "barrier timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static final class ObservedDatabase extends DatabaseManager {
        private final AtomicInteger writes = new AtomicInteger();
        private final AtomicBoolean pauseNextLock = new AtomicBoolean();
        private final CountDownLatch paused = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private Connection observed;

        private ObservedDatabase(Path path) { super(path.toString()); }

        @Override public void initialize() {
            super.initialize();
            Connection delegate = super.getConnection();
            observed = (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("prepareStatement")
                                && args[0] instanceof String sql
                                && (sql.startsWith("INSERT INTO mutation_recovery")
                                || sql.startsWith("DELETE FROM mutation_recovery"))) {
                            writes.incrementAndGet();
                        }
                        try { return method.invoke(delegate, args); }
                        catch (InvocationTargetException error) { throw error.getCause(); }
                    });
        }

        @Override public Connection getConnection() { return observed; }

        @Override public void lock() {
            if (pauseNextLock.compareAndSet(true, false)) {
                paused.countDown();
                await(release);
            }
            super.lock();
        }
    }
}
