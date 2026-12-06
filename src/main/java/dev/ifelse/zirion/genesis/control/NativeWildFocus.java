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
import com.hypixel.hytale.server.npc.entities.NPCEntity;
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
            var template = qualifyRole("Template_Predator", "5b626a65e6eeec59b188ac4129350e9395b81c6215390dfe64cb96359b5c8cbd");
            if (ROOT != null && template != null) {
                var wolf = qualifyRole("Wolf_Black", "6d3f4e98dac9d6c480b441338cb2ba0043a4cc3af9eb7331ec8501802c0fdf42");
                var white = qualifyRole("Wolf_White", "05f16879a61c2f7d91ed92efed41417298001062a8ab7ffb1ac8d85816452660");
                var fox = qualifyRole("Fox", "e7e3118471eae6573ab8ca63be13febc43ac6ae808097a9571a0d52c07125d30");
                if (wolf != null) roles.put("Wolf_Black", wolf);
                if (white != null) roles.put("Wolf_White", white);
                if (fox != null) roles.put("Fox", fox);
            }
            return new Bindings(roles, template);
        }

        RegistryFingerprint check(Ref<EntityStore> ref, NPCEntity npc, Store<EntityStore> store) {
            var qualified = roles.get(npc.getRoleName());
            if (qualified == null || !qualified.current() || !template.current()
                    || qualified.info().getIndex() != npc.getRoleIndex()) return null;
            var model = store.getComponent(ref, ModelComponent.getComponentType());
            var role = npc.getRole();
            return model != null && model.getModel() != null && npc.getRoleName().equals(model.getModel().getModelAssetId())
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
                return new Qualified(info, info.getBuilder(), new RegistryFingerprint(new RulesetVersion(id, 1), expected));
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

    static NativeWildFocus install(NPCEntity npc, Ref<EntityStore> actor) {
        return install(npc, actor, true);
    }

    static NativeWildFocus offer(NPCEntity npc, Ref<EntityStore> actor) {
        return install(npc, actor, false);
    }

    private static NativeWildFocus install(NPCEntity npc, Ref<EntityStore> actor, boolean contact) {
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

    static boolean installed(NPCEntity npc) {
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
            if (!matches(Instruction.class, "26942dfda03058ec77e3ff00aa169bdff02e8607768d9e2771a21b0fe0d515cd")
                    || !matches(BuilderSupport.class, "6b89e3224af25279e5c9ed40d106a27ba2d093220191bc4b9df1391b578073ff")) return null;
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
