package dev.trongphu.verifier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LegacyDataMigrationTest {
    @Test
    void movesLegacyDataIntoNewDirectory(@TempDir Path temp) throws Exception {
        Path legacy = temp.resolve("PluginVerifier");
        Path current = temp.resolve("AetherisVerifier");
        Files.createDirectories(legacy.resolve("bots"));
        Files.writeString(legacy.resolve("config.yml"), "language: vi\n");
        Files.writeString(legacy.resolve("verifier.db"), "database");
        Files.writeString(legacy.resolve("bots/package-lock.json"), "{}");

        assertTrue(LegacyDataMigration.migrate(legacy, current));
        assertFalse(Files.exists(legacy));
        assertEquals("language: vi\n", Files.readString(current.resolve("config.yml")));
        assertEquals("database", Files.readString(current.resolve("verifier.db")));
        assertEquals("{}", Files.readString(current.resolve("bots/package-lock.json")));
    }

    @Test
    void removesOnlyAnEmptyDestinationDirectoryBeforeMoving(@TempDir Path temp) throws Exception {
        Path legacy = Files.createDirectory(temp.resolve("PluginVerifier"));
        Path current = Files.createDirectory(temp.resolve("AetherisVerifier"));
        Files.writeString(legacy.resolve("config.yml"), "language: en\n");

        assertTrue(LegacyDataMigration.migrate(legacy, current));
        assertEquals("language: en\n", Files.readString(current.resolve("config.yml")));
    }

    @Test
    void refusesToMergeTwoPopulatedDirectoriesAndPreservesBoth(@TempDir Path temp) throws Exception {
        Path legacy = Files.createDirectory(temp.resolve("PluginVerifier"));
        Path current = Files.createDirectory(temp.resolve("AetherisVerifier"));
        Files.writeString(legacy.resolve("verifier.db"), "old-db");
        Files.writeString(current.resolve("verifier.db"), "new-db");

        IOException error = assertThrows(IOException.class, () -> LegacyDataMigration.migrate(legacy, current));
        assertTrue(error.getMessage().contains("Both legacy and new data directories"));
        assertEquals("old-db", Files.readString(legacy.resolve("verifier.db")));
        assertEquals("new-db", Files.readString(current.resolve("verifier.db")));
    }

    @Test
    void doesNothingWhenLegacyDirectoryDoesNotExist(@TempDir Path temp) throws Exception {
        assertFalse(LegacyDataMigration.migrate(temp.resolve("PluginVerifier"), temp.resolve("AetherisVerifier")));
        assertFalse(Files.exists(temp.resolve("AetherisVerifier")));
    }
}
