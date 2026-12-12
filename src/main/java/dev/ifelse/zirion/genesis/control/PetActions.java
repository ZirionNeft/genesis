package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.codec.Codec;
import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.protocol.packets.interface_.CustomUIEventBindingType;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.entity.entities.player.pages.InteractiveCustomUIPage;
import com.hypixel.hytale.server.core.modules.entity.component.PreventEmotes;
import com.hypixel.hytale.server.core.ui.builder.EventData;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;

import java.util.UUID;
import java.util.function.Consumer;

/** The wheel captures the player's active pet; only contact actions also require aim. */
final class PetActions {
    static final String EMOTE = "Genesis_Pet_Actions";
    private static final String LANG = "server.genesis.petActions.";

    private enum Action {
        FOLLOW("follow", "#Follow", PetMovementCommand.PERMISSION),
        STAY("stay", "#Stay", PetMovementCommand.PERMISSION),
        TOUCH("touch", "#Touch", null),
        CARD("card", "#Card", OwnedScanCommand.PERMISSION),
        CLOSE("close", "#Close", null);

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

    static final class Activation {
        private String token;
        private String action;
        private static final BuilderCodec<Activation> CODEC = BuilderCodec.builder(Activation.class, Activation::new)
                .append(new KeyedCodec<>("Token", Codec.STRING), (click, value) -> click.token = value, click -> click.token).add()
                .append(new KeyedCodec<>("Action", Codec.STRING), (click, value) -> click.action = value, click -> click.action).add()
                .build();
    }

    private record Selection(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store, World world,
                             NpcControlRuntime.ActivePet pet) {}

    private final NpcControlRuntime control;
    private final PetMovementCommand movement;
    private final OwnedScanCommand scan;

    PetActions(NpcControlRuntime control, PetMovementCommand movement, OwnedScanCommand scan) {
        this.control = control;
        this.movement = movement;
        this.scan = scan;
    }

    void open(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store, World world, Consumer<Message> feedback) {
        var pet = control.activePet(actor, store);
        if (pet == null) {
            denied(feedback);
            return;
        }
        var selection = new Selection(actor, player, store, world, pet);
        control.verifyPetOwner(pet.owner(), pet.target(), store).whenCompleteAsync((allowed, failure) -> {
            if (failure != null || !allowed || !current(selection)) {
                denied(feedback);
                return;
            }
            var entity = store.getComponent(player, Player.getComponentType());
            var npc = store.getComponent(pet.target(), NPCComponent.getComponentType());
            if (entity == null || npc == null) return;
            var pages = entity.getPageManager();
            if (pages.getCustomPage() == null && pages.getActiveServersidePage() == null) {
                pages.openCustomPage(player, store, new Wheel(selection, npc.getRoleName(), feedback));
            }
        }, world);
    }

    private boolean current(Selection selection) {
        var actor = selection.actor();
        var player = selection.player();
        var store = selection.store();
        return actor.getReference() == player && selection.pet().equals(control.activePet(actor, store))
                && store.getComponent(player, PreventEmotes.getComponentType()) == null;
    }

    private boolean canTouch(Selection selection) {
        double range = control.contactRange();
        return range > 0 && ReleasedWolfContact.canTarget(selection.store(), selection.pet().target(), selection.player(), range);
    }

    private void activate(Selection selection, Action action, Consumer<Message> feedback) {
        var actor = selection.actor();
        var player = selection.player();
        var pet = selection.pet();
        var store = selection.store();
        var world = selection.world();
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
            case CLOSE -> { /* The page has already closed. */ }
        }
    }

    private static void denied(Consumer<Message> feedback) {
        feedback.accept(Message.translation(LANG + "unavailable"));
    }

    private final class Wheel extends InteractiveCustomUIPage<Activation> {
        private final Selection selection;
        private final String roleName;
        private final Consumer<Message> feedback;
        private final String token = UUID.randomUUID().toString();

        Wheel(Selection selection, String roleName, Consumer<Message> feedback) {
            super(selection.actor(), CustomPageLifetime.CanDismiss, Activation.CODEC);
            this.selection = selection;
            this.roleName = roleName;
            this.feedback = feedback;
        }

        @Override public void build(Ref<EntityStore> ref, UICommandBuilder ui, UIEventBuilder events, Store<EntityStore> store) {
            ui.append("Genesis/PetActions.ui");
            ui.set("#Title.Text", Message.translation(LANG + "title"));
            ui.set("#Target.Text", Message.translation("server.genesis.npcRoles." + roleName + ".name"));
            boolean contact = canTouch(selection);
            if (!contact) ui.set("#Touch.TooltipText", Message.translation(LANG + "requiresContact"));
            for (var action : Action.values()) {
                ui.set(action.selector + ".Text", Message.translation(LANG + action.id));
                if (action.available(selection.actor()) && (action != Action.TOUCH || contact)) {
                    events.addEventBinding(CustomUIEventBindingType.Activating, action.selector,
                            EventData.of("Token", token).append("Action", action.id), false);
                } else {
                    ui.set(action.selector + ".Disabled", true);
                }
            }
        }

        @Override public void handleDataEvent(Ref<EntityStore> ref, Store<EntityStore> store, Activation click) {
            if (!token.equals(click.token) || ref != selection.player() || store != selection.store() || !ref.isValid()) return;
            var player = store.getComponent(ref, Player.getComponentType());
            if (player == null || player.getPageManager().getCustomPage() != this) return;
            for (var action : Action.values()) {
                if (action.id.equals(click.action)) {
                    close();
                    if (action == Action.CLOSE) return;
                    if (action.available(selection.actor()) && current(selection)) {
                        activate(selection, action, feedback);
                    } else {
                        denied(feedback);
                    }
                    return;
                }
            }
        }
    }
}
