package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.systems.RoleChangeSystem;
import com.hypixel.hytale.server.npc.systems.RoleChangeSystem.RoleChangeQueue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Deque;
import java.util.HexFormat;

/** Cancellation is scoped to the exact request added by Genesis on the world thread. */
final class NativeRoleQueue {
    private static final NativeRoleQueue SUPPORTED = open();
    private final Field requests;
    private final Field requested;

    private NativeRoleQueue(Field requests, Field requested) {
        this.requests = requests;
        this.requested = requested;
    }

    static NativeRoleQueue supported() { return SUPPORTED; }

    Deque<?> requests(Store<EntityStore> store) {
        try {
            return (Deque<?>) requests.get(store.getResource(RoleChangeQueue.getResourceType()));
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Native role queue inaccessible", failure);
        }
    }

    boolean cancel(Store<EntityStore> store, Object request, Role role) {
        if (!requests(store).removeFirstOccurrence(request)) return false;
        try {
            requested.setBoolean(role, false);
            return true;
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Native role request flag inaccessible", failure);
        }
    }

    private static NativeRoleQueue open() {
        try {
            if (!matches(RoleChangeSystem.class, "c689fc02a1a30040b77c22273f47b94c24420ea44e3b6e54a5976ff61e37354b")
                    || !matches(RoleChangeQueue.class, "95baf0e17c8776ed37c6e569bd8413accdebd6da079cf10e3bfe4192b8b7fcbd")
                    || !matches(Role.class, "52b69e2e4134ae0be72051d06c0cf4de4522ecf9f3b2d5e4d58d103f3db700df")) return null;
            var requests = RoleChangeQueue.class.getDeclaredField("requests");
            var requested = Role.class.getDeclaredField("roleChangeRequested");
            return requests.trySetAccessible() && requested.trySetAccessible() ? new NativeRoleQueue(requests, requested) : null;
        } catch (ReflectiveOperationException | IOException | NoSuchAlgorithmException | RuntimeException failure) {
            return null;
        }
    }

    private static boolean matches(Class<?> type, String expected) throws IOException, NoSuchAlgorithmException {
        try (var bytes = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return bytes != null && HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.readAllBytes())).equals(expected);
        }
    }
}
