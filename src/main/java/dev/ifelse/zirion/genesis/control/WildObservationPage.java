package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.ui.Anchor;
import com.hypixel.hytale.server.core.ui.Value;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;
import dev.ifelse.zirion.genesis.persistence.taming.TamingSessionSnapshot;

import javax.annotation.Nonnull;

/** A snapshot of outward observations for a supported native role. */
final class WildObservationPage extends AnimalCardPage {
    private static final String KEY = "server.genesis.observe.card.";
    private static final int METER_WIDTH = 252;

    enum Cue {
        CALM("calm", "•"),
        RESTING("resting", "–"),
        ALERT("alert", "!"),
        SEARCHING("searching", "…"),
        FLEEING("fleeing", "!"),
        COMBAT("combat", "!!"),
        RETURNING("returning", "↶"),
        UNKNOWN("unknown", "?");

        final String key;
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

    private final ObservableCanid canid;
    private final boolean recognizable;
    private final Ref<EntityStore> target;
    private Cue cue;
    private TamingSessionSnapshot taming;

    WildObservationPage(PlayerRef player, Ref<EntityStore> target, ObservableCanid canid, ContentId family, boolean recognizable, Cue cue,
                        TamingSessionSnapshot taming) {
        super(player, family);
        this.target = target;
        this.canid = canid;
        this.recognizable = recognizable;
        this.cue = cue;
        this.taming = taming;
    }

    @Override
    public void build(@Nonnull UICommandBuilder builder) {
        builder.append("Genesis/WildObservation.ui");
        builder.append("#Food", "Genesis/AnimalFood.ui");
        builder.append("Genesis/DismissHint.ui");
        builder.set("#Title.Text", Message.translation(KEY + "title"));
        builder.set("#SpeciesLabel.Text", Message.translation(KEY + "species"));
        builder.set("#Species.Text", Message.translation(KEY + canid.cardKey()));
        builder.set("#FamilyLabel.Text", Message.translation(KEY + "family"));
        builder.set("#Family.Text", Message.translation(KEY + "canids"));
        builder.set("#TraitsLabel.Text", Message.translation(KEY + "traits"));
        builder.set("#Traits.Text", Message.translation(KEY + (recognizable ? canid.traitsKey() : "unknownTraits")));
        renderState(builder);
    }

    private void renderState(UICommandBuilder ui) {
        boolean active = taming != null;
        ui.set("#Behaviour.Visible", !active);
        ui.set("#Taming.Visible", active);
        if (active) {
            setMeter(ui, "#Trust", taming.state().trust());
            setMeter(ui, "#Fear", taming.state().fear());
        } else {
            ui.set("#CueLabel.Text", Message.translation(KEY + "cue"));
            ui.set("#CueIcon.Text", cue.symbol);
            ui.set("#Cue.Text", Message.translation(KEY + "cue." + cue.key));
        }
    }

    private static void setMeter(UICommandBuilder ui, String selector, int value) {
        ui.set(selector + "Value.Text", value + " / 100");
        ui.set(selector + "Fill.Visible", value > 0);
        var anchor = new Anchor();
        anchor.setLeft(Value.of(0));
        anchor.setTop(Value.of(0));
        anchor.setHeight(Value.of(8));
        anchor.setWidth(Value.of(Math.max(1, Math.round(METER_WIDTH * value / 100f))));
        ui.setObject(selector + "Fill.Anchor", anchor);
    }

    /** Updates the open card for this animal, including a card opened before the contact. */
    static void updateContact(PlayerRef actor, Store<EntityStore> store, Ref<EntityStore> target, TamingSessionSnapshot snapshot) {
        var ref = actor.getReference();
        if (ref == null || !ref.isValid() || ref.getStore() != store) return;
        var player = store.getComponent(ref, Player.getComponentType());
        if (player == null || !(player.getPageManager().getCustomPage() instanceof WildObservationPage page)
                || page.target != target || page.taming == snapshot) return;
        page.taming = snapshot;
        if (snapshot == null) {
            page.cue = target.isValid() ? PredatorFoodCue.nativeCue(target, store) : Cue.UNKNOWN;
        }
        var ui = new UICommandBuilder();
        page.renderState(ui);
        page.sendUpdate(ui);
    }
}
