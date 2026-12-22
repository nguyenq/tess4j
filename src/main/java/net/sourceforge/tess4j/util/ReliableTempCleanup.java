package net.sourceforge.tess4j.util;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.stream.Stream;

public class ReliableTempCleanup {

    private static final String PREFIX = "tess4j_";
    private static final String LOCK_FILE_NAME = ".in_use.lock";

    /**
     * Call this at application startup before creating a new temp directory.
     * Deletes any leftover directories from previous JVM runs whose locks are released.
     */
    public static void cleanupStaleDirectories() {
        Path baseTempDir = Paths.get(System.getProperty("java.io.tmpdir"));

        try (DirectoryStream<Path> stream = Files.newDirectoryStream(baseTempDir, PREFIX + "*")) {
            for (Path dir : stream) {
                if (!Files.isDirectory(dir)) continue;

                Path lockFile = dir.resolve(LOCK_FILE_NAME);
                if (isDirectoryAbandoned(lockFile)) {
                    deleteRecursively(dir);
                }
            }
        } catch (IOException ignored) {
            // Best-effort cleanup; ignore permissions issues on other users' folders
        }
    }

    /**
     * Creates a lock file inside the newly created temp directory and holds an exclusive lock
     * for the lifetime of the JVM, then registers a shutdown hook for immediate cleanup.
     * @param tempDir
     * @throws java.io.IOException
     */
    public static void registerForCleanup(Path tempDir) throws IOException {
        Path lockFile = tempDir.resolve(LOCK_FILE_NAME);
        
        // Keep channel and lock open for the entire JVM lifecycle; OS releases it automatically on exit
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = channel.tryLock();
        if (lock == null) {
            channel.close();
            throw new IOException("Could not acquire lock on temp directory: " + tempDir);
        }

        // Shutdown hook deletes immediately on Linux/macOS (and deletes unlocked files on Windows)
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                lock.release();
                channel.close();
            } catch (IOException ignored) {}
            deleteRecursively(tempDir);
        }));
    }

    private static boolean isDirectoryAbandoned(Path lockFile) {
        if (!Files.exists(lockFile)) {
            return true; // No lock file means creation crashed early or it's stale
        }
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock != null) {
                lock.release();
                return true; // Lock succeeded, meaning the owning JVM has exited
            }
        } catch (IOException ignored) {
            // File is actively locked by another running JVM instance
        }
        return false;
    }

    private static void deleteRecursively(Path root) {
        if (!Files.exists(root)) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()) // Delete children before parent directories
                .forEach(path -> {
                    try {
                        System.out.println(path);
                        Files.deleteIfExists(path);
                    } catch (IOException ignored) {
                        // Expected on Windows if the .dll is still mapped in memory at exit
                    }
                });
        } catch (IOException ignored) {}
    }
}
