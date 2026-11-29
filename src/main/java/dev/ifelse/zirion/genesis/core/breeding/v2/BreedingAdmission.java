package dev.ifelse.zirion.genesis.core.breeding.v2;

import dev.ifelse.zirion.genesis.core.content.v2.FormResolver;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;

import java.util.Objects;
import java.util.UUID;

/** Admission on trusted server facts. Adapters must establish each fact before requesting a reservation. */
public final class BreedingAdmission {
    public enum Age { INFANT, JUVENILE, ADULT, VETERAN, UNKNOWN }
    public enum Result { ALLOWED, DISABLED, SAME_PARENT, AGE, HEALTH, WELFARE, CONSENT, ENCLOSURE, DISTANCE,
        FAMILY, GENETICS, MANUAL_DISABLED, AUTO_DISABLED, AUTO_LOCKED }

    public record Parent(BreedingWorkflow.Parent genetics, Age age, boolean alive, int welfare,
                         boolean exhausted, Consent consent) {
        public Parent {
            Objects.requireNonNull(genetics);
            Objects.requireNonNull(age);
            if (welfare < 0 || welfare > 100) throw new IllegalArgumentException("Invalid welfare");
        }
    }

    /** The adapter verifies the current owner and binds their authorization to this coordinator and attempt. */
    public record Consent(UUID actor, UUID session) {
        public Consent { Objects.requireNonNull(actor); Objects.requireNonNull(session); }
    }

    public record Evidence(Parent first, Parent second, double distance, boolean sameAccessibleEnclosure,
                           Harmony.Environment environment, int familySuccesses) {
        public Evidence {
            Objects.requireNonNull(first);
            Objects.requireNonNull(second);
            Objects.requireNonNull(environment);
            if (!Double.isFinite(distance) || distance < 0 || familySuccesses < 0)
                throw new IllegalArgumentException("Invalid breeding evidence");
        }
        public ContentId family() { return first.genetics().genome().familyId(); }
    }

    private BreedingAdmission() {}

    public static Result check(BreedingContext context, UUID actor, UUID session, Evidence evidence, BreedingWorkflow.Mode mode) {
        var config = context.config().breeding();
        var rules = context.catalogs().gameplayRules().breeding();
        var a = evidence.first();
        var b = evidence.second();
        if (!config.enabled()) return Result.DISABLED;
        if (a.genetics().creatureId().equals(b.genetics().creatureId())) return Result.SAME_PARENT;
        if (!adult(a) || !adult(b)) return Result.AGE;
        if (!a.alive() || !b.alive() || a.exhausted() || b.exhausted()) return Result.HEALTH;
        if (a.welfare() < rules.minimumWelfare() || b.welfare() < rules.minimumWelfare()) return Result.WELFARE;
        var consent = new Consent(actor, session);
        if (!consent.equals(a.consent()) || !consent.equals(b.consent())) return Result.CONSENT;
        if (!evidence.sameAccessibleEnclosure() || !evidence.environment().safeSpace()) return Result.ENCLOSURE;
        if (evidence.distance() > rules.parentDistance()) return Result.DISTANCE;
        if (!evidence.family().equals(b.genetics().genome().familyId())) return Result.FAMILY;
        if (!a.genetics().extensions().isEmpty() || !b.genetics().extensions().isEmpty()) return Result.GENETICS;
        try {
            var graph = context.catalogs().hybridGraph();
            var forms = new FormResolver(graph, context.catalogs().families());
            forms.resolve(a.genetics().form(), a.genetics().genome());
            forms.resolve(b.genetics().form(), b.genetics().genome());
            graph.historicalChild(a.genetics().form(), b.genetics().form());
        } catch (IllegalArgumentException invalid) {
            return Result.GENETICS;
        }
        if (mode == BreedingWorkflow.Mode.MANUAL) return config.manualMinigameEnabled() ? Result.ALLOWED : Result.MANUAL_DISABLED;
        if (!config.autoBreedingEnabled()) return Result.AUTO_DISABLED;
        if (config.manualMinigameEnabled() && evidence.familySuccesses() < config.autoUnlockAfterFamilySuccesses())
            return Result.AUTO_LOCKED;
        return Result.ALLOWED;
    }

    private static boolean adult(Parent parent) {
        return parent.age() == Age.ADULT || parent.age() == Age.VETERAN;
    }
}
