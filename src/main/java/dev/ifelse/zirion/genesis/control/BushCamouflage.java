package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.RemoveReason;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.SystemGroup;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.protocol.GameMode;
import com.hypixel.hytale.protocol.InteractionType;
import com.hypixel.hytale.protocol.ItemArmorSlot;
import com.hypixel.hytale.protocol.MovementStates;
import com.hypixel.hytale.protocol.MovementStatesUpdate;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.entityeffect.config.EntityEffect;
import com.hypixel.hytale.server.core.asset.type.entityeffect.config.RemovalBehavior;
import com.hypixel.hytale.server.core.entity.damage.DamageDataComponent;
import com.hypixel.hytale.server.core.entity.effect.EffectControllerComponent;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.hud.CustomUIHud;
import com.hypixel.hytale.server.core.entity.movement.MovementStatesComponent;
import com.hypixel.hytale.server.core.entity.movement.MovementStatesSystems;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.modules.interaction.Interactions;
import com.hypixel.hytale.server.core.modules.time.TimeResource;
import com.hypixel.hytale.server.core.modules.entity.damage.Damage;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageEventSystem;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageModule;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageSystems;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule;
import com.hypixel.hytale.server.core.modules.interaction.event.InteractionChainStartEvent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.NotificationUtil;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Equipment and an opt-in movement effect owned by the current world player. */
final class BushCamouflage implements AutoCloseable {
    private static final String ITEM = "Genesis_Bushes";
    private static final String HOTKEY = "Root_Genesis_Bush_Stealth";
    private static final String EFFECT = "Genesis_Bush_Stealth";
    private static final String HINT = "genesis:bush_stealth_hint";
    private static final double ACTIVE_RANGE_SQUARED = 4 * 4;

    // Presence means equipped. The value indicates whether the active mode was explicitly entered.
    private final Map<Store<EntityStore>, Map<Ref<EntityStore>, Boolean>> wearers = new ConcurrentHashMap<>();
    private final Set<Ref<EntityStore>> displayedCrouching = ConcurrentHashMap.newKeySet();
    private final NativeBushDetection detection;
    private volatile boolean closed;

    BushCamouflage(JavaPlugin plugin) {
        var registry = plugin.getEntityStoreRegistry();
        registry.registerSystem(new EquipmentTick());
        registry.registerSystem(new CrouchAppearance());
        registry.registerSystem(new PlayerRemoval());
        registry.registerSystem(new ActionStart());
        registry.registerSystem(new DamageTaken());
        var pursuit = new NativeBushPursuit(this);
        registry.registerSystem(pursuit.new BeforeBehaviour());
        registry.registerSystem(pursuit.new AfterBehaviour());
        detection = new NativeBushDetection(plugin, this);
    }

    /** Native E falls through to this root only when no item or rune ability owns the key. */
    void toggleFromHotkey(PlayerRef actor, Ref<EntityStore> ref, Store<EntityStore> store) {
        if (closed || !ref.isValid() || actor.getReference() != ref || !equipped(store, ref)) return;
        var player = store.getComponent(ref, Player.getComponentType());
        if (player == null || player.getGameMode() != GameMode.Adventure) return;
        if (!hotkeyFree(store, ref)) return;
        var players = wearers.get(store);
        if (players != null && Boolean.TRUE.equals(players.get(ref))) {
            exit(store, ref, actor);
            return;
        }
        if (inCombat(store, ref) || NativeBushPursuit.isCombatTarget(store, ref)) {
            notify(actor, "combat");
            return;
        }
        var manager = store.getComponent(ref, InteractionModule.get().getInteractionManagerComponent());
        if (manager == null || manager.getChains().values().stream().anyMatch(chain -> breaksStealth(chain.getType())
                && !HOTKEY.equals(chain.getInitialRootInteraction().getId()))) {
            notify(actor, "busy");
            return;
        }
        var effects = store.getComponent(ref, EffectControllerComponent.getComponentType());
        int index = effectIndex();
        var effect = index < 0 ? null : EntityEffect.getAssetMap().getAsset(index);
        if (effects == null || effect == null || !effects.addInfiniteEffect(ref, index, effect, store)) {
            notify(actor, "unavailable");
            return;
        }
        wearers.computeIfAbsent(store, ignored -> new ConcurrentHashMap<>()).put(ref, true);
        notify(actor, "enter");
    }

