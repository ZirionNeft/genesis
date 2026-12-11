package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ComponentAccessor;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.physics.util.PhysicsMath;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.asset.builder.BuilderInfo;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.instructions.BodyMotion;
import com.hypixel.hytale.server.npc.instructions.ExecutionSupport;
import com.hypixel.hytale.server.npc.instructions.HeadMotion;
import com.hypixel.hytale.server.npc.instructions.Instruction;
import com.hypixel.hytale.server.npc.instructions.Sensor;
import com.hypixel.hytale.server.npc.instructions.builders.BuilderInstruction;
import com.hypixel.hytale.server.npc.movement.Steering;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.MotionContextSupport;
import com.hypixel.hytale.server.npc.role.support.RoleStats;
import com.hypixel.hytale.server.npc.sensorinfo.InfoProvider;
import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.Map;

/** Replaces only the transient steering instruction of the current native role. */
final class NativeWildFocus {
    private static final Field ROOT = openRoot();
    private record Qualified(BuilderInfo info, Object builder, RegistryFingerprint fingerprint) {
        boolean current() {
            return !info.isRemoved() && info.getBuilder() == builder
                    && NPCPlugin.get().getRoleBuilderInfo(info.getIndex()) == info;
        }
    }

    static final class Bindings {
        private final Map<String, Qualified> roles;
        private final Qualified template;

        private Bindings(Map<String, Qualified> roles, Qualified template) {
            this.roles = Map.copyOf(roles);
            this.template = template;
        }

        static Bindings qualify() {
            var roles = new HashMap<String, Qualified>();
            var template = qualifyRole("Template_Predator", "873f4673a7afddfa96c5086874de31b471a36a6380820e31d4c31be4bfc7d47d");
            if (ROOT != null && template != null) {
                var wolf = qualifyRole("Wolf_Black", "825d8ae8dced036ebe75f733e867dcd09b82b482b0648bdc13a9fbbadd23bb80");
                var white = qualifyRole("Wolf_White", "52b7d8e56335e86cc3542095a119568daf81be6384453eb2782c1464eb9619a1");
                var fox = qualifyRole("Fox", "ea11164330780f0fa201b1fdbc121fd54d42e995c6df65b01a05e93bc3e40d68");
                if (wolf != null) roles.put("Wolf_Black", wolf);
                if (wolf != null && white != null) roles.put("Wolf_White", white);
                if (fox != null) roles.put("Fox", fox);
            }
            return new Bindings(roles, template);
        }

        RegistryFingerprint check(Ref<EntityStore> ref, NPCComponent npc, Store<EntityStore> store) {
            var roleName = npc.getRoleName();
            if (roleName == null) return null;
            var qualified = roles.get(roleName);
            if (qualified == null || !qualified.current() || !template.current()
                    || ("Wolf_White".equals(roleName) && !roles.get("Wolf_Black").current())
                    || qualified.info().getIndex() != npc.getRoleIndex()) return null;
            var model = store.getComponent(ref, ModelComponent.getComponentType());
            var role = npc.getRole();
            return model != null && model.getModel() != null && roleName.equals(model.getModel().getModelAssetId())
                    && role != null && role.getRootInstruction() != null && !role.isRoleChangeRequested()
                    ? qualified.fingerprint() : null;
        }

