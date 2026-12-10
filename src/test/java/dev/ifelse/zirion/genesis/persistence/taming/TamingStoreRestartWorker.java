package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import dev.ifelse.zirion.genesis.core.taming.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ForkJoinPool;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;

/** Real separate processes. The database supplies the retained contexts, not current configuration or fresh RNG input. */
public final class TamingStoreRestartWorker {
    public static void main(String[] arguments) throws Exception {
        var path = Path.of(arguments[0]); String action = arguments[1];
        var ledger = await(action.equals("write") ? SqliteLedger.create(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT)
                : SqliteLedger.open(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        var repo = new TamingRepository(ledger, ForkJoinPool.commonPool());
        if (action.equals("write")) {
            var candidate = await(repo.observe(new UUID(80, 1), ACTOR, NPC, WOLF, TamingStoreFixtures::candidate));
            var initial = await(repo.begin(new UUID(80, 2), session(candidate.snapshot())));
            await(repo.save(new UUID(80, 3), ACTOR, initial.version(), turn(initial.snapshot(), TamingRules.ActionId.OFFER_FOOD, 1)));
        } else {
            var candidate = await(repo.observe(new UUID(80, 1), ACTOR, NPC, WOLF, () -> { throw new AssertionError("Must not generate another candidate"); }));
            if (candidate.snapshot().candidate().replay().request().seed() != 42) throw new AssertionError("Candidate seed lost");
            var stored = await(repo.currentSession(CANDIDATE)).orElseThrow(); var state = stored.snapshot().state();
            if (!stored.requiresFreshAdmission() || !state.context().contactSeed().equals("example-170")) throw new AssertionError("Recovery fence/seed differs");
            if (action.equals("continue")) {
                if (state.turns() != 1 || state.trust() != 44 || state.fear() != 9 || new TamingResolver(state.context()).cue(state) != TamingRules.Cue.CURIOUS) throw new AssertionError("Active session lost");
                var next = await(repo.save(new UUID(80, 4), ACTOR, stored.version(), turn(stored.snapshot(), TamingRules.ActionId.PLAY_INVITE, 2)));
                var interrupted = next.snapshot().after(new TamingResolver(next.snapshot().state().context()).interrupt(next.snapshot().state()), CLOCK.plusSeconds(3));
                await(repo.save(new UUID(80, 5), ACTOR, next.version(), interrupted));
            } else if (action.equals("check")) {
                if (state.outcome() != TamingResolver.Outcome.INTERRUPTED || state.turns() != 2 || state.trust() != 64 || state.fear() != 5
                        || stored.snapshot().retainedTrust() != 46 || !stored.snapshot().retryAt().orElseThrow().equals(CLOCK.plusSeconds(183))) throw new AssertionError("Interrupted snapshot lost");
            } else {
                throw new IllegalArgumentException("Unknown worker action");
            }
        }
        await(ledger.closeAsync()); System.out.println("TAMING_RESTART_PASS " + action);
    }
}
