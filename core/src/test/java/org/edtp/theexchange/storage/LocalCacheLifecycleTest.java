package org.edtp.theexchange.storage;

import org.edtp.theexchange.compat.ItemSerializer;
import org.edtp.theexchange.model.InventoryScope;
import org.edtp.theexchange.model.NeutralItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LocalCacheLifecycleTest {
    @TempDir Path directory;
    private static final InventoryScope A = InventoryScope.player("11111111-1111-1111-1111-111111111111");
    private static final InventoryScope B = InventoryScope.player("22222222-2222-2222-2222-222222222222");
    private static final ItemSerializer SERIALIZER = new ItemSerializer() {
        public NeutralItem serialize(Object stack) { return null; }
        public Object deserialize(NeutralItem item) { return item; }
        public boolean canDeserialize(NeutralItem item) { return true; }
        public int getMaxStackSize(NeutralItem item) { return 64; }
    };

    @Test
    void simultaneousMissesShareOneLoadWithoutBlockingOtherWarehouses() throws Exception {
        DatabaseManager db = database("load");
        CountDownLatch captured = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        LocalItemStore store = new LocalItemStore(db) {
            @Override ScopeSnapshot loadScopeSnapshot(InventoryScope scope) {
                ScopeSnapshot snapshot = super.loadScopeSnapshot(scope);
                if (scope.equals(A) && loads.incrementAndGet() == 1) {
                    captured.countDown(); await(release);
                }
                return snapshot;
            }
        };
        LocalInventoryCacheManager manager = new LocalInventoryCacheManager(store, SERIALIZER, null, 1);
        store.setCacheManager(manager);
        var loading = CompletableFuture.supplyAsync(() -> manager.getOrLoad(A));
        try {
            await(captured);
            CountDownLatch started = new CountDownLatch(1);
            var mutation = CompletableFuture.supplyAsync(() -> {
                started.countDown();
                return manager.put(A, 0, item(), 0, "test");
            });
            await(started);
            assertThrows(TimeoutException.class, () -> mutation.get(200, TimeUnit.MILLISECONDS),
                    "same-scope mutation bypassed the in-flight load");
            CompletableFuture.runAsync(() -> manager.getOrLoad(B)).get(2, TimeUnit.SECONDS);
            release.countDown();
            loading.get(5, TimeUnit.SECONDS);
            assertTrue(mutation.get(5, TimeUnit.SECONDS).isSuccess());
            assertEquals(1, loads.get());
            assertEquals(1, manager.get(A, 0).getCount());
            assertEquals(1, manager.getVersion(A, 0));
        } finally {
            release.countDown(); loading.get(5, TimeUnit.SECONDS); manager.flushAll(); db.close();
        }
    }

    @Test
    void delayedWriterCannotBeOvertakenByEvictionAndDoesNotBlockMutations() throws Exception {
        DatabaseManager db = database("flush");
        CountDownLatch captured = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        LocalItemStore store = new LocalItemStore(db) {
            @Override void persistScopeSnapshot(InventoryScope scope, List<LocalInventoryCache.SlotSnapshot> slots,
                                                long timestamp, long revision) {
                if (scope.equals(A) && first.compareAndSet(true, false)) {
                    captured.countDown(); await(release);
                }
                super.persistScopeSnapshot(scope, slots, timestamp, revision);
            }
        };
        LocalInventoryCacheManager manager = new LocalInventoryCacheManager(store, SERIALIZER, null, 1);
        store.setCacheManager(manager);
        try {
            assertTrue(manager.put(A, 0, item(), 0, "first").isSuccess());
            await(captured);
            var work = CompletableFuture.runAsync(() -> {
                assertTrue(manager.put(A, 0, item(), 1, "second").isSuccess());
                manager.getOrLoad(B);
                assertTrue(manager.put(A, 1, item(), 0, "independent-slot").isSuccess());
                assertTrue(manager.put(B, 0, item(), 0, "independent-warehouse").isSuccess());
            });
            try { work.get(2, TimeUnit.SECONDS); }
            finally { release.countDown(); work.get(5, TimeUnit.SECONDS); }
            manager.flushAll();
            LocalInventoryCacheManager reloaded = new LocalInventoryCacheManager(store, SERIALIZER, null, 1);
            try {
                assertEquals(2, reloaded.get(A, 0).getCount());
                assertEquals(2, reloaded.getVersion(A, 0));
                assertEquals(1, reloaded.get(A, 1).getCount());
                assertEquals(1, reloaded.get(B, 0).getCount());
            } finally { reloaded.flushAll(); }
        } finally { release.countDown(); manager.flushAll(); db.close(); }
    }

    private DatabaseManager database(String name) {
        DatabaseManager db = new DatabaseManager(directory.resolve(name + ".db").toString());
        db.initialize();
        return db;
    }

    @Test
    void concurrentWarehousesSurviveCachePressureAndReload() throws Exception {
        DatabaseManager db = database("pressure");
        LocalItemStore store = new LocalItemStore(db);
        LocalInventoryCacheManager manager = new LocalInventoryCacheManager(store, SERIALIZER, null, 2);
        store.setCacheManager(manager);
        InventoryScope[] scopes = new InventoryScope[16];
        for (int i = 0; i < scopes.length; i++) scopes[i] = InventoryScope.player("pressure-" + i);
        ExecutorService workers = Executors.newFixedThreadPool(8);
        try {
            CompletableFuture<?>[] mutations = new CompletableFuture<?>[scopes.length];
            for (int i = 0; i < scopes.length; i++) {
                InventoryScope scope = scopes[i];
                mutations[i] = CompletableFuture.runAsync(() -> {
                    for (int version = 0; version < 100; version += 2) {
                        assertTrue(manager.put(scope, 0, item(), version, "test").isSuccess());
                        assertTrue(manager.take(scope, 0, "minecraft:stone", version + 1, 1).isSuccess());
                    }
                }, workers);
            }
            CompletableFuture.allOf(mutations).get(20, TimeUnit.SECONDS);
            manager.flushAll();
            LocalInventoryCacheManager reloaded = new LocalInventoryCacheManager(store, SERIALIZER, null, 2);
            try {
                for (InventoryScope scope : scopes) {
                    assertEquals(100, reloaded.getVersion(scope, 0));
                    NeutralItem remaining = reloaded.get(scope, 0);
                    assertTrue(remaining == null || remaining.isEmpty());
                }
            } finally { reloaded.flushAll(); }
        } finally {
            workers.close(); manager.flushAll(); db.close();
        }
    }

    @Test
    void failedLoadCanBeRetriedAndCloseDoesNotInstallAnInFlightLoad() throws Exception {
        DatabaseManager db = database("load-lifecycle");
        AtomicBoolean fail = new AtomicBoolean(true);
        CountDownLatch captured = new CountDownLatch(1), release = new CountDownLatch(1);
        LocalItemStore store = new LocalItemStore(db) {
            @Override ScopeSnapshot loadScopeSnapshot(InventoryScope scope) {
                if (fail.compareAndSet(true, false)) throw new IllegalStateException("test load failure");
                ScopeSnapshot snapshot = super.loadScopeSnapshot(scope);
                if (scope.equals(B)) { captured.countDown(); await(release); }
                return snapshot;
            }
        };
        LocalInventoryCacheManager manager = new LocalInventoryCacheManager(store, SERIALIZER, null, 2);
        try {
            assertThrows(CompletionException.class, () -> manager.getOrLoad(A));
            assertNotNull(manager.getOrLoad(A));
            var loading = CompletableFuture.supplyAsync(() -> manager.getOrLoad(B));
            await(captured);
            manager.flushAll();
            release.countDown();
            ExecutionException error = assertThrows(ExecutionException.class, () -> loading.get(5, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, error.getCause());
            assertThrows(IllegalStateException.class, () -> manager.getOrLoad(B));
        } finally { release.countDown(); manager.flushAll(); db.close(); }
    }

    private static NeutralItem item() {
        return new NeutralItem("minecraft:stone", 1, "Stone", new byte[0], false, "test");
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue(latch.await(10, TimeUnit.SECONDS), "barrier timed out"); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
    }
}
