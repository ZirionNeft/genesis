package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class WildOriginStorageTest {
    @TempDir Path directory;
    SqliteLedger create() throws Exception { return await(SqliteLedger.create(directory.resolve("origins.db"),STORE,BUNDLE.defaults().storage().sqlite(),TIMEOUT)); }
    SqliteLedger reopen() throws Exception { return await(SqliteLedger.open(directory.resolve("origins.db"),STORE,BUNDLE.defaults().storage().sqlite(),TIMEOUT)); }
    static TamingRepository repo(SqliteLedger ledger){return new TamingRepository(ledger,ForkJoinPool.commonPool());}
    static WildOriginRecord birth(){return new WildOriginRecord(NPC,"Wolf_Black","test_world_population",CLOCK,"a".repeat(64));}
    @Test void unknownOriginsStayUnknownAndRecordingDoesNotReserveTheCandidateNpcBinding() throws Exception {
        var ledger=create();var repo=repo(ledger);
        assertTrue(await(repo.loadWildOrigin(NPC)).isEmpty());assertTrue(await(ledger.findNpc(NPC)).isEmpty());
        assertEquals(birth(),await(repo.recordWildOrigin(birth())));assertTrue(await(ledger.findNpc(NPC)).isEmpty());
        var candidate=await(repo.observe(UUID.randomUUID(),ACTOR,NPC,WOLF,TamingStoreFixtures::candidate));
        assertEquals(CANDIDATE,candidate.snapshot().candidate().candidateId());assertEquals(birth(),await(repo.loadWildOrigin(NPC)).orElseThrow());
        assertTrue(await(ledger.pending(10)).isEmpty());await(ledger.closeAsync());
    }
    @Test void concurrentDuplicatesAndRestartKeepOneImmutableBirth() throws Exception {
        var left=create();var right=reopen();var a=repo(left);var b=repo(right);
        var first=a.recordWildOrigin(birth());var second=b.recordWildOrigin(birth());assertEquals(await(first),await(second));
        await(left.closeAsync());await(right.closeAsync());var reopened=reopen();
        assertEquals(birth(),await(repo(reopened).loadWildOrigin(NPC)).orElseThrow());await(reopened.closeAsync());
    }
    @Test void conflictingRoleConfigTimeOrSourceNeverReplacesAnExistingBirth() throws Exception {
        var ledger=create();var repo=repo(ledger);var original=birth();await(repo.recordWildOrigin(original));
        for(var value:List.of(new WildOriginRecord(NPC,"Fox",original.spawnConfig(),CLOCK,original.sourceSha256()),
                new WildOriginRecord(NPC,original.spawnRole(),"other",CLOCK,original.sourceSha256()),
                new WildOriginRecord(NPC,original.spawnRole(),original.spawnConfig(),CLOCK.plusSeconds(1),original.sourceSha256()),
                new WildOriginRecord(NPC,original.spawnRole(),original.spawnConfig(),CLOCK,"b".repeat(64)))) {
            assertThrows(ExecutionException.class,()->await(repo.recordWildOrigin(value)));
            assertEquals(original,await(repo.loadWildOrigin(NPC)).orElseThrow());
        }
        await(ledger.closeAsync());
    }
    @Test void birthRequiresBoundedExplicitIdentityAndSource() {
        assertThrows(IllegalArgumentException.class,()->new WildOriginRecord(NPC," ","config",CLOCK,"a".repeat(64)));
        assertThrows(IllegalArgumentException.class,()->new WildOriginRecord(NPC,"Wolf_Black","x".repeat(257),CLOCK,"a".repeat(64)));
        assertThrows(IllegalArgumentException.class,()->new WildOriginRecord(NPC,"Wolf_Black","config",CLOCK,"unknown"));
    }
    @Test void concurrentConflictingBirthsHaveOneWinnerAndNeverOverwriteTheWinner() throws Exception {
        var left=create();var right=reopen();var original=birth();var other=new WildOriginRecord(NPC,"Fox",original.spawnConfig(),CLOCK,original.sourceSha256());
        var futures=List.of(repo(left).recordWildOrigin(original),repo(right).recordWildOrigin(other));var wins=new ArrayList<WildOriginRecord>();
        for(var future:futures) {
            try{wins.add(await(future));}catch(ExecutionException conflict){}
        }
        assertEquals(1,wins.size());assertEquals(wins.getFirst(),await(repo(left).loadWildOrigin(NPC)).orElseThrow());
        await(left.closeAsync());await(right.closeAsync());
    }
    @Test void unsupportedStoredEnvelopeIsPreservedAndCannotBeReplacedByAnotherCreation() throws Exception {
        var ledger=create();var repo=repo(ledger);await(repo.recordWildOrigin(birth()));
        var key=new dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key(dev.ifelse.zirion.genesis.core.genetics.ContentId.parse("genesis:wild_origin"),
                UUID.nameUUIDFromBytes(SnapshotBinary.encode(0x4f524944,out->out.npc(NPC)).copy()));
        var row=await(ledger.read(key)).orElseThrow();var future=new dev.ifelse.zirion.genesis.core.genetics.RulesetVersion(row.format().id(),99);
        await(ledger.commit(new dev.ifelse.zirion.genesis.core.persistence.StateLedger.Commit(
                new dev.ifelse.zirion.genesis.core.persistence.StateLedger.OperationKey(UUID.randomUUID(),STORE,dev.ifelse.zirion.genesis.core.genetics.ContentId.parse("test:future_origin"),row.payload()),
                List.of(new dev.ifelse.zirion.genesis.core.persistence.StateLedger.Change(key,Optional.of(row.version()),0,future,row.payload(),Optional.empty())),List.of(),row.payload())));
        assertThrows(ExecutionException.class,()->await(repo.loadWildOrigin(NPC)));assertThrows(ExecutionException.class,()->await(repo.recordWildOrigin(birth())));
        assertEquals(row.payload(),await(ledger.read(key)).orElseThrow().payload());await(ledger.closeAsync());
    }
    @Test void originAccountingPreservesExistingCandidateGenomeAndSessionProgress() throws Exception {
        var ledger=create();var repo=repo(ledger);
        await(repo.observe(UUID.randomUUID(),ACTOR,NPC,WOLF,TamingStoreFixtures::candidate));
        var initial=await(repo.begin(UUID.randomUUID(),session(candidate())));
        var saved=await(repo.save(UUID.randomUUID(),ACTOR,initial.version(),turn(initial.snapshot(),dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId.OFFER_FOOD,1)));
        var candidate=await(repo.loadCandidate(CANDIDATE)).orElseThrow();var before=TamingSnapshots.candidate(candidate.snapshot());
        await(repo.recordWildOrigin(birth()));var after=await(repo.loadCandidate(CANDIDATE)).orElseThrow();
        assertEquals(candidate.version(),after.version());assertEquals(before,TamingSnapshots.candidate(after.snapshot()));
        assertEquals(saved,await(repo.currentSession(CANDIDATE)).orElseThrow());await(ledger.closeAsync());
    }
}
