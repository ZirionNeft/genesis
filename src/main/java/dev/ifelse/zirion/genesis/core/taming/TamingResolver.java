package dev.ifelse.zirion.genesis.core.taming;

import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static dev.ifelse.zirion.genesis.core.taming.TamingRules.*;

/** Pure proposals only. Caller owns trusted facts, resource reservation, CAS/adopt, durable deduplication and NPC reset. */
public final class TamingResolver {
    public static final RulesetVersion ALGORITHM = new RulesetVersion(ContentId.parse("genesis:taming_resolver"), 1);
    /** Internal retained snapshot, not a public UI DTO: temperament is private genetic information. */
    public record Context(long configRevision, RulesetVersion algorithm, RulesetVersion rulesReference, String rulesSha256,
                          ServerConfig.Taming policy, TamingRules rules, ContentId family, String contactSeed,
                          BigDecimal fearGainScale) {
        public Context {
            Objects.requireNonNull(algorithm); Objects.requireNonNull(rulesReference); Objects.requireNonNull(rulesSha256);
            Objects.requireNonNull(policy); Objects.requireNonNull(rules); Objects.requireNonNull(family);
            Objects.requireNonNull(contactSeed); Objects.requireNonNull(fearGainScale);
            if (configRevision < 0 || !ALGORITHM.equals(algorithm) || contactSeed.isEmpty() || !rules.decks().containsKey(family)
                    || !rulesReference.id().equals(ContentId.parse("genesis:gameplay_rules")) || rulesReference.version() != 1
                    || !rulesSha256.matches("[0-9a-f]{64}") || fearGainScale.signum() <= 0) {
                throw new IllegalArgumentException("Unsupported taming context");
            }
        }
    }
    public enum Outcome { ACTIVE, SUCCEEDED, FEAR_FAILURE, TURN_LIMIT_FAILURE, INTERRUPTED }
    public record State(Context context, int trust, int fear, int turns, Map<ActionId, Integer> uses, Outcome outcome) {
        public State {
            Objects.requireNonNull(context); Objects.requireNonNull(outcome); uses = Map.copyOf(uses);
            long count = 0;
            for (int value : uses.values()) {
                if (value <= 0) throw new IllegalArgumentException("Nonpositive action count");
                count += value;
            }
            if (trust < 0 || trust > 100 || fear < 0 || fear > 100 || turns < 0
                    || turns > context.policy().maxContactRounds() || count != turns) {
                throw new IllegalArgumentException("Invalid taming state");
            }
            Outcome expected = TamingResolver.outcome(context, trust, fear, turns, uses.size());
            if (outcome != expected && !(outcome == Outcome.INTERRUPTED && expected == Outcome.ACTIVE)) {
                throw new IllegalArgumentException("Outcome differs from taming state");
            }
        }
    }
    /** Must be supplied by a trusted adapter after rights/Before* and world checks; absence of a component grants nothing. */
    public record Facts(boolean authorized, boolean observed, boolean contactConfirmed, boolean candidateAvailable, boolean accessible, BigDecimal distance,
                        int suitableFoodItems, boolean alreadyTouching) {
        public Facts {
            Objects.requireNonNull(distance);
            if (distance.signum() < 0 || suitableFoodItems < 0) throw new IllegalArgumentException("Invalid contact facts");
        }
    }
    public record Request(int expectedTurn, Cue displayedCue, ActionId action) {
        public Request { Objects.requireNonNull(displayedCue); Objects.requireNonNull(action); }
    }
    public enum Reason { DISABLED, TERMINAL, STALE_TURN, STALE_CUE, NOT_AUTHORIZED, NOT_OBSERVED, CONTACT_NOT_CONFIRMED, CANDIDATE_UNAVAILABLE,
                         INACCESSIBLE, OUT_OF_RANGE, NO_FOOD, PANICKING, ALREADY_TOUCHING, NO_VALID_ACTION, AUTO_NOT_AVAILABLE }
    public sealed interface Result permits Rejected, Turn, Interrupted, Attacked {}
    /** No turn/resource proposal exists for a rejected command. */
    public record Rejected(State state, Reason reason) implements Result {}
    /** Food is a proposed cost, never an actual debit; even a mismatch food choice costs one unit. */
    public record Turn(State before, State after, Cue cue, ActionId action, Band band, Delta actualDelta, int foodItems) implements Result {
        public int retryCooldownSeconds() {
            return after.outcome() == Outcome.FEAR_FAILURE || after.outcome() == Outcome.TURN_LIMIT_FAILURE
                    ? before.context().rules().retryCooldownSeconds() : 0;
        }
    }
    /** No fear cooling curve is invented; the adapter tracks cooling and a server-clock retry deadline separately. */
    public record Interrupted(State before, State after, int retainedTrust, int retryCooldownSeconds) implements Result {}
    public record Attacked(State before, State after, int retryCooldownSeconds) implements Result {}

