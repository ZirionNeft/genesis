package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.protocol.InteractionType;
import com.hypixel.hytale.protocol.InteractableUpdate;
import com.hypixel.hytale.protocol.ComponentUpdateType;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.component.Interactable;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems.EntityViewer;
import com.hypixel.hytale.server.core.modules.interaction.event.InteractionChainStartEvent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Offers taming food with the native "use" key (F by default) instead of an emote.
 * The prompt is sent only to its player, without changing the NPC's native interaction state,
 * and the vanilla "use NPC" chain is cancelled before it runs, so Genesis owns the turn and the food debit.
 */
final class OfferFoodInteraction {
    /** Rendered by the client like the vanilla "Press [{key}] to tame" hints. */
    static final String HINT = "server.genesis.interaction.offerFood";
    /** Shown instead of the offer while the animal is tired of taming. */
    static final String HINT_TIRED = "server.genesis.interaction.tired";
    /** Result text for the player, delivered on the world thread. */
    interface Feedback {
        void accept(PlayerRef actor, World world, String result);
    }

    private record Shown(Ref<EntityStore> player, WeakReference<EntityViewer> viewer, String hint) {}

    private final HytaleLogger logger;
    private final NpcControlRuntime control;
    private final RetamingGameplay game;
    private final Feedback feedback;
    private final Map<Ref<EntityStore>, Shown> shown = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Ref<EntityStore>, WeakReference<Ref<EntityStore>>> byPlayer = Collections.synchronizedMap(new WeakHashMap<>());

    private OfferFoodInteraction(HytaleLogger logger, NpcControlRuntime control,
                                 RetamingGameplay game, Feedback feedback) {
        this.logger = logger;
        this.control = control;
        this.game = game;
        this.feedback = feedback;
    }

    static OfferFoodInteraction install(JavaPlugin plugin, NpcControlRuntime control,
                                        RetamingGameplay game, Feedback feedback) {
        var interaction = new OfferFoodInteraction(plugin.getLogger(), control, game, feedback);
        plugin.getEntityStoreRegistry().registerSystem(interaction.new Use());
        return interaction;
    }

    /** World thread. Shows the prompt to the selected food holder if the client tracks the animal. */
    void sync(Ref<EntityStore> target, Ref<EntityStore> player, boolean tired, Store<EntityStore> store) {
        var npc = store.getComponent(target, NPCComponent.getComponentType());
        double range = control.contactRange();
        if (!player.isValid() || player.getStore() != store || npc == null || !PredatorFoodCue.acceptsMeat(npc.getRoleName())
                || !(ReleasedWolfContact.distanceSquared(store, target, player) <= range * range)
                || control.heldFood(store, player, npc) == null
                || store.getComponent(target, Interactable.getComponentType()) != null) {
            withdraw(target, store);
            return;
        }
        var viewer = store.getComponent(player, EntityViewer.getComponentType());
        if (viewer == null || !viewer.visible.contains(target)) {
            withdraw(target, store);
            return;
        }
        var hint = tired ? HINT_TIRED : HINT;
        var current = shown.get(target);
        if (current != null && current.player() == player && current.viewer().get() == viewer && current.hint().equals(hint)) return;
        withdraw(target, store);
        var previous = byPlayer.put(player, new WeakReference<>(target));
        var previousTarget = previous == null ? null : previous.get();
        if (previousTarget != null && previousTarget != target) withdraw(previousTarget, store);
        viewer.queueUpdate(target, new InteractableUpdate(hint));
        shown.put(target, new Shown(player, new WeakReference<>(viewer), hint));
    }

    boolean hasPrompt(Ref<EntityStore> target) {
        return shown.containsKey(target);
    }

    /** World thread. Removes every Genesis registration from the animal without touching other players' entries. */
    void withdraw(Ref<EntityStore> target, Store<EntityStore> store) {
        var registered = shown.remove(target);
        if (registered == null) return;
        var player = registered.player();
        byPlayer.computeIfPresent(player, (ignored, ref) -> ref.get() == target ? null : ref);
        if (!target.isValid() || !player.isValid() || store.getComponent(target, Interactable.getComponentType()) != null) return;
        var viewer = store.getComponent(player, EntityViewer.getComponentType());
        if (viewer != null && viewer == registered.viewer().get() && viewer.visible.contains(target)) viewer.queueRemove(target, ComponentUpdateType.Interactable);
    }

    private void offer(Ref<EntityStore> target, PlayerRef actor, Store<EntityStore> store) {
        if (actor == null || !actor.isValid() || !actor.hasPermission(HytaleContactAuthorization.PERMISSION, false)
                || !ReleasedWolfContact.canTarget(store, target, actor.getReference(), control.contactRange())
                || control.heldFood(store, actor.getReference(), store.getComponent(target, NPCComponent.getComponentType())) == null) return;
        var world = store.getExternalData().getWorld();
        var identity = store.getComponent(target, UUIDComponent.getComponentType());
        if (!control.canOfferWildFood(target, actor)) {
            withdraw(target, store);
            logger.atInfo().log("Genesis food use denied entity=%s player=%s reason=OBSERVE_FIRST",
                    identity == null ? null : identity.getUuid(), actor.getUuid());
            feedback.accept(actor, world, "OBSERVE_FIRST");
            return;
        }
        game.actionFromInput(actor, world, store, ActionId.OFFER_FOOD, target).whenCompleteAsync((result, failure) -> {
            var description = RetamingGameCommand.describe(result, failure);
            var state = target.isValid() ? store.getComponent(target, StateSupport.getComponentType()) : null;
            logger.atInfo().log("Genesis food use result entity=%s player=%s nativeState=%s result=%s",
                    identity == null ? null : identity.getUuid(), actor.getUuid(), state == null ? null : state.getStateName(), description);
            if (failure != null) logger.atWarning().withCause(failure).log("Genesis food use failed");
            feedback.accept(actor, world, description);
        }, world);
    }

    private final class Use extends EntityEventSystem<EntityStore, InteractionChainStartEvent> {
        Use() { super(InteractionChainStartEvent.class); }

        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, BushCamouflage.ActionStart.class));
        }

        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, InteractionChainStartEvent event) {
            var actor = chunk.getReferenceTo(index);
            if (event.isCancelled() || event.getType() != InteractionType.Use || !actor.isValid()) return;
            // Match the packet target to the authoritative raycast before intercepting native use.
            var data = event.getChain().getChainData();
            if (data == null || data.blockPosition != null || data.entityId <= 0) return;
            var target = store.getExternalData().getRefFromNetworkId(data.entityId);
            // The prompt is presentation only. The authoritative use key must still work if the hint was not rendered.
            if (target == null || !target.isValid()
                    || !ReleasedWolfContact.canTarget(store, target, actor, control.contactRange())) return;
            var player = chunk.getComponent(index, PlayerRef.getComponentType());
            if (player == null || !player.hasPermission(HytaleContactAuthorization.PERMISSION, false)
                    || control.heldFood(store, actor, store.getComponent(target, NPCComponent.getComponentType())) == null) return;
            event.setCancelled(true);
            buffer.run(world -> {
                if (actor.isValid()) offer(target, world.getComponent(actor, PlayerRef.getComponentType()), world);
            });
        }
    }
}
