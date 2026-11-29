package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.player.pages.BasicCustomUIPage;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;

import javax.annotation.Nonnull;

/** A snapshot of outward observations for the qualified Wolf_Black role. */
final class WildObservationPage extends BasicCustomUIPage {
    private static final String KEY = "server.genesis.observe.card.";

    enum Cue {
        CALM("calm", "•"),
        RESTING("resting", "–"),
        ALERT("alert", "!"),
        SEARCHING("searching", "…"),
        FLEEING("fleeing", "!"),
        COMBAT("combat", "!!"),
        RETURNING("returning", "↶"),
        UNKNOWN("unknown", "?");

        private final String key;
        private final String symbol;

        Cue(String key, String symbol) {
            this.key = key;
            this.symbol = symbol;
        }

        static Cue fromNativeState(String state) {
            if (state == null) return UNKNOWN;
            int split = state.indexOf('.');
            String main = split < 0 ? state : state.substring(0, split);
            return switch (main) {
                case "Idle" -> CALM;
                case "Sleep" -> RESTING;
                case "Alerted" -> ALERT;
                case "Search" -> SEARCHING;
                case "Combat" -> COMBAT;
                case "Flee", "Panic" -> FLEEING;
                case "ReturnHome" -> RETURNING;
                default -> UNKNOWN;
            };
        }
    }

    private final boolean recognizableCoat;
    private final Cue cue;

    WildObservationPage(PlayerRef player, boolean recognizableCoat, Cue cue) {
        super(player, CustomPageLifetime.CanDismiss);
        this.recognizableCoat = recognizableCoat;
        this.cue = cue;
    }

    @Override
    public void build(@Nonnull UICommandBuilder builder) {
        builder.append("Genesis/WildObservation.ui");
        builder.set("#Title.Text", Message.translation(KEY + "title"));
        builder.set("#SpeciesLabel.Text", Message.translation(KEY + "species"));
        builder.set("#Species.Text", Message.translation(KEY + "wolf"));
        builder.set("#FamilyLabel.Text", Message.translation(KEY + "family"));
        builder.set("#Family.Text", Message.translation(KEY + "canids"));
        builder.set("#TraitsLabel.Text", Message.translation(KEY + "traits"));
        builder.set("#Traits.Text", Message.translation(KEY + (recognizableCoat ? "wolfTraits" : "unknownTraits")));
        builder.set("#CueLabel.Text", Message.translation(KEY + "cue"));
        builder.set("#CueIcon.Text", cue.symbol);
        builder.set("#Cue.Text", Message.translation(KEY + "cue." + cue.key));
    }
}
