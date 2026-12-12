package dev.ifelse.zirion.genesis.persistence;

import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.persistence.breeding.BreedingRepository;
import dev.ifelse.zirion.genesis.persistence.progression.GrowthRepository;
import dev.ifelse.zirion.genesis.persistence.progression.TrainingRepository;
import dev.ifelse.zirion.genesis.persistence.hytale.HytaleLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import dev.ifelse.zirion.genesis.persistence.rocksdb.RocksLedger;
import dev.ifelse.zirion.genesis.persistence.taming.GentlePlayRepository;
import dev.ifelse.zirion.genesis.persistence.taming.TamingRepository;
import dev.ifelse.zirion.genesis.persistence.taming.SessionResumeCoordinator;
import dev.ifelse.zirion.genesis.persistence.taming.TamingSessionSnapshot;
import dev.ifelse.zirion.genesis.control.ContactAdmission;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Request;
import dev.ifelse.zirion.genesis.persistence.knowledge.KnowledgeRepository;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeService;
import java.util.function.Supplier;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** Plugin-owned async store lifecycle. Persistent selection is never repaired, reset or replaced automatically. */
public final class StorageRuntime {
    public enum State { OPENING, READY, FAILED, CLOSING, CLOSED }
    public static final String SELECTION = "genesis-storage.identity", LOCK = "genesis-storage.lock";
    private static final String NEXT = SELECTION + ".next";
    private final ExecutorService lifecycle = Executors.newSingleThreadExecutor(r -> daemon(r,"genesis-storage-lifecycle"));
    private final ExecutorService codecs = Executors.newSingleThreadExecutor(r -> daemon(r,"genesis-storage-codecs"));
    private final CompletableFuture<UUID> ready = new CompletableFuture<>();
    private final Set<CompletableFuture<?>> accepted = new HashSet<>();
    private volatile State state = State.OPENING;
    private CompletableFuture<Void> closing;
    private FileChannel lockChannel;
    private FileLock lock;
    private StateLedger ledger;
    private volatile ServerConfig.Provider provider;
    private TamingRepository repository;
    private BreedingRepository breedingRepository;
    private GrowthRepository growthRepository;
    private TrainingRepository trainingRepository;
    private GentlePlayRepository gentlePlayRepository;
    private static Thread daemon(Runnable r,String name) { var thread=new Thread(r,name); thread.setDaemon(true); return thread; }
    private StorageRuntime() {}
    public static StorageRuntime start(Path directory, ServerConfig.Storage config, Duration busyTimeout) {
        var runtime = new StorageRuntime();
        runtime.lifecycle.execute(() -> runtime.open(directory, config, busyTimeout));
        return runtime;
    }

    private void open(Path directory, ServerConfig.Storage config, Duration busyTimeout) {
        UUID identity;
        try {
            initialize(directory, config, busyTimeout);
            identity = ledger.storeId();
        } catch (Throwable failure) {
            failOpen(failure);
            return;
        }
        boolean opened;
        synchronized (this) {
            opened = state == State.OPENING;
            if (opened) state = State.READY;
        }
        if (opened) {
            ready.complete(identity);
        } else {
            ready.completeExceptionally(new IllegalStateException("Storage closing"));
        }
    }

    private void failOpen(Throwable failure) {
        boolean cleanUp;
        synchronized (this) {
            cleanUp = state == State.OPENING;
            if (cleanUp) state = State.FAILED;
        }
        if (cleanUp) {
            try {
                closeResources();
            } catch (Throwable cleanupFailure) {
                if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            } finally {
                codecs.shutdown();
            }
        }
        // When startup owns cleanup, callers can retry from the failure handler.
        ready.completeExceptionally(failure);
    }

