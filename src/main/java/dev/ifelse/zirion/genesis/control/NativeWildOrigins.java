package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.dependency.*;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.component.system.RefChangeSystem;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.systems.NPCSystems;
import com.hypixel.hytale.server.spawning.assets.spawns.config.WorldNPCSpawn;
import com.hypixel.hytale.server.spawning.world.system.WorldSpawnJobSystems;
import com.hypixel.hytale.server.spawning.world.system.WorldSpawningSystem;
import com.hypixel.hytale.server.spawning.world.component.SpawnJobData;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.taming.WildOriginRecord;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Observe actual native world-population call sites. SPAWN/role/markers alone never assert an origin. */
final class NativeWildOrigins extends RefSystem<EntityStore> {
    private static final Map<Class<?>,String> PINS = Map.of(
            WorldSpawnJobSystems.class,"ca354c1ccf52506427acf69e91d42f3b94955c7a52b73414945bdc03505a33de",
            WorldSpawnJobSystems.Ticking.class,"c9dfde5aa01818434878f5724d2415a03bccf49a57c7b8df3a05feeeef15346a",
            WorldSpawningSystem.class,"8b3f55baef773530efcfd1aab81d73ed15b8f8a24ab78c6a9442079f6742b188",
            SpawnJobData.class,"4711814b8fa2d1c40ec9c423d34c857e8d3f7f24e92a06328170a8b74e47a77f",
            Store.class,"0b1b4f7db8b2701963b5407fdb8e52263580fbd0c49d96dad2f920fc878d0082",
            NPCPlugin.class,"88a075d069b941c0f103003cecda62a1dad8f2681bf1e2add0be0dd9938ea374",
            NPCComponent.class,"5defafd754bfd06ec784a9b854689a5f31349232b69074f7b85e0981af51d4cc");
    static final String SOURCE = sourceDigest();
    private static final String SOURCE_077 = "f148014b7c8941d817c1e457b364860b0100739cd9560f0ed5d94d7b5f58ec64";

    static boolean matchesReload(WildOriginRecord saved, WildOriginRecord observed) {
        return (SOURCE.equals(saved.sourceSha256()) || SOURCE_077.equals(saved.sourceSha256()))
                && saved.npc().equals(observed.npc())
                && saved.spawnRole().equals(observed.spawnRole())
                && saved.spawnConfig().equals(observed.spawnConfig())
                && saved.spawnInstant().equals(observed.spawnInstant());
    }

