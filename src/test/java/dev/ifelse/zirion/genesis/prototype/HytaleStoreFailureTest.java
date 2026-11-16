package dev.ifelse.zirion.genesis.prototype;

import com.hypixel.hytale.codec.Codec;
import com.hypixel.hytale.codec.KeyedCodec;
import com.hypixel.hytale.codec.builder.BuilderCodec;
import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.HolderSystem;
import com.hypixel.hytale.component.system.RefSystem;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** Native ECS qualification in disposable memory stores, without an NPC plugin, world or disk provider. */
class HytaleStoreFailureTest {
    @Test
    void unloadAndLoadPreserveComponentsButInvalidateThePreviousReference() {
        try (var fixture = new Fixture()) {
            var original = fixture.spawn();
            var state = fixture.store.getComponent(original, fixture.runtimeType);
            state.counter = 37;
            var holder = fixture.store.removeEntity(original, RemoveReason.UNLOAD);
            assertFalse(original.isValid());
            assertEquals(0, fixture.store.getEntityCount());
            assertSame(state, holder.getComponent(fixture.runtimeType));
            var restored = fixture.store.addEntity(holder, AddReason.LOAD);
            assertNotNull(restored);
            assertTrue(restored.isValid());
            assertNotSame(original, restored);
            assertEquals(1, fixture.store.getEntityCount());
            assertSame(state, fixture.store.getComponent(restored, fixture.runtimeType));
            assertEquals(37, state.counter);
        }
    }

    @Test
    void holderCallbackFailureLeavesNoActiveEntityAndDoesNotUndoHolderChanges() {
        try (var fixture = new Fixture()) {
            var original = fixture.spawn();
            var holder = fixture.store.removeEntity(original, RemoveReason.UNLOAD);
            fixture.failure = Failure.HOLDER;
            assertThrows(InjectedFailure.class, () -> fixture.store.addEntity(holder, AddReason.LOAD));
            assertFalse(original.isValid());
            assertEquals(0, fixture.store.getEntityCount());
            assertEquals(91, holder.getComponent(fixture.runtimeType).counter);
            fixture.failure = Failure.NONE;
            var restored = fixture.store.addEntity(holder, AddReason.LOAD);
            assertNotNull(restored);
            assertEquals(91, fixture.store.getComponent(restored, fixture.runtimeType).counter);
            assertEquals("fixture", fixture.store.getComponent(restored, fixture.persistedType).identity);
        }
    }

    @Test
    void refCallbackFailureCanLeaveAnActiveEntityDespiteTheThrownException() {
        try (var fixture = new Fixture()) {
            var original = fixture.spawn();
            var holder = fixture.store.removeEntity(original, RemoveReason.UNLOAD);
            fixture.failure = Failure.REF;
            assertThrows(InjectedFailure.class, () -> fixture.store.addEntity(holder, AddReason.LOAD));
            var active = fixture.lastAdded;
            assertFalse(original.isValid());
            assertNotNull(active);
            assertTrue(active.isValid());
            assertEquals(1, fixture.store.getEntityCount());
            assertEquals("fixture", fixture.store.getComponent(active, fixture.persistedType).identity);
            // Do not retry add: its exception did not roll back the new representation.
        }
    }

    @Test
    void callerSuppliedReferenceExposesRegistrationAfterAnAddException() {
        try (var fixture = new Fixture()) {
            var original = fixture.spawn();
            var holder = fixture.store.removeEntity(original, RemoveReason.UNLOAD);
            var attempt = new Ref<>(fixture.store);
            assertFalse(attempt.isValid());
            fixture.failure = Failure.REF;
            assertThrows(InjectedFailure.class, () -> fixture.store.addEntity(holder, attempt, AddReason.LOAD));
            assertTrue(attempt.isValid());
            assertSame(attempt, fixture.lastAdded);
            assertEquals(1, fixture.store.getEntityCount());
            assertEquals("fixture", fixture.store.getComponent(attempt, fixture.persistedType).identity);
        }
    }

    @Test
    void removalByRefCallbackReturnsNullWithoutAnActiveRepresentation() {
        try (var fixture = new Fixture()) {
            var original = fixture.spawn();
            var holder = fixture.store.removeEntity(original, RemoveReason.UNLOAD);
            fixture.failure = Failure.REMOVE;
            var result = fixture.store.addEntity(holder, AddReason.LOAD);
            assertNull(result);
            assertFalse(original.isValid());
            assertFalse(fixture.lastAdded.isValid());
            assertEquals(0, fixture.store.getEntityCount());
        }
    }

