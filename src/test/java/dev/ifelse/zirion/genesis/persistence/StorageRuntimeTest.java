package dev.ifelse.zirion.genesis.persistence;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class StorageRuntimeTest {
    @TempDir Path dir;
    static final ServerConfig.Storage CONFIG=new CatalogLoader().loadBundled(StorageRuntimeTest.class.getClassLoader()).defaults().storage();
    StorageRuntime start(){return StorageRuntime.start(dir,CONFIG,Duration.ofMillis(200));}
    static <T>T await(CompletableFuture<T> f)throws Exception{return f.get(10,TimeUnit.SECONDS);}
    static void failure(CompletableFuture<?> f){assertThrows(ExecutionException.class,()->f.get(10,TimeUnit.SECONDS));}
    @Test void freshCreateReopenAndExclusiveOwner()throws Exception{
        var first=start();var id=await(first.ready());assertEquals(StorageRuntime.State.READY,first.state());
        var competing=start();failure(competing.ready());await(competing.closeAsync());
        assertEquals(id,await(first.ready()));await(first.closeAsync());
        var second=start();assertEquals(id,await(second.ready()));await(second.closeAsync());assertEquals(StorageRuntime.State.CLOSED,second.state());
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
        var changed=new ServerConfig.Storage(CONFIG.provider(),CONFIG.requiredConsistency(),CONFIG.failIfUnavailable(),CONFIG.allowExperimental(),CONFIG.nativeStorage(),new ServerConfig.Sqlite("another.db",CONFIG.sqlite().journalMode(),CONFIG.sqlite().synchronous()),CONFIG.postgresql(),CONFIG.backup(),CONFIG.migration());
        var other=StorageRuntime.start(dir,changed,Duration.ofSeconds(1));failure(other.ready());await(other.closeAsync());assertFalse(Files.exists(dir.resolve("another.db")));
        var nativeConfig=new ServerConfig.Storage(ServerConfig.Provider.HYTALE_NATIVE,CONFIG.requiredConsistency(),CONFIG.failIfUnavailable(),CONFIG.allowExperimental(),CONFIG.nativeStorage(),CONFIG.sqlite(),CONFIG.postgresql(),CONFIG.backup(),CONFIG.migration());
        var unavailable=StorageRuntime.start(dir,nativeConfig,Duration.ofSeconds(1));failure(unavailable.ready());await(unavailable.closeAsync());assertArrayEquals(pin,Files.readAllBytes(dir.resolve(StorageRuntime.SELECTION)));
    }
    @Test void closeDrainsTrackedWorkEvenWhenCallerCancelsItsView()throws Exception{
        var runtime=start();await(runtime.ready());var entered=new CountDownLatch(1);var finish=new CompletableFuture<String>();
        var view=runtime.use(repo->{entered.countDown();return finish;});assertTrue(entered.await(5,TimeUnit.SECONDS));view.cancel(false);
        var close=runtime.closeAsync();assertFalse(close.isDone());failure(runtime.use(repo->CompletableFuture.completedFuture("late")));
        finish.complete("done");await(close);var reopened=start();await(reopened.ready());await(reopened.closeAsync());
    }
    @Test void stoppingDuringOpenDoesNotPublishUsableStoreOrLeakTheLock()throws Exception{
        var runtime=start();await(runtime.closeAsync());assertEquals(StorageRuntime.State.CLOSED,runtime.state());
        failure(runtime.use(repo->CompletableFuture.completedFuture("late")));
        var next=start();await(next.ready());await(next.closeAsync());
    }
    @Test void preexistingUnselectedFileIsNotAdopted()throws Exception{
        var file=dir.resolve(CONFIG.sqlite().file());Files.writeString(file,"unselected");var runtime=start();failure(runtime.ready());await(runtime.closeAsync());assertEquals("unselected",Files.readString(file));assertFalse(Files.exists(dir.resolve(StorageRuntime.SELECTION)));
    }
}
