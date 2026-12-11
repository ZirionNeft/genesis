package dev.ifelse.zirion.genesis.core.control;

import dev.ifelse.zirion.genesis.control.BeforeContactChecks;
import dev.ifelse.zirion.genesis.control.ContactAdmission;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.ifelse.zirion.genesis.core.control.NpcAuthorityTest.*;
import static org.junit.jupiter.api.Assertions.*;

class ContactAdmissionTest {
    private static final Request REQUEST = new Request(UUID.randomUUID(), UUID.randomUUID(), NPC, Intent.ADOPT);
    private static final StateVersion SUBJECT = new StateVersion(UUID.randomUUID(), 8), AUTH = new StateVersion(UUID.randomUUID(), 4), CONFIG = new StateVersion(UUID.randomUUID(), 1);
    private static final Duration BUDGET = Duration.ofSeconds(2);
    private static final class Scene {
        final NpcAuthorityTest.Scene known = new NpcAuthorityTest.Scene();
        final BeforeContactChecks checks;
        final ContactAdmission service;
        StateVersion authorizationVersion = AUTH, configVersion = CONFIG, subjectVersion = SUBJECT;
        Gate permission = Gate.PASS, enabled = Gate.PASS, available = Gate.PASS;
        int reads;
        Scene(Executor callbacks) {
            known.write(free(Origin.VANILLA_WILD)); checks = new BeforeContactChecks(callbacks); service = new ContactAdmission(known.authority, checks);
        }
        ContactAdmission.Frame frame() {
            reads++;
            return new ContactAdmission.Frame(known.authority.read(NPC), new ContactAdmission.Conditions(NPC, Optional.of(subjectVersion), available,
                    Gate.PASS, Gate.PASS, Optional.of(RestorationFixtures.BINDING), Optional.of(RestorationFixtures.ready(REQUEST, subjectVersion)), Gate.PASS, Gate.PASS, false),
                    new Authorization(REQUEST, Optional.ofNullable(authorizationVersion), permission, Gate.PASS), Optional.ofNullable(configVersion), enabled);
        }
        CompletableFuture<ContactAdmission.Result> prepare() { return service.prepare(REQUEST, this::frame, Runnable::run, BUDGET); }
    }
    private static ContactAdmission.Denied denied(CompletableFuture<ContactAdmission.Result> future) throws Exception {
        return assertInstanceOf(ContactAdmission.Denied.class, future.get(5, TimeUnit.SECONDS));
    }
    @Test void completeTrustedFramesPassAndBeforeIsRepeatedBeforeUse() throws Exception {
        var scene = new Scene(Runnable::run); var calls = new AtomicInteger();
        scene.checks.register(SOURCE, request -> { calls.incrementAndGet(); return CompletableFuture.completedFuture(true); }); scene.checks.freeze();
        var passed = assertInstanceOf(ContactAdmission.Passed.class, scene.prepare().get()); assertEquals(2, scene.reads); assertEquals(1, calls.get());
        assertInstanceOf(ContactAdmission.Passed.class, scene.service.revalidate(passed, scene::frame, Runnable::run, BUDGET).get()); assertEquals(2, calls.get());
        scene.permission = Gate.BLOCKED; assertInstanceOf(ContactAdmission.Denied.class, scene.service.revalidate(passed, scene::frame, Runnable::run, BUDGET).get());
    }
    @Test void unknownOrExternalOwnerControllerAndOriginPreventBeforeCallbacks() throws Exception {
        for (var observation : List.of(new NpcAuthority.Observation(Optional.of(Origin.UNKNOWN), Optional.empty(), Optional.empty()),
                owned(Origin.VANILLA_WILD, REQUEST.actorId(), OTHER))) {
            var scene = new Scene(Runnable::run);
            if (observation.provenance().orElseThrow() == Origin.UNKNOWN) {
                scene.known.source.withdraw(NPC, scene.known.authority.read(NPC).version());
            } else {
                scene.known.write(observation);
            }
            var calls = new AtomicInteger(); scene.checks.register(SOURCE, request -> { calls.incrementAndGet(); return CompletableFuture.completedFuture(true); }); scene.checks.freeze();
            assertFalse(denied(scene.prepare()).policyReasons().isEmpty()); assertEquals(0, calls.get());
        }
    }
    @Test void missingPermissionRevisionConfigurationAndDisabledTamingDeny() throws Exception {
        var scene = new Scene(Runnable::run); scene.checks.freeze(); scene.authorizationVersion = null;
        assertTrue(denied(scene.prepare()).policyReasons().contains(WildAdoptionPolicy.Reason.AUTHORIZATION_REVISION_UNVERIFIED));
        scene.authorizationVersion = AUTH; scene.configVersion = null;
        assertTrue(denied(scene.prepare()).failures().contains(ContactAdmission.Failure.CONFIGURATION_UNVERIFIED));
        scene.configVersion = CONFIG; scene.enabled = Gate.UNKNOWN;
        assertTrue(denied(scene.prepare()).failures().contains(ContactAdmission.Failure.TAMING_DISABLED));
    }
    @Test void beforeVetoExceptionNullAndUnfrozenRegistryNeverApprove() throws Exception {
        for (int scenario = 0; scenario < 5; scenario++) {
            var scene = new Scene(Runnable::run); final int choice = scenario;
            scene.checks.register(SOURCE, request -> switch (choice) {
                case 0 -> CompletableFuture.completedFuture(false); case 1 -> throw new IllegalStateException("listener failure");
                case 2 -> null; case 3 -> CompletableFuture.completedFuture(null); default -> CompletableFuture.completedFuture(true);
            });
            if (scenario != 4) scene.checks.freeze();
            assertTrue(denied(scene.prepare()).failures().contains(ContactAdmission.Failure.BEFORE_DENIED));
        }
    }
    @Test void timeoutAndLateCompletionDoNotApproveOrStartFollowingChecks() throws Exception {
        try (var executor = Executors.newSingleThreadExecutor()) {
            var scene = new Scene(executor); var pending = new CompletableFuture<Boolean>(); var started = new CountDownLatch(1); var later = new AtomicInteger();
            scene.checks.register(ContentId.parse("test:a"), request -> { started.countDown(); return pending; });
            scene.checks.register(ContentId.parse("test:b"), request -> { later.incrementAndGet(); return CompletableFuture.completedFuture(true); }); scene.checks.freeze();
            var result = scene.service.prepare(REQUEST, scene::frame, Runnable::run, Duration.ofMillis(100));
            assertTrue(started.await(5, TimeUnit.SECONDS)); var failure = denied(result);
            assertEquals(Optional.of(BeforeContactChecks.Outcome.TIMEOUT), failure.beforeOutcome());
            pending.complete(true); executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertEquals(0, later.get()); assertSame(failure, result.get()); assertEquals(1, scene.reads);
        }
    }
    @Test void callbackStillQueuedWhenAdmissionTimesOutIsNotInvoked() throws Exception {
        var queued = new ArrayDeque<Runnable>();
        var calls = new AtomicInteger();
        var scene = new Scene(queued::addLast);
        scene.checks.register(SOURCE, request -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(true);
        });
        scene.checks.freeze();

