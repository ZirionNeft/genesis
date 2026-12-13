package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.persistence.*;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

/** Private typed storage, not a contact/action endpoint. Caller still owns admission, items and ECS reconciliation. */
public final class TamingRepository {
    public record StoredCandidate(Version version, CandidateSnapshot snapshot) {}
    public record StoredSession(Version version, TamingSessionSnapshot snapshot) {
        public boolean requiresFreshAdmission() { return true; }
    }
    private record DecodedCandidate(ImmutableBytes payload, CandidateSnapshot snapshot, String pin) {}
    private record CandidateRow(Row row, DecodedCandidate decoded) {
        CandidateSnapshot snapshot() { return decoded.snapshot(); }
        StoredCandidate stored() { return new StoredCandidate(row.version(), snapshot()); }
        ImmutableBytes encodeSession(TamingSessionSnapshot session) {
            return TamingSnapshots.session(session, snapshot(), decoded.pin());
        }
        TamingSessionSnapshot decodeSession(ImmutableBytes payload) {
            return TamingSnapshots.session(payload, snapshot(), decoded.pin());
        }
    }
    private static final int CANDIDATE_CACHE_SIZE = 16;
    private static final int CACHEABLE_CANDIDATE_BYTES = 512 * 1024;
    private static final ContentId CANDIDATES = id("wild_candidate"), SESSIONS = id("taming_session"), SLOTS = id("taming_session_slot");
    private final UUID runtimeEpoch;
    private final Set<UUID> startedHere = ConcurrentHashMap.newKeySet();
    private final StateLedger ledger;
    private final Executor codecExecutor;
    private final Map<Key, DecodedCandidate> decodedCandidates = new LinkedHashMap<>(16, 0.75f, true);
    public TamingRepository(StateLedger ledger, Executor codecExecutor) { this(ledger,codecExecutor,null); }
    private TamingRepository(StateLedger ledger,Executor executor,UUID epoch){this.ledger=Objects.requireNonNull(ledger);this.codecExecutor=Objects.requireNonNull(executor);this.runtimeEpoch=epoch;}
    /** Called once by the OS-lock-owning StorageRuntime, never per request or from a client payload. */
    public static CompletableFuture<TamingRepository> openRuntime(StateLedger ledger,Executor executor){
        return ResumeLeases.boot(ledger,executor).thenApply(epoch->new TamingRepository(ledger,executor,epoch));
    }
    public boolean managedRuntime(){return runtimeEpoch!=null;}
    private static ContentId id(String value) { return ContentId.parse("genesis:" + value); }
    private static final RulesetVersion CLOSED_CANDIDATE = new RulesetVersion(id("closed_wild_candidate"), 1);
    private static final RulesetVersion WILD_ORIGIN = new RulesetVersion(id("wild_origin"), 1);
    private static Key originKey(NpcIdentity npc) {
        var bytes = SnapshotBinary.encode(0x4f524944, out -> out.npc(npc));
        return new Key(WILD_ORIGIN.id(), UUID.nameUUIDFromBytes(bytes.copy()));
    }
    private static ImmutableBytes originBytes(WildOriginRecord value) {
        return SnapshotBinary.encode(0x4f524947, out -> { out.npc(value.npc()); out.text(value.spawnRole());
            out.text(value.spawnConfig()); out.instant(value.spawnInstant()); out.text(value.sourceSha256()); });
    }
    private static WildOriginRecord origin(Row row, NpcIdentity npc) {
        format(row, WILD_ORIGIN, false);
        var value = SnapshotBinary.decode(row.payload(), 0x4f524947, in -> new WildOriginRecord(in.npc(), in.text(), in.text(), in.instant(), in.text()));
        if (!value.npc().equals(npc) || !row.key().equals(originKey(npc))) throw new IllegalArgumentException("Origin identity differs");
        return value;
    }
    public CompletableFuture<Optional<WildOriginRecord>> loadWildOrigin(NpcIdentity npc) {
        return ledger.read(originKey(npc)).thenApplyAsync(found -> found.map(row -> origin(row, npc)), codecExecutor);
    }
    /** Trusted server storage primitive. Only the private native observer publishes these as authority facts. */
    public CompletableFuture<WildOriginRecord> recordWildOrigin(WildOriginRecord birth) {
        var key = originKey(birth.npc()); var bytes = originBytes(birth);
        return loadWildOrigin(birth.npc()).thenComposeAsync(found -> {
            if (found.isPresent()) {
                if (!found.get().equals(birth)) throw new IllegalStateException("Immutable birth evidence conflicts");
                return CompletableFuture.completedFuture(found.get());
            }
            var operation = new OperationKey(key.id(), ledger.storeId(), id("record_wild_origin"), bytes);
            return commit(new Commit(operation, List.of(new Change(key, Optional.empty(), 0, WILD_ORIGIN, bytes, Optional.empty())), List.of(), bytes))
                    .thenCompose(receipt -> loadWildOrigin(birth.npc()).thenApply(Optional::orElseThrow));
        }, codecExecutor);
    }
    private static final RulesetVersion NPC_CONTROL = new RulesetVersion(id("npc_control"), 1);
    private static final RulesetVersion CONTROL_ROLE = new RulesetVersion(id("npc_control_role"), 1);
    private static final RulesetVersion NPC_RELEASED = new RulesetVersion(id("npc_control_released"), 1);
    private static final RulesetVersion CONTROL_EVENT = new RulesetVersion(id("npc_control_transition"), 1);
    private static final ContentId ADOPTED = id("npc_adopted"), RELEASED = id("npc_released");

    public record ControlReceipt(UUID operationId, NpcIdentity npc, Version version, Optional<UUID> owner) {}
    public record StoredNpcControl(UUID storeId, Version version, NpcControlRecord claim) {}
    public record NpcControlState(UUID storeId, Version version, NpcIdentity npc, Optional<NpcControlRecord> claim,
                                  Optional<ControlRoleBinding> roleBinding, boolean roleInstalled) {}

    private static final RulesetVersion PET_NAME = new RulesetVersion(id("pet_name"), 1);
    public static final Duration PET_RENAME_SENSITIVITY = Duration.ofMinutes(10);
    private static final int NAME_DATA = 0x504e414d;
    private static final int NAME_REQUEST = 0x504e524e;

    public record StoredPetName(Version version, String name, Instant changedAt, boolean offended) {}
    public record PetRename(Optional<StoredPetName> name, boolean changed) {}

    private static Key petNameKey(UUID creature) { return new Key(PET_NAME.id(), creature); }

    public static String normalizePetName(String raw) {
        if (Objects.requireNonNull(raw).length() > 96) throw new IllegalArgumentException("Invalid pet name");
        var name = Normalizer.normalize(raw, Normalizer.Form.NFC).strip();
        if (name.codePointCount(0, name.length()) > 24 || name.codePoints().anyMatch(TamingRepository::invisibleNameCharacter)) {
            throw new IllegalArgumentException("Invalid pet name");
        }
        return name;
    }

    private static boolean invisibleNameCharacter(int value) {
        return switch (Character.getType(value)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE,
                 Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true;
            default -> false;
        };
    }

    public CompletableFuture<Optional<StoredPetName>> loadPetName(UUID creature) {
        return ledger.read(petNameKey(creature)).thenApplyAsync(row -> row.map(TamingRepository::readPetName), codecExecutor);
    }

    public CompletableFuture<Optional<StoredPetName>> loadPetName(NpcIdentity npc) {
        return ledger.findNpc(npc).thenCompose(row -> row.isPresent() ? loadPetName(row.orElseThrow().key().id())
                : CompletableFuture.completedFuture(Optional.empty()));
    }

