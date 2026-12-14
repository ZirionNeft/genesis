package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ComponentType;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.DelayedSystem;
import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.protocol.packets.worldmap.MapMarker;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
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

/** Publishes world-thread snapshots to Hytale's asynchronous map and compass tracker. */
final class PetMapMarkers extends DelayedSystem<EntityStore> implements AutoCloseable {
    private static final String PROVIDER = "genesis:pet_locations";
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
        }
    }
}
