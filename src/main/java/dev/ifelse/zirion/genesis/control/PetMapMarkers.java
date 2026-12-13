package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ComponentType;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.DelayedSystem;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.protocol.FormattedMessage;
import com.hypixel.hytale.protocol.packets.interface_.HudComponent;
import com.hypixel.hytale.protocol.packets.worldmap.MapMarker;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.hud.CustomUIHud;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.universe.world.worldmap.WorldMapManager;
import com.hypixel.hytale.server.core.universe.world.worldmap.markers.MapMarkerBuilder;
import com.hypixel.hytale.server.core.universe.world.worldmap.markers.MarkersCollector;
import com.hypixel.hytale.server.npc.components.NPCComponent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;

/** Publishes world-thread snapshots to Hytale's asynchronous map and compass tracker. */
final class PetMapMarkers extends DelayedSystem<EntityStore> implements AutoCloseable {
    private static final String PROVIDER = "genesis:pet_locations";
    private static final String COMPASS_LABEL = "genesis:pet_compass_label";
    private static final String MAP_ICON = "Genesis_Pet.png";
    private static final String COMPASS_ICON = "Genesis_PetCompass.png";
    private final ComponentType<EntityStore, GenesisNpcControl> controlType;
    private final NpcControlProjection projection;
    private final Query<EntityStore> livingPets;
    private volatile boolean closed;

    PetMapMarkers(ComponentType<EntityStore, GenesisNpcControl> controlType, NpcControlProjection projection) {
        super(0.25f);
        this.controlType = controlType;
        this.projection = projection;
        livingPets = Query.and(controlType, NPCComponent.getComponentType(), TransformComponent.getComponentType(),
                Query.not(DeathComponent.getComponentType()));
    }

    @Override public void delayedTick(float seconds, int index, Store<EntityStore> store) {
        if (closed) return;
        var world = store.getExternalData().getWorld();
        var providers = world.getWorldMapManager().getMarkerProviders();
        var provider = (WorldMarkers) providers.computeIfAbsent(PROVIDER, ignored -> new WorldMarkers());
        if (closed) {
            providers.remove(PROVIDER, provider);
            return;
        }

        var snapshot = new HashMap<UUID, List<MapMarker>>();
        store.forEachChunk(livingPets, (chunk, buffer) -> {
            for (int i = 0; i < chunk.size(); i++) {
                var pet = chunk.getComponent(i, controlType);
                var transform = chunk.getComponent(i, TransformComponent.getComponentType());
                if (!transform.getPosition().isFinite()) continue;
                var name = projection.petName(chunk.getReferenceTo(i));
                var role = chunk.getComponent(i, NPCComponent.getComponentType()).getRoleName();
                var marker = new MapMarkerBuilder("genesis:pet:" + pet.npc().entityId(), MAP_ICON,
                        new Transform(transform.getPosition()))
                        .withName(name.isEmpty() ? PetPresentation.speciesName(role) : Message.raw(name))
                        .withCompassImage(COMPASS_ICON)
                        .build();
                snapshot.computeIfAbsent(pet.owner(), ignored -> new ArrayList<>()).add(marker);
            }
        });
        snapshot.replaceAll((owner, markers) -> markers.stream().sorted(Comparator.comparing(marker -> marker.id)).toList());
        provider.byOwner = Map.copyOf(snapshot);
        syncCompassLabels(world, store, world.isCompassUpdating() ? snapshot : Map.of());
    }

    /** The stock marker packet carries a name, but the normal compass can draw the icon without its caption. */
    private static void syncCompassLabels(World world, Store<EntityStore> store, Map<UUID, List<MapMarker>> markers) {
        for (var actor : world.getPlayerRefs()) {
            var ref = actor.getReference();
            if (ref == null || !ref.isValid() || ref.getStore() != store) continue;
            var player = store.getComponent(ref, Player.getComponentType());
            if (player == null) continue;
            var hud = player.getHudManager();
            var pets = markers.getOrDefault(actor.getUuid(), List.of());
            var current = hud.getCustomHud(COMPASS_LABEL);
            if (pets.isEmpty() || !hud.getVisibleHudComponents().contains(HudComponent.Compass)) {
                if (current != null) hud.removeCustomHud(actor, COMPASS_LABEL);
            } else {
                var names = pets.stream().map(marker -> marker.name).toList();
                if (current instanceof CompassLabel caption) {
                    caption.rename(names);
                } else {
                    hud.addCustomHud(actor, new CompassLabel(actor, names));
                }
            }
        }
    }

    private static final class CompassLabel extends CustomUIHud {
        private List<FormattedMessage> names;

        CompassLabel(PlayerRef actor, List<FormattedMessage> names) {
            super(actor, COMPASS_LABEL);
            this.names = names;
        }

        @Override protected void build(UICommandBuilder ui) {
            ui.append("Genesis/PetCompassLabel.ui");
            setNames(ui);
        }

        void rename(List<FormattedMessage> next) {
            if (names.equals(next)) return;
            names = next;
            var ui = new UICommandBuilder();
            setNames(ui);
            update(false, ui);
        }

        private void setNames(UICommandBuilder ui) {
            ui.clear("#PetCompassNames");
            for (int i = 0; i < names.size(); i++) {
                ui.append("#PetCompassNames", "Genesis/PetCompassRow.ui");
                ui.set("#PetCompassNames[" + i + "] #PetCompassName.Text", new Message(names.get(i)));
            }
        }
    }

    private static final class WorldMarkers implements WorldMapManager.MarkerProvider {
        private volatile Map<UUID, List<MapMarker>> byOwner = Map.of();

        @SuppressWarnings("removal") // MarkerProvider supplies Player on the map thread; getPlayerRef avoids an ECS read.
        @Override public void update(World world, Player player, MarkersCollector collector) {
            for (var marker : byOwner.getOrDefault(player.getPlayerRef().getUuid(), List.of())) {
                collector.addIgnoreViewDistance(marker);
            }
        }
    }

    @Override public void close() {
        closed = true;
        var universe = Universe.get();
        if (universe == null) return;
        for (var world : universe.getWorlds().values()) {
            world.getWorldMapManager().getMarkerProviders().remove(PROVIDER);
            try {
                world.execute(() -> syncCompassLabels(world, world.getEntityStore().getStore(), Map.of()));
            } catch (SkipSentryException | RejectedExecutionException stopping) {
                // A stopped world no longer has a player HUD.
            }
        }
    }
}