    private final Context context;
    public TamingResolver(long revision, ServerConfig.Taming policy, GameplayRules definitions,
                          ContentId family, String contactSeed, BigDecimal fearGainScale) {
        Objects.requireNonNull(definitions);
        context = new Context(revision, ALGORITHM, definitions.reference(), definitions.sha256(), policy,
                definitions.taming(), family, contactSeed, fearGainScale);
    }
    /** Replays a retained, trusted internal context; this is not a decoder for client payloads. */
    public TamingResolver(Context context) { this.context = Objects.requireNonNull(context); }
    public Context context() { return context; }
    public State start() {
        return new State(context, context.policy().initialTrust(), context.policy().initialFear(), 0, Map.of(), Outcome.ACTIVE);
    }

    /** A new attempt after interruption. The adapter owns cooldown, fresh rights and authoritative current fear. */
    public State retry(State interrupted, int currentFear) {
        own(interrupted);
        if (!context.policy().enabled() || interrupted.outcome() != Outcome.INTERRUPTED)
            throw new IllegalArgumentException("Only an interrupted enabled contact can retry");
        if (currentFear < 0 || currentFear >= context.policy().failureFearThreshold())
            throw new IllegalArgumentException("Current fear does not permit a new attempt");
        var active = new State(context, interrupted.trust(), interrupted.fear(), interrupted.turns(), interrupted.uses(), Outcome.ACTIVE);
        int retained = ((Interrupted) interrupt(active)).retainedTrust();
        // Preserve the entire context, including contactSeed; interruption never grants another draw.
        return new State(context, retained, currentFear, 0, Map.of(), Outcome.ACTIVE);
    }

