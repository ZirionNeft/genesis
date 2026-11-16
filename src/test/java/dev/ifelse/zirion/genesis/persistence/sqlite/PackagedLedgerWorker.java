package dev.ifelse.zirion.genesis.persistence.sqlite;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** This VM receives only the plugin JAR and test classes, without a server or external JDBC JAR. */
public final class PackagedLedgerWorker {
    public static void main(String[] arguments) throws Exception {
        var file = Path.of(arguments[0]); var id = UUID.randomUUID();
        var config = new ServerConfig.Sqlite("ledger.db", ServerConfig.JournalMode.WAL, ServerConfig.Synchronous.FULL);
        var store = SqliteLedger.create(file, id, config, Duration.ofSeconds(2)).get(10, TimeUnit.SECONDS);
        var key = new Key(ContentId.parse("test:state"), UUID.randomUUID());
        var bytes = new ImmutableBytes(new byte[]{0, -1, 0, 1});
        var format = new RulesetVersion(ContentId.parse("test:format"), 1);
        var operation = new OperationKey(UUID.randomUUID(), UUID.randomUUID(), ContentId.parse("test:write"), bytes);
        var commit = new Commit(operation, List.of(new Change(key, Optional.empty(), 0, format, bytes, Optional.empty())),
                List.of(new Event(UUID.randomUUID(), ContentId.parse("test:effect"), format, bytes)), bytes);
        var expected = store.commit(commit).get(10, TimeUnit.SECONDS);
        store.closeAsync().get(10, TimeUnit.SECONDS);
        store = SqliteLedger.open(file, id, config, Duration.ofSeconds(2)).get(10, TimeUnit.SECONDS);
        if (!expected.equals(store.lookup(operation).get(10, TimeUnit.SECONDS).orElseThrow())
                || !bytes.equals(store.read(key).get(10, TimeUnit.SECONDS).orElseThrow().payload())
                || store.pending(10).get(10, TimeUnit.SECONDS).size() != 1) throw new AssertionError("Packaged ledger mismatch");
        store.closeAsync().get(10, TimeUnit.SECONDS);
        System.out.println("PACKAGED_LEDGER_PASS");
    }
}
