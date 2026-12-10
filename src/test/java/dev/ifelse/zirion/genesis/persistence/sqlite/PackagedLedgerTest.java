package dev.ifelse.zirion.genesis.persistence.sqlite;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

class PackagedLedgerTest {
    @TempDir Path directory;
    @Test void driverNativeResourcesAndLicensesArePresentAndStandaloneJarCanCommitAndReopen() throws Exception {
        String plugin = System.getProperty("genesis.pluginJar");
        try (var jar = new JarFile(plugin)) {
            assertNotNull(jar.getJarEntry("org/sqlite/JDBC.class"));
            assertNotNull(jar.getJarEntry("META-INF/services/java.sql.Driver"));
            assertNotNull(jar.getJarEntry("META-INF/maven/org.xerial/sqlite-jdbc/LICENSE"));
            assertNotNull(jar.getJarEntry("META-INF/maven/org.xerial/sqlite-jdbc/LICENSE.zentus"));
            for (String resource : new String[]{"Mac/aarch64/libsqlitejdbc.dylib", "Mac/x86_64/libsqlitejdbc.dylib", "Linux/x86_64/libsqlitejdbc.so", "Windows/x86_64/sqlitejdbc.dll"}) {
                assertNotNull(jar.getJarEntry("org/sqlite/native/" + resource), resource);
            }
            assertNull(jar.getJarEntry("com/hypixel/hytale/Main.class"));
        }
        String testClasses = Path.of(PackagedLedgerWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        Path special = directory.resolve("spaces #? unicode й"); Files.createDirectory(special);
        var output = directory.resolve("packaged.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-native-access=ALL-UNNAMED", "-cp",
                plugin + java.io.File.pathSeparator + testClasses, PackagedLedgerWorker.class.getName(), special.resolve("ledger.db").toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), () -> read(output)); assertTrue(Files.readString(output).contains("PACKAGED_LEDGER_PASS"));
        } finally { if (process.isAlive()) process.destroyForcibly(); }
    }
    private static String read(Path output) { try { return Files.readString(output); } catch (Exception failure) { return failure.toString(); } }
}
