package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Change;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Row;

import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Personal food discoveries follow the same candidate ID through adoption and release. */
final class TamingFoodKnowledge {
    private static final int MAGIC = 0x54464b4e;
    private static final RulesetVersion FORMAT = new RulesetVersion(ContentId.parse("genesis:taming_food_knowledge"), 1);

    private TamingFoodKnowledge() {}

    static CompletableFuture<List<String>> read(StateLedger ledger, UUID actor, UUID candidate) {
        return ledger.read(key(actor, candidate)).thenApply(found ->
                found.map(row -> decode(row, actor, candidate)).orElseGet(List::of));
    }

    static CompletableFuture<Optional<Change>> discover(StateLedger ledger, UUID actor, UUID candidate, String item) {
        var key = key(actor, candidate);
        return ledger.read(key).thenApply(found -> {
            var items = new TreeSet<>(found.map(row -> decode(row, actor, candidate)).orElseGet(List::of));
            if (!items.add(item)) return Optional.empty();
            var payload = SnapshotBinary.encode(MAGIC, out -> {
                out.uuid(actor);
                out.uuid(candidate);
                out.entries(items.size());
                for (String id : items) out.text(id);
            });
            return Optional.of(new Change(key, found.map(Row::version), 0, FORMAT, payload, Optional.empty()));
        });
    }

    private static Key key(UUID actor, UUID candidate) {
        var scope = SnapshotBinary.encode(MAGIC, out -> {
            out.uuid(actor);
            out.uuid(candidate);
        });
        return new Key(FORMAT.id(), UUID.nameUUIDFromBytes(scope.copy()));
    }

    private static List<String> decode(Row row, UUID actor, UUID candidate) {
        if (!row.format().equals(FORMAT)) throw new IllegalArgumentException("Unknown taming food knowledge format");
        return SnapshotBinary.decode(row.payload(), MAGIC, in -> {
            if (!actor.equals(in.uuid()) || !candidate.equals(in.uuid())) {
                throw new IllegalArgumentException("Taming food knowledge scope differs");
            }
            int count = in.count();
            var items = new TreeSet<String>();
            for (int i = 0; i < count; i++) {
                String item = in.text();
                if (item.isBlank() || !items.add(item)) throw new IllegalArgumentException("Invalid taming food knowledge");
            }
            return List.copyOf(items);
        });
    }
}
