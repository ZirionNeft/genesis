package dev.ifelse.zirion.genesis.prototype.compatibility;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NpcRoleFailureLabTest {
    private static final String WORLD = "cb09f7a4-46cf-40ca-bf89-4d19bd5bfe3c";
    private static final Path LAB = Path.of("run", NpcRoleFailureLab.DIRECTORY);

    @Test
    void explicitCanonicalWorldMustMatchTheDedicatedServerSentinel() {
        assertEquals(UUID.fromString(WORLD), NpcRoleFailureLab.validateWorld(LAB, WORLD, WORLD + "\n"));
    }

    @Test
    void ordinaryRunDirectoryAndFilesystemRootCannotEnableFaultInjection() {
        for (var path : new Path[]{Path.of("run"), Path.of("run", "genesis_failure_lab"), Path.of("/")}) {
            assertThrows(IllegalArgumentException.class, () -> NpcRoleFailureLab.validateWorld(path, WORLD, WORLD));
        }
    }

    @Test
    void missingMismatchedOrNoncanonicalWorldCannotEnableFaultInjection() {
        for (var value : new String[]{"", "1-1-1-1-1", WORLD.toUpperCase(), "not-a-uuid"}) {
            assertThrows(IllegalArgumentException.class, () -> NpcRoleFailureLab.validateWorld(LAB, value, value));
        }
        for (var sentinel : new String[]{"", UUID.randomUUID().toString(), WORLD + "\nother-world"}) {
            assertThrows(IllegalArgumentException.class, () -> NpcRoleFailureLab.validateWorld(LAB, WORLD, sentinel));
        }
    }
}
