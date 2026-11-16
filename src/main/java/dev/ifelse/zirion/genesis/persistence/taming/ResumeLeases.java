package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.persistence.*;
import java.util.*;
import java.util.concurrent.*;
import static dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

/** Private durable fences. A lease is not persisted proof of rights, a native controller or an adopt. */
final class ResumeLeases {
    static final RulesetVersion FORMAT=new RulesetVersion(ContentId.parse("genesis:taming_resume_lease"),1);
    static final RulesetVersion RUNTIME=new RulesetVersion(ContentId.parse("genesis:storage_runtime"),1);
    private static final int LEASE_MAGIC=0x4c454153, RUNTIME_MAGIC=0x424f4f54;
    enum Phase { PENDING, ACTIVE, RELEASED }
    record Data(UUID epoch,UUID claim,UUID session,UUID candidate,UUID actor,Phase phase) {}
    static Key key(UUID session){return new Key(FORMAT.id(),session);}
    static Key runtimeKey(StateLedger ledger){return new Key(RUNTIME.id(),ledger.storeId());}
    static ImmutableBytes runtime(UUID epoch){return SnapshotBinary.encode(RUNTIME_MAGIC,out->out.uuid(epoch));}
    static UUID runtime(Row row){check(row,RUNTIME);return SnapshotBinary.decode(row.payload(),RUNTIME_MAGIC,in->in.uuid());}
    static ImmutableBytes bytes(Data value){return SnapshotBinary.encode(LEASE_MAGIC,out->{out.uuid(value.epoch());out.uuid(value.claim());out.uuid(value.session());out.uuid(value.candidate());out.uuid(value.actor());out.text(value.phase().name());});}
    static Data data(Row row){check(row,FORMAT);var value=SnapshotBinary.decode(row.payload(),LEASE_MAGIC,in->new Data(in.uuid(),in.uuid(),in.uuid(),in.uuid(),in.uuid(),Phase.valueOf(in.text())));if(!row.key().equals(key(value.session())))throw new IllegalArgumentException("Lease key differs");return value;}
    static void check(Row row,RulesetVersion expected){if(!row.format().equals(expected)||row.npc().isPresent()||row.version().activationEpoch()!=0)throw new IllegalArgumentException("Unsupported resume fence");}
    static Change fence(Row row){return new Change(row.key(),Optional.of(row.version()),0,row.format(),row.payload(),Optional.empty());}
    static CompletableFuture<UUID> boot(StateLedger ledger,Executor executor){
        UUID epoch=UUID.randomUUID();var key=runtimeKey(ledger);
        return ledger.read(key).thenComposeAsync(prior->{
            prior.ifPresent(ResumeLeases::runtime);
            var change=new Change(key,prior.map(Row::version),0,RUNTIME,runtime(epoch),Optional.empty());
            var op=new OperationKey(epoch,ledger.storeId(),ContentId.parse("genesis:open_storage_runtime"),runtime(epoch));
            return ledger.commit(new Commit(op,List.of(change),List.of(),runtime(epoch))).thenApply(receipt->epoch);
        },executor);
    }
}
