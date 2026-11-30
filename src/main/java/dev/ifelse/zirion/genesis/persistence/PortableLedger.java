package dev.ifelse.zirion.genesis.persistence;

import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import java.util.concurrent.CompletableFuture;

/** Offline migration access. Runtime callers use StateLedger or a domain repository. */
public interface PortableLedger extends StateLedger {
    CompletableFuture<LedgerSnapshot> snapshot();
    CompletableFuture<Void> restore(LedgerSnapshot snapshot);
}
