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
import com.hypixel.hytale.server.core.event.events.player.PlayerInputActionEvent;
import com.hypixel.hytale.server.core.modules.entity.component.PreventEmotes;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.ui.builder.EventData;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.control.TamingEmotes.Input;

import java.util.Objects;
import java.util.UUID;

/** Opens taming actions for the animal under the reticle, or commands for a nearby pet. */
final class AnimalActions {
    private static final String HOTKEY = "Genesis_Animal_Actions";
    private static final String TAMING = HytaleContactAuthorization.PERMISSION;

    private enum Action {
        OBSERVE("#Observe", Input.OBSERVE, WildObservationCommand.PERMISSION),
        STATUS("#Status", Input.STATUS, TAMING),
        PLAY("#Play", Input.PLAY_INVITE, TAMING),
        VOICE("#Voice", Input.SOFT_VOICE, TAMING),
        SPACE("#Space", Input.GIVE_SPACE, TAMING),
        TOUCH("#Touch", Input.GENTLE_TOUCH, TAMING),
        LOOP("#Loop", Input.PET_LOOP, TAMING);

        final String selector;
        final Input input;
        final String permission;

        Action(String selector, Input input, String permission) {
            this.selector = selector;
            this.input = input;
            this.permission = permission;
        }

        boolean available(PlayerRef actor, Selection selection) {
            return (this == OBSERVE || selection.inContact()) && actor.hasPermission(permission, false);
        }
    }

    private record Selection(Ref<EntityStore> target, String role, boolean inContact) {}

    static final class Activation {
        private String token;
        private String action;
        private static final BuilderCodec<Activation> CODEC = BuilderCodec.builder(Activation.class, Activation::new)
                .append(new KeyedCodec<>("Token", Codec.STRING), (click, value) -> click.token = value, click -> click.token).add()
                .append(new KeyedCodec<>("Action", Codec.STRING), (click, value) -> click.action = value, click -> click.action).add()
                .build();
    }

    private final NpcControlRuntime control;
    private final WildObservationCommand observation;
    private final TamingEmotes emotes;
    private final PetActions petActions;

    private AnimalActions(NpcControlRuntime control, WildObservationCommand observation, TamingEmotes emotes, PetActions petActions) {
        this.control = control;
        this.observation = observation;
        this.emotes = emotes;
        this.petActions = petActions;
    }

    static void install(JavaPlugin plugin, NpcControlRuntime control, WildObservationCommand observation, TamingEmotes emotes,
                        PetActions petActions) {
        var wheel = new AnimalActions(control, observation, emotes, petActions);
        plugin.registerInputAction(PlayerInputActionEvent.Started.class, HOTKEY, wheel::open);
        petActions.registerRelease(plugin, HOTKEY);
    }

    private void open(PlayerInputActionEvent.Started event) {
        var ref = event.getPlayerRef();
        var store = ref.getStore();
        var actor = event.getPlayerRefComponent();
        var pages = event.getPlayer().getPageManager();
        if (pages.getCustomPage() != null || pages.getActiveServersidePage() != null) return;
        var selection = select(actor, ref, store);
        if (selection != null) {
            for (var action : Action.values()) {
                if (action.available(actor, selection)) {
                    petActions.cancel(ref);
                    pages.openCustomPage(ref, store, new Wheel(actor, ref, selection));
                    return;
                }
            }
        }
        if (!petActions.tryOpen(event)) {
            emotes.notify(actor, Message.translation("server.genesis.animalActions.noActions"));
        }
    }

    private Selection select(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store) {
        if (!player.isValid() || actor.getReference() != player
                || store.getComponent(player, DeathComponent.getComponentType()) != null
                || store.getComponent(player, PreventEmotes.getComponentType()) != null) return null;
        double contactRange = control.contactRange();
        float range = (float) Math.max(contactRange, observation.observationRange());
        var target = range > 0 ? TargetUtil.getTargetEntity(player, range, store) : null;
        if (target == null || !target.isValid() || !ReleasedWolfContact.canReach(store, target, player, range)) return null;
        var npc = store.getComponent(target, NPCComponent.getComponentType());
        if (npc == null || store.getComponent(target, DeathComponent.getComponentType()) != null
                || control.projectedPet(target, store) != null) return null;
        var role = npc.getRoleName();
        boolean inContact = contactRange > 0 && ReleasedWolfContact.distanceSquared(store, target, player) <= contactRange * contactRange;
        var catalog = NpcTamingCatalog.bundled();
        return catalog.forSource(role) != null || catalog.forControlled(role) != null
                ? new Selection(target, role, inContact) : null;
    }

    private final class Wheel extends InteractiveCustomUIPage<Activation> {
        private final PlayerRef actor;
        private final Ref<EntityStore> player;
        private final Selection selection;
        private final String token = UUID.randomUUID().toString();

        Wheel(PlayerRef actor, Ref<EntityStore> player, Selection selection) {
            super(actor, CustomPageLifetime.CanDismiss, Activation.CODEC);
            this.actor = actor;
            this.player = player;
            this.selection = selection;
        }

        @Override public void build(Ref<EntityStore> ref, UICommandBuilder ui, UIEventBuilder events, Store<EntityStore> store) {
            ui.append("Genesis/AnimalActions.ui");
            for (var action : Action.values()) {
                if (action.available(actor, selection)) {
                    events.addEventBinding(CustomUIEventBindingType.Activating, action.selector,
                            EventData.of("Token", token).append("Action", action.name()), false);
                } else {
                    ui.set(action.selector + ".Disabled", true);
                }
            }
            events.addEventBinding(CustomUIEventBindingType.Activating, "#Close",
                    EventData.of("Token", token).append("Action", "close"), false);
        }

        @Override public void handleDataEvent(Ref<EntityStore> ref, Store<EntityStore> store, Activation click) {
            if (!token.equals(click.token) || ref != player || !ref.isValid()) return;
            var entity = store.getComponent(ref, Player.getComponentType());
            if (entity == null || entity.getPageManager().getCustomPage() != this) return;
            if ("close".equals(click.action)) {
                close();
                return;
            }
            for (var action : Action.values()) {
                if (!action.name().equals(click.action) || !action.available(actor, selection)) continue;
                close();
                var current = select(actor, ref, store);
                if (current != null && current.target() == selection.target() && Objects.equals(current.role(), selection.role())
                        && action.available(actor, current)) {
                    emotes.play(action.input, actor, ref, store.getExternalData().getWorld(), current.target());
                } else {
                    emotes.notify(actor, Message.translation("server.genesis.animalActions.noTarget"));
                }
                return;
            }
        }
    }
}
