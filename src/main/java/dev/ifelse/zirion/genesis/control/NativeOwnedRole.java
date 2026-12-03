package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.asset.builder.BuilderInfo;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;

import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Pins owned role builders and qualifies the existing Wolf_Black in-place focus slot. */
final class NativeOwnedRole {
    private static final RegistryFingerprint FINGERPRINT = new RegistryFingerprint(
            new RulesetVersion(ContentId.parse("genesis:released_wolf_black"), 1),
            "e27793ccbf6d57e09628b48bb86664226ebf9fb267bd263eae19b3e70bf4effa");
    private static final String MARKED_SHA256 = "9f35ecc08a91e2ad8977dd57e92068b7f4366ec5c40d9e7359f6b4df950de810";

    private final BuilderInfo role;
    private final Object builder;

    private NativeOwnedRole(BuilderInfo role) {
        this.role = role;
        this.builder = role.getBuilder();
    }

    static NativeOwnedRole qualifyReleasedWolf() {
        try (var nativeBytes = MarkedEntitySupport.class.getResourceAsStream("MarkedEntitySupport.class")) {
            if (nativeBytes == null || !MARKED_SHA256.equals(sha256(nativeBytes.readAllBytes()))) return null;
            return qualifyOwnedRole(ControlRoleBinding.WOLF_BLACK);
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    static NativeOwnedRole qualifyOwnedRole(ControlRoleBinding binding) {
        var digest = switch (binding) {
            case WOLF_BLACK -> FINGERPRINT.sha256();
            case FOX -> "b01687e1ee0171ce222d1efaf51ad7437f47ce44e0e656d4977a7fb800699a24";
        };
        try {
            var name = binding.controlled();
            var plugin = NPCPlugin.get();
            int index = plugin.getIndex(name);
            if (index < 0) return null;
            var info = plugin.getRoleBuilderInfo(index);
            if (info == null || !name.equals(info.getKeyName()) || info.getPath() == null
                    || !digest.equals(sha256(Files.readAllBytes(info.getPath())))) return null;
            return new NativeOwnedRole(info);
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    boolean current() {
        return !role.isRemoved() && role.getBuilder() == builder && NPCPlugin.get().getRoleBuilderInfo(role.getIndex()) == role;
    }

    RegistryFingerprint check(Ref<EntityStore> ref, NPCEntity entity, Store<EntityStore> store) {
        if (entity == null || entity.getRole() == null || !role.getKeyName().equals(entity.getRoleName())
                || role.getIndex() != entity.getRoleIndex() || !current()) return null;
        var model = store.getComponent(ref, ModelComponent.getComponentType());
        var marked = store.getComponent(ref, MarkedEntitySupport.getComponentType());
        int slot = ReleasedWolfContact.targetSlot(marked);
        if (model == null || model.getModel() == null || !"Wolf_Black".equals(model.getModel().getModelAssetId())
                || slot < 0 || marked.isRebindSlot(slot)) return null;
        return FINGERPRINT;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
