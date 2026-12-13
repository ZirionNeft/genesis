package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.control.ContactReactions.PetHeight;
import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.AllelePair;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.Band;
import dev.ifelse.zirion.genesis.persistence.taming.TamingSessionSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Committed turns select an animal reaction and a registered player emote. */
class ContactReactionsTest {
    private static final CatalogBundle BUNDLE = new CatalogLoader().loadBundled(ContactReactionsTest.class.getClassLoader());

    /** A frightened animal (fear 85) shows every band without depending on the contact seed. */
    private static TamingResolver.Context frightened() {
        var schema = BUNDLE.families().get(ContentId.parse("genesis:canids"));
        var pairs = new TreeMap<ContentId, AllelePair>();
        schema.genes().forEach((key, gene) -> { var allele = gene.variants().iterator().next(); pairs.put(key, new AllelePair(allele, allele)); });
        var resolver = new ConfigurationRuntime(BUNDLE, BUNDLE.defaults()).snapshot().tamingResolver(schema.createGenome(pairs), "reactions");
        var context = resolver.context();
        assertEquals(dev.ifelse.zirion.genesis.core.taming.TamingRules.Cue.FRIGHTENED, new TamingResolver(context).cue(
                new TamingResolver.State(context, 20, 85, 0, Map.of(), TamingResolver.Outcome.ACTIVE)));
        return context;
    }

    private static TamingResolver.Turn turn(TamingResolver.Context context, ActionId action, Band band) {
        var resolver = new TamingResolver(context);
        var state = new TamingResolver.State(context, 20, 85, 0, Map.of(), TamingResolver.Outcome.ACTIVE);
        var facts = new TamingResolver.Facts(true, true, true, true, true, new BigDecimal("2.5"), 10, false);
        var turn = org.junit.jupiter.api.Assertions.assertInstanceOf(TamingResolver.Turn.class,
                resolver.turn(state, new TamingResolver.Request(0, resolver.cue(state), action), facts));
        assertEquals(band, turn.band());
        return turn;
    }

    @Test
    void eachBandHasItsOwnEmotionAndOnlyVanillaAssets() {
        var context = frightened();
        // Giving space is what a frightened animal wants, a soft voice only soothes it, and an early touch startles it.
        assertEquals("Hearts", ContactReactions.particle(turn(context, ActionId.GIVE_SPACE, Band.SUCCESS)));
        assertEquals(null, ContactReactions.particle(turn(context, ActionId.SOFT_VOICE, Band.SAFE)));
        assertEquals("Alerted", ContactReactions.particle(turn(context, ActionId.GENTLE_TOUCH, Band.MISMATCH)));
    }

    @Test
    void playerAndAnimalAnimationsFollowTheCommittedAction() {
        assertEquals("Genesis_Tame_Play_Invite", ContactReactions.playerEmote(ActionId.PLAY_INVITE));
        assertEquals("Genesis_Tame_Soft_Voice", ContactReactions.playerEmote(ActionId.SOFT_VOICE));
        assertEquals("Genesis_Tame_Soft_Voice", ContactReactions.playerEmote(ActionId.GENTLE_APPROACH));
        assertEquals("Genesis_Tame_Give_Space", ContactReactions.playerEmote(ActionId.GIVE_SPACE));
        var context = frightened();
        assertEquals("Track", ContactReactions.animalAnimation(turn(context, ActionId.SOFT_VOICE, Band.SAFE), "Wolf_Black"));
        assertEquals("TiltHead", ContactReactions.animalAnimation(turn(context, ActionId.GIVE_SPACE, Band.SUCCESS), "Fox"));
        assertEquals("Track", ContactReactions.animalAnimation(turn(context, ActionId.GIVE_SPACE, Band.SUCCESS), "Wolf_Black"));
        assertEquals("Alerted", ContactReactions.animalAnimation(turn(context, ActionId.GENTLE_TOUCH, Band.MISMATCH), "Fox"));
    }

    @Test
    void petHeightUsesEyeHeightAndDefaultsToMid() {
        assertEquals(PetHeight.LOW, ContactReactions.petHeight(Math.nextDown(0.70f)));
        assertEquals(PetHeight.MID, ContactReactions.petHeight(0.70f));
        assertEquals(PetHeight.MID, ContactReactions.petHeight(Math.nextDown(1.05f)));
        assertEquals(PetHeight.HIGH, ContactReactions.petHeight(1.05f));
        assertEquals(PetHeight.MID, ContactReactions.petHeight(Float.NaN));
        assertEquals(PetHeight.MID, ContactReactions.petHeight(Float.POSITIVE_INFINITY));
        assertEquals(PetHeight.MID, ContactReactions.petHeight(0));
    }

    @Test
    void gentleTouchFallbackAndOfferFoodUseTheRegisteredMid() {
        assertEquals("Genesis_Tame_Gentle_Touch", ContactReactions.playerEmote(ActionId.GENTLE_TOUCH));
        assertEquals("Genesis_Tame_Gentle_Touch", ContactReactions.playerEmote(ActionId.OFFER_FOOD));
    }

    @Test
    void continuingTouchUsesTheSameCueTrustFearAndRangeAsOneTouch() {
        var context = frightened();
        int readyTrust = Math.max(context.rules().calmTrust(), context.rules().touchTrust());
        var calm = new TamingResolver.State(context, readyTrust, 0, 0, Map.of(), TamingResolver.Outcome.ACTIVE);
        var afraid = new TamingResolver.State(context, readyTrust, 85, 0, Map.of(), TamingResolver.Outcome.ACTIVE);
        var ended = new TamingResolver.State(context, readyTrust, 0, 0, Map.of(), TamingResolver.Outcome.INTERRUPTED);
        double range = context.rules().touchRange().doubleValue();
        assertTrue(RetamingGameplay.wantsTouch(calm, range));
        assertFalse(RetamingGameplay.wantsTouch(calm, range + 0.1));
        assertFalse(RetamingGameplay.wantsTouch(afraid, range));
        assertFalse(RetamingGameplay.wantsTouch(ended, range));
    }

    @Test
    void contactCardShowsTheSavedMetersInsteadOfReturnHome() {
        var context = frightened();
        var session = TamingSessionSnapshot.start(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new TamingResolver(context), Instant.EPOCH);
        var binding = NpcTamingCatalog.bundled().forSource("Wolf_Black");
        var builder = new UICommandBuilder();
        new WildObservationPage(null, null, binding.observation(), context.family(), true, WildObservationPage.Cue.RETURNING, session)
                .build(builder);
        var commands = Arrays.asList(builder.getCommands());
        assertTrue(commands.stream().anyMatch(command -> "#TrustValue.Text".equals(command.selector)
                && command.data.contains(session.state().trust() + " / 100")));
        assertTrue(commands.stream().anyMatch(command -> "#FearValue.Text".equals(command.selector)
                && command.data.contains(session.state().fear() + " / 100")));
        assertFalse(commands.stream().anyMatch(command -> "#Cue.Text".equals(command.selector)));
    }
}