        var result = scene.service.prepare(REQUEST, scene::frame, Runnable::run, Duration.ofMillis(100));
        var failure = denied(result);
        assertEquals(Optional.of(BeforeContactChecks.Outcome.TIMEOUT), failure.beforeOutcome());
        queued.removeFirst().run();
        assertEquals(0, calls.get());
        assertEquals(1, scene.reads);
    }
    @Test void ownerControllerAbaDuringBeforeInvalidatesTheResult() throws Exception {
        var scene = new Scene(Runnable::run); var pending = new CompletableFuture<Boolean>(); scene.checks.register(SOURCE, request -> pending); scene.checks.freeze();
        var result = scene.prepare(); scene.known.write(owned(Origin.VANILLA_WILD, UUID.randomUUID(), OTHER)); scene.known.write(free(Origin.VANILLA_WILD)); pending.complete(true);
        assertTrue(denied(result).failures().contains(ContactAdmission.Failure.STATE_CHANGED));
    }
    @Test void permissionAndConfigurationVersionChangesDuringBeforeInvalidateApproval() throws Exception {
        for (boolean config : new boolean[]{false, true}) {
            var scene = new Scene(Runnable::run); var pending = new CompletableFuture<Boolean>(); scene.checks.register(SOURCE, request -> pending); scene.checks.freeze();
            var result = scene.prepare();
            if (config) {
                scene.configVersion = new StateVersion(CONFIG.epoch(), CONFIG.revision() + 1);
            } else {
                scene.authorizationVersion = new StateVersion(AUTH.epoch(), AUTH.revision() + 1);
            }
            pending.complete(true);
            assertTrue(denied(result).failures().contains(config ? ContactAdmission.Failure.CONFIGURATION_CHANGED : ContactAdmission.Failure.STATE_CHANGED));
        }
    }
    @Test void aNewLiveSubjectVersionInvalidatesBeforeAndAnAlreadyPassedAdmission() throws Exception {
        var scene = new Scene(Runnable::run);
        var pending = new CompletableFuture<Boolean>();
        scene.checks.register(SOURCE, request -> pending);
        scene.checks.freeze();
        var inFlight = scene.prepare();
        scene.subjectVersion = new StateVersion(SUBJECT.epoch(), SUBJECT.revision() + 1);
        pending.complete(true);
        assertTrue(denied(inFlight).failures().contains(ContactAdmission.Failure.STATE_CHANGED));

        var passed = assertInstanceOf(ContactAdmission.Passed.class, scene.prepare().get(5, TimeUnit.SECONDS));
        scene.subjectVersion = new StateVersion(SUBJECT.epoch(), SUBJECT.revision() + 2);
        assertTrue(denied(scene.service.revalidate(passed, scene::frame, Runnable::run, BUDGET))
                .failures().contains(ContactAdmission.Failure.STATE_CHANGED));
    }

    @Test void freshActorSubjectAndAvailabilityCannotBeSmuggledAcrossTheBeforeBoundary() throws Exception {
        var scene = new Scene(Runnable::run); var pending = new CompletableFuture<Boolean>(); scene.checks.register(SOURCE, request -> pending); scene.checks.freeze();
        var result = scene.prepare(); scene.available = Gate.BLOCKED; pending.complete(true);
        assertTrue(denied(result).policyReasons().contains(WildAdoptionPolicy.Reason.NPC_UNAVAILABLE));
        var good = scene.frame(); var wrong = new Request(REQUEST.operationId(), UUID.randomUUID(), NPC, Intent.ADOPT);
        var checked = scene.service.prepare(wrong, () -> good, Runnable::run, BUDGET);
        assertInstanceOf(ContactAdmission.Denied.class, checked.get());
    }
    @Test void foreignAuthorityAndCollectorErrorsAreDeniedWithoutMutation() throws Exception {
        var scene = new Scene(Runnable::run); scene.checks.freeze(); var original = scene.frame(); var foreign = new NpcAuthorityTest.Scene(); foreign.write(free(Origin.VANILLA_WILD));
        var forged = new ContactAdmission.Frame(foreign.authority.read(NPC), original.conditions(), original.authorization(), original.configurationVersion(), Gate.PASS);
        assertTrue(denied(scene.service.prepare(REQUEST, () -> forged, Runnable::run, BUDGET)).failures().contains(ContactAdmission.Failure.UNTRUSTED_AUTHORITY));
        assertTrue(denied(scene.service.prepare(REQUEST, () -> { throw new IllegalStateException(); }, Runnable::run, BUDGET)).failures().contains(ContactAdmission.Failure.COLLECTOR_ERROR));
    }
    @Test void checksRunOffWorldAndFreshCollectionReturnsToTheWorldExecutor() throws Exception {
        try (var callbacks = Executors.newSingleThreadExecutor(r -> new Thread(r, "before-contact-worker"));
             var world = Executors.newSingleThreadExecutor(r -> new Thread(r, "contact-world"))) {
            var scene = new Scene(callbacks); var threads = new CopyOnWriteArrayList<String>();
            scene.checks.register(SOURCE, request -> { assertEquals("before-contact-worker", Thread.currentThread().getName()); return CompletableFuture.completedFuture(true); }); scene.checks.freeze();
            var result = world.submit(() -> scene.service.prepare(REQUEST, () -> { threads.add(Thread.currentThread().getName()); return scene.frame(); }, world, BUDGET)).get();
            assertInstanceOf(ContactAdmission.Passed.class, result.get(5, TimeUnit.SECONDS)); assertEquals(List.of("contact-world", "contact-world"), threads);
        }
    }
    @Test void beforeRegistryIsClosedAndCallerSuppliedBeforeFlagCannotBypassAVeto() throws Exception {
        var scene = new Scene(Runnable::run); scene.checks.register(SOURCE, request -> CompletableFuture.completedFuture(false));
        assertThrows(IllegalStateException.class, () -> scene.checks.register(SOURCE, request -> CompletableFuture.completedFuture(true)));
        scene.checks.freeze(); assertThrows(IllegalStateException.class, () -> scene.checks.register(OTHER, request -> CompletableFuture.completedFuture(true)));
        assertEquals(Gate.PASS, scene.frame().authorization().beforeChecks()); assertTrue(denied(scene.prepare()).failures().contains(ContactAdmission.Failure.BEFORE_DENIED));
    }
}