    private static boolean inCombat(Store<EntityStore> store, Ref<EntityStore> ref) {
        var data = store.getComponent(ref, DamageDataComponent.getComponentType());
        if (data == null || data.getLastCombatAction() == null) return false;
        var time = store.getResource(TimeResource.getResourceType());
        var now = time == null ? Instant.now() : time.getNow();
        var world = store.getExternalData().getWorld();
        var gameplay = world == null ? null : world.getGameplayConfig();
        var combat = gameplay == null ? null : gameplay.getCombatConfig();
        var delay = combat == null ? Duration.ofSeconds(10) : combat.getOutOfCombatDelay();
        return inCombatAt(data.getLastCombatAction(), now, delay);
    }

    static boolean inCombatAt(Instant lastCombatAction, Instant now, Duration delay) {
        return lastCombatAction != null && delay != null && lastCombatAction.plus(delay).isAfter(now);
    }

    /** E belongs to an equipped rune or a held item ability first; only an unused key falls through. */
    private static boolean hotkeyFree(Store<EntityStore> store, Ref<EntityStore> ref) {
        var slots = store.getComponent(ref, InventoryComponent.AbilitySlots.getComponentType());
        if (slots != null && slots.getInventory().getCapacity() > 0) {
            var rune = slots.getInventory().getItemStack((short) 0);
            if (rune != null && rune.getItem() != null && rune.getItem().getAbility() != null) return false;
        }
        var player = store.getComponent(ref, Player.getComponentType());
        if (player != null) {
            var pages = player.getPageManager();
            if (pages != null && (pages.getCustomPage() != null || pages.getActiveServersidePage() != null)) return false;
            var windows = player.getWindowManager();
            if (windows != null && !windows.getWindows().isEmpty()) return false;
        }
        var held = InventoryComponent.getItemInHand(store, ref);
        return held == null || held.isEmpty() || held.getItem() == null
                || held.getItem().getBuilderTool() == null
                && held.getItem().getAbility() == null
                && held.getItem().getInteractions().get(InteractionType.Ability2) == null;
    }

    private static void syncHotkey(Store<EntityStore> store, Ref<EntityStore> ref, boolean equipped, boolean adventure) {
        var interactions = store.getComponent(ref, Interactions.getComponentType());
        var current = interactions == null ? null : interactions.getInteractionId(InteractionType.Ability2);
        boolean free = equipped && adventure && hotkeyFree(store, ref);
        if (free && current == null) {
            var component = interactions == null ? store.ensureAndGetComponent(ref, Interactions.getComponentType()) : interactions;
            component.setInteractionId(InteractionType.Ability2, HOTKEY);
        } else if (!free && HOTKEY.equals(current)) {
            interactions.removeInteractionId(InteractionType.Ability2);
        }
    }

    private static void syncHint(Store<EntityStore> store, Ref<EntityStore> ref, boolean show) {
        var player = store.getComponent(ref, Player.getComponentType());
        var actor = store.getComponent(ref, PlayerRef.getComponentType());
        if (player == null || actor == null) return;
        var huds = player.getHudManager();
        var current = huds.getCustomHud(HINT);
        if (show && current == null) {
            huds.addCustomHud(actor, new StealthHint(actor));
        } else if (!show && current instanceof StealthHint) {
            huds.removeCustomHud(actor, HINT);
        }
    }

    private static final class StealthHint extends CustomUIHud {
        StealthHint(PlayerRef player) { super(player, HINT); }
        @Override protected void build(UICommandBuilder builder) {
            builder.append("Genesis/BushStealthHint.ui");
            builder.set("#Hint.Text", Message.translation("server.genesis.stealth.hint"));
        }
    }

    static boolean showHint(boolean equipped, boolean free, String current) {
        return equipped && free && (current == null || HOTKEY.equals(current));
    }

    /** Creative mode owns the ability keys for builder tools and does not render this binding. */
    static boolean hintAllowed(GameMode mode) {
        return mode == GameMode.Adventure;
    }

    boolean hasWearers(Store<EntityStore> store) {
        return !closed && wearers.containsKey(store);
    }

    boolean hasActiveWearers(Store<EntityStore> store) {
        var players = closed ? null : wearers.get(store);
        return players != null && players.containsValue(true);
    }

