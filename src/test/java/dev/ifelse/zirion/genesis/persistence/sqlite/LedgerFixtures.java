package dev.ifelse.zirion.genesis.persistence.sqlite;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

final class LedgerFixtures {
    static final Duration TIMEOUT = Duration.ofSeconds(3);
    static final ServerConfig.Sqlite CONFIG = new ServerConfig.Sqlite("ledger.db", ServerConfig.JournalMode.WAL, ServerConfig.Synchronous.FULL);
    static final ContentId ACTION = ContentId.parse("test:record_change");
    static final RulesetVersion FORMAT = new RulesetVersion(ContentId.parse("foreign:opaque"), 42);
    static final Key KEY = new Key(ContentId.parse("test:candidate"), UUID.fromString("00000000-0000-0000-0000-000000000001"));
    static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-000000000002");
    static final UUID CRASH_OP = UUID.fromString("00000000-0000-0000-0000-000000000003");
    static final UUID EVENT = UUID.fromString("00000000-0000-0000-0000-000000000004");
    static ImmutableBytes bytes(String value) { return new ImmutableBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
    static Change create(Key key, String value) { return new Change(key, Optional.empty(), 0, FORMAT, bytes(value), Optional.empty()); }
    static Change update(Row row, String value, long epoch) { return new Change(row.key(), Optional.of(row.version()), epoch, row.format(), bytes(value), row.npc()); }
    static OperationKey operation(UUID id) { return new OperationKey(id, ACTOR, ACTION, bytes("fixed server request")); }
    static Event event(UUID id) { return new Event(id, ContentId.parse("test:activate"), FORMAT, new ImmutableBytes(new byte[]{0, -1, 12, 0, 42})); }
    static Commit proposal(UUID id, List<Change> changes, List<Event> events) { return new Commit(operation(id), changes, events, bytes("retained result")); }
    static Commit crashProposal() {
        return proposal(CRASH_OP, List.of(new Change(KEY, Optional.of(new Version(0, 0)), 1, FORMAT, bytes("after"), Optional.empty())), List.of(event(EVENT)));
    }
    static <T> T await(CompletableFuture<T> future) throws Exception { return future.get(15, TimeUnit.SECONDS); }
}
