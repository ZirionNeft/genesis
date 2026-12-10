package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.Damage;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageEventSystem;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageModule;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageSystems;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.Set;

/** Observes applied damage to the contacted NPC. The engine owns health and combat. */
final class RetamingDamageSystem extends DamageEventSystem {
    private final ReleasedWolfContact contact;
    private final PredatorFoodCue foodCue;

    RetamingDamageSystem(ReleasedWolfContact contact, PredatorFoodCue foodCue) {
        this.contact = contact;
        this.foodCue = foodCue;
    }

    @Override public Query<EntityStore> getQuery() { return Query.and(NPCComponent.getComponentType(), EntityStatMap.getComponentType()); }
    @Override public SystemGroup<EntityStore> getGroup() { return DamageModule.get().getInspectDamageGroup(); }
    @Override public Set<Dependency<EntityStore>> getDependencies() {
        return Set.of(new SystemDependency<>(Order.AFTER, DamageSystems.ApplyDamage.class));
    }

    @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                 CommandBuffer<EntityStore> buffer, Damage damage) {
        if (damage.isCancelled() || !Float.isFinite(damage.getAmount()) || damage.getAmount() <= 0) return;
        var uuid = chunk.getComponent(index, UUIDComponent.getComponentType());
        if (uuid == null) return;
        var world = store.getExternalData().getWorld();
        var attacker = damage.getSource() instanceof Damage.EntitySource source ? source.getRef() : null;
        contact.damaged(new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), uuid.getUuid()),
                chunk.getReferenceTo(index), attacker);
        if (foodCue != null && attacker != null) foodCue.hit(chunk.getReferenceTo(index), attacker, store);
    }
}
