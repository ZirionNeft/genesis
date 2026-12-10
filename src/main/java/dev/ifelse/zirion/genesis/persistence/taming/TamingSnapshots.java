package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.config.*;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.genetics.v2.Genome;
import dev.ifelse.zirion.genesis.core.content.v2.FormIdentity;
import dev.ifelse.zirion.genesis.core.taming.*;
import dev.ifelse.zirion.genesis.core.wild.*;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

import static dev.ifelse.zirion.genesis.persistence.taming.SnapshotBinary.*;

/** Versioned storage codecs, unrelated to GEN1. Catalogs and distribution inputs are retained, never replaced by current defaults. */
public final class TamingSnapshots {
    public static final RulesetVersion CANDIDATE = version("wild_candidate_snapshot"), SESSION = version("taming_session_snapshot"), SLOT = version("taming_session_slot");
    private static final int CAND = 0x43414e44, TAME = 0x54414d45, REF = 0x534c4f54;
    private static RulesetVersion version(String id) { return new RulesetVersion(ContentId.parse("genesis:" + id), 1); }
    private TamingSnapshots() {}
    public static ImmutableBytes candidate(CandidateSnapshot snapshot) {
        var candidate = snapshot.candidate();
        var checked = WildGenomeGenerator.replay(candidate.replay());
        if (!checked.genome().equals(candidate.genome()) || !checked.form().equals(candidate.form())) throw new IllegalArgumentException("Candidate replay differs");
        return encode(CAND, out -> {
            var replay = candidate.replay(); var context = replay.context();
            out.reference(replay.algorithm()); out.writeLong(context.configRevision());
            out.decimal(context.arcana().ordinaryCandidateRate()); out.decimal(context.arcana().affinityCandidateRate()); out.id(context.arcana().distributionVersion());
            var docs = context.catalogs().documents(); out.entries(CatalogDocument.values().length);
            for (var document : CatalogDocument.values()) { out.text(document.filename()); out.blob(docs.get(document.filename())); }
            var policy = context.policy(); out.pin(policy.reference()); out.pin(policy.geneSchema()); out.entries(policy.founders().size());
            for (var entry : new TreeMap<>(policy.founders()).entrySet()) {
                out.id(entry.getKey()); out.entries(entry.getValue().genes().size());
                for (var gene : new TreeMap<>(entry.getValue().genes()).entrySet()) { out.id(gene.getKey()); distribution(out, gene.getValue()); }
                distribution(out, entry.getValue().awakenedArcana());
            }
            var request = replay.request(); out.npc(request.npc()); out.uuid(request.candidateId()); out.id(request.founder()); out.text(request.affinity().name()); out.writeLong(request.seed());
            genome(out, candidate.genome()); out.pin(candidate.form().hybridGraph()); out.id(candidate.form().historicalForm()); out.extensions(snapshot.extensions());
        });
    }
    public static CandidateSnapshot candidate(ImmutableBytes payload) {
        return decode(payload, CAND, in -> {
            var algorithm = in.reference(); long revision = in.readLong();
            var arcana = new ServerConfig.WildArcana(in.decimal(), in.decimal(), in.id());
            var docs = new EnumMap<CatalogDocument, byte[]>(CatalogDocument.class); int documents = in.count();
            for (int i = 0; i < documents; i++) {
                String name = in.text(); var document = Arrays.stream(CatalogDocument.values()).filter(d -> d.filename().equals(name)).findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown retained document"));
                if (docs.put(document, in.blob().copy()) != null) throw new IllegalArgumentException("Duplicate retained document");
            }
            var catalogs = new CatalogLoader().load(docs); var pin = in.pin(); var schema = in.pin();
            var founders = new TreeMap<ContentId, WildDistributionPolicy.Profile>(); int profiles = in.count();
            for (int i = 0; i < profiles; i++) {
                var founder = in.id(); var genes = new TreeMap<ContentId, WildDistributionPolicy.Distribution>(); int count = in.count();
                for (int j = 0; j < count; j++) {
                    if (genes.put(in.id(), distribution(in)) != null) throw new IllegalArgumentException("Duplicate policy gene");
                }
                if (founders.put(founder, new WildDistributionPolicy.Profile(genes, distribution(in))) != null) throw new IllegalArgumentException("Duplicate founder");
            }
            var policy = new WildDistributionPolicy(pin.reference(), schema, founders);
            if (!pin.equals(policy.reference())) throw new IllegalArgumentException("Retained policy hash differs");
            var request = new WildGenomeGenerator.Request(in.npc(), in.uuid(), in.id(), WildGenomeGenerator.Affinity.valueOf(in.text()), in.readLong());
            var expectedGenome = genome(in); var expectedForm = new FormIdentity(in.pin(), in.id()); var extensions = in.extensions();
            var replay = new WildGenomeGenerator.Replay(algorithm, new WildGenerationContext(revision, arcana, catalogs, policy), request);
            var candidate = WildGenomeGenerator.replay(replay);
            if (!candidate.genome().equals(expectedGenome) || !candidate.form().equals(expectedForm)) throw new IllegalArgumentException("Stored candidate differs from replay");
            return new CandidateSnapshot(candidate, extensions);
        });
    }
    private static void distribution(Writer out, WildDistributionPolicy.Distribution distribution) throws IOException {
        var pairs = distribution.probabilities().keySet().stream().sorted(Comparator.comparing(AllelePair::first).thenComparing(AllelePair::second)).toList();
        out.entries(pairs.size()); for (var pair : pairs) { out.id(pair.first()); out.id(pair.second()); out.decimal(distribution.probabilities().get(pair)); }
    }
    private static WildDistributionPolicy.Distribution distribution(Reader in) throws IOException {
        var pairs = new HashMap<AllelePair, BigDecimal>(); int count = in.count();
        for (int i = 0; i < count; i++) {
            if (pairs.put(new AllelePair(in.id(), in.id()), in.decimal()) != null) throw new IllegalArgumentException("Duplicate policy pair");
        }
        return new WildDistributionPolicy.Distribution(pairs);
    }
    private static void genome(Writer out, Genome genome) throws IOException {
        out.pin(genome.geneSchema()); out.id(genome.familyId()); out.entries(genome.genes().size());
        for (var entry : new TreeMap<>(genome.genes()).entrySet()) { out.id(entry.getKey()); out.id(entry.getValue().first()); out.id(entry.getValue().second()); }
    }
    private static Genome genome(Reader in) throws IOException {
        var pin = in.pin(); var family = in.id(); var genes = new TreeMap<ContentId, AllelePair>(); int count = in.count();
        for (int i = 0; i < count; i++) {
            if (genes.put(in.id(), new AllelePair(in.id(), in.id())) != null) throw new IllegalArgumentException("Duplicate gene");
        }
        return new Genome(pin, family, genes);
    }
    public static ImmutableBytes session(TamingSessionSnapshot snapshot, CandidateSnapshot candidate) {
        return session(snapshot, candidate, candidateHash(candidate));
    }
    static ImmutableBytes session(TamingSessionSnapshot snapshot, CandidateSnapshot candidate, String candidatePin) {
        validate(snapshot, candidate);
        return encode(TAME, out -> writeSession(out, snapshot, true, candidatePin));
    }
    /** Clock is not retry identity: a repeated interrupted-save must return the original persisted deadline. */
    static ImmutableBytes sessionIntent(TamingSessionSnapshot snapshot) { return encode(TAME, out -> writeSession(out, snapshot, false, "")); }
    private static void writeSession(Writer out, TamingSessionSnapshot snapshot, boolean clock, String candidatePin) throws IOException {
        out.uuid(snapshot.sessionId()); out.uuid(snapshot.candidateId()); out.uuid(snapshot.actorId()); out.text(candidatePin);
        var state = snapshot.state(); var context = state.context();
        out.writeLong(context.configRevision()); out.reference(context.algorithm()); out.reference(context.rulesReference()); out.text(context.rulesSha256());
        policy(out, context.policy()); out.id(context.family()); out.text(context.contactSeed()); out.decimal(context.fearGainScale());
        out.writeInt(state.trust()); out.writeInt(state.fear()); out.writeInt(state.turns()); out.entries(state.uses().size());
        for (var action : TamingRules.ActionId.values()) {
            if (state.uses().containsKey(action)) { out.text(action.name()); out.writeInt(state.uses().get(action)); }
        }
        out.text(state.outcome().name()); out.writeInt(snapshot.retainedTrust()); out.extensions(snapshot.extensions());
        if (clock) { out.instant(snapshot.updatedAt()); out.writeBoolean(snapshot.retryAt().isPresent()); if (snapshot.retryAt().isPresent()) out.instant(snapshot.retryAt().get()); }
    }
    public static TamingSessionSnapshot session(ImmutableBytes payload, CandidateSnapshot candidate) {
        return session(payload, candidate, candidateHash(candidate));
    }
    static TamingSessionSnapshot session(ImmutableBytes payload, CandidateSnapshot candidate, String candidatePin) {
        return decode(payload, TAME, in -> {
            var session = in.uuid(); var id = in.uuid(); var actor = in.uuid();
            if (!in.text().equals(candidatePin)) throw new IllegalArgumentException("Session candidate pin differs");
            long revision = in.readLong();
            var algorithm = in.reference(); var rules = in.reference(); var sha = in.text(); var policy = policy(in); var family = in.id(); var seed = in.text(); var scale = in.decimal();
            var context = new TamingResolver.Context(revision, algorithm, rules, sha, policy, candidate.candidate().replay().context().catalogs().gameplayRules().taming(), family, seed, scale);
            int trust = in.readInt(), fear = in.readInt(), turns = in.readInt(), count = in.count();
            var uses = new EnumMap<TamingRules.ActionId, Integer>(TamingRules.ActionId.class);
            for (int i = 0; i < count; i++) {
                if (uses.put(TamingRules.ActionId.valueOf(in.text()), in.readInt()) != null) throw new IllegalArgumentException("Duplicate action counter");
            }
            var state = new TamingResolver.State(context, trust, fear, turns, uses, TamingResolver.Outcome.valueOf(in.text()));
            int retained = in.readInt(); var extensions = in.extensions(); var updated = in.instant(); var retry = in.flag() ? Optional.of(in.instant()) : Optional.<java.time.Instant>empty();
            var snapshot = new TamingSessionSnapshot(session, id, actor, state, updated, retry, retained, extensions); validate(snapshot, candidate); return snapshot;
        });
    }
    /** Prefix only for locating the candidate; the caller MUST subsequently perform full session decoding. */
    static UUID sessionCandidate(ImmutableBytes payload) {
        if (payload.size() > MAX_BYTES) throw new IllegalArgumentException("Snapshot too large");
        try (var in = new Reader(payload.copy())) {
            if (in.readInt() != TAME || in.readInt() != 1) throw new IllegalArgumentException("Unknown session schema");
            in.uuid(); return in.uuid();
        } catch (IOException failure) { throw new IllegalArgumentException("Malformed session header", failure); }
    }
    static String candidateHash(CandidateSnapshot candidate) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(candidate(candidate).copy())); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static void validate(TamingSessionSnapshot snapshot, CandidateSnapshot stored) {
        var candidate = stored.candidate(); var context = snapshot.state().context(); var definitions = candidate.replay().context().catalogs();
        var rules = definitions.gameplayRules();
        var scale = definitions.expressionRules().genes().get(ContentId.parse("genesis:temper"))
                .pairs().get(candidate.genome().genes().get(ContentId.parse("genesis:temper"))).utility().get("fearGainScale");
        if (!snapshot.candidateId().equals(candidate.candidateId()) || !context.family().equals(candidate.genome().familyId())
                || !context.rulesReference().equals(rules.reference()) || !context.rulesSha256().equals(rules.sha256()) || !context.rules().equals(rules.taming())
                || scale == null || context.fearGainScale().compareTo(scale) != 0) throw new IllegalArgumentException("Session definition/candidate mismatch");
    }
    static void policy(Writer out, ServerConfig.Taming policy) throws IOException {
        out.writeBoolean(policy.enabled()); out.writeBoolean(policy.minigameEnabled()); out.writeInt(policy.initialTrust()); out.writeInt(policy.initialFear());
        out.writeInt(policy.trustThreshold()); out.writeInt(policy.criticalFearThreshold()); out.writeInt(policy.failureFearThreshold()); out.writeInt(policy.maxContactRounds());
        out.decimal(policy.retainedTrustOnInterrupt()); out.writeBoolean(policy.quickTamingEnabled()); out.writeInt(policy.quickTamingUnlocksAfterSpeciesTamings()); out.writeBoolean(policy.reactionTimerEnabled());
    }
    private static ServerConfig.Taming policy(Reader in) throws IOException {
        return new ServerConfig.Taming(in.flag(), in.flag(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.decimal(), in.flag(), in.readInt(), in.flag());
    }
    static ImmutableBytes slot(UUID candidate, UUID session) { return encode(REF, out -> { out.uuid(candidate); out.uuid(session); }); }
    static UUID slot(ImmutableBytes payload, UUID expectedCandidate) {
        return decode(payload, REF, in -> { if (!expectedCandidate.equals(in.uuid())) throw new IllegalArgumentException("Session slot mismatch"); return in.uuid(); });
    }
}