        private static Qualified qualifyRole(String name, String expected) {
            try {
                var plugin = NPCPlugin.get();
                var info = plugin.getRoleBuilderInfo(plugin.getIndex(name));
                if (info == null || info.getPath() == null || !name.equals(info.getKeyName())
                        || !expected.equals(digest(Files.readAllBytes(info.getPath())))) return null;
                var id = ContentId.parse("genesis:wild_focus_" + name.toLowerCase(java.util.Locale.ROOT));
                return new Qualified(info, info.getBuilder(), new RegistryFingerprint(new RulesetVersion(id, 2), expected));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }
    private final Role role;
    private final Instruction ordinary;
    private final LookInstruction focus;

    private NativeWildFocus(Role role, Instruction ordinary, LookInstruction focus) {
        this.role = role;
        this.ordinary = ordinary;
        this.focus = focus;
    }

    static NativeWildFocus install(NPCComponent npc, Ref<EntityStore> actor) {
        return install(npc, actor, true);
    }

    static NativeWildFocus offer(NPCComponent npc, Ref<EntityStore> actor) {
        return install(npc, actor, false);
    }

    private static NativeWildFocus install(NPCComponent npc, Ref<EntityStore> actor, boolean contact) {
        if (ROOT == null || npc == null || actor == null || !actor.isValid() || !actor.getStore().isInThread()
                || ObservableCanid.forRole(npc.getRoleName()).isEmpty()) return null;
        var role = npc.getRole();
        if (role == null || role.isRoleChangeRequested() || role.getRootInstruction() == null
                || role.getRootInstruction() instanceof LookInstruction) return null;
        var asset = NPCPlugin.get().getRoleBuilderInfo(npc.getRoleIndex());
        if (asset == null || asset.isRemoved() || !npc.getRoleName().equals(asset.getKeyName())) return null;

        var builder = new BuilderInstruction() {
            @Override public boolean isInvertTreeModeResult(BuilderSupport support) { return false; }
            @Override public double getChance(BuilderSupport support) { return 1; }
        };
        var support = new BuilderSupport(null, null, null, asset.getBuilder(), new RoleStats());
        var ordinary = role.getRootInstruction();
        var lease = new NativeWildFocus(role, ordinary, new LookInstruction(builder, support, actor, ordinary, contact));
        lease.write(lease.focus);
        return lease;
    }

    boolean current() {
        return role.getRootInstruction() == focus;
    }

    static boolean installed(NPCComponent npc) {
        return npc.getRole() != null && npc.getRole().getRootInstruction() instanceof LookInstruction look && look.contact;
    }

    static Instruction ordinaryRoot(Role role) {
        var root = role.getRootInstruction();
        return root instanceof LookInstruction look ? look.ordinary : root;
    }

    void reset() {
        focus.end();
        if (current()) {
            write(ordinary);
            ordinary.reset();
        }
    }

    private void write(Instruction instruction) {
        try {
            ROOT.set(role, instruction);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Pinned native NPC instruction inaccessible", failure);
        }
    }

    private static Field openRoot() {
        if (NativeRoleQueue.supported() == null) return null;
        try {
            if (!matches(Instruction.class, "76910884bd2a85d7fd5babbca5776ae3a1544cb334ee498e987b8e363ff0b545")
                    || !matches(BuilderSupport.class, "c87c5875d8c27f1f9afc58297c0a92b38239450aa50b0122700064e1f1743ac8")) return null;
            var root = Role.class.getDeclaredField("rootInstruction");
            return root.trySetAccessible() ? root : null;
        } catch (Exception | LinkageError unsupported) {
            return null;
        }
    }

    private static boolean matches(Class<?> type, String digest) throws Exception {
        try (var bytes = type.getResourceAsStream(type.getSimpleName() + ".class")) {
            return bytes != null && digest.equals(digest(bytes.readAllBytes()));
        }
    }

    private static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static final class LookInstruction extends Instruction implements HeadMotion, BodyMotion {
        private final Ref<EntityStore> actor;
        private final Instruction ordinary;
        private final boolean contact;
        private MotionContextSupport motion;
        private boolean ended;

        LookInstruction(BuilderInstruction builder, BuilderSupport support, Ref<EntityStore> actor,
                        Instruction ordinary, boolean contact) {
            super(builder, Sensor.NULL, Instruction.EMPTY_ARRAY, support);
            this.actor = actor;
            this.ordinary = ordinary;
            this.contact = contact;
        }

        @Override public HeadMotion getHeadMotion() { return this; }
        @Override public BodyMotion getBodyMotion() { return this; }
        @Override public void unloaded(ExecutionSupport support) { ordinary.unloaded(support); }
        @Override public void removed(ExecutionSupport support) { ordinary.removed(support); }

        @Override public void execute(Ref<EntityStore> ref, ExecutionSupport support, double seconds, Store<EntityStore> store) {
            if (ended) return;
            motion = support.getMotionContextSupport();
            motion.setNextHeadMotionStep(this);
            motion.setNextBodyMotionStep(this);
        }

        void end() {
            ended = true;
            if (motion == null) return;
            if (motion.getNextHeadMotionStep() == this) motion.clearNextHeadMotionStep();
            if (motion.getNextBodyMotionStep() == this) motion.clearNextBodyMotionStep();
            motion = null;
        }

        @Override public boolean computeSteering(Ref<EntityStore> npc, ExecutionSupport support, InfoProvider ignored,
                                                  double seconds, Steering steering, ComponentAccessor<EntityStore> store) {
            steering.clear();
            if (ended || !actor.isValid() || actor.getStore() != npc.getStore()) return true;
            var target = store.getComponent(actor, TransformComponent.getComponentType());
            var origin = store.getComponent(npc, TransformComponent.getComponentType());
            if (target == null || origin == null) return true;
            var from = origin.getPosition();
            var to = target.getPosition();
            double x = to.x() - from.x();
            double y = to.y() + eyeHeight(actor, store) - from.y() - eyeHeight(npc, store);
            double z = to.z() - from.z();
            if (Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z) && x * x + y * y + z * z > 1e-8) {
                steering.setYaw(PhysicsMath.normalizeTurnAngle(PhysicsMath.headingFromDirection(x, z)));
                if (steering == support.getRole().getHeadSteering()) steering.setPitch(PhysicsMath.pitchFromDirection(x, y, z));
                steering.setRelativeTurnSpeed(contact ? 1 : 0.5f);
            }
            return true;
        }

        private static float eyeHeight(Ref<EntityStore> ref, ComponentAccessor<EntityStore> store) {
            var component = store.getComponent(ref, ModelComponent.getComponentType());
            return component == null || component.getModel() == null ? 0 : component.getModel().getEyeHeight();
        }
    }
}
