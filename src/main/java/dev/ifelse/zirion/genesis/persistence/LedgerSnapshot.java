package dev.ifelse.zirion.genesis.persistence;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import java.util.*;
import java.util.function.Function;

/** Internal lossless transfer format. Recorded actions are never replayed during migration. */
public record LedgerSnapshot(UUID storeId, List<SavedRow> rows, List<SavedReceipt> operations, List<SavedEvent> events) {
    public LedgerSnapshot {
        Objects.requireNonNull(storeId);
        rows = rows.stream().sorted(Comparator.comparing(SavedRow::key)).toList();
        operations = operations.stream().sorted(Comparator.comparing(SavedReceipt::id)).toList();
        events = events.stream().sorted(Comparator.comparingLong(event -> event.pending().sequence())).toList();
    }

    public record SavedRow(Key key, Version version, RulesetVersion format, ImmutableBytes payload, NpcIdentity npc) {
        public Row row() { return new Row(key, version, format, payload, Optional.ofNullable(npc)); }
    }
    public record Revision(Key key, Version version) {}
    public record SavedReceipt(UUID id, ImmutableBytes identity, ImmutableBytes proposal, ImmutableBytes result,
                                List<Revision> versions) {
        public SavedReceipt {
            Objects.requireNonNull(id); Objects.requireNonNull(result);
            if (identity.size() != 32 || proposal.size() != 32) throw new IllegalArgumentException("Invalid receipt digest");
            versions = versions.stream().sorted(Comparator.comparing(Revision::key)).toList();
            index(versions, Revision::key);
            versions.forEach(version -> Objects.requireNonNull(version.version()));
        }
        public Receipt receipt() {
            var indexed = new TreeMap<Key, Version>();
            for (var version : versions) indexed.put(version.key(), version.version());
            return new Receipt(id, result, indexed);
        }
    }
    public record SavedEvent(Pending pending, boolean delivered) {}

    public static <K, T> Map<K, T> index(List<T> values, Function<T, K> keyOf) {
        var indexed = new LinkedHashMap<K, T>();
        for (var value : values) {
            if (indexed.putIfAbsent(Objects.requireNonNull(keyOf.apply(value)), value) != null)
                throw new IllegalArgumentException("Duplicate ledger snapshot key");
        }
        return indexed;
    }
}
