package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.control.*;
import dev.ifelse.zirion.genesis.core.control.*;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;

/** Explicit synthetic trusted rights and fear; not a native provider or a cooling model. */
final class RetryTestScene implements AutoCloseable {
    final ExecutorService world = Executors.newSingleThreadExecutor(r -> new Thread(r,"retry-test-world"));
    final NpcAuthority authority;
    final NpcAuthority.Publisher publisher;
    final BeforeContactChecks checks = new BeforeContactChecks(ForkJoinPool.commonPool());
    final ContactAdmission admission;
    final StateVersion subject = new StateVersion(UUID.randomUUID(),4), config = new StateVersion(UUID.randomUUID(),1);
    volatile StateVersion auth = new StateVersion(UUID.randomUUID(),2), fearSubject = subject;
    volatile Gate permission = Gate.PASS;
    volatile OptionalInt fear = OptionalInt.of(9);
    final AtomicInteger reads = new AtomicInteger();
    final TestClock clock = new TestClock(CLOCK,ZoneOffset.UTC);
    RetryTestScene() {
        var source = ContentId.parse("test:retry_authority");
        authority = new NpcAuthority(Map.of(source,Set.of(NpcAuthority.Domain.values())));
        publisher = authority.enroll(source); authority.freeze();
        publisher.publish(NPC,authority.read(NPC).version(),new NpcAuthority.Observation(Optional.of(Origin.VANILLA_WILD),
                Optional.of(new Ownership(OwnerState.UNOWNED,Optional.empty())),Optional.of(new NpcAuthority.Controller(ClaimState.UNCLAIMED,Optional.empty()))));
        admission = new ContactAdmission(authority,checks);
    }
    ContactAdmission.Frame frame(Request request) {
        if (!Thread.currentThread().getName().equals("retry-test-world")) throw new IllegalStateException("World executor required");
        reads.incrementAndGet();
        return new ContactAdmission.Frame(authority.read(NPC),new ContactAdmission.Conditions(NPC,Optional.of(subject),Gate.PASS,Gate.PASS,
                Gate.PASS,Optional.of(RestorationFixtures.BINDING),Optional.of(RestorationFixtures.ready(request,subject)),Gate.PASS,Gate.PASS,false),
                new Authorization(request,Optional.ofNullable(auth),permission,Gate.UNKNOWN),Optional.of(config),Gate.PASS);
    }
    SessionResumeCoordinator.RetryFrame retryFrame(Request request) {
        var current = fear;
        return new SessionResumeCoordinator.RetryFrame(frame(request),current.isPresent()
                ? Optional.of(new SessionResumeCoordinator.Fear(fearSubject,current.getAsInt())) : Optional.empty());
    }
    CompletableFuture<SessionResumeCoordinator.Resumed> retry(TamingRepository repo,UUID operation,UUID previous,UUID next,UUID actor) {
        return new SessionResumeCoordinator(repo,admission,clock).retry(operation,previous,next,actor,this::retryFrame,world,Duration.ofSeconds(2));
    }
    CompletableFuture<SessionResumeCoordinator.Resumed> resume(TamingRepository repo,UUID session) {
        return new SessionResumeCoordinator(repo,admission,clock).resume(UUID.randomUUID(),session,ACTOR,this::frame,world,Duration.ofSeconds(2));
    }
    @Override public void close() { world.shutdownNow(); authority.close(); }
    static final class TestClock extends Clock {
        private final AtomicReference<Instant> time;
        private final ZoneId zone;
        TestClock(Instant value,ZoneId zone) { this(new AtomicReference<>(value),zone); }
        private TestClock(AtomicReference<Instant> value,ZoneId zone) { this.time=value;this.zone=zone; }
        void set(Instant value) { time.set(value); }
        public ZoneId getZone() { return zone; }
        public Clock withZone(ZoneId value) { return new TestClock(time,value); }
        public Instant instant() { return time.get(); }
    }
}