    /** Calculated from retained server state, never from an action's client-supplied cue. */
    public Cue cue(State state) {
        own(state);
        if (state.fear() >= context.policy().criticalFearThreshold()) return Cue.FRIGHTENED;
        if (state.fear() >= context.rules().waryFear()) return Cue.WARY;
        if (state.trust() >= context.rules().calmTrust()) return Cue.CALM;
        byte[] input = (context.contactSeed() + ":tameCue:" + state.turns()).getBytes(StandardCharsets.UTF_8);
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(input);
            long unsigned = Integer.toUnsignedLong(ByteBuffer.wrap(hash).getInt());
            List<Cue> deck = context.rules().decks().get(context.family());
            return deck.get((int) (unsigned % deck.size()));
        } catch (java.security.NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    public Result turn(State state, Request request, Facts facts) {
        own(state); Objects.requireNonNull(request); Objects.requireNonNull(facts);
        Reason common = common(state, facts);
        if (common != null) return new Rejected(state, common);
        if (request.expectedTurn() != state.turns()) return new Rejected(state, Reason.STALE_TURN);
        Cue cue = cue(state);
        if (request.displayedCue() != cue) return new Rejected(state, Reason.STALE_CUE);
        ActionId action = request.action(); TamingRules rules = context.rules();
        BigDecimal range = switch (action) {
            case GIVE_SPACE -> rules.observationRange(); case GENTLE_TOUCH -> rules.touchRange(); default -> rules.contactRange();
        };
        if (facts.distance().compareTo(range) > 0) return new Rejected(state, Reason.OUT_OF_RANGE);
        if (action == ActionId.OFFER_FOOD && facts.suitableFoodItems() == 0) return new Rejected(state, Reason.NO_FOOD);
        if (action == ActionId.PLAY_INVITE && state.fear() >= context.policy().criticalFearThreshold()) return new Rejected(state, Reason.PANICKING);
        if (action == ActionId.GENTLE_APPROACH && facts.alreadyTouching()) return new Rejected(state, Reason.ALREADY_TOUCHING);
        Action definition = rules.actions().get(action);
        boolean touchReady = action != ActionId.GENTLE_TOUCH || state.trust() >= rules.touchTrust() && state.fear() <= rules.touchFear();
        Band band = touchReady && definition.successCues().contains(cue) ? Band.SUCCESS
                : touchReady && definition.safeCues().contains(cue) ? Band.SAFE : Band.MISMATCH;
        Delta raw = definition.delta(band);
        int uses = state.uses().getOrDefault(action, 0);
        BigDecimal factor = rules.repetitionFactors().get(Math.min(uses, rules.repetitionFactors().size() - 1));
        int trustDelta = raw.trust() > 0 ? halfUp(BigDecimal.valueOf(raw.trust()).multiply(factor)) : raw.trust();
        BigDecimal fearDelta = raw.fear() > 0 ? BigDecimal.valueOf(raw.fear()).multiply(context.fearGainScale()).setScale(0, RoundingMode.HALF_UP)
                : BigDecimal.valueOf(raw.fear());
        int trust = clamp((long) state.trust() + trustDelta);
        int fear = BigDecimal.valueOf(state.fear()).add(fearDelta).max(BigDecimal.ZERO).min(BigDecimal.valueOf(100)).intValueExact();
        var nextUses = new EnumMap<ActionId, Integer>(ActionId.class); nextUses.putAll(state.uses()); nextUses.put(action, uses + 1);
        int turns = state.turns() + 1;
        var next = new State(context, trust, fear, turns, nextUses, outcome(context, trust, fear, turns, nextUses.size()));
        return new Turn(state, next, cue, action, band, new Delta(trust - state.trust(), fear - state.fear()), action == ActionId.OFFER_FOOD ? 1 : 0);
    }

    /** One automatic move. Revalidate facts/food and commit between moves; this is not an unattended world loop. */
    public Result automaticStep(State state, Facts facts) {
        own(state); Objects.requireNonNull(facts);
        Reason common = common(state, facts);
        if (common != null) return new Rejected(state, common);
        if (context.policy().minigameEnabled()) return new Rejected(state, Reason.AUTO_NOT_AVAILABLE);
        Turn best = null;
        for (ActionId action : ActionId.values()) {
            Result result = turn(state, new Request(state.turns(), cue(state), action), facts);
            if (result instanceof Turn candidate && (best == null || score(candidate) > score(best)
                    || score(candidate) == score(best) && action.id().compareTo(best.action().id()) < 0)) best = candidate;
        }
        return best == null ? new Rejected(state, Reason.NO_VALID_ACTION) : best;
    }
    // Twice the normative score avoids binary floating-point tie errors.
    private static long score(Turn turn) {
        return 2L * turn.actualDelta().trust() - 2L * Math.max(turn.actualDelta().fear(), 0) + Math.max(-turn.actualDelta().fear(), 0);
    }
    public boolean quickInterfaceAvailable(int successfulSpeciesTamings) {
        if (successfulSpeciesTamings < 0) throw new IllegalArgumentException("Negative taming count");
        return context.policy().enabled() && context.policy().quickTamingEnabled()
                && successfulSpeciesTamings >= context.policy().quickTamingUnlocksAfterSpeciesTamings();
    }
    public Result interrupt(State state) {
        own(state);
        if (state.outcome() != Outcome.ACTIVE) return new Rejected(state, Reason.TERMINAL);
        int initial = context.policy().initialTrust();
        int retained = Math.max(initial, initial + BigDecimal.valueOf(state.trust() - initial)
                .multiply(context.policy().retainedTrustOnInterrupt()).setScale(0, RoundingMode.FLOOR).intValueExact());
        return new Interrupted(state, new State(context, state.trust(), state.fear(), state.turns(), state.uses(), Outcome.INTERRUPTED),
                retained, context.rules().retryCooldownSeconds());
    }

    /** A confirmed hit by the player ends contact, including a successful turn awaiting adoption. */
    public Result attacked(State state) {
        own(state);
        if (state.outcome() != Outcome.ACTIVE && state.outcome() != Outcome.SUCCEEDED) return new Rejected(state, Reason.TERMINAL);
        return new Attacked(state, new State(context, 0, 100, state.turns(), state.uses(), Outcome.FEAR_FAILURE),
                context.rules().retryCooldownSeconds());
    }
    private Reason common(State state, Facts facts) {
        if (!context.policy().enabled()) return Reason.DISABLED;
        if (state.outcome() != Outcome.ACTIVE) return Reason.TERMINAL;
        if (!facts.authorized()) return Reason.NOT_AUTHORIZED;
        if (!facts.observed()) return Reason.NOT_OBSERVED;
        if (!facts.contactConfirmed()) return Reason.CONTACT_NOT_CONFIRMED;
        if (!facts.candidateAvailable()) return Reason.CANDIDATE_UNAVAILABLE;
        if (!facts.accessible()) return Reason.INACCESSIBLE;
        return null;
    }
    private void own(State state) {
        if (!Objects.requireNonNull(state).context().equals(context)) throw new IllegalArgumentException("Taming snapshot differs");
    }
    private static Outcome outcome(Context context, int trust, int fear, int turns, int distinct) {
        if (fear >= context.policy().failureFearThreshold()) return Outcome.FEAR_FAILURE;
        if (trust >= context.policy().trustThreshold() && fear < context.policy().criticalFearThreshold()
                && distinct >= context.rules().minDifferentActions()) return Outcome.SUCCEEDED;
        return turns >= context.policy().maxContactRounds() ? Outcome.TURN_LIMIT_FAILURE : Outcome.ACTIVE;
    }
    private static int halfUp(BigDecimal value) { return value.setScale(0, RoundingMode.HALF_UP).intValueExact(); }
    private static int clamp(long value) { return (int) Math.max(0, Math.min(100, value)); }
}
