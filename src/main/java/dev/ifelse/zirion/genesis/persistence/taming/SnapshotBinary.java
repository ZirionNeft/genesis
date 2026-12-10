package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import java.io.*;
import java.math.BigDecimal;
import java.nio.*;
import java.nio.charset.*;
import java.time.Instant;
import java.util.*;

/** Closed internal binary schemas. Bounds are decoder safety limits, not game balance or GEN1 limits. */
final class SnapshotBinary {
    static final int MAX_BYTES = 8 * 1024 * 1024, MAX_ENTRIES = 4096;
    @FunctionalInterface interface Write { void run(Writer out) throws IOException; }
    @FunctionalInterface interface Read<T> { T run(Reader in) throws IOException; }
    static ImmutableBytes encode(int magic, Write write) {
        try {
            var bytes = new LimitedOutput(); var out = new Writer(bytes); out.writeInt(magic); out.writeInt(1); write.run(out); out.flush();
            if (bytes.size() > MAX_BYTES) throw new IllegalArgumentException("Snapshot too large");
            return new ImmutableBytes(bytes.toByteArray());
        } catch (IOException failure) { throw new IllegalArgumentException("Snapshot encode failed", failure); }
    }
    static <T> T decode(ImmutableBytes bytes, int magic, Read<T> read) {
        if (bytes.size() > MAX_BYTES) throw new IllegalArgumentException("Snapshot too large");
        try (var in = new Reader(bytes.copy())) {
            if (in.readInt() != magic || in.readInt() != 1) throw new IllegalArgumentException("Unknown snapshot schema");
            T value = read.run(in); if (in.available() != 0) throw new IllegalArgumentException("Trailing snapshot data"); return value;
        } catch (IOException failure) { throw new IllegalArgumentException("Malformed snapshot", failure); }
    }
    private static final class LimitedOutput extends ByteArrayOutputStream {
        @Override public synchronized void write(int value) {
            if (count == MAX_BYTES) throw new IllegalArgumentException("Snapshot too large"); super.write(value);
        }
        @Override public synchronized void write(byte[] value, int offset, int length) {
            if ((long)count + length > MAX_BYTES) throw new IllegalArgumentException("Snapshot too large"); super.write(value, offset, length);
        }
    }
    static final class Writer extends DataOutputStream {
        Writer(OutputStream output) { super(output); }
        void entries(int value) throws IOException { if (value < 0 || value > MAX_ENTRIES) throw new IllegalArgumentException("Too many entries"); writeInt(value); }
        void blob(ImmutableBytes value) throws IOException { if (value.size() > MAX_BYTES) throw new IllegalArgumentException("Snapshot blob too large"); writeInt(value.size()); write(value.copy()); }
        void text(String value) throws IOException {
            var encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            byte[] bytes = new byte[encoded.remaining()]; encoded.get(bytes); blob(new ImmutableBytes(bytes));
        }
        void id(ContentId value) throws IOException { text(value.toString()); }
        void uuid(UUID value) throws IOException { writeLong(value.getMostSignificantBits()); writeLong(value.getLeastSignificantBits()); }
        void decimal(BigDecimal value) throws IOException { if (Math.abs((long)value.scale()) > 1024 || value.precision() > 1024) throw new IllegalArgumentException("Decimal too large"); text(value.toString()); }
        void reference(RulesetVersion value) throws IOException { id(value.id()); writeInt(value.version()); }
        void pin(RegistryFingerprint value) throws IOException { reference(value.reference()); text(value.sha256()); }
        void npc(NpcIdentity value) throws IOException { id(value.provider()); uuid(value.worldId()); uuid(value.entityId()); }
        void instant(Instant value) throws IOException { writeLong(value.getEpochSecond()); writeInt(value.getNano()); }
        void extensions(Map<RulesetVersion, ImmutableBytes> values) throws IOException {
            var keys = values.keySet().stream().sorted(Comparator.comparing(v -> v.id().toString())).toList(); entries(keys.size());
            for (var key : keys) { reference(key); blob(values.get(key)); }
        }
    }
    static final class Reader extends DataInputStream {
        Reader(byte[] value) { super(new ByteArrayInputStream(value)); }
        int count() throws IOException { int value = readInt(); if (value < 0 || value > MAX_ENTRIES) throw new IllegalArgumentException("Invalid entry count"); return value; }
        ImmutableBytes blob() throws IOException {
            int length = readInt(); if (length < 0 || length > MAX_BYTES || length > available()) throw new IllegalArgumentException("Invalid byte length");
            return new ImmutableBytes(readNBytes(length));
        }
        String text() throws IOException {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(blob().copy())).toString();
        }
        boolean flag() throws IOException { int value = readUnsignedByte(); if (value > 1) throw new IllegalArgumentException("Invalid boolean"); return value == 1; }
        ContentId id() throws IOException { return ContentId.parse(text()); }
        UUID uuid() throws IOException { return new UUID(readLong(), readLong()); }
        BigDecimal decimal() throws IOException { String value = text(); if (value.length() > 1024) throw new IllegalArgumentException("Decimal too long"); var parsed = new BigDecimal(value); if (Math.abs((long)parsed.scale()) > 1024 || parsed.precision() > 1024) throw new IllegalArgumentException("Decimal too large"); return parsed; }
        RulesetVersion reference() throws IOException { return new RulesetVersion(id(), readInt()); }
        RegistryFingerprint pin() throws IOException { return new RegistryFingerprint(reference(), text()); }
        NpcIdentity npc() throws IOException { return new NpcIdentity(id(), uuid(), uuid()); }
        Instant instant() throws IOException { long seconds = readLong(); int nano = readInt(); if (nano < 0 || nano > 999_999_999) throw new IllegalArgumentException("Invalid instant"); return Instant.ofEpochSecond(seconds, nano); }
        Map<RulesetVersion, ImmutableBytes> extensions() throws IOException {
            var values = new HashMap<RulesetVersion, ImmutableBytes>(); int count = count();
            for (int i = 0; i < count; i++) {
                if (values.put(reference(), blob()) != null) throw new IllegalArgumentException("Duplicate extension");
            }
            return CandidateSnapshot.checkedExtensions(values);
        }
    }
}
