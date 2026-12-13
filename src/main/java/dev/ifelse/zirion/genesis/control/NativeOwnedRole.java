package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.asset.builder.BuilderInfo;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;

import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** Pins owned role builders and qualifies the existing in-place focus slot. */
final class NativeOwnedRole {
    private static final String MARKED_SHA256 = "6b4a75f56fd347d3bbd58fc6105f4cf5372a1fe5f3486d0d1c5f2c828e609f2c";

    private final BuilderInfo role;
    private final Object builder;
    private final ControlRoleBinding binding;

    private NativeOwnedRole(BuilderInfo role, ControlRoleBinding binding) {
        this.role = role;
        this.builder = role.getBuilder();
        this.binding = binding;
    }

    static Map<String, NativeOwnedRole> qualifyReleased() {
        try (var nativeBytes = MarkedEntitySupport.class.getResourceAsStream("MarkedEntitySupport.class")) {
            if (nativeBytes == null || !MARKED_SHA256.equals(sha256(nativeBytes.readAllBytes()))) return Map.of();
            var qualified = new HashMap<String, NativeOwnedRole>();
            for (var binding : NpcTamingCatalog.bundled().bindings()) {
                var role = qualifyOwnedRole(binding);
                if (role != null) qualified.put(binding.controlled(), role);
            }
            return Map.copyOf(qualified);
        } catch (Exception | LinkageError unavailable) {
            return Map.of();
        }
    }

    static NativeOwnedRole qualifyOwnedRole(ControlRoleBinding binding) {
        try {
            var name = binding.controlled();
            var plugin = NPCPlugin.get();
            int index = plugin.getIndex(name);
            if (index < 0) return null;
            var info = plugin.getRoleBuilderInfo(index);
            if (info == null || !name.equals(info.getKeyName()) || info.getPath() == null
                    || !binding.ownedFingerprint().sha256().equals(sha256(Files.readAllBytes(info.getPath())))) return null;
            return new NativeOwnedRole(info, binding);
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    boolean current() {
        return !role.isRemoved() && role.getBuilder() == builder && NPCPlugin.get().getRoleBuilderInfo(role.getIndex()) == role;
    }

    RegistryFingerprint check(Ref<EntityStore> ref, NPCComponent entity, Store<EntityStore> store) {
        if (entity == null || entity.getRole() == null || !role.getKeyName().equals(entity.getRoleName())
                || role.getIndex() != entity.getRoleIndex() || !current()) return null;
        var model = store.getComponent(ref, ModelComponent.getComponentType());
        var marked = store.getComponent(ref, MarkedEntitySupport.getComponentType());
        int slot = ReleasedWolfContact.targetSlot(marked);
        int followSlot = ReleasedWolfContact.targetSlot(marked, PetMovementCommand.FOLLOW_SLOT);
        if (model == null || model.getModel() == null || !binding.source().equals(model.getModel().getModelAssetId())
                || slot < 0 || marked.isRebindSlot(slot) || followSlot < 0 || marked.isRebindSlot(followSlot)) return null;
        return binding.ownedFingerprint();
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