    @Test
    void serializableCopyCannotProvePreservationOfRuntimeComponents() {
        try (var fixture = new Fixture()) {
            var ref = fixture.spawn();
            var state = fixture.store.getComponent(ref, fixture.runtimeType);
            state.counter = 37;
            var before = fixture.store.copySerializableEntity(ref);
            assertNull(before.getComponent(fixture.runtimeType));
            assertEquals(37, fixture.store.copyEntity(ref).getComponent(fixture.runtimeType).counter);
            state.counter = 91;
            var after = fixture.store.copySerializableEntity(ref);
            assertEquals(before, after);
            assertEquals(91, fixture.store.getComponent(ref, fixture.runtimeType).counter);
        }
    }

    private enum Failure { NONE, HOLDER, REF, REMOVE }
    private static final class InjectedFailure extends RuntimeException { }
    private static final class TestWorld { }

    public static final class Persisted implements Component<TestWorld> {
        static final BuilderCodec<Persisted> CODEC = BuilderCodec.builder(Persisted.class, Persisted::new)
                .append(new KeyedCodec<>("Identity", Codec.STRING), (c, v) -> c.identity = v, c -> c.identity).add()
                .build();
        private String identity = "fixture";
        @Override public Persisted clone() { var copy = new Persisted(); copy.identity = identity; return copy; }
        @Override public boolean equals(Object other) { return other instanceof Persisted p && identity.equals(p.identity); }
        @Override public int hashCode() { return identity.hashCode(); }
    }

    public static final class RuntimeState implements Component<TestWorld> {
        private int counter;
        @Override public RuntimeState clone() { var copy = new RuntimeState(); copy.counter = counter; return copy; }
    }

    private static final class Fixture implements AutoCloseable {
        private final ComponentRegistry<TestWorld> registry = new ComponentRegistry<>();
        private final ComponentType<TestWorld, Persisted> persistedType = registry.registerComponent(Persisted.class, "Fixture", Persisted.CODEC);
        private final ComponentType<TestWorld, RuntimeState> runtimeType = registry.registerComponent(RuntimeState.class, RuntimeState::new);
        private Failure failure = Failure.NONE;
        private Ref<TestWorld> lastAdded;
        private final Store<TestWorld> store;

        Fixture() {
            registry.registerSystem(new HolderSystem<TestWorld>() {
                @Override public Query<TestWorld> getQuery() { return persistedType; }
                @Override public void onEntityAdd(Holder<TestWorld> holder, AddReason reason, Store<TestWorld> store) {
                    if (failure == Failure.HOLDER) {
                        holder.getComponent(runtimeType).counter = 91;
                        throw new InjectedFailure();
                    }
                }
                @Override public void onEntityRemoved(Holder<TestWorld> holder, RemoveReason reason, Store<TestWorld> store) { }
            });
            registry.registerSystem(new RefSystem<TestWorld>() {
                @Override public Query<TestWorld> getQuery() { return persistedType; }
                @Override public void onEntityAdded(Ref<TestWorld> ref, AddReason reason, Store<TestWorld> store, CommandBuffer<TestWorld> buffer) {
                    lastAdded = ref;
                    if (failure == Failure.REF) throw new InjectedFailure();
                    if (failure == Failure.REMOVE) buffer.removeEntity(ref, RemoveReason.REMOVE);
                }
                @Override public void onEntityRemove(Ref<TestWorld> ref, RemoveReason reason, Store<TestWorld> store, CommandBuffer<TestWorld> buffer) { }
            });
            store = registry.addStore(new TestWorld(), new NoResourceStorage());
        }

        Ref<TestWorld> spawn() {
            var holder = registry.newHolder();
            holder.addComponent(persistedType, new Persisted());
            holder.addComponent(runtimeType, new RuntimeState());
            return java.util.Objects.requireNonNull(store.addEntity(holder, AddReason.SPAWN));
        }

        @Override public void close() { registry.shutdown(); }
    }

    /** No test resources exist; fail if a future change tries to perform provider IO. */
    private static final class NoResourceStorage implements IResourceStorage {
        @Override public <T extends Resource<E>, E> CompletableFuture<T> load(Store<E> store, ComponentRegistry.Data<E> data, ResourceType<E, T> type) {
            throw new AssertionError("Unexpected resource load");
        }
        @Override public <T extends Resource<E>, E> CompletableFuture<Void> save(Store<E> store, ComponentRegistry.Data<E> data, ResourceType<E, T> type, T resource) {
            throw new AssertionError("Unexpected resource save");
        }
        @Override public <T extends Resource<E>, E> CompletableFuture<Void> remove(Store<E> store, ComponentRegistry.Data<E> data, ResourceType<E, T> type) {
            throw new AssertionError("Unexpected resource remove");
        }
    }
}
