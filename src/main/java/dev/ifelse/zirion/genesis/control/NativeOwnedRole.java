package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.asset.builder.BuilderInfo;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;

import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Map;

/** Pins owned role builders and qualifies the existing in-place focus slot. */
final class NativeOwnedRole {
    private static final Map<ControlRoleBinding, RegistryFingerprint> FINGERPRINTS = fingerprints();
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
            var qualified = new EnumMap<ControlRoleBinding, NativeOwnedRole>(ControlRoleBinding.class);
            for (var binding : ControlRoleBinding.values()) {
                var role = qualifyOwnedRole(binding);
                if (role != null) qualified.put(binding, role);
            }
            if (qualified.isEmpty()) return Map.of();
            var byControlled = new java.util.HashMap<String, NativeOwnedRole>();
            qualified.forEach((binding, role) -> byControlled.put(binding.controlled(), role));
            return Map.copyOf(byControlled);
        } catch (Exception | LinkageError unavailable) {
            return Map.of();
        }
    }

    static RegistryFingerprint fingerprintFor(ControlRoleBinding binding) {
        return FINGERPRINTS.get(binding);
    }

    static NativeOwnedRole qualifyOwnedRole(ControlRoleBinding binding) {
        var fingerprint = FINGERPRINTS.get(binding);
        if (fingerprint == null) return null;
        try {
            var name = binding.controlled();
            var plugin = NPCPlugin.get();
            int index = plugin.getIndex(name);
            if (index < 0) return null;
            var info = plugin.getRoleBuilderInfo(index);
            if (info == null || !name.equals(info.getKeyName()) || info.getPath() == null
                    || !fingerprint.sha256().equals(sha256(Files.readAllBytes(info.getPath())))) return null;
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
        return FINGERPRINTS.get(binding);
    }

    private static Map<ControlRoleBinding, RegistryFingerprint> fingerprints() {
        var fingerprints = new EnumMap<ControlRoleBinding, RegistryFingerprint>(ControlRoleBinding.class);
        fingerprints.put(ControlRoleBinding.WOLF_BLACK, fingerprint("released_wolf_black",
                "c296e0324dd444b33eb63a822629121d58e07dd5de2a2d32643470de7d62fd98"));
        fingerprints.put(ControlRoleBinding.WOLF_WHITE, fingerprint("released_wolf_white",
                "1b8898bd3705aeee0571aff0a0866c0660bf49562e0855e382d2c53497087c7f"));
        fingerprints.put(ControlRoleBinding.FOX, fingerprint("released_fox",
                "62341e9d905dcdd5dedd5c515dee6abef7c7f5f3fd3313d317a60dafbd86b89d"));
        return Map.copyOf(fingerprints);
    }

    private static RegistryFingerprint fingerprint(String id, String sha256) {
        return new RegistryFingerprint(new RulesetVersion(ContentId.parse("genesis:" + id), 2), sha256);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
