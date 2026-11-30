package dev.ifelse.zirion.genesis.persistence.hytale;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class HytaleLedgerTest {
    @TempDir Path directory;

    @Test void outboxAndReceiptSurviveReopenAndRefusePartialPublish() throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var identity = UUID.randomUUID();
        var actor = UUID.randomUUID();
        var type = ContentId.parse("test:entity");
        var format = new RulesetVersion(type, 1);
        var bytes = new ImmutableBytes(new byte[] {0, -42, 127});
        var npc = new NpcIdentity(type, UUID.randomUUID(), UUID.randomUUID());
        var event = new Event(UUID.randomUUID(), ContentId.parse("test:projection"), format, bytes);
        var key = new Key(type, UUID.randomUUID());
        var operation = new OperationKey(UUID.randomUUID(), actor, type, bytes);
        var valid = new Commit(operation, List.of(new Change(key, Optional.empty(), 0, format, bytes, Optional.of(npc))),
                List.of(event), bytes);
        var original = HytaleLedger.create(path, identity);
        Receipt receipt;
        try {
            receipt = original.commit(valid).join();
            var duplicateEvent = new OperationKey(UUID.randomUUID(), actor, type, bytes);
            var other = new Key(type, UUID.randomUUID());
            assertThrows(CompletionException.class, () -> original.commit(new Commit(duplicateEvent,
                    List.of(new Change(other, Optional.empty(), 0, format, bytes, Optional.empty())),
                    List.of(event), bytes, Map.of(key, receipt.versions().get(key)))).join());
            assertTrue(original.read(other).join().isEmpty());
            assertTrue(original.lookup(duplicateEvent).join().isEmpty());
            assertEquals(key, original.findNpc(npc).join().orElseThrow().key());
            assertEquals(List.of(new Pending(1, operation.id(), event)), original.pendingAfter(0, Set.of(event.topic()), 1).join());
        } finally { original.closeAsync().join(); }

        Files.writeString(directory.resolve(HytaleLedger.FILE + ".pending"), "partial");
        var store = HytaleLedger.open(path, identity);
        try {
            assertEquals(receipt, store.commit(valid).join());
            assertEquals(1, store.pending(10).join().size());
            assertTrue(store.acknowledge(event.id()).join());
        } finally { store.closeAsync().join(); }
        store = HytaleLedger.open(path, identity);
        try {
            assertEquals(receipt, store.lookup(operation).join().orElseThrow());
            assertTrue(store.pending(10).join().isEmpty());
            assertTrue(store.acknowledge(event.id()).join());
        } finally { store.closeAsync().join(); }
    }
}
