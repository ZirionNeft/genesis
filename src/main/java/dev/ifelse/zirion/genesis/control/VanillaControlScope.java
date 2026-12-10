package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.server.core.event.events.BootEvent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.plugin.PluginManager;
import com.hypixel.hytale.server.core.plugin.PluginState;
import com.hypixel.hytale.server.core.plugin.event.PluginSetupEvent;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Covers the external domain only while the audited server and Genesis are the sole code providers. */
final class VanillaControlScope implements ExternalNpcControl.Source {
    private static final String SERVER_SHA256 = "53c45cdc641b88372d38ac701c437ca5779d5d55ea830c67df4752edab4f848f";
    private static final Ownership UNOWNED = new Ownership(OwnerState.UNOWNED, Optional.empty());
    private static final Ownership UNKNOWN = new Ownership(OwnerState.UNKNOWN, Optional.empty());
    private static final NpcAuthority.Controller UNCLAIMED = new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty());

    private final JavaPlugin genesis;
    private final StateVersion version = new StateVersion(UUID.randomUUID(), 1);
    private volatile PluginManager manager;
    private volatile ReentrantReadWriteLock.ReadLock readLock;
    private volatile boolean foreignSeen;
    private volatile boolean booted;

    VanillaControlScope(JavaPlugin genesis) {
        this.genesis = genesis;
        genesis.getEventRegistry().registerGlobal(PluginSetupEvent.class, event -> {
            if (!audited(event.getPlugin())) foreignSeen = true;
        });
    }

    void reportAtBoot() {
        genesis.getEventRegistry().register(BootEvent.class, ignored -> {
            booted = true;
            genesis.getLogger().atInfo().log("Genesis vanilla NPC control scope=%s", current() ? "READY" : "UNKNOWN");
        });
    }

    void start() {
        try {
            var origin = PluginManager.class.getProtectionDomain().getCodeSource();
            if (origin == null) return;
            var digest = MessageDigest.getInstance("SHA-256");
            try (var bytes = new DigestInputStream(Files.newInputStream(Path.of(origin.getLocation().toURI())), digest)) {
                bytes.transferTo(java.io.OutputStream.nullOutputStream());
            }
            if (!SERVER_SHA256.equals(HexFormat.of().formatHex(digest.digest()))) return;

            var plugins = PluginManager.get();
            // The pinned implementation's public inventory is guarded by this same reentrant lock.
            // A world tick must deny instead of waiting for plugin lifecycle work.
            var field = PluginManager.class.getDeclaredField("lock");
            if (!field.trySetAccessible() || !(field.get(plugins) instanceof ReentrantReadWriteLock lock)) return;
            if (plugins.getPlugins().stream().anyMatch(plugin -> !audited(plugin))) foreignSeen = true;
            manager = plugins;
            readLock = lock.readLock();
        } catch (Exception | LinkageError unsupported) {
            genesis.getLogger().atWarning().log("Genesis vanilla NPC control scope unavailable (%s)", unsupported.getClass().getSimpleName());
        }
    }

    private boolean audited(Object plugin) {
        if (plugin == genesis) return true;
        if (plugin == null) return false;
        var type = plugin.getClass();
        return type.getClassLoader() == PluginManager.class.getClassLoader()
                && java.util.Objects.equals(type.getProtectionDomain().getCodeSource(),
                        PluginManager.class.getProtectionDomain().getCodeSource());
    }

    private boolean current() {
        var lock = readLock;
        if (!booted || foreignSeen || lock == null || !lock.tryLock()) return false;
        try {
            // In 0.8.0 the manager stays in START after BootEvent. Individual plugins become ENABLED.
            if (manager != PluginManager.get() || manager.getState() != PluginState.START || !genesis.isEnabled()) return false;
            var installed = manager.getPlugins();
            if (installed.stream().anyMatch(plugin -> !audited(plugin))) foreignSeen = true;
            return !foreignSeen && installed.contains(genesis);
        } finally {
            lock.unlock();
        }
    }

    @Override public ExternalNpcControl.Reading read(NpcIdentity npc) {
        return current() ? new ExternalNpcControl.Reading(npc, Optional.of(version), UNOWNED, UNCLAIMED)
                : new ExternalNpcControl.Reading(npc, Optional.empty(), UNKNOWN, NpcAuthority.Controller.unknown());
    }

    @Override public boolean isCurrent(ExternalNpcControl.Reading reading) {
        return reading.version().filter(version::equals).isPresent() && current();
    }
}
