package dev.ifelse.zirion.genesis.persistence;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.persistence.hytale.HytaleLedger;
import dev.ifelse.zirion.genesis.persistence.rocksdb.RocksLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class StorageRuntimeTest {
    @TempDir Path dir;
    static final ServerConfig.Storage DEFAULT = new CatalogLoader().loadBundled(StorageRuntimeTest.class.getClassLoader()).defaults().storage();
    static final ServerConfig.Storage CONFIG = new ServerConfig.Storage(ServerConfig.Provider.SQLITE, DEFAULT.requiredConsistency(),
            DEFAULT.failIfUnavailable(), DEFAULT.nativeStorage(), DEFAULT.sqlite(), DEFAULT.postgresql(),
            DEFAULT.backup(), DEFAULT.migration());
    StorageRuntime start(){return StorageRuntime.start(dir,CONFIG,Duration.ofMillis(200));}
    static <T>T await(CompletableFuture<T> f)throws Exception{return f.get(10,TimeUnit.SECONDS);}
    static void failure(CompletableFuture<?> f){assertThrows(ExecutionException.class,()->f.get(10,TimeUnit.SECONDS));}
    @Test void freshCreateReopenAndExclusiveOwner()throws Exception{
        var first=start();var id=await(first.ready());assertEquals(StorageRuntime.State.READY,first.state());
        var competing=start();failure(competing.ready());await(competing.closeAsync());
        assertEquals(id,await(first.ready()));await(first.closeAsync());
        var second=StorageRuntime.start(dir,DEFAULT,Duration.ofSeconds(1));assertEquals(id,await(second.ready()));
        assertEquals(ServerConfig.Provider.SQLITE, second.provider());await(second.closeAsync());assertEquals(StorageRuntime.State.CLOSED,second.state());
    }
    @Test void missingDatabaseAfterSelectionIsNeverRecreated()throws Exception{
        var first=start();await(first.ready());await(first.closeAsync());var file=dir.resolve(CONFIG.sqlite().file());Files.delete(file);
        byte[] pin=Files.readAllBytes(dir.resolve(StorageRuntime.SELECTION));var second=start();failure(second.ready());await(second.closeAsync());
        assertFalse(Files.exists(file));assertArrayEquals(pin,Files.readAllBytes(dir.resolve(StorageRuntime.SELECTION)));
    }
    @Test void missingOrMalformedPinAndOrphanArtifactsFailClosed()throws Exception{
        var first=start();await(first.ready());await(first.closeAsync());var file=dir.resolve(CONFIG.sqlite().file());byte[] before=Files.readAllBytes(file);
        Files.delete(dir.resolve(StorageRuntime.SELECTION));var missing=start();failure(missing.ready());await(missing.closeAsync());assertArrayEquals(before,Files.readAllBytes(file));
        Files.delete(file);var bothGone=start();failure(bothGone.ready());await(bothGone.closeAsync());assertFalse(Files.exists(file));
        Files.writeString(dir.resolve(StorageRuntime.SELECTION),"malformed");var bad=start();failure(bad.ready());await(bad.closeAsync());assertFalse(Files.exists(file));
    }
    @Test void corruptDatabaseAndInitializingPinAreRetained()throws Exception{
        var first=start();await(first.ready());await(first.closeAsync());var file=dir.resolve(CONFIG.sqlite().file());Files.writeString(file,"corrupt");
        var second=start();failure(second.ready());await(second.closeAsync());assertEquals("corrupt",Files.readString(file));
        var pin=dir.resolve(StorageRuntime.SELECTION);Files.writeString(pin,Files.readString(pin).replace("READY","INITIALIZING"));
        Files.delete(file);var incomplete=start();failure(incomplete.ready());await(incomplete.closeAsync());assertFalse(Files.exists(file));
    }
    @Test void renamedDatabaseOrExplicitUnavailableProviderCannotSwitchStore()throws Exception{
        var first=start();await(first.ready());await(first.closeAsync());byte[] pin=Files.readAllBytes(dir.resolve(StorageRuntime.SELECTION));
        var changed=new ServerConfig.Storage(CONFIG.provider(),CONFIG.requiredConsistency(),CONFIG.failIfUnavailable(),CONFIG.nativeStorage(),new ServerConfig.Sqlite("another.db",CONFIG.sqlite().journalMode(),CONFIG.sqlite().synchronous()),CONFIG.postgresql(),CONFIG.backup(),CONFIG.migration());
        var other=StorageRuntime.start(dir,changed,Duration.ofSeconds(1));failure(other.ready());await(other.closeAsync());assertFalse(Files.exists(dir.resolve("another.db")));
        var nativeConfig=new ServerConfig.Storage(ServerConfig.Provider.NATIVE,CONFIG.requiredConsistency(),CONFIG.failIfUnavailable(),CONFIG.nativeStorage(),CONFIG.sqlite(),CONFIG.postgresql(),CONFIG.backup(),CONFIG.migration());
        var unavailable=StorageRuntime.start(dir,nativeConfig,Duration.ofSeconds(1));failure(unavailable.ready());await(unavailable.closeAsync());assertArrayEquals(pin,Files.readAllBytes(dir.resolve(StorageRuntime.SELECTION)));
    }
    @Test void closeDrainsTrackedWorkEvenWhenCallerCancelsItsView()throws Exception{
        var runtime=start();await(runtime.ready());var entered=new CountDownLatch(1);var finish=new CompletableFuture<String>();
        var view=runtime.use(repo->{entered.countDown();return finish;});assertTrue(entered.await(5,TimeUnit.SECONDS));view.cancel(false);
        var close=runtime.closeAsync();assertFalse(close.isDone());failure(runtime.use(repo->CompletableFuture.completedFuture("late")));
        finish.complete("done");await(close);var reopened=start();await(reopened.ready());await(reopened.closeAsync());
    }
    @Test void freshAutoSelectsNative() throws Exception {
        var runtime = StorageRuntime.start(dir, DEFAULT, Duration.ofSeconds(1));
        try {
            await(runtime.ready());
            assertEquals(ServerConfig.Provider.NATIVE, runtime.provider());
            assertTrue(Files.exists(dir.resolve(HytaleLedger.FILE)));
            assertFalse(Files.exists(dir.resolve(DEFAULT.sqlite().file())));
        } finally { await(runtime.closeAsync()); }
    }
    @Test void explicitHytaleCreatesNativeAndAutoReopensSameStoreWithoutFallback() throws Exception {
        var nativeConfig = new ServerConfig.Storage(ServerConfig.Provider.NATIVE, CONFIG.requiredConsistency(),
                CONFIG.failIfUnavailable(), CONFIG.nativeStorage(), CONFIG.sqlite(),
                CONFIG.postgresql(), CONFIG.backup(), CONFIG.migration());
        var nativeStore = StorageRuntime.start(dir, nativeConfig, Duration.ofSeconds(1));
        UUID id = await(nativeStore.ready());
        assertEquals(ServerConfig.Provider.NATIVE, nativeStore.provider());
        await(nativeStore.closeAsync());
        assertFalse(Files.exists(dir.resolve(CONFIG.sqlite().file())));
        var pin = dir.resolve(StorageRuntime.SELECTION);
        Files.writeString(pin, Files.readString(pin).replace("\nnative\n", "\nhytale_native\n"));
        var reopened = StorageRuntime.start(dir, DEFAULT, Duration.ofSeconds(1));
        assertEquals(id, await(reopened.ready()));
        await(reopened.closeAsync());
        var path = dir.resolve(HytaleLedger.FILE);
        var corrupt = Files.writeString(path, "{}");
        var failed = StorageRuntime.start(dir, DEFAULT, Duration.ofSeconds(1));
        failure(failed.ready());
        await(failed.closeAsync());
        assertEquals("{}", Files.readString(corrupt));
        assertFalse(Files.exists(dir.resolve(CONFIG.sqlite().file())));
    }
    @Test void stoppingDuringOpenDoesNotPublishUsableStoreOrLeakTheLock()throws Exception{
        var runtime=start();await(runtime.closeAsync());assertEquals(StorageRuntime.State.CLOSED,runtime.state());
        failure(runtime.use(repo->CompletableFuture.completedFuture("late")));
        var next=start();await(next.ready());await(next.closeAsync());
    }

    @Test void explicitRocksDbCreatesStoreAndAutoReopensPinnedProvider() throws Exception {
        var rocks = new ServerConfig.Storage(ServerConfig.Provider.ROCKSDB, CONFIG.requiredConsistency(),
                CONFIG.failIfUnavailable(), CONFIG.nativeStorage(), CONFIG.sqlite(),
                CONFIG.postgresql(), CONFIG.backup(), CONFIG.migration());
        var created = StorageRuntime.start(dir, rocks, Duration.ofSeconds(1));
        UUID identity;
        try {
            identity = await(created.ready());
            assertEquals(ServerConfig.Provider.ROCKSDB, created.provider());
        } finally { await(created.closeAsync()); }
        assertTrue(Files.isDirectory(dir.resolve(RocksLedger.DIRECTORY)));
        assertEquals(new StorageRuntime.Selection(identity, ServerConfig.Provider.ROCKSDB, RocksLedger.DIRECTORY, "READY"),
                StorageRuntime.read(dir.resolve(StorageRuntime.SELECTION)));

        var reopened = StorageRuntime.start(dir, DEFAULT, Duration.ofSeconds(1));
        try {
            assertEquals(identity, await(reopened.ready()));
            assertEquals(ServerConfig.Provider.ROCKSDB, reopened.provider());
        } finally { await(reopened.closeAsync()); }
    }
    @Test void preexistingUnselectedFileIsNotAdopted()throws Exception{
        var file=dir.resolve(CONFIG.sqlite().file());Files.writeString(file,"unselected");var runtime=start();failure(runtime.ready());await(runtime.closeAsync());assertEquals("unselected",Files.readString(file));assertFalse(Files.exists(dir.resolve(StorageRuntime.SELECTION)));
    }

    @Test void failedOpenReleasesFileLockBeforeNotifyingCallers() throws Exception {
        Files.writeString(dir.resolve(StorageRuntime.SELECTION), "malformed");
        var runtime = start();
        try {
            var unlocked = runtime.ready().handle((identity, failure) -> {
                assertNotNull(failure);
                try (var channel = FileChannel.open(dir.resolve(StorageRuntime.LOCK), StandardOpenOption.WRITE);
                     var lock = channel.tryLock()) {
                    return lock != null;
                } catch (java.io.IOException error) {
                    throw new CompletionException(error);
                }
            });
            assertTrue(await(unlocked));
        } finally {
            await(runtime.closeAsync());
        }
    }
}
