package net.sourceforge.tess4j.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Deletes temp directories on JVM exit, and those left behind by crashed JVMs.
 */
class ReliableTempCleanup {

    private static final String PREFIX = "tess4j_";
    private static final String LOCK_FILE_NAME = ".in_use.lock";
    private static final Duration LOCK_CREATION_GRACE = Duration.ofHours(1);

    /**
     * Directory name prefix unique to this JVM. The start time is included
     * because containers sharing a temp folder often have the same PID.
     */
    static final String JVM_PREFIX = PREFIX + ProcessHandle.current().pid() + "_"
            + ProcessHandle.current().info().startInstant().map(Instant::toEpochMilli).orElse(0L) + "_";

    /**
     * Deletes sibling directories left behind by exited JVMs of the same user.
     *
     * @param currentDir temp directory of this JVM
     */
    static void cleanupStaleDirectories(Path currentDir) {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(currentDir.getParent(), PREFIX + "*")) {
            UserPrincipal currentUser = Files.getOwner(currentDir);
            for (Path dir : stream) {
                // Never open lock files of this JVM (e.g. from another class loader):
                // on POSIX, closing any channel to a file drops the locks the process holds on it
                if (!dir.getFileName().toString().startsWith(JVM_PREFIX) && isAbandoned(dir, currentUser)) {
                    deleteRecursively(dir);
                }
            }
        } catch (IOException | DirectoryIteratorException ignored) {
            // Best-effort cleanup
        }
    }

    /**
     * Creates a lock file inside the newly created temp directory and holds an exclusive lock
     * for the lifetime of the JVM, then registers a shutdown hook for immediate cleanup.
     * @param tempDir
     * @throws java.io.IOException
     */
    static void registerForCleanup(Path tempDir) throws IOException {
        Path lockFile = tempDir.resolve(LOCK_FILE_NAME);
        
        // Keep channel and lock open for the entire JVM lifecycle; OS releases it automatically on exit
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = channel.tryLock();
        if (lock == null) {
            channel.close();
            throw new IOException("Could not acquire lock on temp directory: " + tempDir);
        }

        // Shutdown hook deletes immediately on Linux/macOS (on Windows the next JVM removes the loaded .dll)
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                lock.release();
                channel.close();
            } catch (IOException ignored) {}
            deleteRecursively(tempDir);
        }));
    }

    private static boolean isAbandoned(Path dir, UserPrincipal currentUser) {
        try {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                    || !currentUser.equals(Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS))) {
                return false;
            }

            Path lockFile = dir.resolve(LOCK_FILE_NAME);
            if (!Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
                // Another JVM may have created the directory but not its lock file yet
                Instant lastModified = Files.getLastModifiedTime(dir).toInstant();
                return lastModified.isBefore(Instant.now().minus(LOCK_CREATION_GRACE));
            }

            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.WRITE);
                    FileLock lock = channel.tryLock()) {
                return lock != null;
            }
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Deletes the lock file last, and only once everything else is gone, so
     * that a partially deleted directory is still recognized as abandoned.
     */
    private static void deleteRecursively(Path root) {
        Path lockFile = root.resolve(LOCK_FILE_NAME);
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> contents = walk
                    .filter(path -> !path.equals(root) && !path.equals(lockFile))
                    .sorted(Comparator.reverseOrder()) // Children before parent directories
                    .toList();

            boolean emptied = true;
            for (Path path : contents) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    emptied = false; // Expected on Windows while the .dll is still loaded
                }
            }

            if (emptied) {
                Files.deleteIfExists(lockFile);
                Files.deleteIfExists(root);
            }
        } catch (IOException | UncheckedIOException ignored) {
            // Best-effort cleanup; another JVM may be deleting the same directory
        }
    }
}
