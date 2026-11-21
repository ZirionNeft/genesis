package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.*;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class HytaleContactAuthorizationTest {
    private static Request request(){return new Request(UUID.randomUUID(),UUID.randomUUID(),new NpcIdentity(ContentId.parse("test:world"),UUID.randomUUID(),UUID.randomUUID()),Intent.ADOPT);}
    private static IResourceStorage resources(){return new IResourceStorage(){
        public <T extends Resource<E>,E> CompletableFuture<T> load(Store<E> store,ComponentRegistry.Data<E> data,ResourceType<E,T> type){throw new AssertionError();}
        public <T extends Resource<E>,E> CompletableFuture<Void> save(Store<E> store,ComponentRegistry.Data<E> data,ResourceType<E,T> type,T resource){throw new AssertionError();}
        public <T extends Resource<E>,E> CompletableFuture<Void> remove(Store<E> store,ComponentRegistry.Data<E> data,ResourceType<E,T> type){throw new AssertionError();}
    };}
    @Test void absentActorNeverProducesAnAuthorizationVersionOrNativeGrant() {
        var registry=new ComponentRegistry<EntityStore>();var store=registry.addStore(null,resources());var request=request();
        try {
            var result=HytaleContactAuthorization.inspect(request,null,null,store);assertEquals(Gate.BLOCKED,result.actor());assertEquals(Gate.BLOCKED,result.permission());
            assertTrue(result.failures().contains(HytaleContactAuthorization.Failure.NO_ACTOR));
            var authorization=HytaleContactAuthorization.collect(request,null,null,store);assertTrue(authorization.version().isEmpty());assertEquals(Gate.BLOCKED,authorization.permission());
        } finally {registry.shutdown();}
    }
    @Test void offWorldThreadInspectionCannotBecomeAClaim() throws Exception {
        var registry=new ComponentRegistry<EntityStore>();var store=registry.addStore(null,resources());
        try {
            var future=CompletableFuture.supplyAsync(()->HytaleContactAuthorization.inspect(request(),null,null,store));
            assertInstanceOf(IllegalStateException.class,assertThrows(ExecutionException.class,()->future.get(5,TimeUnit.SECONDS)).getCause());
        } finally {registry.shutdown();}
    }
}
