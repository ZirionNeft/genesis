package dev.ifelse.zirion.genesis.persistence.knowledge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.genetics.v2.Genome;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeSnapshot;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeSubject;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collection;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Closed storage format, independent of the genetic and knowledge model versions. */
final class KnowledgeRecords {
    static final RulesetVersion FORMAT = new RulesetVersion(ContentId.parse("genesis:knowledge_record"), 1);
    static final RulesetVersion SCAN_COOLDOWN = new RulesetVersion(ContentId.parse("genesis:scan_cooldown"), 1);
    static final RulesetVersion FAMILY_PROGRESS = new RulesetVersion(ContentId.parse("genesis:family_research"), 1);
    static final RulesetVersion WILD_PROFILE = new RulesetVersion(ContentId.parse("genesis:family_wild_profile"), 1);
    private static final int MAX_PAYLOAD = 1_048_576;

    private KnowledgeRecords() {}

    static Key key(KnowledgeSnapshot scope) {
        return new Key(FORMAT.id(), UUID.nameUUIDFromBytes(bytes(identity(scope)).copy()));
    }

    static OperationKey operation(UUID id, ContentId action, KnowledgeSnapshot delta) {
        return new OperationKey(id, delta.viewerId(), action, encode(delta));
    }

    static OperationKey scanOperation(UUID id, ContentId action, KnowledgeSnapshot scope, Instant startedAt) {
        var request = identity(scope);
        request.add(scope.blueprintSha256());
        request.add(startedAt.toString());
        return new OperationKey(id, scope.viewerId(), action, bytes(request));
    }

    static Key scanKey(UUID viewer) { return new Key(SCAN_COOLDOWN.id(), viewer); }

    static Key familyKey(UUID viewer, ContentId family) {
        return new Key(FAMILY_PROGRESS.id(), UUID.nameUUIDFromBytes(bytes(familyScope(viewer, family)).copy()));
    }

    static ImmutableBytes profile(UUID viewer, Genome genome) {
        var scope = familyScope(viewer, genome.familyId());
        var genotype = new JsonArray();
        genotype.add(genome.geneSchema().sha256());
        genome.genes().forEach((gene, pair) -> {
            genotype.add(gene.toString());
            genotype.add(pair.first().toString());
            genotype.add(pair.second().toString());
        });
        try {
            scope.add(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(genotype).copy())));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        return bytes(scope);
    }

    private static JsonArray familyScope(UUID viewer, ContentId family) {
        var scope = new JsonArray();
        scope.add(viewer.toString());
        scope.add(family.toString());
        return scope;
    }

    static long readFamily(Row row, UUID viewer, ContentId family) {
        var scope = bytes(familyScope(viewer, family)).copy();
        var payload = row.payload().copy();
        if (!row.format().equals(FAMILY_PROGRESS) || row.npc().isPresent() || row.version().activationEpoch() != 0
                || payload.length != scope.length + Long.BYTES || !Arrays.equals(payload, 0, scope.length, scope, 0, scope.length))
            throw new IllegalArgumentException("Invalid family research record");
        long count = ByteBuffer.wrap(payload, scope.length, Long.BYTES).getLong();
        if (count <= 0 || count - 1 != row.version().revision())
            throw new IllegalArgumentException("Invalid family research count");
        return count;
    }

    static ImmutableBytes familyCount(UUID viewer, ContentId family, long count) {
        var scope = bytes(familyScope(viewer, family)).copy();
        return new ImmutableBytes(ByteBuffer.allocate(scope.length + Long.BYTES).put(scope).putLong(count).array());
    }

    static ImmutableBytes encodeDeadline(Instant deadline) {
        return new ImmutableBytes(deadline.toString().getBytes(StandardCharsets.UTF_8));
    }

    static Instant readDeadline(Row row, Key key) {
        if (!row.key().equals(key) || !row.format().equals(SCAN_COOLDOWN) || row.npc().isPresent()
                || row.version().activationEpoch() != 0 || row.payload().size() > 64)
            throw new IllegalArgumentException("Unsupported genetic scan cooldown");
        var deadline = Instant.parse(new String(row.payload().copy(), StandardCharsets.UTF_8));
        if (!row.payload().equals(encodeDeadline(deadline))) throw new IllegalArgumentException("Invalid genetic scan cooldown");
        return deadline;
    }

    private static JsonArray identity(KnowledgeSnapshot value) {
        var array = new JsonArray();
        array.add(value.viewerId().toString());
        array.add(value.subject().kind().name());
        array.add(value.subject().id().toString());
        return array;
    }

    static ImmutableBytes encode(KnowledgeSnapshot value) {
        var array = identity(value);
        array.add(value.blueprintSha256());
        array.add(value.revision());
        array.add(strings(value.observedVisualSlots()));
        array.add(strings(value.analyzedGenes()));
        return bytes(array);
    }

    private static JsonArray strings(Collection<?> values) {
        var array = new JsonArray();
        values.forEach(value -> array.add(value.toString()));
        return array;
    }

    private static ImmutableBytes bytes(JsonArray array) {
        byte[] encoded = array.toString().getBytes(StandardCharsets.UTF_8);
        if (encoded.length > MAX_PAYLOAD) throw new IllegalArgumentException("Knowledge payload too large");
        return new ImmutableBytes(encoded);
    }

    static KnowledgeSnapshot read(Row row, KnowledgeSnapshot scope) {
        if (!row.format().equals(FORMAT) || !row.key().equals(key(scope)) || row.npc().isPresent()
                || row.version().activationEpoch() != 0 || row.payload().size() > MAX_PAYLOAD)
            throw new IllegalArgumentException("Unsupported knowledge record");
        var array = JsonParser.parseString(new String(row.payload().copy(), StandardCharsets.UTF_8)).getAsJsonArray();
        if (array.size() != 7) throw new IllegalArgumentException("Invalid knowledge record");
        var subject = new KnowledgeSubject(KnowledgeSubject.Kind.valueOf(array.get(1).getAsString()), UUID.fromString(array.get(2).getAsString()));
        var genes = new TreeSet<ContentId>();
        for (String id : facts(array.get(6))) genes.add(ContentId.parse(id));
        var snapshot = new KnowledgeSnapshot(UUID.fromString(array.get(0).getAsString()), subject,
                array.get(3).getAsString(), array.get(4).getAsLong(), facts(array.get(5)), genes);
        if (!snapshot.viewerId().equals(scope.viewerId()) || !subject.equals(scope.subject())
                || !snapshot.blueprintSha256().equals(scope.blueprintSha256())
                || snapshot.revision() != Math.incrementExact(row.version().revision())
                || !row.payload().equals(encode(snapshot))) throw new IllegalArgumentException("Knowledge binding or encoding differs");
        return snapshot;
    }

    private static Set<String> facts(JsonElement values) {
        var result = new TreeSet<String>();
        for (var element : values.getAsJsonArray()) result.add(element.getAsString());
        return result;
    }
}