    /** Null when unequipped, false for passive camouflage, true for active stealth. */
    Boolean mode(Store<EntityStore> store, Ref<EntityStore> actor) {
        if (closed || actor == null || !actor.isValid() || actor.getStore() != store) return null;
        var players = wearers.get(store);
        var active = players == null ? null : players.get(actor);
        return active != null && equipped(store, actor) ? active : null;
    }

    boolean concealsActively(Store<EntityStore> store, Ref<EntityStore> npc, Ref<EntityStore> actor) {
        return Boolean.TRUE.equals(mode(store, actor))
                && outsideActiveRange(ReleasedWolfContact.distanceSquared(store, npc, actor));
    }

    void leaveStealthForCombat(Store<EntityStore> store, Ref<EntityStore> actor) {
        if (Boolean.TRUE.equals(mode(store, actor))) {
            exit(store, actor, store.getComponent(actor, PlayerRef.getComponentType()));
        }
    }

    static boolean outsideActiveRange(double distanceSquared) {
        return Double.isFinite(distanceSquared) && distanceSquared > ACTIVE_RANGE_SQUARED;
    }

    static boolean breaksStealth(InteractionType type) {
        return switch (type) {
            case Primary, Secondary, Ability1, Ability2, Ability3, Ability4, Use, Pick, Wielding, Dodge, GameModeSwap -> true;
            default -> false;
        };
    }

    static boolean hotkey(InteractionType type, String root) {
        return type == InteractionType.Ability2 && HOTKEY.equals(root);
    }

    private static boolean equipped(Store<EntityStore> store, Ref<EntityStore> actor) {
        if (store.getComponent(actor, DeathComponent.getComponentType()) != null) return false;
        var armor = store.getComponent(actor, InventoryComponent.Armor.getComponentType());
        if (armor == null) return false;
        var slot = (short) ItemArmorSlot.Chest.getValue();
        if (armor.getInventory().getCapacity() <= slot) return false;
        var item = armor.getInventory().getItemStack(slot);
        return item != null && ITEM.equals(item.getItemId());
    }

    private static int effectIndex() {
        return EntityEffect.getAssetMap().getIndex(EFFECT);
    }

    private static boolean hasEffect(Store<EntityStore> store, Ref<EntityStore> ref) {
        var effects = store.getComponent(ref, EffectControllerComponent.getComponentType());
        int index = effectIndex();
        return effects != null && index >= 0 && effects.hasEffect(index);
    }

    private void exit(Store<EntityStore> store, Ref<EntityStore> ref, PlayerRef actor) {
        var players = wearers.get(store);
        if (players != null && players.replace(ref, true, false) && actor != null) notify(actor, "exit");
        var effects = store.getComponent(ref, EffectControllerComponent.getComponentType());
        int index = effectIndex();
        if (effects != null && index >= 0 && effects.hasEffect(index)) effects.removeEffect(ref, index, RemovalBehavior.COMPLETE, store);
    }

    private void remove(Store<EntityStore> store, Ref<EntityStore> ref) {
        wearers.computeIfPresent(store, (ignored, players) -> {
            players.remove(ref);
            return players.isEmpty() ? null : players;
        });
    }