    private static String sourceDigest() {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            PINS.entrySet().stream().sorted(Comparator.comparing(e->e.getKey().getName())).forEach(e->
                    digest.update((e.getKey().getName()+":"+e.getValue()+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(digest.digest());
        }catch(Exception failure){throw new ExceptionInInitializerError(failure);}
    }
    private final NpcControlRuntime authority;
    private final Supplier<StorageRuntime> storage;
    private final HytaleLogger logger;
    private final Map<NpcIdentity,UUID> attachments = new ConcurrentHashMap<>();
    private final boolean verified;
    private final Map<SpawnJobData,Ref<ChunkStore>> jobs = Collections.synchronizedMap(new IdentityHashMap<>());
    private NativeWildOrigins(NpcControlRuntime authority,Supplier<StorageRuntime> storage,HytaleLogger logger) {
        this.authority=authority;this.storage=storage;this.logger=logger;verified=verifyArtifact();
        logger.atInfo().log("Genesis native wild origin observer artifactVerified=%s",verified);
    }
    static void install(JavaPlugin plugin,NpcControlRuntime authority,Supplier<StorageRuntime> storage) {
        var observer=new NativeWildOrigins(authority,storage,plugin.getLogger());
        plugin.getChunkStoreRegistry().registerSystem(observer.new Jobs());
        plugin.getEntityStoreRegistry().registerSystem(observer);
    }
    private final class Jobs extends RefChangeSystem<ChunkStore,SpawnJobData> {
        @Override public ComponentType<ChunkStore,SpawnJobData> componentType(){return SpawnJobData.getComponentType();}
        @Override public Query<ChunkStore> getQuery(){return componentType();}
        @Override public void onComponentAdded(Ref<ChunkStore> ref,SpawnJobData value,Store<ChunkStore> store,CommandBuffer<ChunkStore> buffer) {
            try {
                boolean natural=StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames->frames.anyMatch(f->
                        f.getDeclaringClass()==WorldSpawningSystem.class && f.getMethodName().equals("createRandomSpawnJob")));
                if(verified && authority.open() && natural)jobs.put(value,ref);
            }catch(RuntimeException unavailable){jobs.remove(value);}
        }
        @Override public void onComponentSet(Ref<ChunkStore> ref,SpawnJobData before,SpawnJobData after,Store<ChunkStore> store,CommandBuffer<ChunkStore> buffer) {
            jobs.remove(before);onComponentAdded(ref,after,store,buffer);
        }
        @Override public void onComponentRemoved(Ref<ChunkStore> ref,SpawnJobData value,Store<ChunkStore> store,CommandBuffer<ChunkStore> buffer){jobs.remove(value);}
    }
    private boolean naturalJob(Ref<EntityStore> ref,Store<EntityStore> store) {
        var transform=store.getComponent(ref,TransformComponent.getComponentType());
        if(transform==null)return false;
        var position=transform.getPosition();var chunks=store.getExternalData().getWorld().getChunkStore();
        var chunk=chunks.getChunkReference(ChunkUtil.indexChunk(ChunkUtil.chunkCoordinate(position.x()),ChunkUtil.chunkCoordinate(position.z())));
        if(chunk==null || !chunk.isValid())return false;
        var job=chunks.getStore().getComponent(chunk,SpawnJobData.getComponentType());
        var npc=store.getComponent(ref,NPCComponent.getComponentType());
        return job!=null && chunk.equals(jobs.get(job)) && !job.isSpawnFrozen() && job.getRoleIndex()==npc.getSpawnRoleIndex()
                && job.getSpawnConfigIndex()==npc.getSpawnConfiguration();
    }
    static boolean verifyArtifact() {
        try {
            for(var entry:PINS.entrySet()) {
                try(var in=entry.getKey().getResourceAsStream("/"+entry.getKey().getName().replace('.','/')+".class")) {
                    if(in==null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes())).equals(entry.getValue()))return false;
                }
            }
            return true;
        }catch(Exception failure){return false;}
    }
    static boolean nativeBirthCall() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> {
            var list=frames.limit(128).toList();
            for(int i=0;i+1<list.size();i++) {
                var frame=list.get(i);
                if(frame.getDeclaringClass()==NPCPlugin.class && frame.getMethodName().equals("spawnEntity")) {
                    var caller=list.get(i+1);
                    return caller.getDeclaringClass()==WorldSpawnJobSystems.class && caller.getMethodName().equals("spawn")
                            && list.stream().skip(i+2).anyMatch(f->f.getDeclaringClass()==WorldSpawnJobSystems.Ticking.class && f.getMethodName().equals("tick"));
                }
            }
            return false;
        });
    }
    @Override public Query<EntityStore> getQuery(){return NPCComponent.getComponentType();}
    @Override public Set<Dependency<EntityStore>> getDependencies(){return Set.of(new SystemDependency<>(Order.AFTER,NPCSystems.AddedSystem.class));}
    static WildOriginRecord birth(Ref<EntityStore> ref,Store<EntityStore> store) {
        if(!store.isInThread() || !ref.isValid())throw new IllegalStateException("World entity required");
        var npc=store.getComponent(ref,NPCComponent.getComponentType());var uuid=store.getComponent(ref,UUIDComponent.getComponentType());
        var world=store.getExternalData().getWorld();
        if(npc==null || uuid==null || npc.getSpawnRoleIndex()<0 || npc.getSpawnConfiguration()<0)throw new IllegalStateException("Missing birth identity");
        var role=NPCPlugin.get().getName(npc.getSpawnRoleIndex());
        var config=WorldNPCSpawn.getAssetMap().getAsset(npc.getSpawnConfiguration());
        if(config==null)throw new IllegalStateException("Missing world spawn config");
        return new WildOriginRecord(new NpcIdentity(NpcControlRuntime.PROVIDER,world.getWorldConfig().getUuid(),uuid.getUuid()),role,config.getId(),npc.getSpawnInstant(),SOURCE);
    }
    @Override public void onEntityAdded(Ref<EntityStore> ref,AddReason reason,Store<EntityStore> store,CommandBuffer<EntityStore> buffer) {
        if(!verified || !authority.open())return;
        final WildOriginRecord seen;
        try {
            // A new representation must not inherit a pending callback or a live origin solely by UUID.
            var uuid=store.getComponent(ref,UUIDComponent.getComponentType());
            if(uuid==null)return;
            var id=new NpcIdentity(NpcControlRuntime.PROVIDER,store.getExternalData().getWorld().getWorldConfig().getUuid(),uuid.getUuid());
            attachments.remove(id);authority.withdrawNativeWild(id);seen=birth(ref,store);
        }catch(RuntimeException unavailable){return;}
        final boolean created;
        try{created=reason==AddReason.SPAWN && nativeBirthCall() && naturalJob(ref,store);}
        catch(RuntimeException unavailable){return;} // An observer must never abort a vanilla spawn.
        if(!created && reason!=AddReason.LOAD)return;
        var ticket=UUID.randomUUID();attachments.put(seen.npc(),ticket);
        var runtime=storage.get();if(runtime==null)return;
        runtime.ready().thenCompose(identity->runtime.use(repo->created?repo.recordWildOrigin(seen).thenApply(Optional::of):repo.loadWildOrigin(seen.npc())))
            .whenComplete((saved,failure)->store.getExternalData().getWorld().execute(()->{
                if(!authority.open() || !ticket.equals(attachments.get(seen.npc())))return;
                try {
                    if(failure!=null)throw new CompletionException(failure);
                    if(saved.isEmpty())return;
                    if(!(created ? saved.get().equals(seen) : matchesReload(saved.get(), seen)) || !birth(ref,store).equals(seen)
                            || !ref.equals(store.getExternalData().getWorld().getEntityStore().getRefFromUUID(seen.npc().entityId())))throw new IllegalStateException("Birth evidence changed");
                    authority.nativeWild(seen.npc());
                    logger.atInfo().log("Genesis wild origin verified source=%s world=%s entity=%s",created?"world_population":"ledger_reload",seen.npc().worldId(),seen.npc().entityId());
                }catch(RuntimeException invalid){authority.withdrawNativeWild(seen.npc());logger.atWarning().log("Genesis wild origin unavailable: %s",invalid.getClass().getSimpleName());}
            }));
    }
    @Override public void onEntityRemove(Ref<EntityStore> ref,RemoveReason reason,Store<EntityStore> store,CommandBuffer<EntityStore> buffer) {
        try {
            var uuid=store.getComponent(ref,UUIDComponent.getComponentType());if(uuid==null)return;
            var id=new NpcIdentity(NpcControlRuntime.PROVIDER,store.getExternalData().getWorld().getWorldConfig().getUuid(),uuid.getUuid());
            attachments.remove(id);authority.withdrawNativeWild(id);
        }catch(RuntimeException unavailable){ /* Do not abort native removal when identity is unavailable. */ }
    }
}
