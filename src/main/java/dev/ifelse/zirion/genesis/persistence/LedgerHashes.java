package dev.ifelse.zirion.genesis.persistence;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

import java.io.*;
import java.security.*;
import java.util.Comparator;
import java.util.TreeMap;

/** Stable operation and proposal identity shared by the persistence providers. */
public final class LedgerHashes {
    private LedgerHashes() {}
    public static byte[] identityHash(OperationKey key) throws IOException {
        return hash(out -> { out.writeInt(1); text(out, key.id()); text(out, key.actor()); text(out, key.action()); bytes(out, key.request()); });
    }
    public static byte[] proposalHash(Commit proposal) throws IOException {
        return hash(out -> {
            out.writeInt(1); out.write(identityHash(proposal.operation()));
            var changes = proposal.changes().stream().sorted(Comparator.comparing(Change::key)).toList(); out.writeInt(changes.size());
            for (var change : changes) {
                text(out, change.key().kind()); text(out, change.key().id()); out.writeBoolean(change.expected().isPresent());
                if (change.expected().isPresent()) { out.writeLong(change.expected().get().revision()); out.writeLong(change.expected().get().activationEpoch()); }
                out.writeLong(change.activationEpoch()); format(out, change.format()); bytes(out, change.payload()); out.writeBoolean(change.npc().isPresent());
                if (change.npc().isPresent()) { var npc = change.npc().get(); text(out, npc.provider()); text(out, npc.worldId()); text(out, npc.entityId()); }
            }
            out.writeInt(proposal.events().size());
            for (var event : proposal.events()) { text(out, event.id()); text(out, event.topic()); format(out, event.format()); bytes(out, event.payload()); }
            bytes(out, proposal.result());
            if (!proposal.preconditions().isEmpty()) {
                out.writeInt(proposal.preconditions().size());
                for (var condition : new TreeMap<>(proposal.preconditions()).entrySet()) {
                    text(out, condition.getKey().kind()); text(out, condition.getKey().id());
                    out.writeLong(condition.getValue().revision()); out.writeLong(condition.getValue().activationEpoch());
                }
            }
        });
    }
    @FunctionalInterface private interface Encoding { void write(DataOutputStream out) throws IOException; }
    private static byte[] hash(Encoding encoding) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) { encoding.write(out); }
            return digest.digest();
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void text(DataOutputStream out, Object text) throws IOException { byte[] value = text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8); out.writeInt(value.length); out.write(value); }
    private static void bytes(DataOutputStream out, ImmutableBytes value) throws IOException { out.writeInt(value.size()); out.write(value.copy()); }
    private static void format(DataOutputStream out, RulesetVersion value) throws IOException { text(out, value.id()); out.writeInt(value.version()); }
}
