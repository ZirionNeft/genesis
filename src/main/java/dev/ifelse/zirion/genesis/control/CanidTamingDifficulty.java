package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;

/** Provisional species balance for the qualified first gameplay slice, not a genetic trait. */
final class CanidTamingDifficulty {
    private CanidTamingDifficulty() {}

    static ServerConfig.Taming policy(ServerConfig.Taming base, ContentId founder) {
        int rounds = switch (founder.toString()) {
            case "genesis:fox" -> 8;
            case "genesis:wolf" -> 6;
            default -> throw new IllegalArgumentException("Unqualified taming species");
        };
        return new ServerConfig.Taming(base.enabled(), base.minigameEnabled(), base.initialTrust(), base.initialFear(),
                base.trustThreshold(), base.criticalFearThreshold(), base.failureFearThreshold(), rounds,
                base.retainedTrustOnInterrupt(), base.quickTamingEnabled(), base.quickTamingUnlocksAfterSpeciesTamings(),
                base.reactionTimerEnabled());
    }
}