    /** Override only observer packets; never modify the owner's movement, collision or input state. */
    private final class CrouchAppearance extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() {
            return Query.and(PlayerRef.getComponentType(), MovementStatesComponent.getComponentType(),
                    EntityTrackerSystems.Visible.getComponentType());
        }
        @Override public SystemGroup<EntityStore> getGroup() { return EntityTrackerSystems.QUEUE_UPDATE_GROUP; }
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, MovementStatesSystems.TickingSystem.class));
        }
        @Override public boolean isParallel(int archetypeIndex, int size) { return false; }

        @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            var ref = chunk.getReferenceTo(index);
            var players = wearers.get(store);
            boolean active = !closed && players != null && Boolean.TRUE.equals(players.get(ref));
            boolean wasShown = displayedCrouching.contains(ref);
            if (!active && !wasShown) return;
            var original = chunk.getComponent(index, MovementStatesComponent.getComponentType()).getMovementStates();
            if (original == null) return;
            var state = new MovementStates(original);
            if (active) {
                state.crouching = true;
                state.sprinting = false;
                displayedCrouching.add(ref);
            } else {
                displayedCrouching.remove(ref);
            }
            var update = new MovementStatesUpdate(state);
            var visible = chunk.getComponent(index, EntityTrackerSystems.Visible.getComponentType());
            visible.visibleTo.forEach((viewer, target) -> {
                if (!ref.equals(viewer)) target.queueUpdate(ref, update);
            });
        }
    }

    private static void notify(PlayerRef actor, String key) {
        NotificationUtil.sendNotification(actor.getPacketHandler(), Message.translation("server.genesis.stealth." + key));
    }

    final class EquipmentTick extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }
        @Override public boolean isParallel(int archetypeIndex, int size) { return false; }

        @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            if (closed) return;
            var ref = chunk.getReferenceTo(index);
            var players = wearers.get(store);
            boolean active = players != null && Boolean.TRUE.equals(players.get(ref));
            boolean equipped = equipped(store, ref);
            boolean effect = hasEffect(store, ref);
            if (active != effect || active && !equipped)
                exit(store, ref, chunk.getComponent(index, PlayerRef.getComponentType()));
            if (equipped) {
                wearers.computeIfAbsent(store, ignored -> new ConcurrentHashMap<>()).putIfAbsent(ref, false);
            } else if (players != null) {
                remove(store, ref);
            }
            var interactions = store.getComponent(ref, Interactions.getComponentType());
            var current = interactions == null ? null : interactions.getInteractionId(InteractionType.Ability2);
            // Creative mode owns the ability keys for builder tools and does not render this binding.
            var player = store.getComponent(ref, Player.getComponentType());
            boolean adventure = player != null && hintAllowed(player.getGameMode());
            boolean free = equipped && adventure && hotkeyFree(store, ref);
            syncHint(store, ref, showHint(equipped, free, current));
            if (free && current == null || !free && HOTKEY.equals(current))
                buffer.run(world -> syncHotkey(world, ref, equipped, adventure));
        }
    }

    private final class PlayerRemoval extends RefSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }
        @Override public void onEntityAdded(Ref<EntityStore> ref, AddReason reason, Store<EntityStore> store,
                                            CommandBuffer<EntityStore> buffer) {}

        @Override public void onEntityRemove(Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store,
                                             CommandBuffer<EntityStore> buffer) {
            exit(store, ref, null);
            syncHint(store, ref, false);
            remove(store, ref);
            displayedCrouching.remove(ref);
        }
    }

    final class ActionStart extends EntityEventSystem<EntityStore, InteractionChainStartEvent> {
        ActionStart() { super(InteractionChainStartEvent.class); }
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }

        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, InteractionChainStartEvent event) {
            if (closed || event.isCancelled() || !breaksStealth(event.getType())) return;
            var players = wearers.get(store);
            var ref = chunk.getReferenceTo(index);
            var actor = chunk.getComponent(index, PlayerRef.getComponentType());
            if (hotkey(event.getType(), event.getRootInteractionId())) {
                buffer.run(world -> toggleFromHotkey(actor, ref, world));
                return;
            }
            if (players == null || !Boolean.TRUE.equals(players.get(ref))) return;
            event.setCancelled(true);
            exit(store, ref, actor);
        }
    }

    private final class DamageTaken extends DamageEventSystem {
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }
        @Override public SystemGroup<EntityStore> getGroup() { return DamageModule.get().getInspectDamageGroup(); }
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, DamageSystems.ApplyDamage.class));
        }

        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, Damage damage) {
            if (closed || damage.isCancelled() || !Float.isFinite(damage.getAmount()) || damage.getAmount() <= 0) return;
            var players = wearers.get(store);
            var ref = chunk.getReferenceTo(index);
            if (players != null && Boolean.TRUE.equals(players.get(ref))) {
                var actor = chunk.getComponent(index, PlayerRef.getComponentType());
                // Damage can be dispatched synchronously by ActiveEntityEffect.tick while
                // LivingEntityEffectSystem is iterating this same player's active-effects map.
                // Mutating that map here corrupts the iterator; defer until the command buffer flush.
                buffer.run(world -> {
                    if (ref.isValid() && ref.getStore() == world) exit(world, ref, actor);
                });
            }
        }
    }

    @Override public void close() {
        closed = true;
        detection.close();
        wearers.forEach((store, players) -> {
            var world = store.getExternalData().getWorld();
            Runnable clear = () -> {
                players.forEach((player, active) -> {
                    if (player.isValid()) {
                        if (active) exit(store, player, null);
                        syncHint(store, player, false);
                    }
                });
                wearers.remove(store, players);
            };
            if (store.isInThread()) {
                clear.run();
            } else if (world.isAlive()) {
                world.execute(clear);
            }
        });
    }
}
