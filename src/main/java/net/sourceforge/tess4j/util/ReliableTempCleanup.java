package net.sourceforge.tess4j.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.UserPrincipal;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Deletes temp directories on JVM exit, and those left behind by crashed JVMs.
 * <p>
 * A JVM holds the lock on the lock file in its directory until it exits. Only
 * the holder of that lock may delete the contents, and it deletes the lock file
 * last. A directory without a lock file is deleted only if it is empty.
 */
class ReliableTempCleanup {

    private static final String PREFIX = "tess4j_";
    private static final String LOCK_FILE_NAME = ".in_use.lock";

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
                if (!dir.getFileName().toString().startsWith(JVM_PREFIX) && isOwnedDirectory(dir, currentUser)) {
                    deleteIfAbandoned(dir);
                }
            }
        } catch (IOException | DirectoryIteratorException ignored) {
            // Best-effort cleanup
        }
    }

    /**
     * Locks the newly created temp directory for the lifetime of the JVM and registers a
     * shutdown hook for immediate cleanup.
     *
     * @param tempDir
     * @return <code>false</code> if another JVM considered the directory abandoned before it
     * was locked, and deleted it
     * @throws java.io.IOException
     */
    static boolean registerForCleanup(Path tempDir) throws IOException {
        Path lockFile = tempDir.resolve(LOCK_FILE_NAME);
        UserPrincipal owner;
        FileChannel channel; // Kept open for the entire JVM lifecycle; OS releases the lock automatically on exit
        try {
            owner = Files.getOwner(tempDir, LinkOption.NOFOLLOW_LINKS);
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (IOException e) {
            if (Files.exists(tempDir, LinkOption.NOFOLLOW_LINKS)) {
                throw e;
            }
            return false;
        }

        // The lock may be on a file that another JVM has just deleted
        if (!lock(channel) || !Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) {
            channel.close();
            return false;
        }

        // Shutdown hook deletes immediately on Linux/macOS (on Windows the next JVM removes the loaded .dll)
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (isOwnedDirectory(tempDir, owner)) {
                deleteContents(tempDir);
            }
            try {
                channel.close();
            } catch (IOException ignored) {}
            deleteIfEmpty(tempDir);
        }));
        return true;
    }

    private static boolean lock(FileChannel channel) {
        try {
            return channel.tryLock() != null;
        } catch (IOException e) {
            // Not supported by some network file systems. Other JVMs cannot lock
            // the file either, so they do not delete the directory.
            return true;
        }
    }

    /**
     * Checks that a path is a real directory of the given user. In a shared
     * temp folder, other users can create directories and links with any name.
     */
    static boolean isOwnedDirectory(Path dir, UserPrincipal owner) {
        try {
            return Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                    && owner.equals(Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS));
        } catch (IOException e) {
            return false;
        }
    }

    private static void deleteIfAbandoned(Path dir) {
        try (FileChannel channel = FileChannel.open(dir.resolve(LOCK_FILE_NAME), StandardOpenOption.WRITE)) {
            if (channel.tryLock() == null) {
                return; // In use
            }
            deleteContents(dir);
        } catch (NoSuchFileException e) {
            // Not locked yet, or only the empty directory is left
        } catch (IOException e) {
            return;
        }
        deleteIfEmpty(dir);
    }

    /**
     * Deletes the lock file last, and only once everything else is gone, so
     * that a partially deleted directory is still recognized as abandoned.
     */
    private static void deleteContents(Path root) {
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
            }
        } catch (IOException | UncheckedIOException ignored) {
            // Best-effort cleanup
        }
    }

    private static void deleteIfEmpty(Path dir) {
        try {
            Files.deleteIfExists(dir);
        } catch (IOException ignored) {
            // Not empty
        }
    }
}
