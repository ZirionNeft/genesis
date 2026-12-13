package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.protocol.Packet;
import com.hypixel.hytale.protocol.packets.entities.PlayEmote;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.io.adapter.PacketAdapters;
import com.hypixel.hytale.server.core.io.adapter.PacketFilter;
import com.hypixel.hytale.server.core.io.adapter.PlayerPacketFilter;
import com.hypixel.hytale.server.core.modules.entity.component.PreventEmotes;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.NotificationUtil;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

/** Routes Genesis wheel entries to taming actions or cosmetic playback. */
final class TamingEmotes implements AutoCloseable {
    private static final String KEY = "server.genesis.emote.";
    private final WildObservationCommand observation;
    private final RetamingGameplay game;
    private final PetAnimations petAnimations;
    private final OwnedScanCommand ownedScan;
    private final Set<PlayerRef> queued = ConcurrentHashMap.newKeySet();
    private final PacketFilter filter;
    private volatile boolean closed;

    TamingEmotes(WildObservationCommand observation, RetamingGameplay game, PetAnimations petAnimations, OwnedScanCommand ownedScan) {
        this.observation = observation;
        this.game = game;
        this.petAnimations = petAnimations;
        this.ownedScan = ownedScan;
        filter = PacketAdapters.registerInbound((PlayerPacketFilter) this::receive);
    }

    enum Input {
        OBSERVE, STATUS, PLAY_INVITE, SOFT_VOICE, GIVE_SPACE, GENTLE_TOUCH, PET_LOOP;

        static Input forEmote(String id) {
            if (id == null) return null;
            return switch (id) {
                case "Genesis_Observe" -> OBSERVE;
                case "Genesis_Tame_Status" -> STATUS;
                case "Genesis_Tame_Play_Invite" -> PLAY_INVITE;
                case "Genesis_Tame_Soft_Voice" -> SOFT_VOICE;
                case "Genesis_Tame_Give_Space" -> GIVE_SPACE;
                case "Genesis_Tame_Gentle_Touch" -> GENTLE_TOUCH;
                case PetAnimations.LOOP_EMOTE -> PET_LOOP;
                default -> null;
            };
        }
    }

    private boolean receive(PlayerRef actor, Packet packet) {
        if (closed || !(packet instanceof PlayEmote emote)) return false;
        var input = Input.forEmote(emote.emoteId);
        var ref = actor.getReference();
        if (ref == null || !ref.isValid()) return input != null;
        var store = ref.getStore();
        var world = store.getExternalData().getWorld();
        if (input == null) {
            if (petAnimations.active(ref) || queued.contains(actor)) {
                try {
                    world.execute(() -> petAnimations.stop(ref, store));
                } catch (SkipSentryException | RejectedExecutionException stopping) {
                    // The player's world is already stopping.
                }
            }
            return false; // Native cancel and other emotes must still reach Hytale.
        }
        if (!queued.add(actor)) return true;
        try {
            world.execute(() -> {
                try {
                    play(input, actor, ref, world, null);
                } finally {
                    queued.remove(actor);
                }
            });
        } catch (SkipSentryException | RejectedExecutionException stopping) {
            queued.remove(actor);
        }
        return true;
    }

    void play(Input input, PlayerRef actor, Ref<EntityStore> ref, World world, Ref<EntityStore> target) {
        if (closed || !ref.isValid() || ref != actor.getReference()) return;
        var store = ref.getStore();
        if (store.getComponent(ref, PlayerRef.getComponentType()) != actor
                || store.getComponent(ref, DeathComponent.getComponentType()) != null
                || store.getComponent(ref, PreventEmotes.getComponentType()) != null) return;

        if (input == Input.PET_LOOP) {
            petAnimations.playLoop(actor, ref, store, game, target);
            return;
        }
        if (input == Input.GENTLE_TOUCH && petAnimations.tryOwnedTouch(actor, ref, store, target,
                () -> notify(actor, Message.translation(KEY + "unavailable")))) return;

        petAnimations.stop(ref, store);
        if (input == Input.STATUS && ownedScan.tryReadPet(message -> notify(actor, message), actor, world, store, target)) return;
        playWild(input, actor, ref, world, store, target);
    }

    private void playWild(Input input, PlayerRef actor, Ref<EntityStore> ref, World world, Store<EntityStore> store,
                          Ref<EntityStore> target) {
        String permission = input == Input.OBSERVE ? WildObservationCommand.PERMISSION : HytaleContactAuthorization.PERMISSION;
        if (!actor.hasPermission(permission, false)) {
            notify(actor, Message.translation(KEY + "unavailable"));
            return;
        }
        var contact = target == null ? null : game.activeContact(actor, world);
        if (contact != null && contact.target() != target) {
            notify(actor, Message.translation(KEY + "noTarget"));
            return;
        }
        switch (input) {
            case OBSERVE -> observation.observe(message -> notify(actor, message), store, ref, actor, world);
            case STATUS -> feedback(actor, world, game.inspect(actor, world));
            default -> game.actionFromInput(actor, world, store, ActionId.valueOf(input.name()), target).whenCompleteAsync((result, failure) ->
                    feedback(actor, world, RetamingGameCommand.describe(result, failure)), world);
        }
    }

    /** Also used for the native use key with food in hand. */
    void feedback(PlayerRef actor, World world, String result) {
        int separator = result.indexOf(' ');
        String code = separator < 0 ? result : result.substring(0, separator);
        var state = game.activeState(actor, world);
        if (state != null && (code.equals("TURN") || code.equals("CONTACT_ALREADY_OPEN"))) {
            var cue = new TamingResolver(state.context()).cue(state);
            notify(actor, Message.translation(KEY + "turn")
                    .param("cue", Message.translation(KEY + "cue." + cue.name().toLowerCase(java.util.Locale.ROOT)))
                    .param("trust", state.trust()).param("fear", state.fear()));
            return;
        }
        notify(actor, Message.translation(KEY + messageKey(result)));
    }

    /** The one player-facing message for a refused or finished input. An active cooldown means fatigue. */
    static String messageKey(String result) {
        int separator = result.indexOf(' ');
        String code = separator < 0 ? result : result.substring(0, separator);
        return switch (code) {
            case "ADOPTED" -> "adopted";
            case "ADOPTION_PENDING" -> "adoptionPending";
            case "WILD_ROLE_STORAGE_UNAVAILABLE" -> "wildRoleStorageUnavailable";
            case "OBSERVE_FIRST" -> "observeFirst";
            case "NO_TARGET" -> "noTarget";
            case "NO_CONTACT", "CONTACT_ENDED", "FINISH_REQUIRES_CONTACT", "TURN" -> "noContact";
            case "NO_FOOD" -> "noFood";
            case "OUT_OF_RANGE" -> "outOfRange";
            case "ALREADY_TOUCHING", "PANICKING" -> "giveSpace";
            case "ATTEMPT_RESERVED" -> "reserved";
            case "ACTION_PENDING" -> "pending";
            case "FEAR_FAILURE", "INTERRUPTED" -> "interrupted";
            case "TURN_LIMIT_FAILURE" -> "turnLimit";
            case "TIRED" -> "tired";
            case "ADMISSION_DENIED", "STATE_CHANGED", "TARGET_OR_STORAGE_UNAVAILABLE" -> "unverified";
            default -> "unavailable";
        };
    }

    void notify(PlayerRef actor, Message message) {
        if (!closed && actor.isValid()) NotificationUtil.sendNotification(actor.getPacketHandler(), message);
    }

    @Override public void close() {
        closed = true;
        PacketAdapters.deregisterInbound(filter);
        queued.clear();
    }
}
