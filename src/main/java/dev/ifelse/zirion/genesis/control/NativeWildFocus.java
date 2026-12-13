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
import com.hypixel.hytale.server.npc.role.builders.BuilderRoleVariant;
import com.hypixel.hytale.server.npc.role.support.MotionContextSupport;
import com.hypixel.hytale.server.npc.role.support.RoleStats;
import com.hypixel.hytale.server.npc.sensorinfo.InfoProvider;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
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
        private static final RegistryFingerprint PREDATOR_TEMPLATE = new RegistryFingerprint(
                new RulesetVersion(ContentId.parse("genesis:wild_focus_template_predator"), 2),
                "873f4673a7afddfa96c5086874de31b471a36a6380820e31d4c31be4bfc7d47d");
        private final Map<String, Qualified> roles;
        private final Qualified template;

        private Bindings(Map<String, Qualified> roles, Qualified template) {
            this.roles = Map.copyOf(roles);
            this.template = template;
        }

        static Bindings qualify() {
            var roles = new HashMap<String, Qualified>();
            var template = qualifyRole("Template_Predator", PREDATOR_TEMPLATE);
            if (ROOT != null && template != null) {
                for (var binding : NpcTamingCatalog.bundled().bindings()) {
                    var qualified = qualifyRole(binding.source(), binding.wildFingerprint());
                    if (qualified != null) roles.put(binding.source(), qualified);
                }
            }
            return new Bindings(roles, template);
        }

        RegistryFingerprint check(Ref<EntityStore> ref, NPCComponent npc, Store<EntityStore> store) {
            var roleName = npc.getRoleName();
            if (roleName == null) return null;
            var qualified = roles.get(roleName);
            if (qualified == null || !qualified.current() || !template.current()
                    || qualified.info().getIndex() != npc.getRoleIndex()) return null;
            var baseRole = NpcTamingCatalog.bundled().forSource(roleName).baseWildRole();
            var base = baseRole == null ? template : roles.get(baseRole);
            if (base == null || !base.current() || !usesBase(qualified.builder(), base.info().getIndex())) return null;
            if (baseRole != null && !usesBase(base.builder(), template.info().getIndex())) return null;
            var model = store.getComponent(ref, ModelComponent.getComponentType());
            var role = npc.getRole();
            return model != null && model.getModel() != null && roleName.equals(model.getModel().getModelAssetId())
                    && role != null && role.getRootInstruction() != null && !role.isRoleChangeRequested()
                    ? qualified.fingerprint() : null;
        }

        static boolean usesBase(Object builder, int baseIndex) {
            return builder instanceof BuilderRoleVariant variant && variant.getReferenceIndex() == baseIndex;
        }

        private static Qualified qualifyRole(String name, RegistryFingerprint expected) {
            try {
                var plugin = NPCPlugin.get();
                var info = plugin.getRoleBuilderInfo(plugin.getIndex(name));
                if (info == null || info.getPath() == null || !name.equals(info.getKeyName())
                        || !expected.sha256().equals(digest(Files.readAllBytes(info.getPath())))) return null;
                return new Qualified(info, info.getBuilder(), expected);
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
                || NpcTamingCatalog.bundled().forSource(npc.getRoleName()) == null) return null;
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
            // The engine rebuilds this set each tick before running the native role.
            if (contact && actor.isValid()) support.getRole().getIgnoredEntitiesForAvoidance().add(actor);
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