    public State state() { return state; }
    public ServerConfig.Provider provider() { return provider; }
    public CompletableFuture<UUID> ready() { return ready.copy(); }
    /** Runtime-facing handle: every continuation is admitted and drained by the plugin lifecycle. */
    public final class ResumedSession {
        private final SessionResumeCoordinator.Resumed resumed;
        private ResumedSession(SessionResumeCoordinator.Resumed resumed) { this.resumed=resumed; }
        public TamingRepository.StoredSession session() { return resumed.session(); }
        public CompletableFuture<ResumedSession> save(UUID operation,TamingSessionSnapshot next) {
            return use(repo->resumed.save(operation,next)).thenApply(ResumedSession::new);
        }
        public CompletableFuture<Void> release() { return use(repo->resumed.release()); }
    }
    public CompletableFuture<ResumedSession> resume(ContactAdmission admission,UUID operation,UUID session,UUID actor,
                                                   Function<Request,ContactAdmission.Frame> collector,Executor world,Duration budget) {
        return use(repo->new SessionResumeCoordinator(repo,admission).resume(operation,session,actor,collector,world,budget))
                .thenApply(ResumedSession::new);
    }
    /** Clock and collectors are supplied by trusted server code, never by a client command payload. */
    public CompletableFuture<ResumedSession> retry(ContactAdmission admission, UUID operation, UUID previousSession, UUID nextSession, UUID actor,
                                                  Function<Request,SessionResumeCoordinator.RetryFrame> collector, Executor world, Duration budget, Clock clock) {
        return use(repo -> new SessionResumeCoordinator(repo, admission, clock)
                .retry(operation, previousSession, nextSession, actor, collector, world, budget)).thenApply(ResumedSession::new);
    }
    /** A tracked submission; callers cannot retain a raw ledger or start work after shutdown admission closes. */
    public <T> CompletableFuture<T> use(Function<TamingRepository,CompletableFuture<T>> work) {
        Objects.requireNonNull(work);
        return submit(() -> work.apply(repository));
    }

    public <T> CompletableFuture<T> useKnowledge(KnowledgeService policy, Function<KnowledgeRepository, CompletableFuture<T>> work) {
        Objects.requireNonNull(policy);
        Objects.requireNonNull(work);
        return submit(() -> work.apply(new KnowledgeRepository(ledger, policy, codecs)));
    }

    public <T> CompletableFuture<T> useBreeding(Function<BreedingRepository, CompletableFuture<T>> work) {
        Objects.requireNonNull(work);
        return submit(() -> work.apply(breedingRepository));
    }

    public <T> CompletableFuture<T> useGrowth(Function<GrowthRepository, CompletableFuture<T>> work) {
        Objects.requireNonNull(work);
        return submit(() -> work.apply(growthRepository));
    }

    public <T> CompletableFuture<T> useTraining(Function<TrainingRepository, CompletableFuture<T>> work) {
        Objects.requireNonNull(work);
        return submit(() -> work.apply(trainingRepository));
    }

    public <T> CompletableFuture<T> useGentlePlay(Function<GentlePlayRepository, CompletableFuture<T>> work) {
        Objects.requireNonNull(work);
        return submit(() -> work.apply(gentlePlayRepository));
    }

    private synchronized <T> CompletableFuture<T> submit(Supplier<CompletableFuture<T>> work) {
        Objects.requireNonNull(work);
        if(state!=State.READY)return CompletableFuture.failedFuture(new IllegalStateException("Storage not ready: "+state));
        var actual=new CompletableFuture<T>(); accepted.add(actual);
        actual.whenComplete((value,failure)->{synchronized(this){accepted.remove(actual);}});
        codecs.execute(()->{
            try { Objects.requireNonNull(work.get()).whenComplete((value,failure)->{
                if(failure==null) {
                    actual.complete(value);
                } else {
                    actual.completeExceptionally(failure);
                }
            }); } catch(Throwable failure){actual.completeExceptionally(failure);}
        });
        return actual.copy(); // Cancellation of a caller's view must not hide accepted work from shutdown.
    }
    public synchronized CompletableFuture<Void> closeAsync() {
        if (closing != null) return closing.copy();
        state = State.CLOSING;
        closing = new CompletableFuture<>();
        var drain = CompletableFuture.allOf(accepted.toArray(CompletableFuture[]::new)).handle((value, failure) -> null);
        lifecycle.execute(() -> finishClose(drain));
        lifecycle.shutdown();
        return closing.copy();
    }

