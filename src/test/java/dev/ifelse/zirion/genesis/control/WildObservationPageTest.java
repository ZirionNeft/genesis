package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.control.WildObservationPage.Cue;
import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WildObservationPageTest {
    @Test
    void registersPositionalResearchSubcommandsAlongsideBareObservation() {
        var command = new WildObservationCommand(null, () -> null, () -> null);

        assertEquals("genesis.research.observe", command.getPermission());
        assertTrue(command.getRequiredArguments().isEmpty());
        assertEquals("genesis.research.scan", command.getSubCommand("scan").getPermission());
        assertEquals("genesis.research.scan", command.getSubCommand("card").getPermission());
        assertEquals("genesis.research.scan", command.getSubCommand("filter").getPermission());
        assertEquals(1, command.getSubCommand("filter").getRequiredArguments().size());
        assertEquals("genesis.research.scan", command.getSubCommand("code").getPermission());
        assertEquals("genesis.research.scan", command.getSubCommand("family").getPermission());
    }

    @Test
    void translatesSupportedNativeStatesAndKeepsUnknownStatesNeutral() {
        assertEquals(Cue.CALM, Cue.fromNativeState("Idle.Default"));
        assertEquals(Cue.RESTING, Cue.fromNativeState("Sleep.Nap"));
        assertEquals(Cue.SEARCHING, Cue.fromNativeState("Search.Investigate"));
        assertEquals(Cue.ALERT, Cue.fromNativeState("Alerted.Default"));
        assertFalse(WildObservationCommand.eligible(Cue.fromNativeState("Combat.Maybe")));
        assertTrue(WildObservationCommand.eligible(Cue.fromNativeState("Sleep.Nap")));
        assertEquals(Cue.COMBAT, Cue.fromNativeState("Combat.Chase"));
        assertEquals(Cue.FLEEING, Cue.fromNativeState("Panic"));
        assertEquals(Cue.RETURNING, Cue.fromNativeState("ReturnHome.Default"));
        assertEquals(Cue.UNKNOWN, Cue.fromNativeState("Foreign.CustomState"));
        assertEquals(Cue.UNKNOWN, Cue.fromNativeState(null));
    }

    @Test
    void startRequiresTheObserverToBeUnnoticed() {
        var observer = new Ref<EntityStore>(null, 1);
        var other = new Ref<EntityStore>(null, 2);
        assertTrue(WildObservationCommand.unnoticed(Cue.CALM, observer, nativeTarget(null)));
        assertTrue(WildObservationCommand.unnoticed(Cue.RESTING, observer, nativeTarget(null)));
        assertFalse(WildObservationCommand.unnoticed(Cue.CALM, observer, nativeTarget(observer)));
        assertFalse(WildObservationCommand.unnoticed(Cue.ALERT, observer, nativeTarget(observer)));
        assertFalse(WildObservationCommand.unnoticed(Cue.ALERT, observer, nativeTarget(null)));
        assertTrue(WildObservationCommand.unnoticed(Cue.ALERT, observer, nativeTarget(other)));
    }

    private static Function<String, Ref<EntityStore>> nativeTarget(Ref<EntityStore> target) {
        return slot -> {
            assertEquals("LockedTarget", slot);
            return target;
        };
    }

    @Test
    void wildlifeObservationExtendsPastTheNativeAlertRange() {
        var rules = new CatalogLoader().loadBundled(getClass().getClassLoader()).gameplayRules();
        assertEquals(24.0f, WildObservationCommand.wildRange(rules));
        assertEquals(6, rules.taming().contactRange().intValueExact());
    }

    @Test
    void sleepingObservationTakesHalfAgainAsLongAndEmitsMonotonicMilestones() {
        var awake = new WildObservationCommand.Progress(0, 8_000, false);
        assertEquals(25, awake.update(2_000, false));
        assertEquals(0, awake.update(3_000, false));
        assertEquals(50, awake.update(4_000, false));
        assertEquals(100, awake.update(8_000, false));

        var asleep = new WildObservationCommand.Progress(0, 8_000, true);
        assertEquals(25, asleep.update(3_000, true));
        assertEquals(50, asleep.update(8_000, true));
        assertEquals(75, asleep.update(9_000, true));
        assertEquals(100, asleep.update(12_000, true));

        var mixed = new WildObservationCommand.Progress(0, 8_000, false);
        assertEquals(50, mixed.update(4_000, true));
        assertEquals(75, mixed.update(7_000, true));
        assertEquals(100, mixed.update(10_000, false));
    }

    @Test
    void onlySendsThePublicCardFieldsToTheClient() {
        for (var canid : ObservableCanid.values()) {
            var builder = new UICommandBuilder();
            new WildObservationPage(null, canid, true, Cue.ALERT).build(builder);

            var fields = Arrays.stream(builder.getCommands()).skip(1).map(command -> command.selector).toList();
            assertEquals(List.of("#Title.Text", "#SpeciesLabel.Text", "#Species.Text", "#FamilyLabel.Text", "#Family.Text",
                    "#TraitsLabel.Text", "#Traits.Text", "#CueLabel.Text", "#CueIcon.Text", "#Cue.Text"), fields);
        }
    }
}
