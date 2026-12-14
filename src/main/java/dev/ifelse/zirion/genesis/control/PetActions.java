package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.RemoveReason;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.protocol.ClientCameraView;
import com.hypixel.hytale.protocol.ServerCameraSettings;
import com.hypixel.hytale.protocol.packets.camera.SetServerCamera;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.player.hud.CustomUIHud;
import com.hypixel.hytale.server.core.entity.entities.player.hud.HudManager;
import com.hypixel.hytale.server.core.event.events.player.PlayerInputActionEvent;
import com.hypixel.hytale.server.core.event.events.player.PlayerMouseMotionEvent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.NotificationUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Holds the wheel in the gameplay HUD so the client can complete the input action on key release. */
final class PetActions implements AutoCloseable {
    private static final String HOTKEY = "Genesis_Pet_Actions";
    private static final String HUD = "genesis:pet_actions";
    private static final String LANG = "server.genesis.petActions.";
    private static final float OPEN_RANGE = 12;
    private static final double DEAD_ZONE = 18;
    private static final double POINTER_RADIUS = 90;
    private static final long RANGE_CHECK_MILLIS = 125;

    enum Action {
        FOLLOW("follow", "#Follow", PetMovementCommand.PERMISSION),
        STAY("stay", "#Stay", PetMovementCommand.PERMISSION),
        TOUCH("touch", "#Touch", null),
        CARD("card", "#Card", OwnedScanCommand.PERMISSION);

        final String id;
        final String selector;
        final String permission;

        Action(String id, String selector, String permission) {
            this.id = id;
            this.selector = selector;
            this.permission = permission;
        }

        boolean available(PlayerRef actor) {
            return permission == null || actor.hasPermission(permission, false);
        }
    }

    private record Selection(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store, NpcControlRuntime.ActivePet pet) {}

    private final NpcControlRuntime control;
    private final PetMovementCommand movement;
    private final OwnedScanCommand scan;
    private final Map<Ref<EntityStore>, Wheel> wheels = new ConcurrentHashMap<>();
    private volatile boolean closed;

    PetActions(NpcControlRuntime control, PetMovementCommand movement, OwnedScanCommand scan) {
        this.control = control;
        this.movement = movement;
        this.scan = scan;
    }

    void install(JavaPlugin plugin) {
        plugin.registerInputAction(PlayerInputActionEvent.Started.class, HOTKEY, this::open);
        registerRelease(plugin, HOTKEY);
        plugin.getEventRegistry().register(PlayerMouseMotionEvent.class, this::movePointer);
        plugin.getEntityStoreRegistry().registerSystem(new PlayerRemoval());
    }

    void registerRelease(JavaPlugin plugin, String hotkey) {
        plugin.registerInputAction(PlayerInputActionEvent.Completed.class, hotkey, this::release);
        plugin.registerInputAction(PlayerInputActionEvent.Canceled.class, hotkey, this::dismissForInput);
    }

    private void open(PlayerInputActionEvent.Started event) {
        if (!tryOpen(event)) tell(event.getPlayerRefComponent(), Message.translation(LANG + "nearby"));
    }

    boolean tryOpen(PlayerInputActionEvent.Started event) {
        var player = event.getPlayerRef();
        if (closed || !player.isValid()) return false;
        var pages = event.getPlayer().getPageManager();
        if (wheels.containsKey(player) || pages.getCustomPage() != null || pages.getActiveServersidePage() != null) return true;
        var actor = event.getPlayerRefComponent();
        var store = player.getStore();
        var pet = control.selectNearbyPet(actor, store, OPEN_RANGE);
        if (pet == null) return false;
        control.petAnimations().stop(player, store);
        var npc = store.getComponent(pet.target(), NPCComponent.getComponentType());
        var wheel = new Wheel(new Selection(actor, player, store, pet), event.getPlayer().getHudManager(),
                npc == null ? null : npc.getRoleName(), event.getActionId());
        wheels.put(player, wheel);
        wheel.hud.addCustomHud(actor, wheel);
        actor.getPacketHandler().writeNoCache(new SetServerCamera(ClientCameraView.Custom, true, pointerCamera()));
        checkLater(wheel);
        return true;
    }

    static ServerCameraSettings pointerCamera() {
        var camera = new ServerCameraSettings();
        camera.eyeOffset = true;
        camera.followAttachedEntity = true;
        camera.allowPitchControls = true;
        camera.sendMouseMotion = true;
        return camera;
    }

    static boolean inWheelRange(double distanceSquared) {
        return distanceSquared >= 0 && distanceSquared <= OPEN_RANGE * OPEN_RANGE;
    }

    private boolean current(Selection selection) {
        return selection.actor().getReference() == selection.player()
                && control.stillOwnsPet(selection.actor(), selection.store(), selection.pet())
                && inWheelRange(ReleasedWolfContact.distanceSquared(selection.store(), selection.pet().target(), selection.player()));
    }

    private void checkLater(Wheel wheel) {
        var selection = wheel.selection;
        var player = selection.player();
        try {
            control.scheduleOnWorld(selection.store().getExternalData().getWorld(), () -> {
                if (wheels.get(player) != wheel) return;
                if (!current(selection)) {
                    dismiss(player);
                    return;
                }
                checkLater(wheel);
            }, RANGE_CHECK_MILLIS, TimeUnit.MILLISECONDS);
        } catch (SkipSentryException | RejectedExecutionException stopping) {
            dismiss(player);
        }
    }

