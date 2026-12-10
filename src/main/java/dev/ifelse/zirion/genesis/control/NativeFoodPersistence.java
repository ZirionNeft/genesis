package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.codec.Codec;
import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.component.Component;
import com.hypixel.hytale.component.ComponentType;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.inventory.InventoryComponent.Hotbar;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.StorageManager;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.playerdata.PlayerStorage;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.BsonUtil;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** A receipt in the same native player document as the hotbar. Only the pinned disk backend is supported. */
final class NativeFoodPersistence {
    private static final String ID = "genesis:player_food_receipt_v1";
    private static final String OPERATION = "Operation";
    private final ComponentType<EntityStore, Receipt> type;
    private final Field pathField;

    static final class Receipt implements Component<EntityStore> {
        static final BuilderCodec<Receipt> CODEC = BuilderCodec.builder(Receipt.class, Receipt::new)
                .append(new KeyedCodec<>(OPERATION, Codec.STRING), (receipt, raw) -> receipt.operation = raw,
                        receipt -> receipt.operation).add().build();
        private String operation = "";
        Optional<UUID> read() { return operationId(operation); }
        void set(UUID id) { operation = id.toString(); }
        @Override public Receipt clone() {
            var copy = new Receipt();
            copy.operation = operation;
            return copy;
        }
    }

    NativeFoodPersistence(JavaPlugin plugin) {
        type = plugin.getEntityStoreRegistry().registerComponent(Receipt.class, ID, Receipt.CODEC);
        pathField = qualifiedPath();
    }

    boolean supports(World world) {
        return world.getWorldConfig().isSavingPlayers() && provider() != null;
    }

    /** Why food cannot be saved, for the operator log only. Empty when supported. */
    String unsupportedReason(World world) {
        if (!world.getWorldConfig().isSavingPlayers()) return "world does not save players";
        var universe = Universe.get();
        var storage = universe == null ? null : universe.getPlayerStorage();
        if (pathField == null) return "disk storage layout not recognized";
        if (storage == null) return "player storage missing";
        if (storage.getClass() != pathField.getDeclaringClass()) return "storage is " + storage.getClass().getName();
        return "";
    }

    Optional<UUID> live(Store<EntityStore> store, Ref<EntityStore> player) {
        var receipt = store.getComponent(player, type);
        return receipt == null ? Optional.empty() : receipt.read();
    }

    Receipt install(Store<EntityStore> store, Ref<EntityStore> player) {
        var previous = store.getComponent(player, type);
        if (previous != null) return previous;
        var created = new Receipt();
        store.putComponent(player, type, created);
        return created;
    }

    CompletableFuture<Void> save(World world, Store<EntityStore> store, PlayerRef actor) {
        var backend = provider();
        var ref = actor.getReference();
        if (backend == null || !world.getWorldConfig().isSavingPlayers() || !store.isInThread()
                || ref == null || !ref.isValid() || ref.getStore() != store || store.getComponent(ref, Player.getComponentType()) == null)
            return CompletableFuture.failedFuture(new IllegalStateException("Player persistence unavailable"));
        // Native PlayerSavingSystems uses this same shallow Holder strategy. DiskPlayerStorage
        // encodes the complete document synchronously and puts the IO on the native save queue.
        var archetype = store.getArchetype(ref);
        @SuppressWarnings("unchecked") var components = (Component<EntityStore>[]) new Component<?>[archetype.length()];
        for (int i = archetype.getMinIndex(); i < components.length; i++) {
            var component = archetype.get(i);
            if (component != null) components[i] = store.getComponent(ref, component);
        }
        return backend.save(actor.getUuid(), EntityStore.REGISTRY.newHolder(archetype, components), true);
    }

    CompletableFuture<Optional<UUID>> saved(UUID actor) {
        var backend = provider();
        if (backend == null) return CompletableFuture.failedFuture(new IllegalStateException("Player persistence unavailable"));
        return CompletableFuture.supplyAsync(() -> {
            try {
                var path = ((Path) pathField.get(backend)).resolve(actor + ".json");
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    throw new IllegalStateException("Primary player save unavailable");
                return path;
            } catch (IllegalAccessException error) {
                throw new IllegalStateException("Player save path unavailable", error);
            }
        }).thenCompose(path -> BsonUtil.readDocument(path, false)).thenApply(document -> {
            if (document == null) throw new IllegalStateException("Primary player save unavailable");
            var loaded = EntityStore.REGISTRY.deserialize(document);
            var uuid = loaded.getComponent(UUIDComponent.getComponentType());
            if (uuid == null || !actor.equals(uuid.getUuid()) || loaded.getComponent(Hotbar.getComponentType()) == null)
                throw new IllegalStateException("Player save identity or hotbar missing");
            // The Holder decoder can skip invalid components. Only a truly absent marker
            // may count as evidence that the first debit was not saved.
            var components = document.getDocument("Components");
            if (!components.containsKey(ID)) return Optional.empty();
            return operationId(components.getDocument(ID).getString(OPERATION).getValue());
        });
    }

    private static Optional<UUID> operationId(String value) {
        if (value.isEmpty()) return Optional.empty();
        var id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Invalid player food receipt");
        return Optional.of(id);
    }

    private PlayerStorage provider() {
        var universe = Universe.get();
        var storage = universe == null ? null : universe.getPlayerStorage();
        return pathField != null && storage != null && storage.getClass() == pathField.getDeclaringClass() ? storage : null;
    }

    private static Field qualifiedPath() {
        try {
            var disk = Class.forName("com.hypixel.hytale.server.core.universe.playerdata.DiskPlayerStorageProvider$DiskPlayerStorage",
                    false, PlayerStorage.class.getClassLoader());
            if (!matches(disk, "714612d75f09d51290bc4014d956f51fd41139e504baf81b2f2b7572838e1325")
                    || !matches(BsonUtil.class, "7648db95fa004de4264bbf70b44ac665046bd4808a7813cb485b5404919f46e0")
                    || !matches(StorageManager.class, "9000cb36b791ad0dbea279fcacb88fd8fa7d0b806498b1159b7084e466ed0cc8")) return null;
            var field = disk.getDeclaredField("path");
            return field.getType() == Path.class && field.trySetAccessible() ? field : null;
        } catch (Exception | LinkageError unsupported) { return null; }
    }

    private static boolean matches(Class<?> type, String expected) throws Exception {
        var path = "/" + type.getName().replace('.', '/') + ".class";
        try (var bytes = type.getResourceAsStream(path)) {
            return bytes != null && HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.readAllBytes())).equals(expected);
        }
    }
}
