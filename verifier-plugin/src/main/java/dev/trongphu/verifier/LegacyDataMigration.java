package dev.trongphu.verifier;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.stream.Stream;

/**
 * Moves the legacy PluginVerifier data directory to AetherisVerifier without merging or
 * overwriting two independently populated data directories.
 */
public final class LegacyDataMigration {
    private LegacyDataMigration() {}

    /**
     * @return true when the legacy directory was moved, false when no migration was needed.
     * @throws IOException if both directories contain data or the migration cannot be completed.
     */
    public static boolean migrate(Path legacy, Path current) throws IOException {
        if (!Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Legacy data path is not a directory: " + legacy);
        }
        if (legacy.toAbsolutePath().normalize().equals(current.toAbsolutePath().normalize())) return false;

        if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("New data path exists and is not a directory: " + current);
            }
            try (Stream<Path> children = Files.list(current)) {
                if (children.findAny().isPresent()) {
                    throw new IOException("Both legacy and new data directories contain files. "
                            + "No files were overwritten. Merge them manually after stopping the server: "
                            + legacy + " -> " + current);
                }
            }
            Files.delete(current);
        }

        try {
            Files.move(legacy, current, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(legacy, current);
        }
        return true;
    }
}
