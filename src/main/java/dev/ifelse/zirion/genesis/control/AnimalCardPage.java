package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.codec.Codec;
import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.item.config.Item;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.pages.InteractiveCustomUIPage;
import com.hypixel.hytale.server.core.event.events.ecs.InventoryChangeEvent;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

abstract class AnimalCardPage extends InteractiveCustomUIPage<AnimalCardPage.NameSubmission> {
    private static final String LANG = "server.genesis.food.card.";
    private final ContentId family;
    private List<String> foods = List.of();
    private Set<String> carried = Set.of();

    static final class NameSubmission {
        private String token;
        private String name;
        private static final BuilderCodec<NameSubmission> CODEC = BuilderCodec.builder(NameSubmission.class, NameSubmission::new)
                .append(new KeyedCodec<>("Token", Codec.STRING), (value, token) -> value.token = token, value -> value.token).add()
                .append(new KeyedCodec<>("@Name", Codec.STRING), (value, name) -> value.name = name, value -> value.name).add()
                .build();

        String token() { return token; }
        String name() { return name; }
    }

    AnimalCardPage(PlayerRef player, ContentId family) {
        super(player, CustomPageLifetime.CanDismiss, NameSubmission.CODEC);
        this.family = family;
    }

    /** Opens the card immediately; food knowledge loads without extending the observation or analysis. */
    final void open(Ref<EntityStore> ref, Store<EntityStore> store, StorageRuntime storage, UUID candidate) {
        var player = store.getComponent(ref, Player.getComponentType());
        if (player == null) return;
        player.getPageManager().openCustomPage(ref, store, this);
        storage.use(repo -> repo.knownTamingFoods(playerRef.getUuid(), candidate)).whenCompleteAsync((known, failure) -> {
            if (!current(ref, store)) return;
            var ui = new UICommandBuilder();
            if (failure == null) {
                foods = known.stream().filter(id -> Item.getAssetMap().getAsset(id) != null).toList();
                renderFood(ui, ref, store);
            } else {
                ui.set("#FoodHint.Text", Message.translation(LANG + "unavailable"));
            }
            sendUpdate(ui);
        }, store.getExternalData().getWorld());
    }

    final boolean current(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (ref != playerRef.getReference() || !ref.isValid() || ref.getStore() != store) return false;
        var player = store.getComponent(ref, Player.getComponentType());
        return player != null && player.getPageManager().getCustomPage() == this;
    }

    @Override public final void build(Ref<EntityStore> ref, UICommandBuilder ui, UIEventBuilder events, Store<EntityStore> store) {
        build(ui);
        bind(events);
        renderFood(ui, ref, store);
    }

    abstract void build(UICommandBuilder ui);

    void bind(UIEventBuilder events) {}

    private void renderFood(UICommandBuilder ui, Ref<EntityStore> ref, Store<EntityStore> store) {
        carried = carriedFoods(ref, store);
        ui.set("#FoodHint.Text", Message.translation(LANG + familyHint(family)));
        ui.set("#FoodHint.Visible", foods.isEmpty());
        ui.set("#FoodScroll.Visible", !foods.isEmpty());
        ui.clear("#FoodItems");
        for (int i = 0; i < foods.size(); i++) {
            ui.append("#FoodItems", "Pages/AugmentCostSlot.ui");
            String slot = "#FoodItems[" + i + "]";
            ui.set(slot + " #Item.ItemId", foods.get(i));
            ui.set(slot + " #Quantity.Visible", false);
            highlight(ui, slot, carried.contains(foods.get(i)));
        }
    }

    static String familyHint(ContentId family) {
        return switch (family.toString()) {
            case "genesis:canids" -> "canids";
            case "genesis:runners" -> "runners";
            case "genesis:heavies" -> "heavies";
            case "genesis:avians" -> "avians";
            default -> "unknown";
        };
    }

    private Set<String> carriedFoods(Ref<EntityStore> ref, Store<EntityStore> store) {
        if (foods.isEmpty()) return Set.of();
        var carriedItems = new HashSet<String>();
        for (var type : InventoryComponent.EVERYTHING) {
            var inventory = store.getComponent(ref, type);
            if (inventory == null) continue;
            inventory.getInventory().forEach((slot, stack) -> {
                if (foods.contains(stack.getItemId())) carriedItems.add(stack.getItemId());
            });
        }
        return carriedItems;
    }

    private static void highlight(UICommandBuilder ui, String slot, boolean available) {
        ui.set(slot + " #SlotValid.Visible", available);
        ui.set(slot + " #SlotInvalid.Visible", !available);
    }

    private void inventoryChanged(Ref<EntityStore> ref, Store<EntityStore> store) {
        var current = carriedFoods(ref, store);
        if (current.equals(carried)) return;
        var ui = new UICommandBuilder();
        for (int i = 0; i < foods.size(); i++) {
            String item = foods.get(i);
            if (current.contains(item) != carried.contains(item)) {
                highlight(ui, "#FoodItems[" + i + "]", current.contains(item));
            }
        }
        carried = current;
        sendUpdate(ui);
    }

    static final class InventoryChanged extends EntityEventSystem<EntityStore, InventoryChangeEvent> {
        InventoryChanged() { super(InventoryChangeEvent.class); }

        @Override public Query<EntityStore> getQuery() { return Player.getComponentType(); }

        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, InventoryChangeEvent event) {
            var player = chunk.getComponent(index, Player.getComponentType());
            if (player.getPageManager().getCustomPage() instanceof AnimalCardPage page && !page.foods.isEmpty()) {
                var ref = chunk.getReferenceTo(index);
                buffer.run(worldStore -> {
                    if (page.current(ref, worldStore)) page.inventoryChanged(ref, worldStore);
                });
            }
        }
    }
}
