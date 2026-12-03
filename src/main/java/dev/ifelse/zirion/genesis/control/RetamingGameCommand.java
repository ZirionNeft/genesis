package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.arguments.system.OptionalArg;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;

import java.util.Locale;
import java.util.concurrent.CompletionException;

final class RetamingGameCommand extends AbstractPlayerCommand {
    private final RetamingGameplay game;
    private final boolean wild;
    private final RequiredArg<String> action = withRequiredArg("action", "server.genesis.retaming.action", ArgTypes.STRING);
    private final OptionalArg<Integer> turn = withOptionalArg("turn", "server.genesis.retaming.turn", ArgTypes.INTEGER);

    RetamingGameCommand(RetamingGameplay game) {
        this(game, false);
    }

    RetamingGameCommand(RetamingGameplay game, boolean wild) {
        super(wild ? "genesistame" : "genesisretame",
                wild ? "server.genesis.taming.description" : "server.genesis.retaming.description");
        this.game = game;
        this.wild = wild;
        requirePermission(HytaleContactAuthorization.PERMISSION);
    }

    @Override protected void execute(CommandContext context, Store<EntityStore> store, Ref<EntityStore> player,
                                     PlayerRef actor, World world) {
        String command = action.get(context).toLowerCase(Locale.ROOT);
        if (command.equals("status")) { report(context, game.inspect(actor, world)); return; }
        if (command.equals("cancel")) { report(context, game.cancel(actor, world)); return; }
        if (command.equals("auto")) {
            game.auto(actor, world).whenComplete((result, failure) -> report(context, result, failure));
            return;
        }
        if (command.equals("start")) {
            game.start(actor, world, store, wild).whenComplete((result, failure) -> report(context, result, failure));
            return;
        }
        final ActionId move;
        try { move = ActionId.valueOf(command.toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { report(context, "UNKNOWN_ACTION"); return; }
        Integer expected = turn.provided(context) ? turn.get(context) : null;
        if (expected == null || expected < 0) { report(context, "TURN_REQUIRED"); return; }
        game.action(actor, world, move, expected).whenComplete((result, failure) -> report(context, result, failure));
    }

    private static void report(CommandContext context, String result, Throwable failure) {
        report(context, describe(result, failure));
    }

    static String describe(String result, Throwable failure) {
        if (failure instanceof CompletionException wrapped) failure = wrapped.getCause();
        if (failure instanceof IllegalStateException && failure.getMessage() != null
                && (failure.getMessage().startsWith("ADMISSION_DENIED") || failure.getMessage().equals("FOOD_PENDING_REVIEW")
                || failure.getMessage().equals("OBSERVE_FIRST"))) {
            result = failure.getMessage();
        } else if (failure != null) {
            result = "CONTACT_OR_STORAGE_UNAVAILABLE";
        }
        return result;
    }

    private static void report(CommandContext context, String result) {
        context.sendMessage(Message.translation("server.genesis.retaming.result").param("result", result));
    }
}