    /** The name is its own revisioned record so renaming cannot supersede the control projection. */
    public CompletableFuture<PetRename> renamePet(UUID operationId, UUID actor, NpcControlState control,
                                                   StoredCandidate candidate, String rawName, Instant now) {
        var subject = candidate.snapshot().candidate();
        if (!subject.npc().equals(control.npc()) || !ledger.storeId().equals(control.storeId())
                || !candidate.snapshot().extensions().isEmpty()) throw new IllegalArgumentException("Pet identity differs");
        var name = normalizePetName(rawName);
        var key = petNameKey(subject.candidateId());
        var guards = new HashMap<>(ownerPrecondition(control, actor));
        guards.put(candidateKey(subject.candidateId()), candidate.version());
        var intent = SnapshotBinary.encode(NAME_REQUEST, out -> {
            out.uuid(subject.candidateId());
            out.writeLong(control.version().revision());
            out.writeLong(control.version().activationEpoch());
            out.text(name);
        });
        var operation = new OperationKey(operationId, actor, id("rename_pet"), intent);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return CompletableFuture.completedFuture(petRename(key, prior.orElseThrow(), false));
            return loadPetName(subject.candidateId()).thenCompose(current -> {
                if (current.map(StoredPetName::name).orElse("").equals(name)) {
                    return CompletableFuture.completedFuture(new PetRename(current, false));
                }
                boolean offended = current.filter(saved -> now.isBefore(saved.changedAt().plus(PET_RENAME_SENSITIVITY))).isPresent();
                var bytes = SnapshotBinary.encode(NAME_DATA, out -> {
                    out.text(name);
                    out.instant(now);
                    out.writeBoolean(offended);
                });
                var change = new Change(key, current.map(StoredPetName::version), 0, PET_NAME, bytes, Optional.empty());
                return commit(new Commit(operation, List.of(change), List.of(), bytes, guards))
                        .thenApply(receipt -> petRename(key, receipt, true));
            });
        }, codecExecutor);
    }

    private static StoredPetName readPetName(Row row) {
        format(row, PET_NAME, false);
        return decodePetName(row.version(), row.payload());
    }

    private static PetRename petRename(Key key, Receipt receipt, boolean changed) {
        return new PetRename(Optional.of(decodePetName(Objects.requireNonNull(receipt.versions().get(key)), receipt.result())), changed);
    }

    private static StoredPetName decodePetName(Version version, ImmutableBytes payload) {
        return SnapshotBinary.decode(payload, NAME_DATA, in -> new StoredPetName(version, normalizePetName(in.text()), in.instant(), in.flag()));
    }

    /** Read-only ownership precondition for a knowledge commit on an already adopted creature. */
    public static Map<Key, Version> ownerPrecondition(NpcControlState state, UUID actor) {
        var claim = state.claim().orElseThrow();
        if (!state.roleInstalled() || !claim.npc().equals(state.npc()) || !claim.owner().equals(Optional.of(actor))
                || !claim.controller().equals(dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy.GENESIS_CONTROLLER))
            throw new IllegalArgumentException("Installed Genesis ownership required");
        return Map.of(controlKey(state.npc()), state.version());
    }

    private static Key controlKey(NpcIdentity npc) {
        var identity = SnapshotBinary.encode(0x4e434944, out -> out.npc(npc));
        return new Key(NPC_CONTROL.id(), UUID.nameUUIDFromBytes(identity.copy()));
    }

    public CompletableFuture<Optional<StoredNpcControl>> loadNpcControl(NpcIdentity npc) {
        return loadNpcControlState(npc).thenApply(found -> found.flatMap(state ->
                state.claim().map(claim -> new StoredNpcControl(state.storeId(), state.version(), claim))));
    }

    public CompletableFuture<Optional<NpcControlState>> loadNpcControlState(NpcIdentity npc) {
        var key = controlKey(npc);
        return ledger.read(key).thenComposeAsync(found -> {
            if (found.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            return ledger.read(bindingKey(npc)).thenCompose(binding -> roleInstalled(npc, binding).thenApply(installed -> found.map(row -> {
                var roles = binding.map(value -> decodeBinding(value, npc));
                if (!row.key().equals(key)) throw new IllegalArgumentException("Control key differs");
                if (row.format().equals(NPC_RELEASED)) {
                    format(row, NPC_RELEASED, false);
                    if (!SnapshotBinary.decode(row.payload(), 0x4e524c53, SnapshotBinary.Reader::npc).equals(npc))
                        throw new IllegalArgumentException("Released NPC identity differs");
                    return new NpcControlState(ledger.storeId(), row.version(), npc, Optional.empty(), roles, installed);
                }
                return new NpcControlState(ledger.storeId(), row.version(), npc, Optional.of(decodeControl(row, npc).claim()), roles, installed);
            })));
        }, codecExecutor);
    }

    private static Key bindingKey(NpcIdentity npc) { return new Key(CONTROL_ROLE.id(), controlKey(npc).id()); }
    private static ControlRoleBinding decodeBinding(Row row, NpcIdentity npc) {
        format(row, CONTROL_ROLE, false);
        return SnapshotBinary.decode(row.payload(), 0x4e524f4c, in -> {
            if (!row.key().equals(bindingKey(npc)) || !in.npc().equals(npc))
                throw new IllegalArgumentException("NPC role binding identity differs");
            var binding = NpcTamingCatalog.bundled().forId(in.text());
            if (binding == null) throw new IllegalArgumentException("Unknown NPC role binding");
            return binding;
        });
    }

    private static ImmutableBytes encodeBinding(NpcIdentity npc, ControlRoleBinding binding) {
        if (!binding.equals(NpcTamingCatalog.bundled().forId(binding.storageId())))
            throw new IllegalArgumentException("Unregistered NPC role binding");
        return SnapshotBinary.encode(0x4e524f4c, out -> { out.npc(npc); out.text(binding.storageId()); });
    }

    private static Key installationKey(NpcIdentity npc) { return new Key(id("npc_role_installed"), controlKey(npc).id()); }

    private CompletableFuture<Boolean> roleInstalled(NpcIdentity npc, Optional<Row> binding) {
        if (binding.isEmpty()) return CompletableFuture.completedFuture(false);
        return ledger.read(installationKey(npc)).thenApply(found -> found.map(installed -> {
            format(installed, CONTROL_ROLE, false);
            if (!installed.payload().equals(binding.orElseThrow().payload()))
                throw new IllegalStateException("Role installation does not match binding");
            return true;
        }).orElse(false));
    }

    /** Called only after the registered live NPC has the verified Genesis role. */
    public CompletableFuture<Boolean> confirmRoleInstalled(NpcControlState state) {
        if (state.roleInstalled() || state.roleBinding().isEmpty() || state.claim().isEmpty())
            return CompletableFuture.completedFuture(true);
        var npc = state.npc();
        return ledger.read(bindingKey(npc)).thenCompose(raw -> {
            var binding = raw.orElseThrow();
            if (!state.storeId().equals(ledger.storeId()) || !decodeBinding(binding, npc).equals(state.roleBinding().orElseThrow()))
                throw new IllegalStateException("Role installation scope differs");
            var key = installationKey(npc);
            return roleInstalled(npc, raw).thenCompose(installed -> {
                if (installed) return CompletableFuture.completedFuture(true);
                var operation = new OperationKey(key.id(), ledger.storeId(), key.kind(), binding.payload());
                var change = new Change(key, Optional.empty(), 0, CONTROL_ROLE, binding.payload(), Optional.empty());
                return commit(new Commit(operation, List.of(change), List.of(), binding.payload())).thenApply(receipt -> true);
            });
        });
    }

    private StoredNpcControl decodeControl(Row row, NpcIdentity npc) {
        format(row, NPC_CONTROL, false);
        var claim = SnapshotBinary.decode(row.payload(), 0x4e434c4d, in -> new NpcControlRecord(
                in.npc(), in.flag() ? Optional.of(in.uuid()) : Optional.empty(), in.id()));
        if (!row.key().equals(controlKey(npc)) || !claim.npc().equals(npc)) throw new IllegalArgumentException("Control identity differs");
        return new StoredNpcControl(ledger.storeId(), row.version(), claim);
    }

    private static ImmutableBytes controlBytes(NpcControlRecord claim) {
        return SnapshotBinary.encode(0x4e434c4d, out -> {
            out.npc(claim.npc());
            out.writeBoolean(claim.owner().isPresent());
            if (claim.owner().isPresent()) out.uuid(claim.owner().orElseThrow());
            out.id(claim.controller());
        });
    }

    /** Internal create-only registry import. */
    public CompletableFuture<StoredNpcControl> recordNpcControl(NpcControlRecord claim) {
        var key = controlKey(claim.npc());
        var bytes = controlBytes(claim);
        return loadNpcControl(claim.npc()).thenComposeAsync(found -> {
            if (found.isPresent()) {
                if (!found.get().claim().equals(claim)) throw new IllegalStateException("NPC control claim conflicts");
                return CompletableFuture.completedFuture(found.get());
            }
            var operation = new OperationKey(key.id(), ledger.storeId(), id("record_npc_control"), bytes);
            var change = new Change(key, Optional.empty(), 0, NPC_CONTROL, bytes, Optional.empty());
            return commit(new Commit(operation, List.of(change), List.of(), bytes))
                    .thenCompose(receipt -> loadNpcControl(claim.npc()).thenApply(Optional::orElseThrow));
        }, codecExecutor);
    }

    private static OperationKey adoptionOperation(UUID operation, UUID actor, NpcIdentity npc, UUID session, Version expected) {
        return new OperationKey(operation, actor, ADOPTED, SnapshotBinary.encode(0x4e414450, out -> {
            out.npc(npc); out.uuid(session); out.writeLong(expected.revision()); out.writeLong(expected.activationEpoch());
        }));
    }

    public CompletableFuture<Optional<ControlReceipt>> adoptionReceipt(UUID operation, UUID actor, NpcIdentity npc, UUID session, Version expected) {
        return ledger.lookup(adoptionOperation(operation, actor, npc, session, expected))
                .thenApply(found -> found.map(receipt -> controlReceipt(receipt, npc, Optional.of(actor))));
    }

    /** Trusted commit after fresh live admission. The terminal session alone grants no permission. */
    public CompletableFuture<ControlReceipt> commitAdoption(UUID operation, UUID actor, NpcIdentity npc, UUID session, Version expected) {
        return commitAdoption(operation, actor, npc, session, expected, Optional.empty());
    }

    public CompletableFuture<ControlReceipt> commitAdoption(UUID operation, UUID actor, NpcIdentity npc, UUID session, Version expected,
                                                            Optional<ControlRoleBinding> roleBinding) {
        Objects.requireNonNull(roleBinding);
        var key = adoptionOperation(operation, actor, npc, session, expected);
        return ledger.lookup(key).thenComposeAsync(prior -> {
            if (prior.isPresent()) return CompletableFuture.completedFuture(controlReceipt(prior.orElseThrow(), npc, Optional.of(actor)));
            return ledger.read(sessionKey(session)).thenCompose(raw -> {
                var row = raw.orElseThrow(() -> new IllegalArgumentException("Session missing"));
                format(row, TamingSnapshots.SESSION, false);
                if (!row.version().equals(expected)) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                return requiredLiveCandidate(sessionCandidate(row.payload())).thenCompose(candidate -> {
                    var snapshot = candidate.decodeSession(row.payload());
                    known(candidate.snapshot(), snapshot);
                    if (!snapshot.sessionId().equals(session) || !snapshot.actorId().equals(actor)
                            || !candidate.snapshot().candidate().npc().equals(npc)
                            || snapshot.state().outcome() != TamingResolver.Outcome.SUCCEEDED)
                        throw new IllegalStateException("No successful session for this actor and NPC");
                    return ledger.read(slotKey(snapshot.candidateId())).thenCompose(slotRow -> {
                        var slot = slotRow.orElseThrow();
                        format(slot, TamingSnapshots.SLOT, false);
                        if (!TamingSnapshots.slot(slot.payload(), snapshot.candidateId()).equals(session)) throw new IllegalStateException("Session superseded");
                        var payload = controlBytes(new NpcControlRecord(npc, Optional.of(actor),
                                dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy.GENESIS_CONTROLLER));
                        var control = new Change(controlKey(npc), Optional.empty(), 0, NPC_CONTROL, payload, Optional.empty());
                        var changes = new ArrayList<>(List.of(candidateFence(candidate), ResumeLeases.fence(row),
                                ResumeLeases.fence(slot), control));
                        roleBinding.ifPresent(binding -> {
                            if (!binding.observation().founder().equals(candidate.snapshot().candidate().founder()))
                                throw new IllegalArgumentException("NPC role binding does not match the founder");
                            var bytes = encodeBinding(npc, binding);
                            changes.add(new Change(bindingKey(npc), Optional.empty(), 0, CONTROL_ROLE, bytes, Optional.empty()));
                        });
                        return ledger.read(controlKey(npc)).thenCompose(existing -> {
                            if (existing.isEmpty()) return controlCommit(key, npc, Optional.of(actor), changes);
                            var released = existing.orElseThrow();
                            if (roleBinding.isPresent() || !released.format().equals(NPC_RELEASED))
                                throw new IllegalStateException("NPC already claimed");
                            return ledger.read(retamingKey(session)).thenCompose(ticket -> {
                                var attempt = ticket.orElseThrow(() -> new IllegalStateException("Fresh retaming attempt required"));
                                format(attempt, RETAMING, false);
                                if (!attempt.payload().equals(retamingScope(npc, released.version())))
                                    throw new IllegalStateException("Release revision differs");
                                changes.set(3, new Change(controlKey(npc), Optional.of(released.version()), 0,
                                        NPC_CONTROL, payload, Optional.empty()));
                                return controlCommit(key, npc, Optional.of(actor), changes);
                            });
                        });
                    });
                });
            });
        }, codecExecutor).exceptionallyCompose(failure -> ledger.lookup(key).thenCompose(prior ->
                prior.isPresent() ? CompletableFuture.completedFuture(controlReceipt(prior.orElseThrow(), npc, Optional.of(actor)))
                        : CompletableFuture.failedFuture(cause(failure))));
    }

    /** Releases only Genesis's own claim for the exact owner and revision. It retains a tombstone. */
    public CompletableFuture<ControlReceipt> releaseNpc(UUID operation, UUID actor, NpcIdentity npc, Version expected) {
        var key = new OperationKey(operation, actor, RELEASED, SnapshotBinary.encode(0x4e524551, out -> {
            out.npc(npc); out.writeLong(expected.revision()); out.writeLong(expected.activationEpoch());
        }));
        return ledger.lookup(key).thenComposeAsync(prior -> {
            if (prior.isPresent()) return CompletableFuture.completedFuture(controlReceipt(prior.orElseThrow(), npc, Optional.empty()));
            return ledger.read(controlKey(npc)).thenCompose(raw -> {
                var row = raw.orElseThrow(() -> new IllegalStateException("NPC control missing"));
                if (!row.version().equals(expected)) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                var current = decodeControl(row, npc);
                if (!current.claim().owner().equals(Optional.of(actor)) || !current.claim().controller()
                        .equals(dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy.GENESIS_CONTROLLER))
                    throw new IllegalStateException("Only the owner can release Genesis control");
                var payload = SnapshotBinary.encode(0x4e524c53, out -> out.npc(npc));
                var change = new Change(row.key(), Optional.of(expected), 0, NPC_RELEASED, payload, Optional.empty());
                return ledger.read(bindingKey(npc)).thenCompose(binding -> roleInstalled(npc, binding).thenCompose(installed -> {
                    if (binding.isPresent() && !installed) throw new IllegalStateException("Genesis role installation is pending");
                    return controlCommit(key, npc, Optional.empty(), List.of(change));
                }));
            });
        }, codecExecutor);
    }

    private CompletableFuture<ControlReceipt> controlCommit(OperationKey operation, NpcIdentity npc, Optional<UUID> owner,
                                                              List<Change> changes) {
        var effects = SnapshotBinary.encode(0x4e434556, out -> {
            out.npc(npc); out.writeBoolean(owner.isPresent());
            if (owner.isPresent()) out.uuid(owner.orElseThrow());
        });
        var event = new Event(operation.id(), operation.action(), CONTROL_EVENT, effects);
        return commit(new Commit(operation, changes, List.of(event), effects)).thenApply(receipt -> controlReceipt(receipt, npc, owner));
    }

    private static ControlReceipt controlReceipt(Receipt receipt, NpcIdentity npc, Optional<UUID> owner) {
        SnapshotBinary.decode(receipt.result(), 0x4e434556, in -> {
            if (!in.npc().equals(npc) || !(in.flag() ? Optional.of(in.uuid()) : Optional.empty()).equals(owner))
                throw new IllegalArgumentException("Control receipt scope differs");
            return true;
        });
        var version = Objects.requireNonNull(receipt.versions().get(controlKey(npc)), "Control receipt version missing");
        return new ControlReceipt(receipt.operationId(), npc, version, owner);
    }

    public record ControlDelivery(long sequence, UUID event, NpcIdentity npc) {}

    public CompletableFuture<List<Pending>> pendingControl(long cursor, int limit) {
        return ledger.pendingAfter(cursor, Set.of(ADOPTED, RELEASED), limit);
    }

    public static ControlDelivery controlDelivery(Pending pending) {
        var event = pending.event();
        if (!event.format().equals(CONTROL_EVENT) || !event.id().equals(pending.operationId())
                || !(ADOPTED.equals(event.topic()) || RELEASED.equals(event.topic()))) {
            throw new IllegalArgumentException("Unsupported control event");
        }
        return SnapshotBinary.decode(event.payload(), 0x4e434556, in -> {
            var npc = in.npc();
            boolean owned = in.flag();
            if (owned) in.uuid();
            if (owned != ADOPTED.equals(event.topic())) throw new IllegalArgumentException("Control event topic differs");
            return new ControlDelivery(pending.sequence(), event.id(), npc);
        });
    }

    public CompletableFuture<Boolean> acknowledgeControl(ControlDelivery delivery) {
        return ledger.acknowledge(delivery.event());
    }

    static Key candidateKey(UUID value) { return new Key(CANDIDATES, value); }
    private static Key sessionKey(UUID value) { return new Key(SESSIONS, value); }
    private static Key slotKey(UUID value) { return new Key(SLOTS, value); }
    private static void format(Row row, RulesetVersion format, boolean bound) {
        if (!row.format().equals(format) || row.version().activationEpoch() != 0 || row.npc().isPresent() != bound) throw new IllegalArgumentException("Unsupported typed record envelope");
    }
    private CandidateRow candidate(Row row) {
        format(row, row.format().equals(CLOSED_CANDIDATE) ? CLOSED_CANDIDATE : TamingSnapshots.CANDIDATE, true);
        DecodedCandidate cached;
        synchronized (decodedCandidates) { cached = decodedCandidates.get(row.key()); }
        // The ledger is still read for every operation. Only reuse data decoded from these exact bytes.
        if (cached == null || !cached.payload().equals(row.payload())) {
            var snapshot = TamingSnapshots.candidate(row.payload());
            cached = new DecodedCandidate(row.payload(), snapshot, TamingSnapshots.candidateHash(snapshot));
        }
        var value = cached.snapshot().candidate();
        if (!row.key().equals(candidateKey(value.candidateId())) || !row.npc().orElseThrow().equals(value.npc()))
            throw new IllegalArgumentException("Candidate row identity differs");
        if (cached.payload().size() <= CACHEABLE_CANDIDATE_BYTES) {
            synchronized (decodedCandidates) {
                decodedCandidates.put(row.key(), cached);
                if (decodedCandidates.size() > CANDIDATE_CACHE_SIZE) decodedCandidates.remove(decodedCandidates.keySet().iterator().next());
            }
        }
        return new CandidateRow(row, cached);
    }
    private CompletableFuture<CandidateRow> requiredCandidate(UUID id) {
        return ledger.read(candidateKey(id)).thenApplyAsync(row -> candidate(row.orElseThrow(() -> new IllegalArgumentException("Candidate missing"))), codecExecutor);
    }
    private static boolean liveCandidate(Row row) {
        return !row.format().equals(CLOSED_CANDIDATE);
    }

    private CandidateRow requireLiveCandidate(Row row) {
        if (!liveCandidate(row)) throw new IllegalStateException("WILD_CANDIDATE_CLOSED");
        return candidate(row);
    }

    private CompletableFuture<CandidateRow> requiredLiveCandidate(UUID id) {
        return ledger.read(candidateKey(id)).thenApplyAsync(row ->
                requireLiveCandidate(row.orElseThrow(() -> new IllegalArgumentException("Candidate missing"))), codecExecutor);
    }

    public CompletableFuture<Optional<StoredCandidate>> findCandidate(NpcIdentity npc) {
        return ledger.findNpc(npc).thenApplyAsync(row ->
                row.filter(TamingRepository::liveCandidate).map(value -> candidate(value).stored()), codecExecutor);
    }

    public CompletableFuture<Optional<StoredCandidate>> loadCandidate(UUID candidateId) {
        return ledger.read(candidateKey(candidateId)).thenApplyAsync(row ->
                row.filter(TamingRepository::liveCandidate).map(value -> candidate(value).stored()), codecExecutor);
    }

    /** Trusted server operation after a positive native death observation. Retains the exact snapshot and UUID binding. */
    public CompletableFuture<Void> closeDeadWildCandidate(NpcIdentity npc) {
        return ledger.findNpc(npc).thenComposeAsync(found -> {
            if (found.isEmpty() || !liveCandidate(found.orElseThrow())) return CompletableFuture.completedFuture(null);
            var row = found.orElseThrow();
            format(row, TamingSnapshots.CANDIDATE, true);
            // Adoption advances this same row. Read ownership after the revision we intend to close.
            return ledger.read(controlKey(npc)).thenCompose(control -> {
                if (control.isPresent()) return CompletableFuture.completedFuture(null);
                var intent = SnapshotBinary.encode(0x57444541, out -> out.npc(npc));
                var operation = new OperationKey(UUID.randomUUID(), ledger.storeId(), CLOSED_CANDIDATE.id(), intent);
                var closed = new Change(row.key(), Optional.of(row.version()), 0, CLOSED_CANDIDATE, row.payload(), row.npc());
                return commit(new Commit(operation, List.of(closed), List.of(), intent)).thenAccept(receipt -> {
                    synchronized (decodedCandidates) { decodedCandidates.remove(row.key()); }
                }).exceptionallyCompose(failure -> {
                    if (cause(failure) instanceof LedgerConflict conflict && conflict.reason() == LedgerConflict.Reason.STALE_VERSION)
                        return closeDeadWildCandidate(npc);
                    return CompletableFuture.failedFuture(cause(failure));
                });
            });
        }, codecExecutor);
    }

    private static final RulesetVersion WILD_OBSERVATION = new RulesetVersion(id("wild_observation"), 1);

    private static ImmutableBytes observationScope(UUID actor, UUID candidate) {
        return SnapshotBinary.encode(0x574f4253, out -> { out.uuid(actor); out.uuid(candidate); });
    }

    private static Key observationKey(ImmutableBytes scope) {
        return new Key(WILD_OBSERVATION.id(), UUID.nameUUIDFromBytes(scope.copy()));
    }

    public CompletableFuture<Boolean> hasObserved(UUID actor, UUID candidate) {
        var scope = observationScope(actor, candidate);
        return ledger.read(observationKey(scope)).thenApply(found -> found.filter(row ->
                row.format().equals(WILD_OBSERVATION) && row.payload().equals(scope)).isPresent());
    }

    /** A wild scan shares the candidate CAS fence used by adoption. */
    public static Map<Key, Version> wildScanPrecondition(StoredCandidate candidate) {
        return Map.of(candidateKey(candidate.snapshot().candidate().candidateId()), candidate.version());
    }

    private CompletableFuture<Receipt> commitObservation(OperationKey operation, UUID candidate,
                                                         List<Change> changes, ImmutableBytes result, Map<Key, Version> preconditions) {
        var scope = observationScope(operation.actor(), candidate);
        var key = observationKey(scope);
        return ledger.read(key).thenCompose(found -> {
            if (found.isPresent()) {
                format(found.orElseThrow(), WILD_OBSERVATION, false);
                if (!found.orElseThrow().payload().equals(scope)) throw new IllegalStateException("Observation scope differs");
                return commit(new Commit(operation, changes, List.of(), result, preconditions));
            }
            var writes = new ArrayList<>(changes);
            writes.add(new Change(key, Optional.empty(), 0, WILD_OBSERVATION, scope, Optional.empty()));
            return commit(new Commit(operation, writes, List.of(), result, preconditions));
        });
    }

    /** Supplier runs only for a missing candidate, off tick. Existing persisted identity wins over new seeds/IDs/policies. */
    public CompletableFuture<StoredCandidate> observe(UUID operationId, UUID actor, NpcIdentity npc, ContentId founder,
                                                        Supplier<CandidateSnapshot> proposal) {
        var request = SnapshotBinary.encode(0x4f425356, out -> { out.npc(npc); out.id(founder); });
        var operation = new OperationKey(operationId, actor, id("observe_candidate"), request);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return observedReceipt(prior.get(), npc, founder);
            return ledger.findNpc(npc).thenComposeAsync(found -> {
                if (found.isPresent()) return rememberObservation(operation, requireLiveCandidate(found.get()), npc, founder);
                var snapshot = Objects.requireNonNull(proposal.get()); var value = snapshot.candidate();
                if (!value.npc().equals(npc) || !value.founder().equals(founder)) throw new IllegalArgumentException("Observation proposal identity differs");
                var bytes = TamingSnapshots.candidate(snapshot);
                var change = new Change(candidateKey(value.candidateId()), Optional.empty(), 0, TamingSnapshots.CANDIDATE, bytes, Optional.of(npc));
                return commitObservation(operation, value.candidateId(), List.of(change), bytes, Map.of())
                        .thenComposeAsync(receipt -> observedReceipt(receipt, npc, founder), codecExecutor)
                        .exceptionallyComposeAsync(failure -> {
                            if (!(cause(failure) instanceof LedgerConflict conflict) || conflict.reason() != LedgerConflict.Reason.NPC_ALREADY_BOUND
                                    && conflict.reason() != LedgerConflict.Reason.STALE_VERSION) return CompletableFuture.failedFuture(cause(failure));
                            // Another first observation may have won; never generate another candidate or overwrite its bytes.
                            return ledger.lookup(operation).thenComposeAsync(done -> {
                                if (done.isPresent()) return observedReceipt(done.get(), npc, founder);
                                return ledger.findNpc(npc).thenComposeAsync(winner -> {
                                    if (winner.isEmpty()) return CompletableFuture.failedFuture(cause(failure));
                                    return rememberObservation(operation, requireLiveCandidate(winner.get()), npc, founder);
                                }, codecExecutor);
                            }, codecExecutor);
                        }, codecExecutor);
            }, codecExecutor);
        }, codecExecutor);
    }
    private CompletableFuture<StoredCandidate> rememberObservation(OperationKey operation, CandidateRow row, NpcIdentity npc, ContentId founder) {
        sameNpc(row.snapshot(), npc, founder);
        return commitObservation(operation, row.snapshot().candidate().candidateId(), List.of(), row.row().payload(),
                Map.of(row.row().key(), row.row().version()))
                .thenComposeAsync(receipt -> observedReceipt(receipt, npc, founder), codecExecutor)
                .exceptionallyComposeAsync(failure -> {
                    if (cause(failure) instanceof LedgerConflict conflict && (conflict.reason() == LedgerConflict.Reason.STALE_VERSION
                            || conflict.reason() == LedgerConflict.Reason.PRECONDITION_CHANGED))
                        return ledger.lookup(operation).thenCompose(prior -> prior.isPresent()
                                ? observedReceipt(prior.orElseThrow(), npc, founder)
                                : ledger.findNpc(npc).thenCompose(current -> rememberObservation(operation,
                                        requireLiveCandidate(current.orElseThrow()), npc, founder)));
                    return CompletableFuture.failedFuture(cause(failure));
                }, codecExecutor);
    }
    private CompletableFuture<StoredCandidate> observedReceipt(Receipt receipt, NpcIdentity npc, ContentId founder) {
        return ledger.findNpc(npc).thenApplyAsync(row -> {
            var current = requireLiveCandidate(row.orElseThrow(() -> new IllegalArgumentException("Candidate missing")));
            sameNpc(current.snapshot(), npc, founder);
            if (!current.row().payload().equals(receipt.result())) throw new IllegalArgumentException("Immutable candidate changed"); return current.stored();
        }, codecExecutor);
    }
    private static void sameNpc(CandidateSnapshot snapshot, NpcIdentity npc, ContentId founder) {
        if (!snapshot.candidate().npc().equals(npc) || !snapshot.candidate().founder().equals(founder)) throw new IllegalArgumentException("Existing candidate identity/species differs");
    }
    private static void known(CandidateSnapshot candidate, TamingSessionSnapshot session) {
        if (!candidate.extensions().isEmpty() || !session.extensions().isEmpty()) throw new IllegalArgumentException("Dependent operation requires unsupported extensions");
    }
    private static final RulesetVersion RETAMING = new RulesetVersion(id("retaming_attempt"), 1);
    private static Key retamingKey(UUID session) { return new Key(RETAMING.id(), session); }

    /** Recover only the current attempt tied to this exact release generation. */
    public CompletableFuture<Boolean> isRetamingAttempt(UUID session, NpcIdentity npc, Version released) {
        return ledger.read(retamingKey(session)).thenApply(row -> row.map(ticket -> {
            format(ticket, RETAMING, false);
            return ticket.payload().equals(retamingScope(npc, released));
        }).orElse(false));
    }

    /** The live caller must hold the qualified contact. Restore write access only to its exact current attempt. */
    public CompletableFuture<StoredSession> attachRetaming(StoredSession session, NpcIdentity npc, Version released, UUID actor) {
        if (!session.snapshot().actorId().equals(actor))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Retaming actor differs"));
        return isRetamingAttempt(session.snapshot().sessionId(), npc, released).thenCompose(bound -> {
            if (!bound) throw new IllegalStateException("Retaming release differs");
            return currentSession(session.snapshot().candidateId()).thenCombine(loadNpcControlState(npc), (current, control) -> {
                if (current.filter(session::equals).isEmpty() || control.filter(value -> value.claim().isEmpty()
                        && value.roleInstalled() && value.version().equals(released)).isEmpty())
                    throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                startedHere.add(session.snapshot().sessionId());
                return session;
            });
        });
    }
    private static ImmutableBytes retamingScope(NpcIdentity npc, Version released) {
        return SnapshotBinary.encode(0x5245544d, out -> {
            out.npc(npc); out.writeLong(released.revision()); out.writeLong(released.activationEpoch());
        });
    }

    /** Internal commit after live admission. Reuses the canonical candidate and retained resolver context. */
    public CompletableFuture<StoredSession> beginRetaming(UUID operationId, UUID actor, NpcIdentity npc, UUID next,
                                                          Version released, Instant now) {
        return beginRetaming(operationId, actor, npc, next, released, now, null);
    }

    public record RetamingRules(long revision, ServerConfig.Taming policy, UUID previous, Version previousVersion) {}

    public CompletableFuture<StoredSession> beginRetaming(UUID operationId, UUID actor, NpcIdentity npc, UUID next,
                                                          Version released, Instant now, RetamingRules live) {
        var request = SnapshotBinary.encode(0x52455451, out -> {
            out.blob(retamingScope(npc, released));
            out.uuid(next);
            if (live != null) {
                out.uuid(live.previous()); out.writeLong(live.previousVersion().revision());
                out.writeLong(live.previousVersion().activationEpoch()); out.writeLong(live.revision());
                TamingSnapshots.policy(out, live.policy());
            }
        });
        var operation = new OperationKey(operationId, actor, id("begin_retaming"), request);
        return findCandidate(npc).thenCompose(found -> requiredLiveCandidate(found.orElseThrow().snapshot().candidate().candidateId()))
                .thenCompose(candidate -> {
                    var candidateId = candidate.snapshot().candidate().candidateId();
                    return ledger.lookup(operation).thenCompose(prior -> {
                        if (prior.isPresent()) return sessionReceipt(prior.orElseThrow(), candidateId, next, actor);
                        return loadNpcControlState(npc).thenCompose(state -> {
                            var current = state.orElseThrow();
                            if (!current.roleInstalled() || current.claim().isPresent() || !released.equals(current.version()))
                                throw new IllegalStateException("Installed and released Genesis creature required");
                            return ledger.read(controlKey(npc)).thenCompose(control -> {
                                var row = control.orElseThrow();
                                format(row, NPC_RELEASED, false);
                                if (!row.version().equals(released)) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                                return ledger.read(slotKey(candidateId)).thenCompose(savedSlot -> {
                                    var slot = savedSlot.orElseThrow();
                                    format(slot, TamingSnapshots.SLOT, false);
                                    var previous = TamingSnapshots.slot(slot.payload(), candidateId);
                                    return loadSession(previous).thenCompose(saved -> {
                                        var before = saved.orElseThrow().snapshot();
                                        known(candidate.snapshot(), before);
                                        if (!before.canStartRetaming(now))
                                            throw new IllegalStateException("Previous attempt is active or cooling down");
                                        if (live != null && (!previous.equals(live.previous())
                                                || !saved.orElseThrow().version().equals(live.previousVersion())))
                                            throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                                        return ledger.read(sessionKey(previous)).thenCompose(previousRow -> {
                                            var latest = previousRow.orElseThrow();
                                            if (!latest.version().equals(saved.orElseThrow().version()))
                                                throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                                            var initial = nextRetamingSession(before, next, actor, now, live);
                                            var payload = candidate.encodeSession(initial);
                                            var changes = List.of(candidateFence(candidate), ResumeLeases.fence(row), ResumeLeases.fence(latest),
                                                new Change(slot.key(), Optional.of(slot.version()), 0, slot.format(),
                                                        TamingSnapshots.slot(candidateId, next), Optional.empty()),
                                                new Change(sessionKey(next), Optional.empty(), 0, TamingSnapshots.SESSION, payload, Optional.empty()),
                                                new Change(retamingKey(next), Optional.empty(), 0, RETAMING,
                                                        retamingScope(npc, new Version(Math.incrementExact(released.revision()), released.activationEpoch())), Optional.empty()));
                                            return commit(new Commit(operation, changes, List.of(), payload))
                                                    .thenCompose(receipt -> sessionReceipt(receipt, candidateId, next, actor));
                                        });
                                    });
                                });
                            });
                        });
                    });
                }).thenApply(saved -> { startedHere.add(saved.snapshot().sessionId()); return saved; });
    }

    /** Genesis owns this role's contact fear. The cooldown deadline is the first eligible sample at baseline. */
    static TamingSessionSnapshot nextRetamingSession(TamingSessionSnapshot before, UUID next, UUID actor,
                                                    Instant now, RetamingRules live) {
        var state = before.state();
        var context = state.context();
        // A fresh attempt follows the live rules (for example a longer turn limit); candidate, seed and algorithm stay.
        boolean retry = state.outcome() == TamingResolver.Outcome.INTERRUPTED && actor.equals(before.actorId());
        if (live != null && !retry) {
            context = new TamingResolver.Context(live.revision(), context.algorithm(), context.rulesReference(),
                    context.rulesSha256(), live.policy(), context.rules(), context.family(), context.contactSeed(), context.fearGainScale());
        }
        if (retry) return before.retry(next, now, context.policy().initialFear());
        return TamingSessionSnapshot.start(next, before.candidateId(), actor, new TamingResolver(context), now);
    }

    public CompletableFuture<StoredSession> begin(UUID operationId, TamingSessionSnapshot initial) {
        var request = SnapshotBinary.encode(0x53544152, out -> { out.uuid(initial.candidateId()); out.uuid(initial.sessionId()); });
        var operation = new OperationKey(operationId, initial.actorId(), id("begin_taming_session"), request);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return sessionReceipt(prior.get(), initial.candidateId(), initial.sessionId(), initial.actorId());
            return requiredLiveCandidate(initial.candidateId()).thenComposeAsync(candidate -> {
                known(candidate.snapshot(), initial);
                if (!new TamingResolver(initial.state().context()).start().equals(initial.state())) throw new IllegalArgumentException("Session must start at its retained initial state");
                var payload = candidate.encodeSession(initial);
                var changes = List.of(candidateFence(candidate), new Change(slotKey(initial.candidateId()), Optional.empty(), 0, TamingSnapshots.SLOT,
                                TamingSnapshots.slot(initial.candidateId(), initial.sessionId()), Optional.empty()),
                        new Change(sessionKey(initial.sessionId()), Optional.empty(), 0, TamingSnapshots.SESSION, payload, Optional.empty()));
                return commit(new Commit(operation, changes, List.of(), payload))
                        .thenComposeAsync(receipt -> sessionReceipt(receipt, initial.candidateId(), initial.sessionId(), initial.actorId()), codecExecutor)
                        .thenApply(saved -> { startedHere.add(initial.sessionId()); return saved; });
            }, codecExecutor);
        }, codecExecutor);
    }

    public record ObservedWildAttempt(StoredCandidate candidate, Optional<StoredSession> session) {}

    public CompletableFuture<Optional<StoredCandidate>> observedWildCandidate(NpcIdentity npc, UUID actor) {
        return findCandidate(npc).thenCompose(found -> {
            var candidate = found.filter(value -> value.snapshot().extensions().isEmpty());
            if (candidate.isEmpty()) return CompletableFuture.completedFuture(candidate);
            return hasObserved(actor, candidate.orElseThrow().snapshot().candidate().candidateId())
                    .thenApply(observed -> observed ? candidate : Optional.empty());
        });
    }

    public CompletableFuture<Optional<ObservedWildAttempt>> observedWildAttempt(NpcIdentity npc, UUID actor) {
        return observedWildCandidate(npc, actor).thenCombine(loadNpcControlState(npc), (candidate, claim) ->
                claim.isEmpty() ? candidate : Optional.<StoredCandidate>empty()).thenCompose(candidate -> {
            if (candidate.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            var value = candidate.orElseThrow();
            return currentSession(value.snapshot().candidate().candidateId())
                    .thenApply(session -> Optional.of(new ObservedWildAttempt(value, session)));
        });
    }

    public CompletableFuture<Optional<Instant>> wildRetryAt(NpcIdentity npc) {
        return ledger.findNpc(npc).thenComposeAsync(found -> {
            var raw = found.filter(TamingRepository::liveCandidate).orElse(null);
            if (raw == null) return CompletableFuture.completedFuture(Optional.empty());
            format(raw, TamingSnapshots.CANDIDATE, true);
            return currentSessionId(raw.key().id()).thenCompose(sessionId -> {
                if (sessionId.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
                return ledger.read(sessionKey(sessionId.orElseThrow())).thenApplyAsync(row -> {
                    var stored = row.orElseThrow(() -> new IllegalArgumentException("Broken session slot"));
                    return decodeSession(stored, candidate(raw)).snapshot().retryAt();
                }, codecExecutor);
            });
        }, codecExecutor);
    }

    public CompletableFuture<StoredSession> attachWild(NpcIdentity npc, UUID actor, StoredSession expected) {
        return observedWildAttempt(npc, actor).thenApply(found -> {
            if (!expected.snapshot().actorId().equals(actor) || !expected.snapshot().extensions().isEmpty()
                    || found.flatMap(ObservedWildAttempt::session).filter(expected::equals).isEmpty())
                throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
            startedHere.add(expected.snapshot().sessionId());
            return expected;
        });
    }

    public CompletableFuture<StoredSession> retryWild(UUID operationId, NpcIdentity npc, UUID actor, UUID next,
                                                       StoredSession previous, Instant now, RetamingRules live) {
        var before = previous.snapshot();
        if (before.retryAt().filter(deadline -> !now.isBefore(deadline)).isEmpty())
            return CompletableFuture.failedFuture(new IllegalStateException("Cooldown active"));
        var operation = new OperationKey(operationId, actor, id("retry_wild_taming"),
                SnapshotBinary.encode(0x57545259, out -> { out.npc(npc); out.uuid(before.sessionId()); out.uuid(next);
                    out.writeLong(previous.version().revision()); out.writeLong(previous.version().activationEpoch()); }));
        return ledger.lookup(operation).thenCompose(prior -> {
            if (prior.isPresent()) return sessionReceipt(prior.orElseThrow(), before.candidateId(), next, actor);
            return observedWildAttempt(npc, actor).thenCompose(observed -> {
                if (observed.flatMap(ObservedWildAttempt::session).filter(previous::equals).isEmpty())
                    throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                return requiredLiveCandidate(before.candidateId());
            }).thenCompose(candidate -> {
                known(candidate.snapshot(), before);
                var initial = nextRetamingSession(before, next, actor, now, live);
                var payload = candidate.encodeSession(initial);
                return ledger.read(slotKey(before.candidateId())).thenCombine(ledger.read(sessionKey(before.sessionId())), (slotRow, previousRow) -> {
                    var slot = slotRow.orElseThrow();
                    var session = previousRow.orElseThrow();
                    format(slot, TamingSnapshots.SLOT, false);
                    if (!TamingSnapshots.slot(slot.payload(), before.candidateId()).equals(before.sessionId())
                            || !session.version().equals(previous.version())) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                    return List.of(candidateFence(candidate), ResumeLeases.fence(session),
                            new Change(slot.key(), Optional.of(slot.version()), 0, slot.format(),
                                    TamingSnapshots.slot(before.candidateId(), next), Optional.empty()),
                            new Change(sessionKey(next), Optional.empty(), 0, TamingSnapshots.SESSION, payload, Optional.empty()));
                }).thenCompose(changes -> commit(new Commit(operation, changes, List.of(), payload)))
                        .thenCompose(receipt -> sessionReceipt(receipt, before.candidateId(), next, actor));
            });
        }).thenApply(saved -> { startedHere.add(next); return saved; });
    }

    /** A better offering replaces the live actor. Interrupt the old attempt and move the slot in one commit. */
    public CompletableFuture<StoredSession> transferWild(UUID operationId, NpcIdentity npc, UUID actor, UUID next,
                                                          StoredSession previous, Instant now) {
        var before = previous.snapshot();
        if (actor.equals(before.actorId()) || before.state().outcome() != TamingResolver.Outcome.ACTIVE
                || !before.extensions().isEmpty()) return CompletableFuture.failedFuture(new IllegalStateException("Active rival required"));
        var operation = new OperationKey(operationId, actor, id("transfer_wild_taming"),
                SnapshotBinary.encode(0x57545246, out -> { out.npc(npc); out.uuid(before.sessionId()); out.uuid(next);
                    out.writeLong(previous.version().revision()); out.writeLong(previous.version().activationEpoch()); }));
        return ledger.lookup(operation).thenCompose(prior -> {
            if (prior.isPresent()) return sessionReceipt(prior.orElseThrow(), before.candidateId(), next, actor);
            return observedWildAttempt(npc, actor).thenCompose(observed -> {
                if (observed.flatMap(ObservedWildAttempt::session).filter(previous::equals).isEmpty())
                    throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                return requiredLiveCandidate(before.candidateId());
            }).thenCompose(candidate -> {
                known(candidate.snapshot(), before);
                var resolver = new TamingResolver(before.state().context());
                var interrupted = before.after(resolver.interrupt(before.state()), now);
                var replacement = TamingSessionSnapshot.start(next, before.candidateId(), actor, resolver, now);
                var payload = candidate.encodeSession(replacement);
                return ledger.read(slotKey(before.candidateId())).thenCombine(ledger.read(sessionKey(before.sessionId())), (slotRow, previousRow) -> {
                    var slot = slotRow.orElseThrow();
                    var session = previousRow.orElseThrow();
                    format(slot, TamingSnapshots.SLOT, false);
                    if (!TamingSnapshots.slot(slot.payload(), before.candidateId()).equals(before.sessionId())
                            || !session.version().equals(previous.version())) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                    return List.of(candidateFence(candidate),
                            new Change(session.key(), Optional.of(session.version()), 0, session.format(),
                                    candidate.encodeSession(interrupted), Optional.empty()),
                            new Change(slot.key(), Optional.of(slot.version()), 0, slot.format(),
                                    TamingSnapshots.slot(before.candidateId(), next), Optional.empty()),
                            new Change(sessionKey(next), Optional.empty(), 0, TamingSnapshots.SESSION, payload, Optional.empty()));
                }).thenCompose(changes -> commit(new Commit(operation, changes, List.of(), payload)))
                        .thenCompose(receipt -> sessionReceipt(receipt, before.candidateId(), next, actor));
            });
        }).thenApply(saved -> { startedHere.add(next); return saved; });
    }
    public CompletableFuture<Optional<StoredSession>> loadSession(UUID sessionId) {
        return ledger.read(sessionKey(sessionId)).thenComposeAsync(row -> {
            if (row.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            return decodeSession(row.get()).thenApply(Optional::of);
        }, codecExecutor);
    }
    public CompletableFuture<Optional<StoredSession>> currentSession(UUID candidateId) {
        return currentSessionId(candidateId).thenCompose(session -> {
            if (session.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            return loadSession(session.orElseThrow()).thenApply(found -> {
                if (found.isEmpty() || !found.orElseThrow().snapshot().candidateId().equals(candidateId))
                    throw new IllegalArgumentException("Broken session slot");
                return found;
            });
        });
    }

    private CompletableFuture<Optional<UUID>> currentSessionId(UUID candidateId) {
        return ledger.read(slotKey(candidateId)).thenApplyAsync(slot -> slot.map(row -> {
            format(row, TamingSnapshots.SLOT, false);
            return TamingSnapshots.slot(row.payload(), candidateId);
        }), codecExecutor);
    }

    private CompletableFuture<StoredSession> decodeSession(Row row) {
        format(row, TamingSnapshots.SESSION, false);
        // The candidate UUID is part of the closed header; full decoding verifies the retained context.
        return requiredCandidate(sessionCandidate(row.payload())).thenApply(candidate -> decodeSession(row, candidate));
    }

    private static StoredSession decodeSession(Row row, CandidateRow candidate) {
        format(row, TamingSnapshots.SESSION, false);
        var snapshot = candidate.decodeSession(row.payload());
        if (!row.key().equals(sessionKey(snapshot.sessionId()))
                || !candidate.snapshot().candidate().candidateId().equals(snapshot.candidateId()))
            throw new IllegalArgumentException("Session row identity differs");
        return new StoredSession(row.version(), snapshot);
    }

    private static UUID sessionCandidate(ImmutableBytes payload) { return TamingSnapshots.sessionCandidate(payload); }
    private CompletableFuture<StoredSession> sessionReceipt(Receipt receipt, UUID candidate, UUID session, UUID actor) {
        return requiredCandidate(candidate).thenApplyAsync(found -> {
            var snapshot = found.decodeSession(receipt.result());
            if (!snapshot.sessionId().equals(session) || !snapshot.actorId().equals(actor) || !snapshot.candidateId().equals(candidate)) throw new IllegalArgumentException("Receipt scope differs");
            var version = receipt.versions().get(sessionKey(session)); if (version == null) throw new IllegalArgumentException("Receipt version missing");
            return new StoredSession(version, snapshot);
        }, codecExecutor);
    }
    /** Store a trusted server snapshot only. Food reservation/debit and live permissions must be coordinated separately. */
    public CompletableFuture<StoredSession> save(UUID operationId, UUID actor, Version expected, TamingSessionSnapshot next) {
        return save(operationId, actor, expected, next, null, null);
    }

    private static final RulesetVersion FOOD_PENDING = new RulesetVersion(id("taming_food_pending"), 1);
    private static final RulesetVersion FOOD_PREPARED = new RulesetVersion(id("taming_food_prepared"), 1);
    private static final RulesetVersion FOOD_SETTLED = new RulesetVersion(id("taming_food_settled"), 1);

    /** One outstanding native debit per actor. The journal survives an ambiguous native/SQLite crash boundary. */
    public record FoodDebit(UUID operation, UUID actor, UUID session, Version sessionVersion, int turn,
                            short slot, String item, int quantity, Version reservation) {}

    public record PreparedFood(FoodDebit debit, Optional<UUID> previousReceipt, TamingSessionSnapshot next) {
        public enum Recovery { CANCEL, COMMIT, REVIEW }

        public Recovery recoveryFor(Optional<UUID> observedReceipt) {
            if (observedReceipt.equals(Optional.of(debit.operation()))) return Recovery.COMMIT;
            if (observedReceipt.equals(previousReceipt)) return Recovery.CANCEL;
            return Recovery.REVIEW;
        }
    }

    private static Key foodKey(UUID actor) { return new Key(id("taming_food_debit"), actor); }

    private static ImmutableBytes foodIntent(UUID operation, UUID session, Version version, int turn, short slot, String item, int quantity) {
        return SnapshotBinary.encode(0x464f4f44, out -> {
            out.uuid(operation);
            out.uuid(session);
            out.writeLong(version.revision());
            out.writeLong(version.activationEpoch());
            out.writeInt(turn);
            out.writeShort(slot);
            out.text(item);
            out.writeInt(quantity);
        });
    }

    private static ImmutableBytes foodIntent(FoodDebit debit) {
        return foodIntent(debit.operation(), debit.session(), debit.sessionVersion(), debit.turn(),
                debit.slot(), debit.item(), debit.quantity());
    }

    public CompletableFuture<Optional<FoodDebit>> reserveFood(UUID operation, StoredSession current,
                                                              short slot, String item, int quantity) {
        if (slot < 0 || item.isBlank() || quantity <= 0 || current.snapshot().state().outcome() != TamingResolver.Outcome.ACTIVE)
            throw new IllegalArgumentException("Invalid food reservation");
        var snapshot = current.snapshot();
        var key = foodKey(snapshot.actorId());
        var intent = foodIntent(operation, snapshot.sessionId(), current.version(), snapshot.state().turns(), slot, item, quantity);
        return ledger.read(key).thenComposeAsync(row -> {
            if (row.isPresent() && !row.orElseThrow().format().equals(FOOD_SETTLED))
                return CompletableFuture.completedFuture(Optional.empty());
            var reserve = new OperationKey(UUID.randomUUID(), snapshot.actorId(), id("reserve_taming_food"), intent);
            var change = new Change(key, row.map(Row::version), 0, FOOD_PENDING, intent, Optional.empty());
            return commit(new Commit(reserve, List.of(change), List.of(), intent)).thenApply(receipt ->
                    Optional.of(new FoodDebit(operation, snapshot.actorId(), snapshot.sessionId(), current.version(),
                            snapshot.state().turns(), slot, item, quantity, receipt.versions().get(key))));
        }, codecExecutor);
    }

    /** Store the exact deterministic transition before starting the native write. */
    public CompletableFuture<Optional<PreparedFood>> prepareFood(UUID operation, StoredSession current, short slot,
                                                                String item, int quantity, Optional<UUID> previousReceipt,
                                                                TamingSessionSnapshot next) {
        var before = current.snapshot();
        progress(before, next);
        if (slot < 0 || item.isBlank() || quantity <= 0 || previousReceipt.equals(Optional.of(operation))
                || next.state().uses().getOrDefault(ActionId.OFFER_FOOD, 0) != before.state().uses().getOrDefault(ActionId.OFFER_FOOD, 0) + 1)
            throw new IllegalArgumentException("Invalid prepared feeding");
        var key = foodKey(before.actorId());
        var intent = foodIntent(operation, before.sessionId(), current.version(), before.state().turns(), slot, item, quantity);
        return requiredLiveCandidate(before.candidateId()).thenComposeAsync(candidate -> ledger.read(key).thenCompose(row -> {
            if (row.filter(existing -> !existing.format().equals(FOOD_SETTLED)).isPresent())
                return CompletableFuture.completedFuture(Optional.empty());
            var payload = SnapshotBinary.encode(0x46505250, out -> {
                out.blob(intent);
                out.writeBoolean(previousReceipt.isPresent());
                if (previousReceipt.isPresent()) out.uuid(previousReceipt.orElseThrow());
                out.blob(candidate.encodeSession(next));
            });
            var reserve = new OperationKey(UUID.randomUUID(), before.actorId(), id("prepare_taming_food"), payload);
            var change = new Change(key, row.map(Row::version), 0, FOOD_PREPARED, payload, Optional.empty());
            return commit(new Commit(reserve, List.of(change), List.of(), intent,
                    Map.of(candidate.row().key(), candidate.row().version()))).thenApply(receipt ->
                    Optional.of(new PreparedFood(new FoodDebit(operation, before.actorId(), before.sessionId(), current.version(),
                            before.state().turns(), slot, item, quantity, receipt.versions().get(key)), previousReceipt, next)));
        }), codecExecutor);
    }

    private record FoodPayload(FoodDebit debit, Optional<UUID> previous, ImmutableBytes next) {}

    public CompletableFuture<Optional<PreparedFood>> pendingFood(UUID actor) {
        return ledger.read(foodKey(actor)).thenComposeAsync(found -> {
            if (found.isEmpty() || found.orElseThrow().format().equals(FOOD_SETTLED)
                    || found.orElseThrow().format().equals(FOOD_PENDING))
                return CompletableFuture.completedFuture(Optional.empty());
            var row = found.orElseThrow();
            format(row, FOOD_PREPARED, false);
            var saved = SnapshotBinary.decode(row.payload(), 0x46505250, in -> {
                var debit = SnapshotBinary.decode(in.blob(), 0x464f4f44, body -> new FoodDebit(body.uuid(), actor, body.uuid(),
                        new Version(body.readLong(), body.readLong()), body.readInt(), body.readShort(), body.text(),
                        body.readInt(), row.version()));
                return new FoodPayload(debit, in.flag() ? Optional.of(in.uuid()) : Optional.empty(), in.blob());
            });
            return requiredCandidate(sessionCandidate(saved.next())).thenApply(candidate -> {
                var next = candidate.decodeSession(saved.next());
                if (!actor.equals(next.actorId()) || !next.sessionId().equals(saved.debit().session()))
                    throw new IllegalArgumentException("Pending food scope differs");
                return Optional.of(new PreparedFood(saved.debit(), saved.previous(), next));
            });
        }, codecExecutor);
    }

    /** Only called after the adapter validates the saved native receipt. */
    public CompletableFuture<StoredSession> recoverPaidFood(PreparedFood prepared) {
        var debit = prepared.debit();
        return pendingFood(debit.actor()).thenCompose(pending -> {
            if (pending.filter(prepared::equals).isEmpty()) return paidFoodReceipt(debit, prepared.next())
                    .thenApply(found -> found.orElseThrow(() -> new LedgerConflict(LedgerConflict.Reason.STALE_VERSION)));
            return save(debit.operation(), debit.actor(), debit.sessionVersion(), prepared.next(), debit, null, true);
        });
    }

    private static Change settleFood(FoodDebit debit) {
        return new Change(foodKey(debit.actor()), Optional.of(debit.reservation()), 0, FOOD_SETTLED, foodIntent(debit), Optional.empty());
    }

    /** Called after no debit or after the exact removed unit has been returned. */
    public CompletableFuture<Void> cancelFood(FoodDebit debit) {
        var cancel = new OperationKey(UUID.randomUUID(), debit.actor(), id("cancel_taming_food"), foodIntent(debit));
        return commit(new Commit(cancel, List.of(settleFood(debit)), List.of(), foodIntent(debit))).thenApply(ignored -> null);
    }

    public CompletableFuture<StoredSession> savePaidFood(FoodDebit debit, TamingSessionSnapshot next) {
        return save(debit.operation(), debit.actor(), debit.sessionVersion(), next, debit, null);
    }

    public CompletableFuture<List<String>> knownTamingFoods(UUID actor, UUID candidate) {
        return TamingFoodKnowledge.read(ledger, actor, candidate);
    }

    public CompletableFuture<Optional<StoredSession>> paidFoodReceipt(FoodDebit debit, TamingSessionSnapshot next) {
        return ledger.lookup(saveOperation(debit.operation(), debit.actor(), debit.sessionVersion(), next, debit))
                .thenCompose(found -> found.isEmpty() ? CompletableFuture.completedFuture(Optional.empty())
                        : sessionReceipt(found.orElseThrow(), next.candidateId(), next.sessionId(), next.actorId()).thenApply(Optional::of));
    }

    private static OperationKey saveOperation(UUID operationId, UUID actor, Version expected, TamingSessionSnapshot next, FoodDebit debit) {
        var request = SnapshotBinary.encode(0x53415645, out -> {
            out.writeLong(expected.revision());
            out.writeLong(expected.activationEpoch());
            out.blob(TamingSnapshots.sessionIntent(next));
            if (debit != null) out.blob(foodIntent(debit));
        });
        return new OperationKey(operationId, actor, id(debit == null ? "save_taming_session" : "save_paid_taming_food"), request);
    }

    public CompletableFuture<StoredSession> saveContactHit(UUID operation, UUID actor, Version expected, TamingSessionSnapshot next, NpcIdentity npc) {
        return save(operation, actor, expected, next, null, Objects.requireNonNull(npc));
    }

    private CompletableFuture<StoredSession> save(UUID operationId, UUID actor, Version expected, TamingSessionSnapshot next, FoodDebit debit, NpcIdentity hit) {
        return save(operationId, actor, expected, next, debit, hit, false);
    }

    private CompletableFuture<StoredSession> save(UUID operationId, UUID actor, Version expected, TamingSessionSnapshot next,
                                                   FoodDebit debit, NpcIdentity hit, boolean recoveringFood) {
        if (!next.actorId().equals(actor)) return CompletableFuture.failedFuture(new IllegalArgumentException("Session actor differs"));
        if (managedRuntime() && !recoveringFood && !startedHere.contains(next.sessionId()))
            return CompletableFuture.failedFuture(new IllegalStateException("Restored session requires fresh resume admission"));
        var operation = hit == null ? saveOperation(operationId, actor, expected, next, debit)
                : new OperationKey(operationId, actor, id("taming_contact_hit"), SnapshotBinary.encode(0x54484954, out -> {
                    out.npc(hit);
                    out.writeLong(expected.revision());
                    out.writeLong(expected.activationEpoch());
                    out.blob(TamingSnapshots.sessionIntent(next));
                }));
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return sessionReceipt(prior.get(), next.candidateId(), next.sessionId(), actor);
            boolean settlesContact = debit != null || hit != null || next.state().outcome() == TamingResolver.Outcome.INTERRUPTED;
            var subject = settlesContact ? requiredCandidate(next.candidateId()) : requiredLiveCandidate(next.candidateId());
            return subject.thenComposeAsync(candidate -> {
                known(candidate.snapshot(), next);
                return ledger.read(sessionKey(next.sessionId())).thenComposeAsync(raw -> {
                    var row = raw.orElseThrow(() -> new IllegalArgumentException("Session missing")); format(row, TamingSnapshots.SESSION, false);
                    if (!row.version().equals(expected)) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                    var before = candidate.decodeSession(row.payload());
                    if (hit == null) {
                        progress(before, next);
                    } else {
                        if (!hit.equals(candidate.snapshot().candidate().npc())
                                || !before.after(new TamingResolver(before.state().context()).attacked(before.state()), next.updatedAt()).equals(next))
                            throw new IllegalArgumentException("Confirmed hit does not match the session");
                    }
                    if (debit != null && (!debit.session().equals(next.sessionId()) || debit.turn() != before.state().turns()
                            || next.state().uses().getOrDefault(ActionId.OFFER_FOOD, 0)
                            != before.state().uses().getOrDefault(ActionId.OFFER_FOOD, 0) + 1))
                        throw new IllegalArgumentException("Food reservation does not match accepted turn");
                    return ledger.read(ResumeLeases.key(next.sessionId())).thenComposeAsync(resume -> {
                    if(resume.isPresent())throw new IllegalStateException("Resume-fenced session requires coordinator save");
                    return ledger.read(slotKey(next.candidateId())).thenComposeAsync(found -> {
                        var slot = found.orElseThrow(() -> new IllegalArgumentException("Session slot missing")); format(slot, TamingSnapshots.SLOT, false);
                        if (!TamingSnapshots.slot(slot.payload(), next.candidateId()).equals(next.sessionId())) throw new IllegalArgumentException("Session superseded");
                        var payload = candidate.encodeSession(next);
                        var changes = new ArrayList<>(List.of(candidateFence(candidate),
                                new Change(slot.key(), Optional.of(slot.version()), 0, slot.format(), slot.payload(), Optional.empty()),
                                new Change(row.key(), Optional.of(expected), 0, TamingSnapshots.SESSION, payload, Optional.empty())));
                        if (debit != null) changes.add(settleFood(debit));
                        var protectedChanges = hit == null ? CompletableFuture.completedFuture(changes)
                                : ledger.read(controlKey(hit)).thenCompose(control -> {
                                    if (control.isEmpty()) return CompletableFuture.completedFuture(changes);
                                    var release = control.orElseThrow();
                                    format(release, NPC_RELEASED, false);
                                    return isRetamingAttempt(next.sessionId(), hit, release.version()).thenApply(bound -> {
                                        if (!bound) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                                        changes.add(ResumeLeases.fence(release));
                                        return changes;
                                    });
                                });
                         return protectedChanges.thenCompose(fenced -> discoverFood(fenced, next, debit))
                                 .thenCompose(fenced -> commit(new Commit(operation, fenced, List.of(), payload)))
                                .thenComposeAsync(receipt -> sessionReceipt(receipt, next.candidateId(), next.sessionId(), actor), codecExecutor);
                    }, codecExecutor);
                    }, codecExecutor);
                }, codecExecutor);
            }, codecExecutor);
        }, codecExecutor).exceptionallyCompose(failure -> ledger.lookup(operation).thenCompose(prior ->
                prior.isPresent() ? sessionReceipt(prior.orElseThrow(), next.candidateId(), next.sessionId(), actor)
                        : CompletableFuture.failedFuture(cause(failure))));
    }

    private CompletableFuture<List<Change>> discoverFood(List<Change> changes, TamingSessionSnapshot next, FoodDebit debit) {
        if (debit == null) return CompletableFuture.completedFuture(changes);
        return TamingFoodKnowledge.discover(ledger, next.actorId(), next.candidateId(), debit.item()).thenApply(discovery -> {
            discovery.ifPresent(changes::add);
            return changes;
        });
    }

    private static Change candidateFence(CandidateRow candidate) {
        var row = candidate.row(); return new Change(row.key(), Optional.of(row.version()), 0, row.format(), row.payload(), row.npc());
    }
    private static void progress(TamingSessionSnapshot before, TamingSessionSnapshot after) {
        if (!before.extensions().isEmpty() || !before.sessionId().equals(after.sessionId()) || !before.candidateId().equals(after.candidateId())
                || !before.actorId().equals(after.actorId()) || !before.state().context().equals(after.state().context())
                || after.updatedAt().isBefore(before.updatedAt()) || before.state().outcome() != TamingResolver.Outcome.ACTIVE) throw new IllegalArgumentException("Immutable/terminal session changed");
        if (after.state().outcome() == TamingResolver.Outcome.INTERRUPTED) {
            var expected = ((TamingResolver.Interrupted)new TamingResolver(before.state().context()).interrupt(before.state())).after();
            if (!expected.equals(after.state())) throw new IllegalArgumentException("Interrupted state differs");
        } else {
            if (after.state().turns() != before.state().turns() + 1) throw new IllegalArgumentException("Invalid turn progression");
            int increases = 0;
            for (var action : dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId.values()) {
                int delta = after.state().uses().getOrDefault(action, 0) - before.state().uses().getOrDefault(action, 0);
                if (delta == 1) {
                    increases++;
                } else if (delta != 0) {
                    throw new IllegalArgumentException("Invalid action counters");
                }
            }
            if (increases != 1) throw new IllegalArgumentException("Invalid action counters");
        }
    }
    private CompletableFuture<Receipt> commit(Commit proposal) {
        return ledger.commit(proposal).exceptionallyComposeAsync(failure ->
                ledger.lookup(proposal.operation()).thenComposeAsync(prior -> prior.isPresent()
                        ? CompletableFuture.completedFuture(prior.get()) : CompletableFuture.failedFuture(cause(failure)), codecExecutor), codecExecutor);
    }
    /** Opaque in-memory capability minted only after a durable CAS; never reconstruct it from persisted bytes. */
    public static final class ResumeClaim {
        private final TamingRepository issuer;
        private final ResumeLeases.Data data;
        private final Version leaseVersion;
        private final StoredSession session;
        private ResumeClaim(TamingRepository issuer,ResumeLeases.Data data,Version leaseVersion,StoredSession session){this.issuer=issuer;this.data=data;this.leaseVersion=leaseVersion;this.session=session;}
        public StoredSession session(){return session;}
    }
    private CompletableFuture<Row> runtimeFence(){
        if(runtimeEpoch==null)return CompletableFuture.failedFuture(new IllegalStateException("No managed runtime"));
        return ledger.read(ResumeLeases.runtimeKey(ledger)).thenApplyAsync(found->{
            var row=found.orElseThrow();if(!ResumeLeases.runtime(row).equals(runtimeEpoch))throw new IllegalStateException("Runtime superseded");return row;
        },codecExecutor);
    }
    CompletableFuture<ResumeClaim> claimResume(UUID request,UUID actor,StoredSession baseline){
        var snapshot=baseline.snapshot();
        if(!actor.equals(snapshot.actorId())||snapshot.state().outcome()!=TamingResolver.Outcome.ACTIVE)return CompletableFuture.failedFuture(new IllegalArgumentException("Session is not resumable for actor"));
        return runtimeFence().thenComposeAsync(runtime->requiredLiveCandidate(snapshot.candidateId()).thenComposeAsync(candidate->{
            known(candidate.snapshot(),snapshot);
            return ledger.read(sessionKey(snapshot.sessionId())).thenComposeAsync(current->{
                var row=current.orElseThrow();format(row,TamingSnapshots.SESSION,false);
                if(!row.version().equals(baseline.version())||!candidate.decodeSession(row.payload()).equals(snapshot))throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                return ledger.read(slotKey(snapshot.candidateId())).thenComposeAsync(found->{
                    var slot=found.orElseThrow();format(slot,TamingSnapshots.SLOT,false);
                    if(!TamingSnapshots.slot(slot.payload(),snapshot.candidateId()).equals(snapshot.sessionId()))throw new IllegalStateException("Session superseded");
                    return ledger.read(ResumeLeases.key(snapshot.sessionId())).thenComposeAsync(prior->{
                        if(prior.isPresent()){
                            var old=ResumeLeases.data(prior.get());
                            if(!old.candidate().equals(snapshot.candidateId())||!old.actor().equals(actor))throw new IllegalStateException("Lease scope differs");
                            if(old.epoch().equals(runtimeEpoch)&&old.phase()!=ResumeLeases.Phase.RELEASED)throw new IllegalStateException("Session already claimed");
                        }
                        var data=new ResumeLeases.Data(runtimeEpoch,request,snapshot.sessionId(),snapshot.candidateId(),actor,ResumeLeases.Phase.PENDING);
                        var op=resumeOperation(request,actor,"claim_taming_resume",data);
                        return ledger.lookup(op).thenComposeAsync(used->{
                            if(used.isPresent())throw new IllegalStateException("Resume request already used");
                            var change=new Change(ResumeLeases.key(snapshot.sessionId()),prior.map(Row::version),0,ResumeLeases.FORMAT,ResumeLeases.bytes(data),Optional.empty());
                            return ledger.commit(new Commit(op,List.of(ResumeLeases.fence(runtime),candidateFence(candidate),ResumeLeases.fence(slot),ResumeLeases.fence(row),change),List.of(),ResumeLeases.bytes(data)))
                                    .thenApply(receipt->new ResumeClaim(this,data,receipt.versions().get(change.key()),new StoredSession(receipt.versions().get(row.key()),snapshot)));
                        },codecExecutor);
                    },codecExecutor);
                },codecExecutor);
            },codecExecutor);
        },codecExecutor),codecExecutor);
    }
    private static OperationKey resumeOperation(UUID id,UUID actor,String action,ResumeLeases.Data data){return new OperationKey(id,actor,ContentId.parse("genesis:"+action),ResumeLeases.bytes(data));}
    static final class RetryClaim {
        private final ResumeClaim reservation;
        private final UUID nextSession;
        private RetryClaim(ResumeClaim reservation, UUID nextSession) { this.reservation = reservation; this.nextSession = nextSession; }
        ResumeClaim reservation() { return reservation; }
    }
    /** Reserve the terminal slot without consuming retained trust or creating the next attempt. */
    CompletableFuture<RetryClaim> claimRetry(UUID operation, UUID actor, StoredSession baseline, UUID nextSession, Instant now) {
        var before = baseline.snapshot();
        if (!actor.equals(before.actorId())) return CompletableFuture.failedFuture(new IllegalArgumentException("Session actor differs"));
        before.checkRetry(nextSession, now);
        return runtimeFence().thenComposeAsync(runtime -> requiredLiveCandidate(before.candidateId()).thenComposeAsync(candidate -> {
            known(candidate.snapshot(), before);
            return ledger.read(sessionKey(before.sessionId())).thenComposeAsync(found -> {
                var row = found.orElseThrow(); format(row, TamingSnapshots.SESSION, false);
                if (!row.version().equals(baseline.version()) || !candidate.decodeSession(row.payload()).equals(before))
                    throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                return ledger.read(slotKey(before.candidateId())).thenComposeAsync(foundSlot -> {
                    var slot = foundSlot.orElseThrow(); format(slot, TamingSnapshots.SLOT, false);
                    if (!TamingSnapshots.slot(slot.payload(), before.candidateId()).equals(before.sessionId()))
                        throw new IllegalStateException("Attempt superseded");
                    return ledger.read(ResumeLeases.key(before.sessionId())).thenComposeAsync(prior -> {
                        if (prior.isPresent()) {
                            var old = ResumeLeases.data(prior.get());
                            if (!old.candidate().equals(before.candidateId()) || !old.actor().equals(actor)) throw new IllegalStateException("Lease scope differs");
                            if (old.epoch().equals(runtimeEpoch) && old.phase() == ResumeLeases.Phase.PENDING)
                                throw new IllegalStateException("Retry already reserved");
                        }
                        var data = new ResumeLeases.Data(runtimeEpoch, operation, before.sessionId(), before.candidateId(), actor, ResumeLeases.Phase.PENDING);
                        var intent = SnapshotBinary.encode(0x52545259, out -> { out.blob(ResumeLeases.bytes(data)); out.uuid(nextSession); });
                        var key = new OperationKey(operation, actor, id("claim_taming_retry"), intent);
                        return ledger.lookup(key).thenComposeAsync(used -> {
                            if (used.isPresent()) throw new IllegalStateException("Retry request already used; read current session");
                            var change = new Change(ResumeLeases.key(before.sessionId()), prior.map(Row::version), 0, ResumeLeases.FORMAT, ResumeLeases.bytes(data), Optional.empty());
                            return ledger.commit(new Commit(key, List.of(ResumeLeases.fence(runtime), candidateFence(candidate),
                                    ResumeLeases.fence(slot), ResumeLeases.fence(row), change), List.of(), change.payload()))
                                .thenApply(receipt -> new RetryClaim(new ResumeClaim(this, data, receipt.versions().get(change.key()),
                                        new StoredSession(receipt.versions().get(row.key()), before)), nextSession));
                        }, codecExecutor);
                    }, codecExecutor);
                }, codecExecutor);
            }, codecExecutor);
        }, codecExecutor), codecExecutor);
    }
    /** The slot switch, previous lease invalidation, new snapshot and new ACTIVE claim are one SQL commit. */
    CompletableFuture<ResumeClaim> activateRetry(RetryClaim retry, int currentFear, Instant now) {
        var reservation = retry.reservation;
        var before = reservation.session.snapshot();
        var next = before.retry(retry.nextSession, now, currentFear);
        return runtimeFence().thenComposeAsync(runtime -> lease(reservation, ResumeLeases.Phase.PENDING).thenComposeAsync(oldLease ->
            requiredLiveCandidate(before.candidateId()).thenComposeAsync(candidate -> {
                known(candidate.snapshot(), next);
                return ledger.read(sessionKey(before.sessionId())).thenComposeAsync(found -> {
                    var row = found.orElseThrow(); format(row, TamingSnapshots.SESSION, false);
                    if (!row.version().equals(reservation.session.version()) || !candidate.decodeSession(row.payload()).equals(before))
                        throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                    return ledger.read(slotKey(before.candidateId())).thenComposeAsync(foundSlot -> {
                        var slot = foundSlot.orElseThrow(); format(slot, TamingSnapshots.SLOT, false);
                        if (!TamingSnapshots.slot(slot.payload(), before.candidateId()).equals(before.sessionId())) throw new IllegalStateException("Attempt superseded");
                        var d = reservation.data;
                        var released = new ResumeLeases.Data(d.epoch(), d.claim(), d.session(), d.candidate(), d.actor(), ResumeLeases.Phase.RELEASED);
                        var active = new ResumeLeases.Data(d.epoch(), d.claim(), next.sessionId(), d.candidate(), d.actor(), ResumeLeases.Phase.ACTIVE);
                        var payload = candidate.encodeSession(next);
                        var changes = List.of(ResumeLeases.fence(runtime), candidateFence(candidate), ResumeLeases.fence(row),
                                new Change(oldLease.key(), Optional.of(oldLease.version()), 0, oldLease.format(), ResumeLeases.bytes(released), Optional.empty()),
                                new Change(slot.key(), Optional.of(slot.version()), 0, slot.format(), TamingSnapshots.slot(before.candidateId(), next.sessionId()), Optional.empty()),
                                new Change(sessionKey(next.sessionId()), Optional.empty(), 0, TamingSnapshots.SESSION, payload, Optional.empty()),
                                new Change(ResumeLeases.key(next.sessionId()), Optional.empty(), 0, ResumeLeases.FORMAT, ResumeLeases.bytes(active), Optional.empty()));
                        var key = new OperationKey(UUID.randomUUID(), next.actorId(), id("activate_taming_retry"), TamingSnapshots.sessionIntent(next));
                        return ledger.read(retamingKey(before.sessionId())).thenCompose(ticket -> {
                            var fenced = new ArrayList<>(changes);
                            ticket.ifPresent(existing -> {
                                format(existing, RETAMING, false);
                                fenced.add(new Change(retamingKey(next.sessionId()), Optional.empty(), 0,
                                        RETAMING, existing.payload(), Optional.empty()));
                            });
                            return ledger.commit(new Commit(key, fenced, List.of(), payload)).thenApply(receipt ->
                                    new ResumeClaim(this, active, receipt.versions().get(ResumeLeases.key(next.sessionId())),
                                            new StoredSession(receipt.versions().get(sessionKey(next.sessionId())), next)));
                        });
                    }, codecExecutor);
                }, codecExecutor);
            }, codecExecutor), codecExecutor), codecExecutor);
    }
    private CompletableFuture<Row> lease(ResumeClaim claim,ResumeLeases.Phase phase){
        if(claim.issuer!=this)return CompletableFuture.failedFuture(new IllegalStateException("Foreign resume capability"));
        return ledger.read(ResumeLeases.key(claim.data.session())).thenApplyAsync(found->{
            var row=found.orElseThrow();if(!row.version().equals(claim.leaseVersion)||!ResumeLeases.data(row).equals(claim.data)||claim.data.phase()!=phase)throw new IllegalStateException("Stale resume capability");return row;
        },codecExecutor);
    }
    CompletableFuture<ResumeClaim> activateResume(ResumeClaim claim){
        return runtimeFence().thenComposeAsync(runtime->lease(claim,ResumeLeases.Phase.PENDING).thenComposeAsync(row->{
            var d=claim.data;var active=new ResumeLeases.Data(d.epoch(),d.claim(),d.session(),d.candidate(),d.actor(),ResumeLeases.Phase.ACTIVE);
            var change=new Change(row.key(),Optional.of(row.version()),0,row.format(),ResumeLeases.bytes(active),Optional.empty());
            return ledger.commit(new Commit(resumeOperation(UUID.randomUUID(),d.actor(),"activate_taming_resume",active),List.of(ResumeLeases.fence(runtime),change),List.of(),change.payload()))
                    .thenApply(receipt->new ResumeClaim(this,active,receipt.versions().get(row.key()),claim.session));
        },codecExecutor),codecExecutor);
    }
    CompletableFuture<Void> releaseResume(ResumeClaim claim){
        return runtimeFence().thenComposeAsync(runtime->lease(claim,claim.data.phase()).thenComposeAsync(row->{
            var d=claim.data;var released=new ResumeLeases.Data(d.epoch(),d.claim(),d.session(),d.candidate(),d.actor(),ResumeLeases.Phase.RELEASED);
            var change=new Change(row.key(),Optional.of(row.version()),0,row.format(),ResumeLeases.bytes(released),Optional.empty());
            return ledger.commit(new Commit(resumeOperation(UUID.randomUUID(),d.actor(),"release_taming_resume",released),List.of(ResumeLeases.fence(runtime),change),List.of(),change.payload())).thenApply(r->(Void)null);
        },codecExecutor),codecExecutor);
    }
    CompletableFuture<ResumeClaim> saveResumed(UUID operation,ResumeClaim claim,TamingSessionSnapshot next){
        var old=claim.session.snapshot();progress(old,next);
        return runtimeFence().thenComposeAsync(runtime->lease(claim,ResumeLeases.Phase.ACTIVE).thenComposeAsync(resumeRow->requiredLiveCandidate(next.candidateId()).thenComposeAsync(candidate->{
            known(candidate.snapshot(),next);
            return ledger.read(sessionKey(next.sessionId())).thenComposeAsync(found->{
                var row=found.orElseThrow();format(row,TamingSnapshots.SESSION,false);
                if(!row.version().equals(claim.session.version())||!candidate.decodeSession(row.payload()).equals(old))throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                return ledger.read(slotKey(next.candidateId())).thenComposeAsync(slotFound->{
                    var slot=slotFound.orElseThrow();format(slot,TamingSnapshots.SLOT,false);if(!TamingSnapshots.slot(slot.payload(),next.candidateId()).equals(next.sessionId()))throw new IllegalStateException("Session superseded");
                    var payload=candidate.encodeSession(next);
                    var change=new Change(row.key(),Optional.of(row.version()),0,row.format(),payload,Optional.empty());
                    var op=new OperationKey(operation,next.actorId(),id("save_resumed_taming"),TamingSnapshots.sessionIntent(next));
                    return ledger.commit(new Commit(op,List.of(ResumeLeases.fence(runtime),ResumeLeases.fence(resumeRow),candidateFence(candidate),ResumeLeases.fence(slot),change),List.of(),payload))
                            .thenApply(receipt->new ResumeClaim(this,claim.data,receipt.versions().get(resumeRow.key()),new StoredSession(receipt.versions().get(row.key()),next)));
                },codecExecutor);
            },codecExecutor);
        },codecExecutor),codecExecutor),codecExecutor);
    }
    private static Throwable cause(Throwable value) {
        while ((value instanceof CompletionException || value instanceof ExecutionException) && value.getCause() != null) value = value.getCause(); return value;
    }
}