    private void finishClose(CompletableFuture<?> drain) {
        Throwable error = null;
        try {
            drain.join();
            closeResources();
        } catch (Throwable failure) {
            error = failure;
        } finally {
            codecs.shutdown();
            state = State.CLOSED;
        }
        if (error == null) {
            closing.complete(null);
        } else {
            closing.completeExceptionally(error);
        }
    }
    private void initialize(Path directory,ServerConfig.Storage config,Duration busyTimeout) throws Exception {
        if(config.provider()==ServerConfig.Provider.POSTGRESQL)throw new IOException("Configured provider unavailable; no fallback");
        String file=config.sqlite().file();
        if(Set.of(SELECTION,LOCK,NEXT,HytaleLedger.FILE,HytaleLedger.JOURNAL,HytaleLedger.FILE+".pending",HytaleLedger.FILE+".pending.tmp",
                HytaleLedger.HEAD,HytaleLedger.HEAD+".pending",HytaleLedger.HEAD+".pending.tmp",RocksLedger.DIRECTORY).contains(file))
            throw new IOException("Reserved storage filename");
        if (config.provider() == ServerConfig.Provider.ROCKSDB) RocksLedger.requireAvailable();
        Files.createDirectories(directory); directory=directory.toRealPath();
        Path pin=directory.resolve(SELECTION), lockFile=directory.resolve(LOCK), database=directory.resolve(file);
        boolean previousLock=Files.exists(lockFile,LinkOption.NOFOLLOW_LINKS);
        if(Files.isSymbolicLink(lockFile))throw new IOException("Storage lock symlink denied");
        lockChannel=FileChannel.open(lockFile,StandardOpenOption.CREATE,StandardOpenOption.WRITE);
        lock=lockChannel.tryLock(); if(lock==null)throw new IOException("Storage already owned");
        UUID identity;
        if(Files.exists(pin,LinkOption.NOFOLLOW_LINKS)) {
            var selection=read(pin);
            provider=selection.provider;
            if((config.provider()!=ServerConfig.Provider.AUTO && config.provider()!=provider)
                    || !selection.file.equals(locator(config,provider)) || !selection.phase.equals("READY"))
                throw new IOException("Storage selection incomplete/changed; explicit recovery required");
            identity=selection.id;
            ledger=openLedger(directory, config, provider, identity, busyTimeout, false);
        } else {
            if(previousLock || Files.exists(database,LinkOption.NOFOLLOW_LINKS) || Files.exists(directory.resolve(file+"-wal"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(file+"-shm"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(HytaleLedger.FILE),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(RocksLedger.DIRECTORY),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(HytaleLedger.JOURNAL),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(HytaleLedger.HEAD),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(HytaleLedger.HEAD+".pending"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(HytaleLedger.HEAD+".pending.tmp"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(HytaleLedger.FILE+".pending"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(HytaleLedger.FILE+".pending.tmp"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(directory.resolve(NEXT),LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Unclaimed/pre-existing storage artifacts; explicit recovery required");
            provider=config.provider()==ServerConfig.Provider.AUTO ? ServerConfig.Provider.NATIVE : config.provider();
            String locator=locator(config,provider);
            identity=UUID.randomUUID(); write(pin,new Selection(identity,provider,locator,"INITIALIZING")); syncDirectory(directory);
            ledger=openLedger(directory, config, provider, identity, busyTimeout, true);
            Path next=directory.resolve(NEXT);write(next,new Selection(identity,provider,locator,"READY"));
            Files.move(next,pin,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);syncDirectory(directory);
        }
        repository=TamingRepository.openRuntime(ledger,codecs).get();
        breedingRepository = new BreedingRepository(ledger, codecs, Clock.systemUTC());
        growthRepository = new GrowthRepository(ledger, codecs);
        trainingRepository = new TrainingRepository(ledger, growthRepository, codecs);
        gentlePlayRepository = new GentlePlayRepository(ledger, repository, codecs, Clock.systemUTC());
    }

    static PortableLedger openLedger(Path directory, ServerConfig.Storage config, ServerConfig.Provider provider,
                                     UUID identity, Duration busyTimeout, boolean create) throws IOException {
        return switch (provider) {
            case NATIVE -> {
                var file = directory.resolve(HytaleLedger.FILE);
                yield create ? HytaleLedger.create(file, identity) : HytaleLedger.open(file, identity);
            }
            case SQLITE -> {
                var file = directory.resolve(config.sqlite().file());
                yield (create ? SqliteLedger.create(file, identity, config.sqlite(), busyTimeout)
                        : SqliteLedger.open(file, identity, config.sqlite(), busyTimeout)).join();
            }
            case ROCKSDB -> {
                var path = directory.resolve(RocksLedger.DIRECTORY);
                yield create ? RocksLedger.create(path, identity) : RocksLedger.open(path, identity);
            }
            default -> throw new IOException("Configured provider unavailable; no fallback");
        };
    }

    static String locator(ServerConfig.Storage config, ServerConfig.Provider provider) {
        return switch (provider) {
            case NATIVE -> config.nativeStorage().resourceId().toString();
            case SQLITE -> config.sqlite().file();
            case ROCKSDB -> RocksLedger.DIRECTORY;
            default -> throw new IllegalArgumentException("Unresolved storage provider");
        };
    }
    record Selection(UUID id,ServerConfig.Provider provider,String file,String phase) {}
    static Selection read(Path pin) throws IOException {
        if(!Files.isRegularFile(pin,LinkOption.NOFOLLOW_LINKS) || Files.size(pin)>4096)throw new IOException("Invalid storage selection");
        String text=Files.readString(pin,StandardCharsets.UTF_8);
        String[] lines=text.split("\n",-1);
        if(lines.length!=6 || !lines[0].equals("genesis-storage-v1") || !lines[5].isEmpty())throw new IOException("Unknown storage selection");
        var provider=switch(lines[1]) {
            case "sqlite" -> ServerConfig.Provider.SQLITE;
            case "rocksdb" -> ServerConfig.Provider.ROCKSDB;
            case "native", "hytale_native" -> ServerConfig.Provider.NATIVE;
            default -> throw new IOException("Unknown storage provider");
        };
        UUID id=UUID.fromString(lines[2]); if(!id.toString().equals(lines[2]))throw new IOException("Invalid storage identity");
        if(!lines[4].equals("READY") && !lines[4].equals("INITIALIZING"))throw new IOException("Unknown storage phase");
        return new Selection(id,provider,lines[3],lines[4]);
    }
    static void write(Path file,Selection value) throws IOException {
        byte[] bytes=("genesis-storage-v1\n"+value.provider.name().toLowerCase(Locale.ROOT)+"\n"+value.id+"\n"+value.file+"\n"+value.phase+"\n").getBytes(StandardCharsets.UTF_8);
        try(var channel=FileChannel.open(file,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
            var buffer=ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);
        }
    }
    static void syncDirectory(Path path)throws IOException {try(var channel=FileChannel.open(path,StandardOpenOption.READ)){channel.force(true);}}
    private void closeResources() throws IOException {
        try (var _ = lockChannel; var _ = lock) {
            if (ledger != null) ledger.closeAsync().join();
        } finally {
            ledger = null;
            lock = null;
            lockChannel = null;
        }
    }
}