    private void movePointer(PlayerMouseMotionEvent event) {
        var wheel = wheels.get(event.getPlayerRef());
        var motion = event.getMouseMotion();
        if (wheel != null && motion != null && motion.relativeMotion != null) {
            wheel.move(motion.relativeMotion.x, motion.relativeMotion.y);
        }
    }

    static Action sector(double x, double y) {
        if (x * x + y * y < DEAD_ZONE * DEAD_ZONE) return null;
        if (Math.abs(x) > Math.abs(y)) return x < 0 ? Action.STAY : Action.TOUCH;
        return y < 0 ? Action.FOLLOW : Action.CARD;
    }

    private void release(PlayerInputActionEvent.Completed event) {
        var wheel = dismissForInput(event);
        if (wheel == null || wheel.highlighted == null || closed) return;
        var selection = wheel.selection;
        var actor = selection.actor();
        if (actor == event.getPlayerRefComponent() && current(selection) && wheel.highlighted.available(actor)) {
            activate(selection, wheel.highlighted, message -> tell(actor, message));
        } else {
            tell(actor, Message.translation(LANG + "unavailable"));
        }
    }

    private Wheel dismissForInput(PlayerInputActionEvent event) {
        var player = event.getPlayerRef();
        var wheel = wheels.get(player);
        return wheel != null && wheel.hotkey.equals(event.getActionId()) ? dismiss(player) : null;
    }

    private Wheel dismiss(Ref<EntityStore> player) {
        var wheel = wheels.remove(player);
        if (wheel != null) wheel.hide();
        return wheel;
    }

    void cancel(Ref<EntityStore> player) { dismiss(player); }

    private boolean canTouch(Selection selection) {
        double range = control.contactRange();
        return range > 0 && ReleasedWolfContact.canTarget(selection.store(), selection.pet().target(), selection.player(), range);
    }

    private void activate(Selection selection, Action action, Consumer<Message> feedback) {
        var actor = selection.actor();
        var player = selection.player();
        var pet = selection.pet();
        var store = selection.store();
        var world = store.getExternalData().getWorld();
        switch (action) {
            case FOLLOW -> movement.issue(feedback, store, player, actor, world, pet, PetMovementCommand.Order.FOLLOW);
            case STAY -> movement.issue(feedback, store, player, actor, world, pet, PetMovementCommand.Order.STAY);
            case TOUCH -> {
                Runnable missingContact = () -> feedback.accept(Message.translation(LANG + "requiresContact"));
                if (!canTouch(selection) || !control.petAnimations().tryOwnedTouch(actor, player, store, pet.target(), missingContact)) {
                    missingContact.run();
                }
            }
            case CARD -> scan.openCard(feedback, actor, world, store, pet);
        }
    }

    private static void tell(PlayerRef actor, Message message) {
        if (actor.isValid()) NotificationUtil.sendNotification(actor.getPacketHandler(), message);
    }

    private final class Wheel extends CustomUIHud {
        private final Selection selection;
        private final HudManager hud;
        private final String roleName;
        private final String hotkey;
        private double x;
        private double y;
        private Action highlighted;

        Wheel(Selection selection, HudManager hud, String roleName, String hotkey) {
            super(selection.actor(), HUD, 10);
            this.selection = selection;
            this.hud = hud;
            this.roleName = roleName;
            this.hotkey = hotkey;
        }

        @Override public void build(UICommandBuilder ui) {
            ui.append("Genesis/PetActions.ui");
            var language = selection.actor().getLanguage();
            var nickname = control.petName(selection.pet().target());
            ui.set("#Title.Text", PetPresentation.plainTranslation(LANG + "title", language));
            ui.set("#Target.Text", nickname.isEmpty()
                    ? PetPresentation.plainTranslation(PetPresentation.speciesNameKey(roleName), language) : nickname);
            boolean contact = canTouch(selection);
            for (var action : Action.values()) {
                ui.set(action.selector + " #Button.Text", PetPresentation.plainTranslation(LANG + action.id, language));
                ui.set(action.selector + " #Button.Disabled", !action.available(selection.actor()) || action == Action.TOUCH && !contact);
            }
        }

        void move(int dx, int dy) {
            x += dx;
            y += dy;
            double radius = Math.hypot(x, y);
            if (radius > POINTER_RADIUS) {
                x *= POINTER_RADIUS / radius;
                y *= POINTER_RADIUS / radius;
            }
            var next = sector(x, y);
            if (next == highlighted) return;
            var ui = new UICommandBuilder();
            if (highlighted != null) ui.set(highlighted.selector + " #Highlight.Visible", false);
            if (next != null) ui.set(next.selector + " #Highlight.Visible", true);
            highlighted = next;
            update(false, ui);
        }

        void hide() {
            var actor = selection.actor();
            if (hud.getCustomHud(HUD) != this) return;
            hud.removeCustomHud(actor, HUD);
            actor.getPacketHandler().writeNoCache(new SetServerCamera(ClientCameraView.Custom, false, null));
        }
    }

    private final class PlayerRemoval extends RefSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }

        @Override public void onEntityAdded(Ref<EntityStore> ref, AddReason reason, Store<EntityStore> store,
                                            CommandBuffer<EntityStore> buffer) {}

        @Override public void onEntityRemove(Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store,
                                             CommandBuffer<EntityStore> buffer) {
            dismiss(ref);
        }
    }

    @Override public void close() {
        closed = true;
        wheels.forEach((player, wheel) -> {
            try {
                wheel.selection.store().getExternalData().getWorld().execute(() -> dismiss(player));
            } catch (SkipSentryException | RejectedExecutionException stopping) {
                wheels.remove(player, wheel); // A stopped world has no open client HUD.
            }
        });
    }
}
