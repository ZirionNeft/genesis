package dev.ifelse.zirion.genesis.persistence.sqlite;

import java.nio.file.Path;
import java.util.UUID;
import static dev.ifelse.zirion.genesis.persistence.sqlite.LedgerFixtures.*;

/** Separate VM: halt deliberately skips JDBC close/shutdown hooks, leaving SQLite to recover its WAL. */
public final class LedgerCrashWorker {
    public static void main(String[] arguments) throws Exception {
        var point = SqliteLedger.Boundary.valueOf(arguments[2]);
        var ledger = await(SqliteLedger.open(Path.of(arguments[0]), UUID.fromString(arguments[1]), CONFIG, TIMEOUT,
                boundary -> { if (boundary == point) Runtime.getRuntime().halt(73); }));
        await(ledger.commit(crashProposal())); throw new AssertionError("Crash boundary not reached");
    }
}
