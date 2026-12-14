package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ComponentType;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.DelayedSystem;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.protocol.packets.interface_.HudComponent;
import com.hypixel.hytale.protocol.packets.worldmap.MapMarker;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.hud.CustomUIHud;
import com.hypixel.hytale.server.core.modules.entity.component.HeadRotation;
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
    private static final double COMPASS_FOCUS = Math.cos(Math.toRadians(8));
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

    /** A caption is shown only while a pet marker is under the center of the compass. */
    private static void syncCompassLabels(World world, Store<EntityStore> store, Map<UUID, List<MapMarker>> markers) {
        for (var actor : world.getPlayerRefs()) {
            var ref = actor.getReference();
            if (ref == null || !ref.isValid() || ref.getStore() != store) continue;
            var player = store.getComponent(ref, Player.getComponentType());
            if (player == null) continue;
            var hud = player.getHudManager();
            var pets = markers.getOrDefault(actor.getUuid(), List.of());
            var marker = hud.getVisibleHudComponents().contains(HudComponent.Compass) ? focusedMarker(store, ref, pets) : null;
            var current = hud.getCustomHud(COMPASS_LABEL);
            if (marker == null) {
                if (current != null) hud.removeCustomHud(actor, COMPASS_LABEL);
            } else {
                var name = PetPresentation.plainText(marker.name, actor.getLanguage());
                if (current instanceof CompassLabel caption) {
                    caption.rename(name);
                } else {
                    hud.addCustomHud(actor, new CompassLabel(actor, name));
                }
            }
        }
    }

    private static MapMarker focusedMarker(Store<EntityStore> store, Ref<EntityStore> ref, List<MapMarker> markers) {
        if (markers.isEmpty() || store.getComponent(ref, DeathComponent.getComponentType()) != null) return null;
        var transform = store.getComponent(ref, TransformComponent.getComponentType());
        var head = store.getComponent(ref, HeadRotation.getComponentType());
        if (transform == null || head == null || !Float.isFinite(head.getRotation().y())) return null;
        var forward = Transform.getDirection(0, head.getRotation().y());
        var origin = transform.getPosition();
        MapMarker best = null;
        double alignment = COMPASS_FOCUS;
        for (var marker : markers) {
            var position = marker.transform.position;
            double dot = compassAlignment(forward.x, forward.z, position.x - origin.x, position.z - origin.z);
            if (dot > alignment) {
                best = marker;
                alignment = dot;
            }
        }
        return best;
    }

    static double compassAlignment(double forwardX, double forwardZ, double dx, double dz) {
        double distance = Math.hypot(dx, dz);
        return distance > 0 ? (dx * forwardX + dz * forwardZ) / distance : -1;
    }

    private static final class CompassLabel extends CustomUIHud {
        private String name;

        CompassLabel(PlayerRef actor, String name) {
            super(actor, COMPASS_LABEL);
            this.name = name;
        }

        @Override protected void build(UICommandBuilder ui) {
            ui.append("Genesis/PetCompassLabel.ui");
            ui.set("#PetCompassName.Text", name);
        }

        void rename(String next) {
            if (name.equals(next)) return;
            name = next;
            var ui = new UICommandBuilder();
            ui.set("#PetCompassName.Text", name);
            update(false, ui);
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
