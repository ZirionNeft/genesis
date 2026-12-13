package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NativeOwnedRoleTest {
    @Test void everyOwnedRoleFileMatchesItsPinnedFingerprint() throws Exception {
        for (var binding : NpcTamingCatalog.bundled().bindings()) {
            var path = Path.of("src/main/resources/Server/NPC/Roles/Genesis/" + binding.controlled() + ".json");
            var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Files.readAllBytes(path)));
            assertEquals(digest, binding.ownedFingerprint().sha256(), binding.storageId());
        }
    }
}
