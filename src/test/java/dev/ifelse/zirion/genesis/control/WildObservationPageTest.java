package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.control.WildObservationPage.Cue;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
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
        var command = new WildObservationCommand(null, null, () -> null, () -> null);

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
    void distanceBasedObservationHasClampedBoundsAndRetainsProgress() {
        assertEquals(2.0, WildObservationCommand.observationSeconds(0, 25));
        assertEquals(2.0, WildObservationCommand.observationSeconds(5, 25));
        assertEquals(7.0, WildObservationCommand.observationSeconds(15, 25));
        assertEquals(12.0, WildObservationCommand.observationSeconds(25, 25));
        assertEquals(12.0, WildObservationCommand.observationSeconds(100, 25));
        var progress = new WildObservationCommand.Progress(0);
        progress.resume(.5, List.of("species", "traits", "behaviour"));
        assertEquals(75, progress.update(500_000_000L, 5, 25, Cue.CALM));
        assertEquals(100, progress.update(1_000_000_000L, 5, 25, Cue.CALM));
        assertEquals(.75, WildObservationCommand.observationFactor(Cue.RESTING));
        assertEquals(1.25, WildObservationCommand.observationFactor(Cue.ALERT));
        assertEquals(1.25, WildObservationCommand.observationFactor(Cue.COMBAT));
        assertEquals(1.0, WildObservationCommand.observationFactor(Cue.CALM));
        assertTrue(WildObservationCommand.observationTargetAllowed(Cue.COMBAT, true, false));
        assertFalse(WildObservationCommand.observationTargetAllowed(Cue.COMBAT, true, true));
        assertFalse(WildObservationCommand.observationTargetAllowed(Cue.COMBAT, false, false));
        assertFalse(WildObservationCommand.observationTargetAllowed(Cue.UNKNOWN, true, false));
    }

    @Test
    void onlySendsThePublicCardFieldsToTheClient() {
        for (var binding : NpcTamingCatalog.bundled().bindings()) {
            var builder = new UICommandBuilder();
            new WildObservationPage(null, null, binding.observation(), ContentId.parse("genesis:canids"), true, Cue.ALERT, null).build(builder);

            var fields = Arrays.stream(builder.getCommands()).skip(3).map(command -> command.selector).toList();
            assertEquals(List.of("#Title.Text", "#SpeciesLabel.Text", "#Species.Text", "#FamilyLabel.Text", "#Family.Text",
                    "#TraitsLabel.Text", "#Traits.Text", "#Behaviour.Visible", "#Taming.Visible", "#CueLabel.Text",
                    "#CueIcon.Text", "#Cue.Text"), fields);
        }
    }

    @Test
    void showsTheFamilyClueWithoutRevealingUndiscoveredItemIds() {
        var binding = NpcTamingCatalog.bundled().bindings().iterator().next();
        var builder = new UICommandBuilder();
        var page = new WildObservationPage(null, null, binding.observation(), ContentId.parse("genesis:canids"), true, Cue.CALM, null);
        page.build(null, builder, null, null);

        assertTrue(Arrays.stream(builder.getCommands())
                .anyMatch(command -> "#FoodHint.Text".equals(command.selector) && command.data.contains("server.genesis.food.card.canids")));
        assertFalse(Arrays.stream(builder.getCommands())
                .anyMatch(command -> command.selector != null && command.selector.endsWith(".ItemId")));
    }
}
